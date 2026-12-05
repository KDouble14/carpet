package io.github.kdouble.carpet.common;

import java.util.LinkedHashMap;
import java.util.Map;

/** 与 OpenAI 一致的错误体：{"error":{"message":..,"type":..,"param":null,"code":..}} */
public record ApiError(Map<String, Object> error) {

  public static ApiError of(String type, String code, String message) {
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("message", message);
    body.put("type", type);
    body.put("param", null);
    body.put("code", code);
    return new ApiError(body);
  }
}
