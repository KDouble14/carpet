package io.github.kdouble.carpet.store.entity;

/** 上游密钥（表 provider_key）。明文永不落库，secretCipher 是 AES-GCM 密文。见 PLAN §5.2。 */
public record ProviderKey(
    String id,
    String providerId,
    String name,
    byte[] secretCipher,
    String hint,
    String fingerprint,
    int weight,
    int priority,
    String health,
    int failStreak,
    Long disabledUntil,
    String disabledReason,
    Long lastUsedAt,
    long createdAt,
    long updatedAt) {

  public static final String HEALTHY = "HEALTHY";
  public static final String DEGRADED = "DEGRADED";
  public static final String DISABLED = "DISABLED";
  public static final String HALF_OPEN = "HALF_OPEN";

  /** P0 的简化判断：没被禁用就能用。P1 换成带冷却与半开的状态机。 */
  public boolean usable() {
    return !DISABLED.equals(health);
  }
}
