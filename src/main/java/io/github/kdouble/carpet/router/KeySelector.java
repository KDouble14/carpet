package io.github.kdouble.carpet.router;

import io.github.kdouble.carpet.store.crypto.CryptoService;
import io.github.kdouble.carpet.store.entity.ProviderKey;
import io.github.kdouble.carpet.store.repository.ProviderKeyRepository;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Key 选择（PLAN §P1）：priority → 健康状态 → weight 轮询，外加粘性与半开探活。
 * <p>挑选顺序：
 * <ol>
 *   <li>先用粘性会话记住的那把（如果它还能用）</li>
 *   <li>priority 数值小的优先</li>
 *   <li>同 priority 内：HEALTHY &gt; HALF_OPEN &gt; DEGRADED</li>
 *   <li>同一档内按 weight 做加权轮询（weight 越大被选中的比例越高）</li>
 *   <li>冷却到期的 DISABLED 只允许一个探活请求（HALF_OPEN 语义）</li>
 * </ol>
 */
@Component
public class KeySelector {
  private static final Logger log = LoggerFactory.getLogger(KeySelector.class);

  public record Selected(ProviderKey key, String secret) {}

  private final ProviderKeyRepository keys;
  private final CryptoService crypto;
  private final StickyRouter sticky;
  /** providerId → 加权轮询的游标。 */
  private final Map<String, Integer> cursors = new ConcurrentHashMap<>();
  /** 正在探活的 Key（冷却到期后只放一个请求进来）。 */
  private final Set<String> probing = ConcurrentHashMap.newKeySet();

  public KeySelector(ProviderKeyRepository keys, CryptoService crypto, StickyRouter sticky) {
    this.keys = keys;
    this.crypto = crypto;
    this.sticky = sticky;
  }

  /** 没有可用 Key 时返回 null，由调用方决定怎么报错。 */
  public Selected pick(String providerId, String sessionId, Set<String> exclude) {
    long now = System.currentTimeMillis();
    List<ProviderKey> candidates = new ArrayList<>();
    for (ProviderKey k : keys.findByProvider(providerId)) {
      if (exclude != null && exclude.contains(k.id())) continue;
      if (!KeyHealth.selectable(k, now) && !KeyHealth.cooldownExpired(k, now)) continue;
      candidates.add(k);
    }
    if (candidates.isEmpty()) return null;

    // 1) 粘性优先：会话记得的那把还能用就继续用它（省钱：prompt cache 命中）
    String stickyKeyId = sticky.keyFor(sessionId);
    if (stickyKeyId != null) {
      for (ProviderKey k : candidates) {
        if (k.id().equals(stickyKeyId) && claim(k, now)) {
          return new Selected(k, crypto.decrypt(k.secretCipher()));
        }
      }
    }

    // 2) 排序 + 加权轮询，遇到探活名额被占就换下一把
    candidates.sort(Comparator
        .comparingInt(ProviderKey::priority)
        .thenComparingInt(k -> healthRank(k, now))
        .thenComparing(ProviderKey::id));
    List<ProviderKey> ordered = new ArrayList<>(candidates);
    while (!ordered.isEmpty()) {
      ProviderKey chosen = weightedPick(providerId, ordered, now);
      if (chosen == null) return null;
      if (claim(chosen, now)) {
        return new Selected(chosen, crypto.decrypt(chosen.secretCipher()));
      }
      ordered.remove(chosen);
    }
    return null;
  }

  /** 冷却到期的 DISABLED：抢到一个探活名额才能选（否则等别人试完）。同时把库里状态标成 HALF_OPEN，管理台才看得见。 */
  private boolean claim(ProviderKey k, long now) {
    if (!KeyHealth.cooldownExpired(k, now)) return true;
    boolean won = probing.add(k.id());
    if (won) {
      keys.markHalfOpen(k.id(), now);
      log.info("key {} cooldown expired -> HALF_OPEN probe", k.hint());
    }
    return won;
  }

  /** 探活结束（成功或失败都要还名额）。 */
  public void releaseProbe(String keyId) {
    if (keyId != null) probing.remove(keyId);
  }

  /**
   * 健康档位：数字小的先选。
   * <p>**冷却到期要算作第一档**——否则池子里只要还有一把健康 Key，禁用的那把永远排最后、永远轮不到探活，
   * 等于永久废掉（这是 P1 自测抓到的真 bug）。
   */
  static int healthRank(ProviderKey k, long now) {
    if (KeyHealth.cooldownExpired(k, now)) return 0;
    return switch (k.health()) {
      case ProviderKey.HEALTHY, ProviderKey.HALF_OPEN -> 0;
      default -> 1; // DEGRADED
    };
  }

  /** 在「同 priority + 同健康档」的第一组里按 weight 轮询。 */
  private ProviderKey weightedPick(String providerId, List<ProviderKey> ordered, long now) {
    ProviderKey head = ordered.get(0);
    List<ProviderKey> bucket = ordered.stream()
        .filter(k -> k.priority() == head.priority() && healthRank(k, now) == healthRank(head, now))
        .toList();
    int total = bucket.stream().mapToInt(k -> Math.max(1, k.weight())).sum();
    int n = cursors.merge(providerId, 1, Integer::sum);
    int point = Math.floorMod(n, total);
    for (ProviderKey k : bucket) {
      point -= Math.max(1, k.weight());
      if (point < 0) return k;
    }
    return bucket.get(bucket.size() - 1);
  }

  /** 供测试/管理台查看当前探活中的 Key。 */
  public Set<String> probingKeys() {
    return Set.copyOf(probing);
  }
}
