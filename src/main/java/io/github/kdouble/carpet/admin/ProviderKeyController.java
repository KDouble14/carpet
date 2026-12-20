package io.github.kdouble.carpet.admin;

import io.github.kdouble.carpet.admin.Admin;
import io.github.kdouble.carpet.common.ApiException;
import io.github.kdouble.carpet.store.crypto.CryptoService;
import io.github.kdouble.carpet.store.crypto.TokenHash;
import io.github.kdouble.carpet.store.entity.ProviderKey;
import io.github.kdouble.carpet.store.repository.ProviderKeyRepository;
import io.github.kdouble.carpet.store.repository.ProviderRepository;
import java.util.List;
import java.util.Set;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** /api/admin/provider-keys —— 上游 Key。明文只在创建 / 轮换的请求体里出现一次，之后只返回提示。 */
@RestController
@RequestMapping("/api/admin/provider-keys")
public class ProviderKeyController {
  private static final Set<String> HEALTH_STATES = Set.of(
      ProviderKey.HEALTHY, ProviderKey.DEGRADED, ProviderKey.DISABLED, ProviderKey.HALF_OPEN);

  public record KeyIn(String providerId, String name, String secret, Integer weight, Integer priority, String health) {}

  /** 永远不包含密文与指纹。额度字段来自内存缓存（null = 中转站不支持或还没刷到）。 */
  public record KeyView(String id, String providerId, String name, String hint, int weight, int priority,
                        String health, int failStreak, Long disabledUntil, String disabledReason, Long lastUsedAt,
                        Double quotaTotalUsd, Double quotaUsedUsd, Double quotaRemainingUsd, Long quotaCheckedAt,
                        String quotaError) {
    static KeyView of(ProviderKey k, UpstreamQuotaService.Quota q) {
      return new KeyView(k.id(), k.providerId(), k.name(), k.hint(), k.weight(), k.priority(), k.health(),
          k.failStreak(), k.disabledUntil(), k.disabledReason(), k.lastUsedAt(),
          q == null ? null : q.totalUsd(), q == null ? null : q.usedUsd(),
          q == null ? null : q.remainingUsd(), q == null ? null : q.checkedAt(),
          q == null ? null : q.error());
    }
  }

  private final ProviderKeyRepository keys;
  private final ProviderRepository providers;
  private final CryptoService crypto;
  private final UpstreamQuotaService quotas;

  public ProviderKeyController(ProviderKeyRepository keys, ProviderRepository providers, CryptoService crypto,
      UpstreamQuotaService quotas) {
    this.keys = keys;
    this.providers = providers;
    this.crypto = crypto;
    this.quotas = quotas;
  }

  @GetMapping
  public List<KeyView> list(@RequestParam(required = false) String providerId) {
    List<ProviderKey> rows = providerId == null || providerId.isBlank()
        ? keys.findAll() : keys.findByProvider(providerId);
    return rows.stream().map(k -> KeyView.of(k, quotas.cached(k.id()))).toList();
  }

  /** 立刻去中转站刷这把 Key 的额度（手动按钮）。后台每 5 分钟也会自动刷一轮。 */
  @PostMapping("/{id}/refresh-quota")
  public KeyView refreshQuota(@PathVariable String id) {
    ProviderKey k = keys.find(id)
        .orElseThrow(() -> ApiException.notFound("key_not_found", "provider key '" + id + "' does not exist"));
    return KeyView.of(k, quotas.refresh(id));
  }

  @PostMapping
  public ResponseEntity<KeyView> create(@RequestBody KeyIn in) {
    String providerId = Admin.required(in.providerId(), "providerId");
    String secret = Admin.required(in.secret(), "secret");
    if (providers.find(providerId).isEmpty()) {
      throw ApiException.badRequest("provider_not_found", "provider '" + providerId + "' does not exist");
    }
    String fingerprint = TokenHash.sha256Hex(secret);
    if (keys.findByFingerprint(fingerprint).isPresent()) {
      throw ApiException.conflict("this upstream key is already stored");
    }
    long now = Admin.now();
    ProviderKey k = new ProviderKey(
        Admin.newId("pk"), providerId, Admin.blankToNull(in.name()),
        crypto.encrypt(secret), TokenHash.hint(secret), fingerprint,
        Admin.firstNonNull(in.weight(), 1), Admin.firstNonNull(in.priority(), 0),
        healthOrDefault(in.health(), ProviderKey.HEALTHY), 0, null, null, null, now, now);
    keys.insert(k);
    return ResponseEntity.status(HttpStatus.CREATED).body(KeyView.of(k, null));
  }

  @PutMapping("/{id}")
  public KeyView update(@PathVariable String id, @RequestBody KeyIn in) {
    ProviderKey old = keys.find(id)
        .orElseThrow(() -> ApiException.notFound("key_not_found", "provider key '" + id + "' does not exist"));

    byte[] cipher = old.secretCipher();
    String hint = old.hint();
    String fingerprint = old.fingerprint();
    if (Admin.blankToNull(in.secret()) != null) {
      String rotated = in.secret().trim();
      String rotatedFp = TokenHash.sha256Hex(rotated);
      keys.findByFingerprint(rotatedFp).filter(other -> !other.id().equals(id)).ifPresent(other -> {
        throw ApiException.conflict("this upstream key is already stored as " + other.id());
      });
      cipher = crypto.encrypt(rotated);
      hint = TokenHash.hint(rotated);
      fingerprint = rotatedFp;
    }

    ProviderKey k = new ProviderKey(
        old.id(), old.providerId(),
        Admin.firstNonNull(Admin.blankToNull(in.name()), old.name()),
        cipher, hint, fingerprint,
        Admin.firstNonNull(in.weight(), old.weight()),
        Admin.firstNonNull(in.priority(), old.priority()),
        Admin.firstNonNull(healthOrDefault(in.health(), null), old.health()),
        old.failStreak(), old.disabledUntil(), old.disabledReason(), old.lastUsedAt(),
        old.createdAt(), Admin.now());
    keys.update(k);
    return KeyView.of(k, quotas.cached(id));
  }

  @DeleteMapping("/{id}")
  public ResponseEntity<Void> delete(@PathVariable String id) {
    if (keys.find(id).isEmpty()) {
      throw ApiException.notFound("key_not_found", "provider key '" + id + "' does not exist");
    }
    keys.delete(id);
    return ResponseEntity.noContent().build();
  }

  private static String healthOrDefault(String value, String fallback) {
    String v = Admin.blankToNull(value);
    if (v == null) return fallback;
    String upper = v.toUpperCase();
    if (!HEALTH_STATES.contains(upper)) {
      throw ApiException.badRequest("invalid_health", "health must be one of " + HEALTH_STATES);
    }
    return upper;
  }
}
