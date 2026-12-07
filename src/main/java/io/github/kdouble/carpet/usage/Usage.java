package io.github.kdouble.carpet.usage;

/**
 * 一次调用的 token 用量。
 * <p>{@code estimated} 很重要：上游没给 usage 时我们只能估，**必须标出来**，
 * 否则账单页上「精确」和「猜的」混在一起，用户会据此做错误决策。
 */
public record Usage(long promptTokens, long completionTokens, long cachedTokens, long reasoningTokens,
                    long totalTokens, boolean estimated) {

  public static final Usage EMPTY = new Usage(0, 0, 0, 0, 0, true);

  public static Usage of(long prompt, long completion, long cached, long reasoning) {
    return new Usage(prompt, completion, cached, reasoning, prompt + completion, false);
  }

  /** 带上估算标记（上游没回 usage 时用）。 */
  public Usage asEstimated() {
    return new Usage(promptTokens, completionTokens, cachedTokens, reasoningTokens, totalTokens, true);
  }

  public Usage plus(Usage o) {
    if (o == null) return this;
    return new Usage(promptTokens + o.promptTokens, completionTokens + o.completionTokens,
        cachedTokens + o.cachedTokens, reasoningTokens + o.reasoningTokens, totalTokens + o.totalTokens,
        estimated || o.estimated);
  }
}
