package io.github.kdouble.carpet.router;

import io.github.kdouble.carpet.store.entity.ProviderKey;
import io.github.kdouble.carpet.store.repository.ProviderKeyRepository;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 把健康状态机的结论落到数据库。
 * <p>并发要点（PLAN §P1 已知坑）：{@code fail_streak} 用 {@code fail_streak + 1} 在 SQL 里自增，
 * 避免「读出来 +1 再写回去」在并发下丢计数。状态字段则用刚读到的快照算出来的值覆盖。
 */
@Component
public class KeyHealthService {
  private static final Logger log = LoggerFactory.getLogger(KeyHealthService.class);

  private final ProviderKeyRepository keys;
  /** 每个 Key 上一次的 fail_streak，仅用于让日志好读（真值以数据库为准）。 */
  private final Map<String, Integer> lastStreak = new ConcurrentHashMap<>();

  public KeyHealthService(ProviderKeyRepository keys) {
    this.keys = keys;
  }

  /** 成功：清零并回到 HEALTHY。本来干净就不写库。 */
  public ProviderKey success(ProviderKey k) {
    long now = System.currentTimeMillis();
    ProviderKey next = KeyHealth.onSuccess(k, now);
    if (next == k) return k;
    keys.clearFailure(k.id(), now);
    lastStreak.remove(k.id());
    log.info("key {} recovered -> HEALTHY", k.hint());
    return next;
  }

  /** 失败：按分类升级状态并落库。 */
  public ProviderKey failure(ProviderKey k, FailureClass cls) {
    long now = System.currentTimeMillis();
    ProviderKey next = KeyHealth.onFailure(k, cls, now);
    if (next == k) return k;
    keys.recordFailure(k.id(), next.health(), next.disabledUntil(), next.disabledReason(), now);
    lastStreak.put(k.id(), next.failStreak());
    log.warn("key {} {} -> {} (streak={}, until={})",
        k.hint(), cls, next.health(), next.failStreak(), next.disabledUntil());
    return next;
  }
}
