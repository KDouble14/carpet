package io.github.kdouble.carpet.router;

import io.github.kdouble.carpet.store.entity.ModelRow;
import io.github.kdouble.carpet.store.entity.RoutingGroup;
import org.springframework.stereotype.Component;

/**
 * 路由组闸门（PLAN §4.5）：降级不是「随便找个能用的」，能力不满足就不许降到那里。
 * <p>没有闸门的降级比不降级更糟：用户以为还在用支持工具调用的模型，实际落到一个不支持的，
 * 表现为「工具调着调着没了」，查起来极费时间。
 */
@Component
public class GuardEvaluator {

  public record Verdict(boolean pass, String reason) {
    static Verdict ok() {
      return new Verdict(true, null);
    }

    static Verdict no(String reason) {
      return new Verdict(false, reason);
    }
  }

  /**
   * @param baselineOutputPrice 首选成员的价格，用于 maxPriceRatio（可为 null，表示没有比较基准）
   */
  public Verdict check(RoutingGroup group, ModelRow model, Double baselineOutputPrice) {
    if (group == null || !group.hasGuards()) return Verdict.ok();

    if (group.requireTools() && !model.supportsTools()) {
      return Verdict.no("model does not support tool calling");
    }
    // 上下文窗口未知（没采集到）时不拦：宁可放行，也不要因为元数据缺失把候选全排掉
    if (group.minContext() != null && model.contextWindow() != null
        && model.contextWindow() < group.minContext()) {
      return Verdict.no("context window " + model.contextWindow() + " < required " + group.minContext());
    }
    if (group.maxPriceRatio() != null && baselineOutputPrice != null && baselineOutputPrice > 0) {
      double limit = baselineOutputPrice * group.maxPriceRatio();
      if (model.outputPrice() > limit) {
        return Verdict.no("output price " + model.outputPrice() + " > " + limit
            + " (" + group.maxPriceRatio() + "x of " + baselineOutputPrice + ")");
      }
    }
    return Verdict.ok();
  }
}
