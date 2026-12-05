package io.github.kdouble.carpet.gateway.stream;

import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.io.InputStream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 流式搬运：上游的字节原样写给客户端，边读边 flush。不解析、不重组 SSE 帧。
 * 两种中断要分清楚——客户端断开（关上游、停止）与上游中断（给客户端发 SSE error 事件）。
 */
@Component
public class SseForwarder {
  private static final Logger log = LoggerFactory.getLogger(SseForwarder.class);

  /** @return 实际写给客户端的字节数 */
  public long forward(String traceId, HttpServletResponse res, InputStream upstream, String contentType)
      throws IOException {
    res.setStatus(200);
    res.setContentType(contentType == null || contentType.isBlank() ? "text/event-stream;charset=UTF-8" : contentType);
    res.setHeader("Cache-Control", "no-cache");
    res.setHeader("X-Accel-Buffering", "no"); // 经 Nginx / Vite 代理时关掉攒批
    res.flushBuffer();                        // 先把响应头发出去，客户端立刻知道已开始

    long total = 0;
    boolean clientGone = false;
    byte[] buf = new byte[8192];
    try (upstream) {
      ServletOutputStream out = res.getOutputStream();
      int n;
      while ((n = upstream.read(buf)) != -1) {
        try {
          out.write(buf, 0, n);
          out.flush();
          total += n;
        } catch (IOException e) {
          clientGone = true;
          log.warn("[{}] client_disconnected after {} bytes: {}", traceId, total, e.toString());
          break; // try-with-resources 会顺手关掉上游连接，别再替已离开的客户端烧 token
        }
      }
    } catch (IOException e) {
      log.warn("[{}] upstream_interrupted after {} bytes: {}", traceId, total, e.toString());
      writeErrorEvent(res, "upstream_interrupted", "upstream connection closed mid-stream");
      return total;
    }
    if (!clientGone) {
      log.info("[{}] stream completed, {} bytes", traceId, total);
    }
    return total;
  }

  private static void writeErrorEvent(HttpServletResponse res, String code, String message) {
    String payload = "{\"error\":{\"message\":\"" + message + "\",\"type\":\"upstream_error\",\"code\":\"" + code + "\"}}";
    try {
      res.getOutputStream().println("event: error");
      res.getOutputStream().println("data: " + payload);
      res.getOutputStream().println();
      res.getOutputStream().flush();
    } catch (IOException ignored) {
      // 客户端已经不在了
    }
  }
}
