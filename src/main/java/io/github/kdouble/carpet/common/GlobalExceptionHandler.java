package io.github.kdouble.carpet.common;

import java.io.IOException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.servlet.resource.NoResourceFoundException;

/** 所有接口抛出的异常在这里统一成 OpenAI 风格的错误体。 */
@RestControllerAdvice
public class GlobalExceptionHandler {
  private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

  @ExceptionHandler(ApiException.class)
  public ResponseEntity<ApiError> api(ApiException e) {
    return ResponseEntity.status(e.status()).body(ApiError.of(e.type(), e.code(), e.getMessage()));
  }

  @ExceptionHandler(HttpMessageNotReadableException.class)
  public ResponseEntity<ApiError> unreadable(HttpMessageNotReadableException e) {
    return ResponseEntity.badRequest()
        .body(ApiError.of("invalid_request_error", "malformed_json", "request body is not valid JSON: " + rootMessage(e)));
  }

  @ExceptionHandler(IOException.class)
  public void clientGone(IOException e) {
    // 多半是客户端断开（流式输出写到一半）。响应已提交，不做任何事。
    log.debug("I/O while writing response: {}", e.toString());
  }

  @ExceptionHandler(NoResourceFoundException.class)
  public ResponseEntity<ApiError> noResource(NoResourceFoundException e) {
    // 浏览器顺带请求 /favicon.ico 这类静态资源时走到这里。这是客户端找错东西，
    // 不是服务端故障：按 404 回，且不要打堆栈（否则日志里全是红字噪音）。
    return ResponseEntity.status(HttpStatus.NOT_FOUND)
        .body(ApiError.of("invalid_request_error", "not_found", "No such endpoint: " + e.getResourcePath()));
  }

  @ExceptionHandler(Exception.class)
  public ResponseEntity<ApiError> unexpected(Exception e) {
    log.error("unhandled exception", e);
    return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
        .body(ApiError.of("server_error", "internal_error", e.getClass().getSimpleName() + ": " + e.getMessage()));
  }

  private static String rootMessage(Throwable t) {
    Throwable c = t;
    while (c.getCause() != null && c.getCause() != c) c = c.getCause();
    return c.getMessage();
  }
}
