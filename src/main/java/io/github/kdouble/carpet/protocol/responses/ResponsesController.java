package io.github.kdouble.carpet.protocol.responses;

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
 * POST /v1/responses —— OpenAI Responses 入口适配器（Codex 这类客户端的接口）。
 *
 * <p>和其它入口一样只做四件事：解析、交给 {@link ProtocolGateway}、把结果翻回 Responses 形状、记台账。
 * **路由 / 故障转移 / 降级判定一行都不在这里写**。
 *
 * <p>错误体是 OpenAI 形状（{@code {"error":{...}}}），与 chat 入口共用全局异常处理器的形状约定；
 * 但这里不抛 {@link ApiException}——Responses 客户端（Codex）对 5xx 会重试，对 4xx 不会，
 * 把 503（候选链空）抛出去比让客户端收到一个成功状态更诚实。
 */
@RestController
public class ResponsesController {
  private static final Logger log = LoggerFactory.getLogger(ResponsesController.class);

  private final ProtocolGateway gateway;
  private final GatewayKeyRepository gatewayKeys;
  private final GatewayRecorder recorder;
  private final ActivityTracker activity;

  public ResponsesController(ProtocolGateway gateway, GatewayKeyRepository gatewayKeys, GatewayRecorder recorder,
                             ActivityTracker activity) {
    this.gateway = gateway;
    this.gatewayKeys = gatewayKeys;
    this.recorder = recorder;
    this.activity = activity;
  }

  @PostMapping("/v1/responses")
  public void responses(HttpServletRequest req, HttpServletResponse res) throws IOException {
    long startedAt = System.currentTimeMillis();
    String traceId = (String) req.getAttribute(AccessFilter.ATTR_TRACE);
    AccessContext access = (AccessContext) req.getAttribute(AccessFilter.ATTR_ACCESS);
    String subject = access == null ? "loopback" : access.subject();
    byte[] body = req.getInputStream().readAllBytes();

    // 1. 解析。Responses 客户端发的字段比 chat 多得多（instructions / input / 扁平 tools / reasoning），
    //    字段写错时必须回 OpenAI 形状的 400
    Canonical.Req canonical;
    String requested;
    String user;
    try {
      JsonNode root = Json.readTree(new String(body, StandardCharsets.UTF_8));
      canonical = ResponsesCodec.parseRequest(root);
      requested = ResponsesCodec.modelOf(root);
      user = ResponsesCodec.userOf(root);
      if (requested == null || requested.isBlank()) {
        writeError(res, 400, "invalid_request_error", "missing_required_parameter",
            "'model' is required");
        record(traceId, subject, null, null, 400, false, startedAt, Usage.EMPTY, false, "missing_model", null, null);
        activity.finish(traceId, 400);
        return;
      }
    } catch (RuntimeException e) {
      log.warn("[{}] malformed responses request: {}", traceId, e.toString());
      writeError(res, 400, "invalid_request_error", "malformed_json",
          "request body is not valid JSON");
      record(traceId, subject, null, null, 400, false, startedAt, Usage.EMPTY, false, "malformed_json", null, null);
      activity.finish(traceId, 400);
      return;
    }
    boolean stream = canonical.stream();
    activity.begin(traceId, subject, requested);
    log.info("[{}] {} -> {} (responses) stream={}", traceId, subject, requested, stream);

    // 2. 统一转发
    ProtocolGateway.Relay relay;
    try {
      relay = gateway.send(traceId, subject, user, requested, canonical);
    } catch (ApiException e) {
      int status = e.status();
      log.warn("[{}] rejected ({}): {}", traceId, status, e.getMessage());
      writeError(res, status, errorType(status), e.code(), e.getMessage());
      record(traceId, subject, requested, null, status, stream, startedAt, Usage.EMPTY, false, e.code(), null, null);
      activity.finish(traceId, status);
      return;
    }

    if (access != null && access.gatewayKey() != null) {
      gatewayKeys.touch(access.gatewayKey().id(), System.currentTimeMillis());
    }

    if (relay.noCandidate()) {
      String message = noCandidateMessage(relay);
      log.warn("[{}] {}", traceId, message);
      writeError(res, 503, "server_error", "no_usable_candidate", message);
      record(traceId, subject, relay.plan().requested(), null, 503, stream, startedAt, Usage.EMPTY, false,
          "no_usable_candidate", null, null);
      activity.finish(traceId, 503);
      return;
    }

    RouterService.Outcome out = relay.outcome();
    if (out.exhausted()) {
      String message = allFailedMessage(relay.plan().requested(), out.failures());
      log.warn("[{}] {}", traceId, message);
      writeError(res, 503, "server_error", "all_keys_failed", message);
      record(traceId, subject, relay.plan().requested(), out, 503, stream, startedAt, Usage.EMPTY, false,
          "all_keys_failed", null, null);
      activity.finish(traceId, 503);
      return;
    }

    // 3. 降级可见性
    ProtocolGateway.applyFallbackHeaders(res, relay);
    String actual = out.model() == null ? relay.plan().requested() : out.model().id();
    if (relay.fallback()) {
      log.info("[{}] fallback {} -> {} reason={}", traceId, relay.plan().candidates().get(0).model().id(), actual,
          relay.fallbackReason());
    }

    // 4. 出口
    byte[] upstreamBody = out.body();
    if (upstreamBody != null && (out.status() < 200 || out.status() >= 300)) {
      int status = out.status() >= 400 && out.status() < 500 ? out.status() : 502;
      String message = upstreamMessage(upstreamBody);
      log.warn("[{}] upstream terminal {}: {}", traceId, out.status(), message);
      writeError(res, status, errorType(status), ProtocolGateway.failureCode(out), message);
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
        writeError(res, 502, "api_error", "upstream_read_failed", "failed to read upstream response");
        record(traceId, subject, relay.plan().requested(), out, 502, false, startedAt, Usage.EMPTY, false,
            "upstream_read_failed", relay.fallbackReason(), null);
        activity.finish(traceId, 502);
        return;
      }
    }

    Canonical.Res parsed;
    try {
      parsed = ChatCodec.parseResponseBody(upstreamBody);
    } catch (RuntimeException e) {
      log.warn("[{}] upstream body is not a chat completion: {}", traceId, e.toString());
      writeError(res, 502, "api_error", "upstream_bad_body", "upstream returned a body that is not a chat completion");
      record(traceId, subject, relay.plan().requested(), out, 502, false, startedAt, Usage.EMPTY, false,
          "upstream_bad_body", relay.fallbackReason(), null);
      activity.finish(traceId, 502);
      return;
    }
    byte[] payload = Json.write(ResponsesCodec.toResponse(parsed, actual)).getBytes(StandardCharsets.UTF_8);
    res.setStatus(200);
    res.setContentType("application/json; charset=utf-8");
    res.getOutputStream().write(payload);
    log.info("[{}] done, {} bytes, model={}", traceId, payload.length, actual);
    record(traceId, subject, relay.plan().requested(), out, 200, false, startedAt, parsed.usage(), false, null,
        relay.fallbackReason(), null);
    activity.finish(traceId, 200);
  }

  // ------------------------------------------------------------------ 流式

  private record StreamOutcome(Usage usage, boolean aborted, boolean upstreamInterrupted, long ttftMs) {}

  private static StreamOutcome writeStream(String traceId, HttpServletResponse res, InputStream upstream,
                                           String actualModel, byte[] requestBody) throws IOException {
    res.setStatus(200);
    res.setContentType("text/event-stream;charset=UTF-8");
    res.setHeader("Cache-Control", "no-cache");
    res.setHeader("X-Accel-Buffering", "no");
    res.flushBuffer();

    ResponsesCodec.StreamWriter writer = ResponsesCodec.newStreamWriter(res.getOutputStream(), actualModel);
    long startedAt = System.currentTimeMillis();
    long[] ttft = {-1};
    long[] chars = {0};
    Canonical.Done[] pending = {null};

    boolean clean;
    try {
      clean = ChatSsePump.pump(upstream, event -> {
        if (event instanceof Canonical.Done done) {
          pending[0] = done;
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
      log.warn("[{}] client_disconnected during responses stream", traceId);
    } else {
      log.info("[{}] stream finished, clean={}, usage={}", traceId, clean, usage.totalTokens());
    }
    return new StreamOutcome(usage, aborted, !clean && !aborted, Math.max(ttft[0], 0));
  }

  private static final class ClientGoneSignal extends RuntimeException {
    ClientGoneSignal() {
      super(null, null, false, false);
    }
  }

  private static final ClientGoneSignal CLIENT_GONE = new ClientGoneSignal();

  private static boolean isContent(Canonical.Event e) {
    return e instanceof Canonical.TextDelta || e instanceof Canonical.ReasoningDelta
        || e instanceof Canonical.ToolStart || e instanceof Canonical.ToolArgsDelta;
  }

  private static long charsOf(Canonical.Event e) {
    return switch (e) {
      case Canonical.TextDelta d -> d.text() == null ? 0 : d.text().length();
      case Canonical.ReasoningDelta d -> d.text() == null ? 0 : d.text().length();
      case Canonical.ToolArgsDelta d -> d.fragment() == null ? 0 : d.fragment().length();
      default -> 0;
    };
  }

  // ------------------------------------------------------------------ 错误体（OpenAI 形状）

  /** {@code {"error":{"type":"...","code":"...","message":"..."}}}。 */
  private static void writeError(HttpServletResponse res, int status, String type, String code, String message)
      throws IOException {
    Map<String, Object> error = new LinkedHashMap<>();
    error.put("type", type);
    error.put("code", code);
    error.put("message", message == null || message.isBlank() ? "unknown error" : message);
    Map<String, Object> payload = new LinkedHashMap<>();
    payload.put("error", error);
    res.setStatus(status);
    res.setContentType("application/json; charset=utf-8");
    res.getOutputStream().write(Json.write(payload).getBytes(StandardCharsets.UTF_8));
  }

  private static String errorType(int status) {
    return switch (status) {
      case 400, 409, 422 -> "invalid_request_error";
      case 401, 403 -> "authentication_error";
      case 404 -> "not_found_error";
      case 429 -> "rate_limit_error";
      default -> status >= 500 ? "server_error" : "invalid_request_error";
    };
  }

  private static String noCandidateMessage(ProtocolGateway.Relay relay) {
    return Json.write(ProtocolGateway.noCandidateError(relay.plan()));
  }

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

  private static String upstreamMessage(byte[] body) {
    if (body == null || body.length == 0) return "upstream returned an empty error body";
    String text = new String(body, StandardCharsets.UTF_8);
    try {
      JsonNode root = Json.readTree(text);
      JsonNode error = root == null ? null : root.get("error");
      String message = error != null && error.isObject() ? ResponsesCodec.str(error, "message")
          : ResponsesCodec.str(root, "message");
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
