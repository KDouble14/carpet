package io.github.kdouble.carpet.store.entity;

/**
 * 发给客户端的网关 Key（表 gateway_key）。
 * <p>存两样东西：SHA-256 哈希（鉴权用，和原来一样）+ 加密的明文（管理台「看一眼」用，V4 起）。
 * 明文密文只在 loopback-only 的管理接口里解出来，请求日志和常规列表都不带。
 */
public record GatewayKey(
    String id,
    String name,
    String tokenHash,
    String tokenHint,
    /** AES-GCM 密文（IV || ciphertext）；V4 之前建的 Key 这里是 null，reveal 会给出明确提示。 */
    byte[] tokenCipher,
    boolean enabled,
    String allowedModels,
    Long dailyTokenLimit,
    Double dailyCostLimit,
    Long lastUsedAt,
    long createdAt,
    long updatedAt) {}
