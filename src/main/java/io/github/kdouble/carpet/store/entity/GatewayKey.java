package io.github.kdouble.carpet.store.entity;

/** 发给客户端的网关 Key（表 gateway_key）。只存 SHA-256 哈希。见 PLAN §4.9、§5.4。 */
public record GatewayKey(
    String id,
    String name,
    String tokenHash,
    String tokenHint,
    boolean enabled,
    String allowedModels,
    Long dailyTokenLimit,
    Double dailyCostLimit,
    Long lastUsedAt,
    long createdAt,
    long updatedAt) {}
