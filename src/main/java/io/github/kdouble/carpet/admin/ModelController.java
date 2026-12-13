package io.github.kdouble.carpet.admin;

import io.github.kdouble.carpet.common.ApiException;
import io.github.kdouble.carpet.store.entity.ModelRow;
import io.github.kdouble.carpet.store.repository.ModelRepository;
import io.github.kdouble.carpet.store.repository.ProviderRepository;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** /api/admin/models —— 模型与能力、单价。 */
@RestController
@RequestMapping("/api/admin/models")
public class ModelController {

  public record ModelIn(String providerId, String modelId, String displayName, Integer contextWindow, Integer maxOutput,
                        Boolean supportsTools, Boolean supportsVision, Boolean supportsReasoning,
                        Double inputPrice, Double outputPrice, Double cacheReadPrice, Boolean available) {}

  private final ModelRepository models;
  private final ProviderRepository providers;
  private final RemoteModelsFetcher remoteModels;

  public ModelController(ModelRepository models, ProviderRepository providers, RemoteModelsFetcher remoteModels) {
    this.models = models;
    this.providers = providers;
    this.remoteModels = remoteModels;
  }

  @GetMapping
  public List<ModelRow> list(@RequestParam(required = false) String providerId) {
    return providerId == null || providerId.isBlank() ? models.findAll() : models.findByProvider(providerId);
  }

  /** 去上游拉「能用什么模型」（管理台导入用）。 */
  @GetMapping("/remote")
  public RemoteModelsFetcher.Fetched remote(@RequestParam String providerId) {
    return remoteModels.fetch(providerId);
  }

  @PostMapping
  public ResponseEntity<ModelRow> create(@RequestBody ModelIn in) {
    String providerId = Admin.required(in.providerId(), "providerId").toLowerCase();
    String modelId = Admin.required(in.modelId(), "modelId");
    if (modelId.contains("/")) {
      throw ApiException.badRequest("invalid_modelId", "modelId 不能包含 '/'");
    }
    if (providers.find(providerId).isEmpty()) {
      throw ApiException.badRequest("provider_not_found", "provider '" + providerId + "' does not exist");
    }
    String id = providerId + "/" + modelId;
    if (models.find(id).isPresent()) {
      throw ApiException.conflict("model '" + id + "' already exists");
    }
    long now = Admin.now();
    ModelRow m = fromIn(id, providerId, modelId, in, now, now);
    models.insert(m);
    return ResponseEntity.status(HttpStatus.CREATED).body(m);
  }

  // 模型的 id 形如 "xf/deepseek-flash"（providerId/modelId），天然带斜杠。
  // 单段路由 + encodeURIComponent(%2F) 会被 Tomcat 拒绝（400）；拆成两段就不会。
  @PutMapping("/{providerId}/{modelId}")
  public ModelRow update(@PathVariable String providerId, @PathVariable String modelId,
      @RequestBody ModelIn in) {
    String id = providerId + "/" + modelId;
    ModelRow old = models.find(id)
        .orElseThrow(() -> ApiException.notFound("model_not_found", "model '" + id + "' does not exist"));
    ModelRow m = fromIn(old.id(), old.providerId(), old.modelId(), in, old.createdAt(), Admin.now());
    models.update(m);
    return m;
  }

  @DeleteMapping("/{providerId}/{modelId}")
  public ResponseEntity<Void> delete(@PathVariable String providerId, @PathVariable String modelId) {
    String id = providerId + "/" + modelId;
    if (models.find(id).isEmpty()) {
      throw ApiException.notFound("model_not_found", "model '" + id + "' does not exist");
    }
    models.delete(id);
    return ResponseEntity.noContent().build();
  }

  private static ModelRow fromIn(String id, String providerId, String modelId, ModelIn in, long createdAt, long now) {
    return new ModelRow(
        id, providerId, modelId,
        Admin.firstNonNull(Admin.blankToNull(in.displayName()), modelId),
        in.contextWindow(), in.maxOutput(),
        Admin.firstNonNull(in.supportsTools(), Boolean.TRUE),
        Admin.firstNonNull(in.supportsVision(), Boolean.FALSE),
        Admin.firstNonNull(in.supportsReasoning(), Boolean.FALSE),
        Admin.firstNonNull(in.inputPrice(), 0d),
        Admin.firstNonNull(in.outputPrice(), 0d),
        Admin.firstNonNull(in.cacheReadPrice(), 0d),
        Admin.firstNonNull(in.available(), Boolean.TRUE),
        "manual",
        createdAt, now);
  }
}
