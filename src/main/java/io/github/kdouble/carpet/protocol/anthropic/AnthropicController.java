package io.github.kdouble.carpet.protocol.anthropic;

import io.github.kdouble.carpet.activity.ActivityTracker;
import io.github.kdouble.carpet.auth.AccessContext;
import io.github.kdouble.carpet.auth.AccessFilter;
import io.github.kdouble.carpet.common.ApiException;
import io.github.kdouble.carpet.common.Json;
import io.github.kdouble.carpet.protocol.Canonical;
import io.github.kdouble.carpet.protocol.ChatCodec;
import io.github.kdouble.carpet.protocol.ChatSsePump;
import io.github.kdouble.carpet.protocol.GatewayRecorder;
import io.github.kdouble.carpet.protocol.ProtocolGateway;
import io.github.kdouble.carpet.router.CandidatePlanner;
import io.github.kdouble.carpet.router.RouterService;
import io.github.kdouble.carpet.store.repository.GatewayKeyRepository;
import io.github.kdouble.carpet.usage.Usage;
import io.github.kdouble.carpet.usage.UsageExtractor;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

/**
 * POST /v1/messages —— Anthropic Messages 入口适配器（Claude Code 这类客户端的接口）。
 *
 * <p>和其它入口一样只做四件事：解析、交给 {@link ProtocolGateway}、把结果翻回 Anthropic 形状、记台账。
 * **路由 / 故障转移 / 降级判定一行都不在这里写**。
 *
 * <p>两处与 chat 入口不同，都是协议差异逼出来的：
 * <ul>
 *   <li><b>错误体是 Anthropic 形状</b>（{@code {"type":"error","error":{...}}}），所以这里不抛
 *       {@link ApiException}——抛出去会被全局处理器写成 OpenAI 形状，Claude Code 会显示成一句莫名其妙的报错；</li>
 *   <li><b>流式不是字节透传</b>：上游是 chat 的 SSE，必须经 {@link ChatSsePump} 转成规范事件，
 *       再由 {@code AnthropicCodec.StreamWriter} 写成 Anthropic 事件（块 index 要连续、要成对开闭）。</li>
 * </ul>
 *
 * <p>错误码选择：模型名不存在 → <b>404 + not_found_error</b>（与 Anthropic 官方一致，Claude Code 会直接提示
 * 模型不可用）；候选链为空 / 全部 Key 失败 → <b>503 + api_error</b>（网关侧容量问题，客户端重试有意义）。
 */
@RestController
public class AnthropicController {
  private static final Logger log = LoggerFactory.getLogger(AnthropicController.class);

  private final ProtocolGateway gateway;
  private final GatewayKeyRepository gatewayKeys;
  private final GatewayRecorder recorder;
  private final ActivityTracker activity;

  public AnthropicController(ProtocolGateway gateway, GatewayKeyRepository gatewayKeys, GatewayRecorder recorder,
                             ActivityTracker activity) {
    this.gateway = gateway;
    this.gatewayKeys = gatewayKeys;
    this.recorder = recorder;
    this.activity = activity;
  }

  @PostMapping("/v1/messages")
  public void messages(HttpServletRequest req, HttpServletResponse res) throws IOException {
    long startedAt = System.currentTimeMillis();
    String traceId = (String) req.getAttribute(AccessFilter.ATTR_TRACE);
    AccessContext access = (AccessContext) req.getAttribute(AccessFilter.ATTR_ACCESS);
    String subject = access == null ? "loopback" : access.subject();
    byte[] body = req.getInputStream().readAllBytes();

    // 1. 解析。这一步的失败率最高（客户端字段写错 / 不是 JSON），必须回 Anthropic 形状的 400
    Canonical.Req canonical;
    String requested;
    try {
      JsonNode root = Json.readTree(new String(body, StandardCharsets.UTF_8));
      canonical = AnthropicCodec.parseRequest(root);
      requested = AnthropicCodec.modelOf(root);
    } catch (RuntimeException e) {
      log.warn("[{}] malformed anthropic request: {}", traceId, e.toString());
      writeError(res, 400, "invalid_request_error", "request body is not valid Anthropic Messages JSON");
      record(traceId, subject, null, null, 400, false, startedAt, Usage.EMPTY, false, "malformed_json", null, null);
      activity.finish(traceId, 400);
      return;
    }
    boolean stream = canonical.stream();
    activity.begin(traceId, subject, requested);
    log.info("[{}] {} -> {} (anthropic messages) stream={}", traceId, subject, requested, stream);

    // 2. 统一转发：选路 / 故障转移 / 降级都在 ProtocolGateway 后面那一套里
    ProtocolGateway.Relay relay;
    try {
      // Anthropic 的 metadata.user_id 不参与会话粘性（和 chat 入口的 user 字段不是一回事），这里只传 null
      relay = gateway.send(traceId, subject, null, requested, canonical);
    } catch (ApiException e) {
      // 模型名写错（404 model_not_found）/ provider 没开（503）等，由 CandidatePlanner 抛出
      int status = e.status();
      log.warn("[{}] rejected ({}): {}", traceId, status, e.getMessage());
      writeError(res, status, errorType(status), e.getMessage());
      record(traceId, subject, requested, null, status, stream, startedAt, Usage.EMPTY, false, e.code(), null, null);
      activity.finish(traceId, status);
      return;
    }

    if (access != null && access.gatewayKey() != null) {
      gatewayKeys.touch(access.gatewayKey().id(), System.currentTimeMillis());
    }

    if (relay.noCandidate()) {
      String message = noCandidateMessage(relay.plan());
      log.warn("[{}] {}", traceId, message);
      writeError(res, 503, "api_error", message);
      record(traceId, subject, relay.plan().requested(), null, 503, stream, startedAt, Usage.EMPTY, false,
          "no_usable_candidate", null, null);
      activity.finish(traceId, 503);
      return;
    }

    RouterService.Outcome out = relay.outcome();
    if (out.exhausted()) {
      String message = allFailedMessage(relay.plan().requested(), out.failures());
      log.warn("[{}] {}", traceId, message);
      writeError(res, 503, "api_error", message);
      record(traceId, subject, relay.plan().requested(), out, 503, stream, startedAt, Usage.EMPTY, false,
          "all_keys_failed", null, null);
      activity.finish(traceId, 503);
      return;
    }

    // 3. 降级可见性（和 chat 入口同一套头，客户端据此判断「以为的模型」和「实际用的模型」）
    ProtocolGateway.applyFallbackHeaders(res, relay);
    String actual = out.model() == null ? relay.plan().requested() : out.model().id();
    if (relay.fallback()) {
      log.info("[{}] fallback {} -> {} reason={}", traceId, relay.plan().candidates().get(0).model().id(), actual,
          relay.fallbackReason());
    }

    // 4. 出口：终态上游错误 / 流式 / 非流式（与 chat 入口同样的四种形态）
    byte[] upstreamBody = out.body();
    if (upstreamBody != null && (out.status() < 200 || out.status() >= 300)) {
      int status = errorStatus(out.status());
      String message = upstreamMessage(upstreamBody);
      log.warn("[{}] upstream terminal {}: {}", traceId, out.status(), message);
      writeError(res, status, errorType(status), message);
      record(traceId, subject, relay.plan().requested(), out, status, stream, startedAt, Usage.EMPTY, false,
          ProtocolGateway.failureCode(out), relay.fallbackReason(), null);
      activity.finish(traceId, status);
      return;
    }

    if (stream && out.upstream() != null) {
      StreamOutcome so = writeStream(traceId, res, out.upstream().body(), actual, body);
      int status = so.aborted() ? 499 : 200;
      record(traceId, subject, relay.plan().requested(), out, status, true, startedAt, so.usage(), so.aborted(),
          so.upstreamInterrupted() ? "upstream_interrupted" : null, relay.fallbackReason(), so.ttftMs());
      activity.finish(traceId, status);
      return;
    }

    if (upstreamBody == null) {
      try (InputStream in = out.upstream().body()) {
        upstreamBody = in.readAllBytes();
      } catch (IOException e) {
        log.warn("[{}] failed to read upstream body: {}", traceId, e.toString());
        writeError(res, 502, "api_error", "failed to read upstream response");
        record(traceId, subject, relay.plan().requested(), out, 502, false, startedAt, Usage.EMPTY, false,
            "upstream_read_failed", relay.fallbackReason(), null);
        activity.finish(traceId, 502);
        return;
      }
    }

    // 上游回的是 chat 形状，这里翻成 Anthropic 消息体；翻不动（比如 HTML 错误页）就是上游的问题
    Canonical.Res parsed;
    try {
      parsed = ChatCodec.parseResponseBody(upstreamBody);
    } catch (RuntimeException e) {
      log.warn("[{}] upstream body is not a chat completion: {}", traceId, e.toString());
      writeError(res, 502, "api_error", "upstream returned a body that is not a chat completion");
      record(traceId, subject, relay.plan().requested(), out, 502, false, startedAt, Usage.EMPTY, false,
          "upstream_bad_body", relay.fallbackReason(), null);
      activity.finish(traceId, 502);
      return;
    }
    byte[] payload = Json.write(AnthropicCodec.toResponse(parsed, actual)).getBytes(StandardCharsets.UTF_8);
    res.setStatus(200);
    res.setContentType("application/json; charset=utf-8");
    res.getOutputStream().write(payload);
    log.info("[{}] done, {} bytes, model={}", traceId, payload.length, actual);
    record(traceId, subject, relay.plan().requested(), out, 200, false, startedAt, parsed.usage(), false, null,
        relay.fallbackReason(), null);
    activity.finish(traceId, 200);
  }

  // ------------------------------------------------------------------ 流式

  /** 一次流式转发的产出（记账用）。 */
  private record StreamOutcome(Usage usage, boolean aborted, boolean upstreamInterrupted, long ttftMs) {}

  /**
   * 上游 chat SSE → 规范事件 → Anthropic SSE。
   *
   * <p>两处细节：
   * <ul>
   *   <li>{@code Done} 先扣着不发：上游中途断掉时，最后要发的是 {@code error} 事件而不是
   *       {@code message_delta}/{@code message_stop}（前者客户端会当成完整回复）；</li>
   *   <li>客户端断开（写出抛 IOException）后，用一个运行时信号打断上游读取，
   *       否则会把一整段没人要的生成读完、白烧 token。</li>
   * </ul>
   */
  private static StreamOutcome writeStream(String traceId, HttpServletResponse res, InputStream upstream,
                                           String actualModel, byte[] requestBody) throws IOException {
    res.setStatus(200);
    res.setContentType("text/event-stream;charset=UTF-8");
    res.setHeader("Cache-Control", "no-cache");
    res.setHeader("X-Accel-Buffering", "no"); // 经 Nginx / Vite 代理时别攒批
    res.flushBuffer();                        // 先把响应头发出去，客户端立刻知道流已经开始

    AnthropicCodec.StreamWriter writer = AnthropicCodec.newStreamWriter(res.getOutputStream(), actualModel);
    long startedAt = System.currentTimeMillis();
    long[] ttft = {-1};
    long[] chars = {0};
    Canonical.Done[] pending = {null};

    boolean clean;
    try {
      clean = ChatSsePump.pump(upstream, event -> {
        if (event instanceof Canonical.Done done) {
          pending[0] = done; // 收尾时才决定写 message_stop 还是 error
          return;
        }
        if (writer.aborted()) throw CLIENT_GONE;
        if (ttft[0] < 0 && isContent(event)) ttft[0] = System.currentTimeMillis() - startedAt;
        chars[0] += charsOf(event);
        writer.write(event);
      });
    } catch (ClientGoneSignal signal) {
      clean = false;
    }

    boolean aborted = writer.aborted();
    if (!aborted) {
      if (clean && pending[0] != null) {
        writer.write(pending[0]);
      } else {
        writer.write(new Canonical.Failed("upstream_interrupted", "upstream connection closed mid-stream"));
      }
    }

    Usage usage = pending[0] == null ? null : pending[0].usage();
    if (usage == null || usage.totalTokens() == 0) usage = UsageExtractor.estimate(requestBody, chars[0]);
    if (aborted) {
      log.warn("[{}] client_disconnected during anthropic stream", traceId);
    } else {
      log.info("[{}] stream finished, clean={}, usage={}", traceId, clean, usage.totalTokens());
    }
    return new StreamOutcome(usage, aborted, !clean && !aborted, Math.max(ttft[0], 0));
  }

  /** 客户端断开时打断上游读取的信号（{@code ChatSsePump} 的 sink 不能抛受检异常）。 */
  private static final class ClientGoneSignal extends RuntimeException {
    ClientGoneSignal() {
      super(null, null, false, false); // 不带栈：它不是 bug，是控制流
    }
  }

  private static final ClientGoneSignal CLIENT_GONE = new ClientGoneSignal();

  private static boolean isContent(Canonical.Event e) {
    return e instanceof Canonical.TextDelta || e instanceof Canonical.ReasoningDelta
        || e instanceof Canonical.ToolStart || e instanceof Canonical.ToolArgsDelta;
  }

  /** 没有精确 usage 时的估算输入：搬运过去的内容字符数。 */
  private static long charsOf(Canonical.Event e) {
    return switch (e) {
      case Canonical.TextDelta d -> d.text() == null ? 0 : d.text().length();
      case Canonical.ReasoningDelta d -> d.text() == null ? 0 : d.text().length();
      case Canonical.ToolArgsDelta d -> d.fragment() == null ? 0 : d.fragment().length();
      default -> 0;
    };
  }

  // ------------------------------------------------------------------ 错误体（Anthropic 形状）

  /** {@code {"type":"error","error":{"type":"...","message":"..."}}}。 */
  private static void writeError(HttpServletResponse res, int status, String type, String message)
      throws IOException {
    Map<String, Object> error = new LinkedHashMap<>();
    error.put("type", type);
    error.put("message", message == null || message.isBlank() ? "unknown error" : message);
    Map<String, Object> payload = new LinkedHashMap<>();
    payload.put("type", "error");
    payload.put("error", error);
    res.setStatus(status);
    res.setContentType("application/json; charset=utf-8");
    res.getOutputStream().write(Json.write(payload).getBytes(StandardCharsets.UTF_8));
  }

  /** HTTP 状态 → Anthropic 错误 type。404 用 not_found_error（模型名不存在），5xx 一律 api_error。 */
  private static String errorType(int status) {
    return switch (status) {
      case 400, 409, 422 -> "invalid_request_error";
      case 401 -> "authentication_error";
      case 403 -> "permission_error";
      case 404 -> "not_found_error";
      case 413 -> "request_too_large";
      case 429 -> "rate_limit_error";
      default -> status >= 500 ? "api_error" : "invalid_request_error";
    };
  }

  /** 上游代理层的 5xx 不该原样给客户端：对 Claude Code 来说「网关坏了」就是 502。 */
  private static int errorStatus(int upstreamStatus) {
    return upstreamStatus >= 400 && upstreamStatus < 500 ? upstreamStatus : 502;
  }

  /** 候选链为空：把每个成员为什么不行摊开（不要回一个含糊的 "model not found"）。 */
  private static String noCandidateMessage(CandidatePlanner.Plan plan) {
    StringBuilder sb = new StringBuilder("No usable candidate for '").append(plan.requested()).append("'");
    if (!plan.skips().isEmpty()) {
      sb.append(" (");
      for (int i = 0; i < plan.skips().size(); i++) {
        if (i > 0) sb.append("; ");
        sb.append(plan.skips().get(i).modelId()).append(": ").append(plan.skips().get(i).reason());
      }
      sb.append(')');
    }
    return sb.toString();
  }

  /** 候选链全灭：每个 Key 各自的失败原因。 */
  private static String allFailedMessage(String modelId, List<RouterService.Failure> failures) {
    if (failures.isEmpty()) {
      return "No usable upstream key for model '" + modelId + "' (all disabled or cooling down)";
    }
    StringBuilder sb = new StringBuilder("All upstream keys failed for model '").append(modelId).append('\'');
    for (RouterService.Failure f : failures) {
      sb.append(" [").append(f.modelId()).append(" #").append(f.keyIndex()).append(' ').append(f.keyHint())
          .append(": ").append(f.failureClass()).append('/').append(f.status()).append(']');
    }
    return sb.toString();
  }

  /** 上游错误体一般是 chat 形状（{@code {"error":{"message":...}}}），掏出来当 Anthropic 的 message。 */
  private static String upstreamMessage(byte[] body) {
    if (body == null || body.length == 0) return "upstream returned an empty error body";
    String text = new String(body, StandardCharsets.UTF_8);
    try {
      JsonNode root = Json.readTree(text);
      JsonNode error = root == null ? null : root.get("error");
      String message = error != null && error.isObject() ? AnthropicCodec.str(error, "message")
          : AnthropicCodec.str(root, "message");
      if (message != null && !message.isBlank()) return message;
    } catch (RuntimeException ignored) {
      // 不是 JSON（上游偶尔回一个 HTML 错误页）：下面用原文
    }
    String trimmed = text.strip().replace('\n', ' ');
    return trimmed.length() > 300 ? trimmed.substring(0, 300) + "…" : trimmed;
  }

  // ------------------------------------------------------------------ 台账

  private void record(String traceId, String subject, String requested, RouterService.Outcome out, int status,
                      boolean stream, long startedAt, Usage usage, boolean aborted, String errorCode,
                      String fallbackReason, Long ttftMs) {
    recorder.record(traceId, subject, requested, out == null ? null : out.model(), out == null ? null : out.key(),
        status, stream, startedAt, usage, aborted, errorCode, fallbackReason, ttftMs);
  }
}
