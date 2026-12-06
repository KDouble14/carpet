package io.github.kdouble.carpet.gateway;

import io.github.kdouble.carpet.auth.AccessContext;
import io.github.kdouble.carpet.auth.AccessFilter;
import io.github.kdouble.carpet.common.ApiException;
import io.github.kdouble.carpet.common.Json;
import io.github.kdouble.carpet.gateway.stream.SseForwarder;
import io.github.kdouble.carpet.router.CandidatePlanner;
import io.github.kdouble.carpet.router.RouterService;
import io.github.kdouble.carpet.router.StickyRouter;
import io.github.kdouble.carpet.store.repository.GatewayKeyRepository;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * POST /v1/chat/completions —— 入口适配器。
 * <p>职责只有四件：解析出「要哪个模型 / 是不是流式 / 会话是谁」，让 {@link CandidatePlanner} 展开候选链，
 * 交给 {@link RouterService} 选路，再把结果（含降级标记）交回客户端。
 * **路由、故障转移、健康状态、降级判定一律不在这里写**（PLAN §4.3 的硬约束）。
 */
@RestController
public class ChatCompletionsController {
  private static final Logger log = LoggerFactory.getLogger(ChatCompletionsController.class);

  /** 只取路由需要的字段，其余字段（messages、tools……）一个都不碰。 */
  public record ChatRequestView(String model, Boolean stream, String user) {}

  private final CandidatePlanner planner;
  private final RouterService router;
  private final GatewayKeyRepository gatewayKeys;
  private final SseForwarder sse;

  public ChatCompletionsController(CandidatePlanner planner, RouterService router,
                                   GatewayKeyRepository gatewayKeys, SseForwarder sse) {
    this.planner = planner;
    this.router = router;
    this.gatewayKeys = gatewayKeys;
    this.sse = sse;
  }

  @PostMapping("/v1/chat/completions")
  public void chat(HttpServletRequest req, HttpServletResponse res) throws IOException {
    String traceId = (String) req.getAttribute(AccessFilter.ATTR_TRACE);
    byte[] body = req.getInputStream().readAllBytes();

    ChatRequestView view;
    try {
      view = Json.read(body, ChatRequestView.class);
    } catch (RuntimeException e) {
      throw ApiException.badRequest("malformed_json", "request body is not valid JSON");
    }
    boolean stream = Boolean.TRUE.equals(view.stream());

    // 1. 展开候选链（单模型 = 1 个；group/xxx = 按顺序多个，逐个过闸门）
    CandidatePlanner.Plan plan = planner.plan(view.model());

    AccessContext access = (AccessContext) req.getAttribute(AccessFilter.ATTR_ACCESS);
    String subject = access == null ? null : access.subject();
    String sessionId = StickyRouter.sessionId(subject, view.user(), body);
    log.info("[{}] {} -> {} ({} candidate{}) stream={}", traceId, subject == null ? "?" : subject, plan.requested(),
        plan.candidates().size(), plan.candidates().size() == 1 ? "" : "s", stream);

    if (plan.candidates().isEmpty()) {
      writeNoCandidate(res, traceId, plan);
      return;
    }

    // 2. 交给路由器：选 Key、发请求、按失败分类决定换 Key / 换模型 / 直接返回
    RouterService.Outcome out = router.chat(traceId, sessionId, plan.requested(), plan.candidates(), body, stream);

    if (access != null && access.gatewayKey() != null) {
      gatewayKeys.touch(access.gatewayKey().id(), System.currentTimeMillis());
    }

    // 3. 结果交回客户端：三种形态（全灭 / 缓冲 / 流式）
    if (out.exhausted()) {
      writeAllFailed(res, traceId, plan.requested(), out.failures());
      return;
    }

    // 4. 降级可见性（PLAN §4.6）：静默降级是网关最危险的失败
    String actual = out.model().id();
    String first = plan.candidates().get(0).model().id();
    boolean fallback = !actual.equals(first);
    if (fallback) {
      String reason = fallbackReason(out.failures(), actual);
      res.setHeader("X-Fallback", "1");
      res.setHeader("X-Fallback-Reason", reason);
      res.setHeader("X-Fallback-Chain", fallbackChain(plan, out.failures(), actual));
      log.info("[{}] fallback {} -> {} reason={}", traceId, first, actual, reason);
    }

    if (out.body() != null) {
      // 降级后响应里的 model 必须是**实际用的模型**，否则客户端以为自己还在用首选
      byte[] payload = shouldRewrite(out, fallback) ? Json.withModel(out.body(), actual) : out.body();
      res.setStatus(out.status());
      res.setContentType(out.upstream().contentType());
      res.getOutputStream().write(payload);
      log.info("[{}] done (buffered), {} bytes, status {}", traceId, payload.length, out.status());
      return;
    }
    if (stream) {
      sse.forward(traceId, res, out.upstream().body(), out.upstream().contentType());
    } else {
      try (InputStream in = out.upstream().body()) {
        byte[] bytes = in.readAllBytes();
        byte[] payload = shouldRewrite(out, fallback) ? Json.withModel(bytes, actual) : bytes;
        res.setStatus(200);
        res.setContentType(out.upstream().contentType());
        res.getOutputStream().write(payload);
        log.info("[{}] done, {} bytes", traceId, payload.length);
      }
    }
  }

  /** 只对成功的响应改写 model；错误体原样透传（错误体里没有 model，改它是多余动作）。 */
  private static boolean shouldRewrite(RouterService.Outcome out, boolean fallback) {
    return fallback && out.status() >= 200 && out.status() < 300;
  }

  /** 降级原因取「被跳过的那个模型」的失败分类，小写化（如 model_gone）。 */
  private static String fallbackReason(List<RouterService.Failure> failures, String actualModelId) {
    return failures.stream()
        .filter(f -> !f.modelId().equals(actualModelId))
        .map(f -> f.failureClass().name().toLowerCase(java.util.Locale.ROOT))
        .findFirst()
        .orElse("model_unavailable");
  }

  /** 形如 {@code xf/a > xf/b > xf/c}：把试过的模型按顺序摊开。 */
  private static String fallbackChain(CandidatePlanner.Plan plan, List<RouterService.Failure> failures,
                                      String actual) {
    List<String> chain = new ArrayList<>();
    for (var c : plan.candidates()) {
      String id = c.model().id();
      if (id.equals(actual)) break;
      if (!chain.contains(id)) chain.add(id);
    }
    for (RouterService.Failure f : failures) {
      if (!f.modelId().equals(actual) && !chain.contains(f.modelId())) chain.add(f.modelId());
    }
    chain.add(actual);
    return String.join(" > ", chain);
  }

  /** 候选链在闸门/可用性上就是空的：503 + 每个成员为什么不行。 */
  private static void writeNoCandidate(HttpServletResponse res, String traceId, CandidatePlanner.Plan plan)
      throws IOException {
    Map<String, Object> error = new LinkedHashMap<>();
    error.put("message", "No usable candidate for '" + plan.requested() + "'");
    error.put("code", "no_usable_candidate");
    error.put("type", "server_error");
    error.put("param", null);
    List<Map<String, Object>> details = new ArrayList<>();
    for (CandidatePlanner.Skip skip : plan.skips()) {
      Map<String, Object> d = new LinkedHashMap<>();
      d.put("model", skip.modelId());
      d.put("reason", skip.reason());
      details.add(d);
    }
    error.put("details", details);
    byte[] out = Json.write(Map.of("error", error)).getBytes(StandardCharsets.UTF_8);
    log.warn("[{}] no_usable_candidate for {} ({} skipped)", traceId, plan.requested(), plan.skips().size());
    res.setStatus(503);
    res.setContentType("application/json; charset=utf-8");
    res.getOutputStream().write(out);
  }

  /** 候选链全灭：503 + 每个 Key 各自的失败原因（不是一个含糊的 "upstream error"）。 */
  private static void writeAllFailed(HttpServletResponse res, String traceId, String modelId,
                                     List<RouterService.Failure> failures) throws IOException {
    Map<String, Object> error = new LinkedHashMap<>();
    if (failures.isEmpty()) {
      error.put("message", "No usable upstream key for model '" + modelId + "' (all disabled or cooling down)");
      error.put("code", "no_usable_key");
    } else {
      error.put("message", "All upstream keys failed for model '" + modelId + "'");
      error.put("code", "all_keys_failed");
      List<Map<String, Object>> details = new ArrayList<>();
      for (RouterService.Failure f : failures) {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("model", f.modelId());
        d.put("attempt", f.keyIndex());
        d.put("key", f.keyHint());
        d.put("class", f.failureClass().name());
        d.put("status", f.status());
        d.put("reason", f.reason());
        details.add(d);
      }
      error.put("details", details);
    }
    error.put("type", "server_error");
    error.put("param", null);

    byte[] out = Json.write(Map.of("error", error)).getBytes(StandardCharsets.UTF_8);
    log.warn("[{}] {}: {} ({} attempts)", traceId, error.get("code"), modelId, failures.size());
    res.setStatus(503);
    res.setContentType("application/json; charset=utf-8");
    res.getOutputStream().write(out);
  }
}
