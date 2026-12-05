package io.github.kdouble.carpet.gateway;

import io.github.kdouble.carpet.store.repository.ModelRepository;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** GET /v1/models —— OpenAI 格式的模型列表，来自 carpet 自己的 model 表，不打上游。 */
@RestController
public class ModelListController {
  private final ModelRepository models;

  public ModelListController(ModelRepository models) {
    this.models = models;
  }

  @GetMapping("/v1/models")
  public Map<String, Object> list() {
    List<Map<String, Object>> data = models.findAvailable().stream()
        .map(m -> Map.<String, Object>of(
            "id", m.id(),
            "object", "model",
            "created", m.createdAt() / 1000,
            "owned_by", m.providerId()))
        .toList();
    return Map.of("object", "list", "data", data);
  }
}
