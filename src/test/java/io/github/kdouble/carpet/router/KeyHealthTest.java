package io.github.kdouble.carpet.router;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kdouble.carpet.store.entity.ProviderKey;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class KeyHealthTest {
  private static final long NOW = 1_700_000_000_000L;

  private static ProviderKey key(String health, int streak, Long until) {
    return new ProviderKey("pk_1", "xf", "k", new byte[] {1}, "sk-****abcd", "fp", 1, 0,
        health, streak, until, null, null, NOW - 10_000, NOW - 10_000);
  }

  @Test
  @DisplayName("成功 → HEALTHY，连续失败与冷却清零")
  void successResets() {
    ProviderKey degraded = key(ProviderKey.DEGRADED, 2, NOW + 5000);
    ProviderKey after = KeyHealth.onSuccess(degraded, NOW);
    assertEquals(ProviderKey.HEALTHY, after.health());
    assertEquals(0, after.failStreak());
    assertNull(after.disabledUntil());
    assertNull(after.disabledReason());
  }

  @Test
  @DisplayName("本来就干净 → 返回同一个对象（调用方据此跳过写库）")
  void successOnCleanKeyIsNoop() {
    ProviderKey clean = key(ProviderKey.HEALTHY, 0, null);
    assertSame(clean, KeyHealth.onSuccess(clean, NOW));
  }

  @Test
  @DisplayName("CREDENTIAL → 直接 DISABLED，冷却 30 秒（不经过 DEGRADED）")
  void credentialDisablesImmediately() {
    ProviderKey after = KeyHealth.onFailure(key(ProviderKey.HEALTHY, 0, null), FailureClass.CREDENTIAL, NOW);
    assertEquals(ProviderKey.DISABLED, after.health());
    assertEquals(1, after.failStreak());
    assertEquals("CREDENTIAL", after.disabledReason());
    assertEquals(NOW + 30_000L, after.disabledUntil());
  }

  @Test
  @DisplayName("QUOTA 同样直接禁用")
  void quotaDisablesImmediately() {
    assertEquals(ProviderKey.DISABLED,
        KeyHealth.onFailure(key(ProviderKey.HEALTHY, 0, null), FailureClass.QUOTA, NOW).health());
  }

  @Test
  @DisplayName("退避指数增长：30s → 2min → 10min → 30min 封顶")
  void backoffGrows() {
    assertEquals(30_000L, KeyHealth.backoffMs(1));
    assertEquals(120_000L, KeyHealth.backoffMs(2));
    assertEquals(600_000L, KeyHealth.backoffMs(3));
    assertEquals(1_800_000L, KeyHealth.backoffMs(4));
    assertEquals(1_800_000L, KeyHealth.backoffMs(99));
  }

  @Test
  @DisplayName("反复失败的 Key 冷却越来越长（fail_streak 即位阶）")
  void repeatedFailureGetsLongerCooldown() {
    ProviderKey first = KeyHealth.onFailure(key(ProviderKey.HEALTHY, 0, null), FailureClass.CREDENTIAL, NOW);
    ProviderKey second = KeyHealth.onFailure(first, FailureClass.CREDENTIAL, NOW + 30_000);
    assertEquals(2, second.failStreak());
    assertEquals(NOW + 30_000 + 120_000, second.disabledUntil());
  }

  @Test
  @DisplayName("RATE_LIMIT → 先降级 + 30 秒短冷却；连续第 3 次才升级成禁用")
  void rateLimitDegradesFirst() {
    ProviderKey first = KeyHealth.onFailure(key(ProviderKey.HEALTHY, 0, null), FailureClass.RATE_LIMIT, NOW);
    assertEquals(ProviderKey.DEGRADED, first.health());
    assertEquals(NOW + KeyHealth.RATE_LIMIT_COOLDOWN_MS, first.disabledUntil());

    ProviderKey third = KeyHealth.onFailure(key(ProviderKey.HEALTHY, 2, null), FailureClass.RATE_LIMIT, NOW);
    assertEquals(ProviderKey.DISABLED, third.health());
    assertEquals(NOW + 600_000L, third.disabledUntil());
  }

  @Test
  @DisplayName("UPSTREAM → 只降级不设冷却；连坏 3 次才禁用")
  void upstreamDegradesThenDisables() {
    ProviderKey one = KeyHealth.onFailure(key(ProviderKey.HEALTHY, 0, null), FailureClass.UPSTREAM, NOW);
    assertEquals(ProviderKey.DEGRADED, one.health());
    assertNull(one.disabledUntil());

    ProviderKey three = KeyHealth.onFailure(key(ProviderKey.HEALTHY, 2, null), FailureClass.UPSTREAM, NOW);
    assertEquals(ProviderKey.DISABLED, three.health());
    assertEquals(NOW + 600_000L, three.disabledUntil());
  }

  @Test
  @DisplayName("REQUEST / MODEL_GONE / CONTEXT_OVERFLOW 不碰 Key（最关键的一条）")
  void requestFailuresDoNotTouchKey() {
    ProviderKey clean = key(ProviderKey.HEALTHY, 0, null);
    assertSame(clean, KeyHealth.onFailure(clean, FailureClass.REQUEST, NOW));
    assertSame(clean, KeyHealth.onFailure(clean, FailureClass.MODEL_GONE, NOW));
    assertSame(clean, KeyHealth.onFailure(clean, FailureClass.CONTEXT_OVERFLOW, NOW));
  }

  @Test
  @DisplayName("可选性：DISABLED 永不入选，冷却到期的可以让选择器按半开探活处理")
  void selectableRules() {
    assertTrue(KeyHealth.selectable(key(ProviderKey.HEALTHY, 0, null), NOW));
    assertTrue(KeyHealth.selectable(key(ProviderKey.HALF_OPEN, 1, null), NOW));
    assertTrue(KeyHealth.selectable(key(ProviderKey.DEGRADED, 1, null), NOW));
    // 降级 + 冷却中 → 不选
    assertFalse(KeyHealth.selectable(key(ProviderKey.DEGRADED, 1, NOW + 10_000), NOW));
    assertTrue(KeyHealth.selectable(key(ProviderKey.DEGRADED, 1, NOW - 10_000), NOW));
    // 禁用 → 一律不在 selectable 里，但冷却到了算「可探活」
    ProviderKey disabled = key(ProviderKey.DISABLED, 1, NOW - 1);
    assertFalse(KeyHealth.selectable(disabled, NOW));
    assertTrue(KeyHealth.cooldownExpired(disabled, NOW));
    assertFalse(KeyHealth.cooldownExpired(key(ProviderKey.DISABLED, 1, NOW + 10_000), NOW));
    assertFalse(KeyHealth.cooldownExpired(key(ProviderKey.DISABLED, 1, null), NOW));
  }
}
