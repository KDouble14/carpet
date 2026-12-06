package io.github.kdouble.carpet.router;

/**
 * 上游失败分类（PLAN §4.2）。整个容错逻辑的地基：归错类会导致灾难。
 * <p>最危险的一类错判是把 {@link #REQUEST} 当成可重试——一次坏请求会把池子里所有 Key
 * 依次打到失败并禁用，造成全站瘫痪。
 */
public enum FailureClass {
  /** 请求本身有问题（400 参数错 / schema 不合法）。绝不重试，绝不动 Key 和模型。 */
  REQUEST,
  /** Key 无效或没权限（401 / 403）。直接禁用这把 Key。 */
  CREDENTIAL,
  /** 余额/配额用尽（402 / insufficient_quota）。禁用，长冷却。 */
  QUOTA,
  /** 限流（429）。可重试：换 Key + 退避。 */
  RATE_LIMIT,
  /** 这个模型在上游没了（404 / model_not_found）。换模型，不动 Key。 */
  MODEL_GONE,
  /** 上游 5xx / 连不上 / 读超时。可重试：换 Key 再试。 */
  UPSTREAM,
  /** 上下文超长。不重试（同一个模型重试也没用），记下「此模型装不下」。 */
  CONTEXT_OVERFLOW;

  /** 能不能换一把 Key 再试。 */
  public boolean retryable() {
    return this == RATE_LIMIT || this == UPSTREAM;
  }

  /** 要不要动手改这把 Key 的健康状态。 */
  public boolean blamesKey() {
    return this == CREDENTIAL || this == QUOTA || this == RATE_LIMIT || this == UPSTREAM;
  }

  /** 要不要标记模型不可用 / 装不下。 */
  public boolean blamesModel() {
    return this == MODEL_GONE || this == CONTEXT_OVERFLOW;
  }
}
