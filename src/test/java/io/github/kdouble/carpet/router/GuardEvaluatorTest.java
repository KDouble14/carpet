package io.github.kdouble.carpet.router;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kdouble.carpet.store.entity.ModelRow;
import io.github.kdouble.carpet.store.entity.RoutingGroup;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class GuardEvaluatorTest {
  private final GuardEvaluator guards = new GuardEvaluator();

  private static ModelRow model(boolean tools, Integer context, double outputPrice) {
    return new ModelRow("xf/m", "xf", "m", "m", context, null, tools, false, false,
        0, outputPrice, 0, true, "manual", 0, 0);
  }

  private static RoutingGroup group(boolean requireTools, Integer minContext, Double maxPriceRatio) {
    return new RoutingGroup("daily", null, RoutingGroup.MODE_ORDER, requireTools, minContext, maxPriceRatio,
        true, 0, 0);
  }

  @Test
  @DisplayName("没配闸门 → 一律放行")
  void noGuardsPasses() {
    assertTrue(guards.check(group(false, null, null), model(false, 1000, 99), 1.0).pass());
  }

  @Test
  @DisplayName("require tools：不支持工具调用的模型不许降到这里")
  void requireTools() {
    assertFalse(guards.check(group(true, null, null), model(false, 128000, 1), 1.0).pass());
    assertTrue(guards.check(group(true, null, null), model(true, 128000, 1), 1.0).pass());
  }

  @Test
  @DisplayName("minContext：窗口太小不行；窗口未知时不拦（元数据缺失不该把候选全排掉）")
  void minContext() {
    assertFalse(guards.check(group(false, 64000, null), model(true, 8192, 1), 1.0).pass());
    assertTrue(guards.check(group(false, 64000, null), model(true, 128000, 1), 1.0).pass());
    assertTrue(guards.check(group(false, 64000, null), model(true, null, 1), 1.0).pass());
  }

  @Test
  @DisplayName("maxPriceRatio：比首选贵超过倍数就不许降级")
  void maxPriceRatio() {
    // 首选 1.0，ratio 1.5 → 上限 1.5
    assertTrue(guards.check(group(false, null, 1.5), model(true, 128000, 1.4), 1.0).pass());
    assertFalse(guards.check(group(false, null, 1.5), model(true, 128000, 2.0), 1.0).pass());
    // 没有基准（首选价格未知/为 0）→ 不拦
    assertTrue(guards.check(group(false, null, 1.5), model(true, 128000, 99), 0.0).pass());
  }

  @Test
  @DisplayName("被拦时要说得出原因（管理台与错误体都要用）")
  void reasonIsReadable() {
    GuardEvaluator.Verdict v = guards.check(group(true, null, null), model(false, 128000, 1), 1.0);
    assertEquals(false, v.pass());
    assertTrue(v.reason().contains("tool"), v.reason());
  }
}
