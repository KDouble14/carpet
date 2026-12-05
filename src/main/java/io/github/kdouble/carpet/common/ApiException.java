package io.github.kdouble.carpet.common;

/** OpenAI 风格的 API 错误：HTTP 状态 + type + code + message。见 PLAN §4.2、§5。 */
public class ApiException extends RuntimeException {
  private final int status;
  private final String type;
  private final String code;

  public ApiException(int status, String type, String code, String message) {
    super(message);
    this.status = status;
    this.type = type;
    this.code = code;
  }

  public int status() { return status; }
  public String type() { return type; }
  public String code() { return code; }

  public static ApiException badRequest(String code, String message) {
    return new ApiException(400, "invalid_request_error", code, message);
  }

  public static ApiException unauthorized(String code, String message) {
    return new ApiException(401, "invalid_request_error", code, message);
  }

  public static ApiException forbidden(String message) {
    return new ApiException(403, "invalid_request_error", "forbidden", message);
  }

  public static ApiException notFound(String code, String message) {
    return new ApiException(404, "invalid_request_error", code, message);
  }

  public static ApiException conflict(String message) {
    return new ApiException(409, "invalid_request_error", "conflict", message);
  }

  public static ApiException upstream(String code, String message) {
    return new ApiException(502, "upstream_error", code, message);
  }

  public static ApiException unavailable(String code, String message) {
    return new ApiException(503, "server_error", code, message);
  }
}
