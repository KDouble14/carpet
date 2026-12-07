package io.github.kdouble.carpet.usage;

import io.github.kdouble.carpet.store.entity.ModelRow;

/**
 * 价格本（PLAN §6.1）：把 token 用量换算成钱。
 * <p>单价在库里是「每百万 token」，缓存读单价为 0 时回退到普通输入单价——
 * 宁可算贵一点，也别让缓存命中的部分凭空免费。
 */
public final class PriceBook {

  private PriceBook() {}

  /** 缓存读的 token 是提示词的一部分，不能既算普通价又算缓存价。 */
  public static Usage splitForPricing(Usage u) {
    long cached = Math.min(u.cachedTokens(), u.promptTokens());
    return new Usage(u.promptTokens() - cached, u.completionTokens(), cached, u.reasoningTokens(), u.totalTokens(),
        u.estimated());
  }

  public static double cost(ModelRow model, Usage usage) {
    if (model == null || usage == null) return 0d;
    Usage s = splitForPricing(usage);
    double input = s.promptTokens() * model.inputPrice();
    double cacheRead = s.cachedTokens() * (model.cacheReadPrice() > 0 ? model.cacheReadPrice() : model.inputPrice());
    double output = s.completionTokens() * model.outputPrice();
    return (input + cacheRead + output) / 1_000_000d;
  }
}
