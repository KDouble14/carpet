package io.github.kdouble.carpet.router;

import io.github.kdouble.carpet.common.ApiException;
import io.github.kdouble.carpet.store.entity.ModelRow;
import io.github.kdouble.carpet.store.entity.Provider;
import io.github.kdouble.carpet.store.entity.RoutingGroup;
import io.github.kdouble.carpet.store.entity.RoutingGroupMember;
import io.github.kdouble.carpet.store.repository.ModelRepository;
import io.github.kdouble.carpet.store.repository.ProviderRepository;
import io.github.kdouble.carpet.store.repository.RoutingGroupRepository;
import java.util.ArrayList;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 把客户端写的 model 展开成候选链（PLAN §4.3 的「候选链」、§4.5 的组）。
 * <ul>
 *   <li>{@code provider/model} 或裸模型名 → 只有一个候选</li>
 *   <li>{@code group/名字} → 组内成员按 position 展开，逐个过闸门</li>
 * </ul>
 * 被跳过的候选**必须留下原因**，否则「为什么没降级到 B」永远说不清。
 */
@Component
public class CandidatePlanner {
  private static final Logger log = LoggerFactory.getLogger(CandidatePlanner.class);
  static final String GROUP_PREFIX = "group/";

  /** 一个候选被跳过的原因（管理台/错误体都要用）。 */
  public record Skip(String modelId, String reason) {}

  public record Plan(String requested, boolean group, List<RouterService.Candidate> candidates, List<Skip> skips) {}

  private final ModelResolver resolver;
  private final ModelRepository models;
  private final ProviderRepository providers;
  private final RoutingGroupRepository groups;
  private final GuardEvaluator guards;

  public CandidatePlanner(ModelResolver resolver, ModelRepository models, ProviderRepository providers,
                          RoutingGroupRepository groups, GuardEvaluator guards) {
    this.resolver = resolver;
    this.models = models;
    this.providers = providers;
    this.groups = groups;
    this.guards = guards;
  }

  public Plan plan(String requestedModel) {
    if (requestedModel == null || requestedModel.isBlank()) {
      throw ApiException.badRequest(null, "you must provide a model parameter");
    }
    String r = requestedModel.trim();
    if (r.startsWith(GROUP_PREFIX)) {
      return planGroup(r, r.substring(GROUP_PREFIX.length()));
    }
    ModelResolver.Resolved resolved = resolver.resolve(r);
    ModelRow model = models.find(resolved.id()).filter(ModelRow::available)
        .orElseThrow(() -> ApiException.notFound("model_not_found", "The model '" + resolved.id() + "' does not exist"));
    Provider provider = providers.find(model.providerId()).filter(Provider::enabled)
        .orElseThrow(() -> ApiException.unavailable("provider_disabled",
            "Provider '" + model.providerId() + "' is not available"));
    if (!Provider.PROTOCOL_OPENAI_CHAT.equals(provider.protocol())) {
      throw ApiException.badRequest("protocol_not_supported", "protocol '" + provider.protocol() + "' arrives in P4");
    }
    return new Plan(r, false, List.of(new RouterService.Candidate(model, provider)), List.of());
  }

  private Plan planGroup(String requested, String groupId) {
    RoutingGroup group = groups.find(groupId).filter(RoutingGroup::enabled)
        .orElseThrow(() -> ApiException.notFound("group_not_found",
            "routing group '" + groupId + "' does not exist or is disabled"));
    List<RoutingGroupMember> members = groups.members(groupId);
    List<RouterService.Candidate> chain = new ArrayList<>();
    List<Skip> skips = new ArrayList<>();
    Double baseline = null;

    for (RoutingGroupMember member : members) {
      if (!member.enabled()) {
        skips.add(new Skip(member.modelId(), "member disabled"));
        continue;
      }
      ModelRow model = models.find(member.modelId()).orElse(null);
      if (model == null) {
        skips.add(new Skip(member.modelId(), "model is not registered"));
        continue;
      }
      if (!model.available()) {
        skips.add(new Skip(member.modelId(), "model is marked unavailable (MODEL_GONE)"));
        continue;
      }
      // 价格闸门以「首选成员」为基准，所以基准在被跳过的成员上也要取到
      if (baseline == null) baseline = model.outputPrice();

      GuardEvaluator.Verdict verdict = guards.check(group, model, baseline);
      if (!verdict.pass()) {
        skips.add(new Skip(member.modelId(), "guard: " + verdict.reason()));
        continue;
      }
      Provider provider = providers.find(model.providerId()).filter(Provider::enabled).orElse(null);
      if (provider == null) {
        skips.add(new Skip(member.modelId(), "provider '" + model.providerId() + "' is disabled"));
        continue;
      }
      if (!Provider.PROTOCOL_OPENAI_CHAT.equals(provider.protocol())) {
        skips.add(new Skip(member.modelId(), "protocol '" + provider.protocol() + "' is not supported yet"));
        continue;
      }
      chain.add(new RouterService.Candidate(model, provider));
    }

    log.info("group {} -> [{}]{}", groupId,
        chain.stream().map(c -> c.model().id()).reduce((a, b) -> a + ", " + b).orElse(""),
        skips.isEmpty() ? "" : " (skipped: " + skips.size() + ")");
    return new Plan(requested, true, chain, skips);
  }
}
