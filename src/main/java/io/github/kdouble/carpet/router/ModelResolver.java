package io.github.kdouble.carpet.router;

import io.github.kdouble.carpet.common.ApiException;
import io.github.kdouble.carpet.store.entity.ModelRow;
import io.github.kdouble.carpet.store.repository.ModelRepository;
import java.util.List;
import org.springframework.stereotype.Component;

/** 把客户端写的 model 解析成 provider/model。规则见 PLAN §4.1：有歧义时报错而不是猜。 */
@Component
public class ModelResolver {

  public record Resolved(String id, String providerId, String modelId) {}

  private final ModelRepository models;

  public ModelResolver(ModelRepository models) {
    this.models = models;
  }

  public Resolved resolve(String requested) {
    if (requested == null || requested.isBlank()) {
      throw ApiException.badRequest(null, "you must provide a model parameter");
    }
    String r = requested.trim();

    if (r.startsWith("group/")) {
      throw ApiException.badRequest("group_not_supported_yet", "路由组在 P2 提供，当前请使用 provider/model 或裸模型名");
    }

    int slash = r.indexOf('/');
    if (slash >= 0) {
      String providerId = r.substring(0, slash);
      String modelId = r.substring(slash + 1);
      if (providerId.isEmpty() || modelId.isEmpty()) {
        throw ApiException.badRequest("invalid_model", "model 必须是 provider/model 的形式");
      }
      return new Resolved(r, providerId, modelId);
    }

    List<ModelRow> rows = models.findByModelId(r).stream().filter(ModelRow::available).toList();
    if (rows.isEmpty()) {
      throw ApiException.notFound("model_not_found", "The model '" + r + "' does not exist");
    }
    if (rows.size() > 1) {
      List<String> ids = rows.stream().map(ModelRow::id).toList();
      throw ApiException.badRequest("model_ambiguous", "模型 '" + r + "' 存在于多个 provider：" + ids + "，请使用 provider/model");
    }
    ModelRow m = rows.get(0);
    return new Resolved(m.id(), m.providerId(), m.modelId());
  }
}
