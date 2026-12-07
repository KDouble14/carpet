package io.github.kdouble.carpet.usage;

/** 一条请求台账（表 request_log）。字段含义见 V3__request_log.sql。 */
public record RequestLogRow(
    Long id,
    long ts,
    String traceId,
    String subject,
    String route,
    String modelActual,
    String providerId,
    String keyId,
    String keyHint,
    int status,
    boolean stream,
    long latencyMs,
    Long ttftMs,
    long promptTokens,
    long completionTokens,
    long cachedTokens,
    long reasoningTokens,
    long totalTokens,
    boolean estimated,
    double cost,
    String fallbackReason,
    String errorCode,
    boolean clientAborted) {}
