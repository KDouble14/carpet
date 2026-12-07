package io.github.kdouble.carpet.gateway.stream;

import io.github.kdouble.carpet.common.Json;
import io.github.kdouble.carpet.usage.Usage;
import io.github.kdouble.carpet.usage.UsageExtractor;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.http.HttpServletResponse;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

/**
 * 流式搬运：上游字节**原样**写给客户端，边读边 flush。
 * <p>唯一的两处介入，都是为了 P3 的计量，且都不改变客户端看到的内容：
 * <ol>
 *   <li>把 {@code usage} 从最后一帧里读出来（请求侧已加 {@code stream_options.include_usage}）；</li>
 *   <li>纯元数据的那一帧（{@code choices: []} 只带 usage）**不转发给客户端**——客户端要的是内容，
 *       突然多出一个空 choices 的块会让一些严格实现犯迷糊。</li>
 * </ol>
 * 两种中断要分清楚——客户端断开（关上游、停止）与上游中断（给客户端发 SSE error 事件）。
 */
@Component
public class SseForwarder {
  private static final Logger log = LoggerFactory.getLogger(SseForwarder.class);

  /** 一次流式转发的产出：字节数、usage、以及怎么结束的。 */
  public record StreamOutcome(long bytes, Usage usage, long dataChars, long ttftMs, boolean clientAborted,
                              boolean upstreamInterrupted) {}

  public StreamOutcome forward(String traceId, HttpServletResponse res, InputStream upstream, String contentType)
      throws IOException {
    res.setStatus(200);
    res.setContentType(contentType == null || contentType.isBlank() ? "text/event-stream;charset=UTF-8" : contentType);
    res.setHeader("Cache-Control", "no-cache");
    res.setHeader("X-Accel-Buffering", "no"); // 经 Nginx / Vite 代理时关掉攒批
    res.flushBuffer();                        // 先把响应头发出去，客户端立刻知道已开始

    ServletOutputStream out = res.getOutputStream();
    long startedAt = System.currentTimeMillis();
    long ttft = -1;
    long total = 0;
    long dataChars = 0;
    Usage usage = null;
    boolean clientGone = false;
    boolean dropNextBlank = false;

    ByteArrayOutputStream line = new ByteArrayOutputStream(512);
    byte[] buf = new byte[8192];
    try (upstream) {
      int n;
      while ((n = upstream.read(buf)) != -1) {
        for (int i = 0; i < n; i++) {
          line.write(buf[i]);
          if (buf[i] != '\n') continue;

          // 一整行到手：判断要不要丢、要不要读 usage
          String text = line.toString(StandardCharsets.UTF_8);
          line.reset();
          if (dropNextBlank && text.isBlank()) {
            dropNextBlank = false;
            continue;
          }
          dropNextBlank = false;

          JsonNode chunk = parseChunk(text);
          if (chunk != null) {
            Usage u = UsageExtractor.fromNode(chunk.get("usage"));
            if (u != null) usage = u;
            if (isUsageOnly(chunk)) {
              dropNextBlank = true; // 连同它后面那个空行一起丢掉
              continue;
            }
            dataChars += contentLength(chunk);
          }

          try {
            byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
            out.write(bytes);
            out.flush();
            total += bytes.length;
            if (ttft < 0) ttft = System.currentTimeMillis() - startedAt;
          } catch (IOException e) {
            clientGone = true;
            log.warn("[{}] client_disconnected after {} bytes: {}", traceId, total, e.toString());
            return new StreamOutcome(total, usage, dataChars, ttft, true, false);
          }
        }
      }
    } catch (IOException e) {
      log.warn("[{}] upstream_interrupted after {} bytes: {}", traceId, total, e.toString());
      writeErrorEvent(res, "upstream_interrupted", "upstream connection closed mid-stream");
      return new StreamOutcome(total, usage, dataChars, ttft, false, true);
    }
    if (!clientGone) {
      log.info("[{}] stream completed, {} bytes, usage={}", traceId, total,
          usage == null ? "none (will estimate)" : usage.totalTokens() + " tokens");
    }
    return new StreamOutcome(total, usage, dataChars, Math.max(ttft, 0), false, false);
  }

  /** 只认 {@code data: {...}} 这种行；其余（注释、event、空行、[DONE]）一律不当 JSON 解析。 */
  private static JsonNode parseChunk(String line) {
    if (line == null) return null;
    String t = line.strip();
    if (!t.startsWith("data:")) return null;
    String json = t.substring(5).strip();
    if (json.isEmpty() || !json.startsWith("{")) return null;
    try {
      return Json.readTree(json);
    } catch (RuntimeException e) {
      return null; // 上游发来半截 JSON？原样转发，不因为计量把流搞断
    }
  }

  /** {@code choices} 为空且带 usage → 纯元数据帧。 */
  private static boolean isUsageOnly(JsonNode chunk) {
    JsonNode choices = chunk.get("choices");
    if (choices == null || !choices.isArray() || !choices.isEmpty()) return false;
    JsonNode usage = chunk.get("usage");
    return usage != null && usage.isObject();
  }

  /** 这一帧的内容字符数，用于没有 usage 时的估算。 */
  private static long contentLength(JsonNode chunk) {
    JsonNode choices = chunk.get("choices");
    if (choices == null || !choices.isArray()) return 0;
    long chars = 0;
    for (JsonNode c : choices) {
      JsonNode delta = c.get("delta");
      if (delta == null) delta = c.get("message");
      JsonNode content = delta == null ? null : delta.get("content");
      if (content != null && content.isString()) chars += content.asString().length();
      JsonNode reasoning = delta == null ? null : delta.get("reasoning_content");
      if (reasoning != null && reasoning.isString()) chars += reasoning.asString().length();
    }
    return chars;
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
