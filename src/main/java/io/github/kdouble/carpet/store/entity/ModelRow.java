package io.github.kdouble.carpet.store.entity;

/** 模型（表 model），含能力位与单价（每百万 token）。id = provider_id/model_id。见 PLAN §5.3。 */
public record ModelRow(
    String id,
    String providerId,
    String modelId,
    String displayName,
    Integer contextWindow,
    Integer maxOutput,
    boolean supportsTools,
    boolean supportsVision,
    boolean supportsReasoning,
    double inputPrice,
    double outputPrice,
    double cacheReadPrice,
    boolean available,
    String source,
    long createdAt,
    long updatedAt) {}
