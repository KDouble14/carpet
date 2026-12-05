package io.github.kdouble.carpet.provider;

import java.io.InputStream;

/**
 * 上游的原始响应。P0–P3 原则上不解析 body：status 决定是否透传，body 是字节流，
 * 由调用方负责关闭。
 */
public record UpstreamResponse(int status, String contentType, InputStream body) {}
