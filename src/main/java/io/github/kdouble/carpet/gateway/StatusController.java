package io.github.kdouble.carpet.gateway;

import io.github.kdouble.carpet.store.repository.ModelRepository;
import io.github.kdouble.carpet.store.repository.ProviderRepository;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * GET / —— 在浏览器里打开时确认「服务活着」，以及当前挂了多少上游和模型。
 * 顺带把 /favicon.ico 收成 204：不然浏览器每次都会触发一次静态资源 404。
 */
@RestController
public class StatusController {
  private final ModelRepository models;
  private final ProviderRepository providers;

  public StatusController(ModelRepository models, ProviderRepository providers) {
    this.models = models;
    this.providers = providers;
  }

  @GetMapping("/")
  public Map<String, Object> root() {
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("name", "carpet");
    body.put("version", version());
    body.put("ok", true);
    body.put("providers", providers.findAll().size());
    body.put("models", models.findAvailable().size());
    body.put("endpoints", Map.of(
        "models", "GET /v1/models",
        "chat", "POST /v1/chat/completions",
        "admin", "/api/admin/* （只在本机）"));
    return body;
  }

  @GetMapping("/favicon.ico")
  public ResponseEntity<Void> favicon() {
    return ResponseEntity.noContent().build();
  }

  private static String version() {
    String v = StatusController.class.getPackage().getImplementationVersion();
    return v == null || v.isBlank() ? "dev" : v;
  }
}
