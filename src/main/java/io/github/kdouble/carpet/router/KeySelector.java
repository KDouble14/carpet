package io.github.kdouble.carpet.router;

import io.github.kdouble.carpet.store.crypto.CryptoService;
import io.github.kdouble.carpet.store.entity.ProviderKey;
import io.github.kdouble.carpet.store.repository.ProviderKeyRepository;
import org.springframework.stereotype.Component;

/**
 * P0 版 Key 选择：该 provider 下第一把没被禁用的 Key（按 priority, id）。
 * P1 换成：priority -> weight -> 粘性 + 健康状态机 + 冷却，接口保持不变。
 */
@Component
public class KeySelector {

  public record Selected(ProviderKey key, String secret) {}

  private final ProviderKeyRepository keys;
  private final CryptoService crypto;

  public KeySelector(ProviderKeyRepository keys, CryptoService crypto) {
    this.keys = keys;
    this.crypto = crypto;
  }

  /** 没有可用 Key 时返回 null，由调用方决定怎么报错。 */
  public Selected pick(String providerId) {
    return keys.findByProvider(providerId).stream()
        .filter(ProviderKey::usable)
        .findFirst()
        .map(k -> new Selected(k, crypto.decrypt(k.secretCipher())))
        .orElse(null);
  }
}
