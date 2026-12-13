package io.github.kdouble.carpet.admin;

import io.github.kdouble.carpet.common.ApiException;
import io.github.kdouble.carpet.store.crypto.CryptoService;
import io.github.kdouble.carpet.store.crypto.TokenHash;
import io.github.kdouble.carpet.store.entity.GatewayKey;
import io.github.kdouble.carpet.store.repository.GatewayKeyRepository;
import java.util.List;
import java.util.Map;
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
 * <p>明文存两处：创建响应里出现一次（和原来一样），另外从 V4 起在库里存一份加密的明文，
 * 管理台可以随时「看一眼」（{@code GET /{id}/token}）。这个接口在 {@code /api/admin/**} 下，
 * 只允许 loopback 访问，所以不会泄露到局域网。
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

  /** token 只在这两个响应里出现：创建 + 显式 reveal。 */
  public record CreatedKey(GatewayKeyView key, String token) {}

  public record RevealedToken(String id, String name, String token) {}

  private final GatewayKeyRepository gatewayKeys;
  private final CryptoService crypto;

  public GatewayKeyController(GatewayKeyRepository gatewayKeys, CryptoService crypto) {
    this.gatewayKeys = gatewayKeys;
    this.crypto = crypto;
  }

  @GetMapping
  public List<GatewayKeyView> list() {
    return gatewayKeys.findAll().stream().map(GatewayKeyView::of).toList();
  }

  /** 看一眼完整 Key（管理台的「眼睛」按钮）。旧 Key（V4 之前创建）没有存密文，给个明确的提示。 */
  @GetMapping("/{id}/token")
  public RevealedToken reveal(@PathVariable String id) {
    GatewayKey k = get(id);
    if (k.tokenCipher() == null || k.tokenCipher().length == 0) {
      throw ApiException.badRequest("token_not_stored",
          "这把 Key 创建于「明文存储」功能上线之前，看不了；删掉重建一把即可（调用方只需要换一次 Key）");
    }
    return new RevealedToken(k.id(), k.name(), crypto.decrypt(k.tokenCipher()));
  }

  @PostMapping
  public ResponseEntity<CreatedKey> create(@RequestBody GatewayKeyIn in) {
    String name = Admin.required(in.name(), "name");
    String token = TokenHash.randomToken("cp");
    long now = Admin.now();
    GatewayKey k = new GatewayKey(
        Admin.newId("gk"), name, TokenHash.sha256Hex(token), TokenHash.hint(token),
        crypto.encrypt(token),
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
        old.tokenHash(), old.tokenHint(), old.tokenCipher(),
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
