package io.github.kdouble.carpet.router;

import io.github.kdouble.carpet.store.entity.ProviderKey;
import java.util.List;

/**
 * 健康状态机（PLAN §4.4）。**纯函数**：给它一把 Key 和一次结果，算出新的 Key，不碰数据库。
 * <pre>
 *   HEALTHY ──连续失败>=2──► DEGRADED ──连续失败>=3──► DISABLED ──冷却到期──► HALF_OPEN
 *      ▲                                                                          │
 *      └──────────────────────── 探活成功 ─────────────────────────────────────────┘
 * </pre>
 * CREDENTIAL / QUOTA 不进 DEGRADED，直接 DISABLED（Key 已经废了，别浪费时间试）。
 * 退避级别借用 {@code fail_streak}：成功清零，所以「反复失败 → 冷却越来越长」自然成立，不需要额外列。
 */
public final class KeyHealth {
  /** 指数退避：30s → 2min → 10min → 30min（上限）。下标 = fail_streak - 1。 */
  public static final List<Long> BACKOFF_MS = List.of(30_000L, 120_000L, 600_000L, 1_800_000L);
  /** 429 的短冷却：限流是暂时的，先凉 30 秒再试，别一上来就长禁。 */
  public static final long RATE_LIMIT_COOLDOWN_MS = 30_000L;
  /** 连续失败到这个次数 → DEGRADED（仍可选，排最后）。 */
  public static final int DEGRADE_AT = 2;
  /** 连续失败到这个次数 → DISABLED（冷却期内不选）。 */
  public static final int DISABLE_AT = 3;

  private KeyHealth() {}

  /** 这一轮能不能被选中。DISABLED 一律不在候选里（冷却到期由选择器按 HALF_OPEN 探活，见 KeySelector）。 */
  public static boolean selectable(ProviderKey k, long now) {
    return switch (k.health()) {
      case ProviderKey.HEALTHY, ProviderKey.HALF_OPEN -> true;
      case ProviderKey.DEGRADED -> k.disabledUntil() == null || now >= k.disabledUntil();
      default -> false;
    };
  }

  /** 冷却是否已到期：DISABLED 的 Key 到期后可以当 HALF_OPEN 放一个探活请求。 */
  public static boolean cooldownExpired(ProviderKey k, long now) {
    return ProviderKey.DISABLED.equals(k.health()) && k.disabledUntil() != null && now >= k.disabledUntil();
  }

  /** 成功：一切清零。状态没变化时返回**同一个对象**，调用方据此跳过数据库写入。 */
  public static ProviderKey onSuccess(ProviderKey k, long now) {
    boolean clean = ProviderKey.HEALTHY.equals(k.health()) && k.failStreak() == 0
        && k.disabledUntil() == null && k.disabledReason() == null;
    if (clean) return k;
    return new ProviderKey(k.id(), k.providerId(), k.name(), k.secretCipher(), k.hint(), k.fingerprint(),
        k.weight(), k.priority(), ProviderKey.HEALTHY, 0, null, null, now, k.createdAt(), now);
  }

  /**
   * 失败：按分类决定新状态。不归咎于 Key 的分类（REQUEST / MODEL_GONE / CONTEXT_OVERFLOW）原样返回。
   */
  public static ProviderKey onFailure(ProviderKey k, FailureClass cls, long now) {
    if (!cls.blamesKey()) return k;
    int streak = k.failStreak() + 1;
    String state;
    Long until = null;
    switch (cls) {
      case CREDENTIAL, QUOTA -> {
        state = ProviderKey.DISABLED;
        until = now + backoffMs(streak);
      }
      case RATE_LIMIT -> {
        // 限流：先降级 + 短冷却；连续触发才升级成禁用 + 长冷却
        state = streak >= DISABLE_AT ? ProviderKey.DISABLED : ProviderKey.DEGRADED;
        until = now + (streak >= DISABLE_AT ? backoffMs(streak) : RATE_LIMIT_COOLDOWN_MS);
      }
      default -> { // UPSTREAM
        state = streak >= DISABLE_AT ? ProviderKey.DISABLED : ProviderKey.DEGRADED;
        until = streak >= DISABLE_AT ? now + backoffMs(streak) : null;
      }
    }
    return new ProviderKey(k.id(), k.providerId(), k.name(), k.secretCipher(), k.hint(), k.fingerprint(),
        k.weight(), k.priority(), state, streak, until, cls.name(), k.lastUsedAt(), k.createdAt(), now);
  }

  /** 第 {@code streak} 次连续失败对应的冷却时长。 */
  public static long backoffMs(int streak) {
    int idx = Math.max(0, Math.min(streak - 1, BACKOFF_MS.size() - 1));
    return BACKOFF_MS.get(idx);
  }
}
