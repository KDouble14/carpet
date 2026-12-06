package io.github.kdouble.carpet.gateway;

import io.github.kdouble.carpet.auth.AccessContext;
import io.github.kdouble.carpet.auth.AccessFilter;
import io.github.kdouble.carpet.common.ApiException;
import io.github.kdouble.carpet.common.Json;
import io.github.kdouble.carpet.gateway.stream.SseForwarder;
import io.github.kdouble.carpet.router.ModelResolver;
import io.github.kdouble.carpet.router.RouterService;
import io.github.kdouble.carpet.router.StickyRouter;
import io.github.kdouble.carpet.store.entity.ModelRow;
import io.github.kdouble.carpet.store.entity.Provider;
import io.github.kdouble.carpet.store.repository.GatewayKeyRepository;
import io.github.kdouble.carpet.store.repository.ModelRepository;
import io.github.kdouble.carpet.store.repository.ProviderRepository;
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
 * <p>职责只有三件：解析出「要哪个模型 / 是不是流式 / 会话是谁」，交给 {@link RouterService} 选路，
 * 再把结果原样交回客户端。**路由、故障转移、健康状态一律不在这里写**（PLAN §4.3 的硬约束）。
 */
@RestController
public class ChatCompletionsController {
  private static final Logger log = LoggerFactory.getLogger(ChatCompletionsController.class);

  /** 只取路由需要的字段，其余字段（messages、tools……）一个都不碰。 */
  public record ChatRequestView(String model, Boolean stream, String user) {}

  private final ModelResolver modelResolver;
  private final ModelRepository models;
  private final ProviderRepository providers;
  private final RouterService router;
  private final GatewayKeyRepository gatewayKeys;
  private final SseForwarder sse;

  public ChatCompletionsController(ModelResolver modelResolver, ModelRepository models, ProviderRepository providers,
                                   RouterService router, GatewayKeyRepository gatewayKeys, SseForwarder sse) {
    this.modelResolver = modelResolver;
    this.models = models;
    this.providers = providers;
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

    // 1. 解析模型与 provider（P1 的候选链只有 1 个；P2 起按路由组展开）
    ModelResolver.Resolved resolved = modelResolver.resolve(view.model());
    ModelRow model = models.find(resolved.id()).filter(ModelRow::available).orElse(null);
    if (model == null) {
      throw ApiException.notFound("model_not_found", "The model '" + resolved.id() + "' does not exist");
    }
    Provider provider = providers.find(model.providerId()).filter(Provider::enabled).orElse(null);
    if (provider == null) {
      throw ApiException.unavailable("provider_disabled", "Provider '" + model.providerId() + "' is not available");
    }
    if (!Provider.PROTOCOL_OPENAI_CHAT.equals(provider.protocol())) {
      throw ApiException.badRequest("protocol_not_supported", "protocol '" + provider.protocol() + "' arrives in P4");
    }

    AccessContext access = (AccessContext) req.getAttribute(AccessFilter.ATTR_ACCESS);
    String subject = access == null ? null : access.subject();
    String sessionId = StickyRouter.sessionId(subject, view.user(), body);
    log.info("[{}] {} -> {} stream={}", traceId, subject == null ? "?" : subject, resolved.id(), stream);

    // 2. 交给路由器：选 Key、发请求、按失败分类决定换 Key / 换模型 / 直接返回
    RouterService.Outcome out = router.chat(traceId, sessionId, resolved.id(),
        List.of(new RouterService.Candidate(model, provider)), body, stream);

    if (access != null && access.gatewayKey() != null) {
      gatewayKeys.touch(access.gatewayKey().id(), System.currentTimeMillis());
    }

    // 3. 结果交回客户端：三种形态（全灭 / 缓冲 / 流式）
    if (out.exhausted()) {
      writeAllFailed(res, traceId, resolved.id(), out.failures());
      return;
    }
    if (out.body() != null) {
      res.setStatus(out.status());
      res.setContentType(out.upstream().contentType());
      res.getOutputStream().write(out.body());
      log.info("[{}] done (buffered), {} bytes, status {}", traceId, out.body().length, out.status());
      return;
    }
    if (stream) {
      sse.forward(traceId, res, out.upstream().body(), out.upstream().contentType());
    } else {
      try (InputStream in = out.upstream().body()) {
        byte[] bytes = in.readAllBytes();
        res.setStatus(200);
        res.setContentType(out.upstream().contentType());
        res.getOutputStream().write(bytes);
        log.info("[{}] done, {} bytes", traceId, bytes.length);
      }
    }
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
