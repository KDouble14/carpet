package io.github.kdouble.carpet.admin;

import io.github.kdouble.carpet.common.ApiException;
import io.github.kdouble.carpet.store.crypto.TokenHash;
import io.github.kdouble.carpet.store.entity.GatewayKey;
import io.github.kdouble.carpet.store.repository.GatewayKeyRepository;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * /api/admin/gateway-keys —— 发给客户端的 cp_xxx。
 * 明文只在创建时的响应里出现一次（库里只有 SHA-256 哈希），丢了就重新生成一把。
 */
@RestController
@RequestMapping("/api/admin/gateway-keys")
public class GatewayKeyController {

  public record GatewayKeyIn(String name, String allowedModels, Long dailyTokenLimit, Double dailyCostLimit,
                             Boolean enabled) {}

  public record GatewayKeyView(String id, String name, String tokenHint, boolean enabled, String allowedModels,
                               Long dailyTokenLimit, Double dailyCostLimit, Long lastUsedAt, long createdAt) {
    static GatewayKeyView of(GatewayKey k) {
      return new GatewayKeyView(k.id(), k.name(), k.tokenHint(), k.enabled(), k.allowedModels(),
          k.dailyTokenLimit(), k.dailyCostLimit(), k.lastUsedAt(), k.createdAt());
    }
  }

  /** token 只在这一个响应里出现。 */
  public record CreatedKey(GatewayKeyView key, String token) {}

  private final GatewayKeyRepository gatewayKeys;

  public GatewayKeyController(GatewayKeyRepository gatewayKeys) {
    this.gatewayKeys = gatewayKeys;
  }

  @GetMapping
  public List<GatewayKeyView> list() {
    return gatewayKeys.findAll().stream().map(GatewayKeyView::of).toList();
  }

  @PostMapping
  public ResponseEntity<CreatedKey> create(@RequestBody GatewayKeyIn in) {
    String name = Admin.required(in.name(), "name");
    String token = TokenHash.randomToken("cp");
    long now = Admin.now();
    GatewayKey k = new GatewayKey(
        Admin.newId("gk"), name, TokenHash.sha256Hex(token), TokenHash.hint(token),
        Admin.firstNonNull(in.enabled(), Boolean.TRUE),
        Admin.blankToNull(in.allowedModels()), in.dailyTokenLimit(), in.dailyCostLimit(),
        null, now, now);
    gatewayKeys.insert(k);
    return ResponseEntity.status(HttpStatus.CREATED).body(new CreatedKey(GatewayKeyView.of(k), token));
  }

  @PutMapping("/{id}")
  public GatewayKeyView update(@PathVariable String id, @RequestBody GatewayKeyIn in) {
    GatewayKey old = get(id);
    GatewayKey k = new GatewayKey(
        old.id(),
        Admin.firstNonNull(Admin.blankToNull(in.name()), old.name()),
        old.tokenHash(), old.tokenHint(),
        Admin.firstNonNull(in.enabled(), old.enabled()),
        // 允许模型：null/未传 = 不改；空串 = 明确清空（否则「改成不限制」永远改不掉）
        in.allowedModels() == null ? old.allowedModels() : Admin.blankToNull(in.allowedModels()),
        Admin.firstNonNull(in.dailyTokenLimit(), old.dailyTokenLimit()),
        Admin.firstNonNull(in.dailyCostLimit(), old.dailyCostLimit()),
        old.lastUsedAt(), old.createdAt(), Admin.now());
    gatewayKeys.update(k);
    return GatewayKeyView.of(k);
  }

  @DeleteMapping("/{id}")
  public ResponseEntity<Void> delete(@PathVariable String id) {
    get(id);
    gatewayKeys.delete(id);
    return ResponseEntity.noContent().build();
  }

  private GatewayKey get(String id) {
    return gatewayKeys.find(id)
        .orElseThrow(() -> ApiException.notFound("gateway_key_not_found", "gateway key '" + id + "' does not exist"));
  }
}
