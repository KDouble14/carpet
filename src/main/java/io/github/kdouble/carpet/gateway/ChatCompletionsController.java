package io.github.kdouble.carpet.gateway;

import io.github.kdouble.carpet.auth.AccessContext;
import io.github.kdouble.carpet.auth.AccessFilter;
import io.github.kdouble.carpet.common.ApiException;
import io.github.kdouble.carpet.common.Json;
import io.github.kdouble.carpet.gateway.stream.SseForwarder;
import io.github.kdouble.carpet.provider.ProviderClient;
import io.github.kdouble.carpet.provider.UpstreamResponse;
import io.github.kdouble.carpet.router.KeySelector;
import io.github.kdouble.carpet.router.ModelResolver;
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
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * POST /v1/chat/completions —— P0：透传。
 * 只改 body 里的 model 字段（换成上游认识的名字），其余字段与响应字节一律原样搬运。
 */
@RestController
public class ChatCompletionsController {
  private static final Logger log = LoggerFactory.getLogger(ChatCompletionsController.class);

  /** 只取路由需要的两个字段，其余字段（messages、tools……）不碰。 */
  public record ChatRequestView(String model, Boolean stream) {}

  private final ModelResolver modelResolver;
  private final ModelRepository models;
  private final ProviderRepository providers;
  private final KeySelector keySelector;
  private final ProviderClient providerClient;
  private final GatewayKeyRepository gatewayKeys;
  private final SseForwarder sse;

  public ChatCompletionsController(ModelResolver modelResolver, ModelRepository models, ProviderRepository providers,
                                   KeySelector keySelector, ProviderClient providerClient,
                                   GatewayKeyRepository gatewayKeys, SseForwarder sse) {
    this.modelResolver = modelResolver;
    this.models = models;
    this.providers = providers;
    this.keySelector = keySelector;
    this.providerClient = providerClient;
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

    // 1. 选模型、选 provider、选 Key（P0：单把 Key；P1 起带故障转移）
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
    KeySelector.Selected key = keySelector.pick(provider.id());
    if (key == null) {
      throw ApiException.unavailable("no_usable_key", "No usable upstream key for provider '" + provider.id() + "'");
    }

    AccessContext access = (AccessContext) req.getAttribute(AccessFilter.ATTR_ACCESS);
    log.info("[{}] {} -> {} stream={} key={}", traceId, access == null ? "?" : access.subject(),
        resolved.id(), stream, key.key().hint());

    // 2. 把 model 改写成上游认识的名字（provider/modelId → modelId），其余字节不动
    byte[] upstreamBody = Json.withModel(body, model.modelId());
    if (!model.modelId().equals(view.model())) {
      log.info("[{}] upstream model name: {} -> {}", traceId, view.model(), model.modelId());
    }

    // 3. 发上游
    UpstreamResponse up = providerClient.chat(provider.baseUrl(), key.secret(), upstreamBody, stream);

    // 4. 把结果交回去
    if (access != null && access.gatewayKey() != null) {
      gatewayKeys.touch(access.gatewayKey().id(), System.currentTimeMillis());
    }
    if (up.status() >= 400) {
      try (InputStream in = up.body()) {
        byte[] err = in.readAllBytes();
        log.warn("[{}] upstream {} for {}: {}", traceId, up.status(), resolved.id(), preview(err));
        res.setStatus(up.status());
        res.setContentType(up.contentType());
        res.getOutputStream().write(err);
      }
      return;
    }
    if (stream) {
      sse.forward(traceId, res, up.body(), up.contentType());
    } else {
      try (InputStream in = up.body()) {
        byte[] out = in.readAllBytes();
        res.setStatus(200);
        res.setContentType(up.contentType());
        res.getOutputStream().write(out);
        log.info("[{}] done, {} bytes", traceId, out.length);
      }
    }
  }

  private static String preview(byte[] bytes) {
    if (bytes == null || bytes.length == 0) return "<empty>";
    String s = new String(bytes, StandardCharsets.UTF_8).replace('\n', ' ');
    return s.length() > 500 ? s.substring(0, 500) + "…" : s;
  }
}
