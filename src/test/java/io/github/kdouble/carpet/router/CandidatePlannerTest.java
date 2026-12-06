package io.github.kdouble.carpet.router;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

import io.github.kdouble.carpet.common.ApiException;
import io.github.kdouble.carpet.store.entity.ModelRow;
import io.github.kdouble.carpet.store.entity.Provider;
import io.github.kdouble.carpet.store.entity.RoutingGroup;
import io.github.kdouble.carpet.store.entity.RoutingGroupMember;
import io.github.kdouble.carpet.store.repository.ModelRepository;
import io.github.kdouble.carpet.store.repository.ProviderRepository;
import io.github.kdouble.carpet.store.repository.RoutingGroupRepository;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

class CandidatePlannerTest {
  private ModelRepository models;
  private ProviderRepository providers;
  private RoutingGroupRepository groups;
  private CandidatePlanner planner;

  @BeforeEach
  void setUp() {
    models = Mockito.mock(ModelRepository.class);
    providers = Mockito.mock(ProviderRepository.class);
    groups = Mockito.mock(RoutingGroupRepository.class);
    planner = new CandidatePlanner(new ModelResolver(models), models, providers, groups, new GuardEvaluator());
    when(providers.find(anyString())).thenReturn(Optional.of(provider("openai-chat")));
  }

  private static Provider provider(String protocol) {
    return new Provider("xf", "relay", null, "https://example/v1", protocol, null, null, true, 0, 0);
  }

  private static ModelRow model(String id, boolean tools, Integer context, double price) {
    String[] parts = id.split("/");
    return new ModelRow(id, parts[0], parts[1], parts[1], context, null, tools, false, false,
        0, price, 0, true, "manual", 0, 0);
  }

  private static RoutingGroup group(boolean requireTools, Integer minContext, Double ratio) {
    return new RoutingGroup("daily", null, RoutingGroup.MODE_ORDER, requireTools, minContext, ratio, true, 0, 0);
  }

  private void member(String modelId, int position) {
    when(groups.members("daily")).thenReturn(List.of(
        new RoutingGroupMember("rgm" + position, "daily", modelId, position, true)));
  }

  @Test
  @DisplayName("单模型 → 一个候选，不走组逻辑")
  void singleModel() {
    when(models.findByModelId("m1")).thenReturn(List.of(model("xf/m1", true, 1000, 1)));
    when(models.find("xf/m1")).thenReturn(Optional.of(model("xf/m1", true, 1000, 1)));
    CandidatePlanner.Plan plan = planner.plan("m1");
    assertFalse(plan.group());
    assertEquals(1, plan.candidates().size());
    assertEquals("xf/m1", plan.candidates().get(0).model().id());
  }

  @Test
  @DisplayName("组按 position 展开成候选链，顺序就是降级顺序")
  void groupExpandsInOrder() {
    when(groups.find("daily")).thenReturn(Optional.of(group(false, null, null)));
    when(groups.members("daily")).thenReturn(List.of(
        new RoutingGroupMember("a", "daily", "xf/a", 0, true),
        new RoutingGroupMember("b", "daily", "xf/b", 1, true)));
    when(models.find("xf/a")).thenReturn(Optional.of(model("xf/a", true, 1000, 1)));
    when(models.find("xf/b")).thenReturn(Optional.of(model("xf/b", true, 1000, 2)));
    CandidatePlanner.Plan plan = planner.plan("group/daily");
    assertTrue(plan.group());
    assertEquals(List.of("xf/a", "xf/b"), plan.candidates().stream().map(c -> c.model().id()).toList());
    assertTrue(plan.skips().isEmpty());
  }

  @Test
  @DisplayName("闸门拦下的成员不进球，且留下原因（请求带 tools 时不许落到不支持工具调用的模型）")
  void guardSkipsMember() {
    when(groups.find("daily")).thenReturn(Optional.of(group(true, null, null)));
    when(groups.members("daily")).thenReturn(List.of(
        new RoutingGroupMember("a", "daily", "xf/a", 0, true),
        new RoutingGroupMember("b", "daily", "xf/b", 1, true)));
    when(models.find("xf/a")).thenReturn(Optional.of(model("xf/a", true, 1000, 1)));
    when(models.find("xf/b")).thenReturn(Optional.of(model("xf/b", false, 1000, 1)));
    CandidatePlanner.Plan plan = planner.plan("group/daily");
    assertEquals(List.of("xf/a"), plan.candidates().stream().map(c -> c.model().id()).toList());
    assertEquals(1, plan.skips().size());
    assertEquals("xf/b", plan.skips().get(0).modelId());
    assertTrue(plan.skips().get(0).reason().contains("tool"), plan.skips().get(0).reason());
  }

  @Test
  @DisplayName("不可用的模型（MODEL_GONE 标记过）直接跳过，不浪费一次请求")
  void unavailableModelSkipped() {
    when(groups.find("daily")).thenReturn(Optional.of(group(false, null, null)));
    member("xf/a", 0);
    ModelRow gone = new ModelRow("xf/a", "xf", "a", "a", 1000, null, true, false, false,
        0, 1, 0, false, "manual", 0, 0);
    when(models.find("xf/a")).thenReturn(Optional.of(gone));
    CandidatePlanner.Plan plan = planner.plan("group/daily");
    assertTrue(plan.candidates().isEmpty());
    assertTrue(plan.skips().get(0).reason().contains("unavailable"), plan.skips().get(0).reason());
  }

  @Test
  @DisplayName("名字写错 / 组不存在 → 明确的 404，而不是含糊的 500")
  void unknownGroup() {
    when(groups.find("nope")).thenReturn(Optional.empty());
    ApiException e = assertThrows(ApiException.class, () -> planner.plan("group/nope"));
    assertEquals(404, e.status());
  }

  @Test
  @DisplayName("协议不支持（P4 才有）只跳过该成员，不让整个请求失败")
  void unsupportedProtocolSkips() {
    when(groups.find("daily")).thenReturn(Optional.of(group(false, null, null)));
    member("xf/a", 0);
    when(models.find("xf/a")).thenReturn(Optional.of(model("xf/a", true, 1000, 1)));
    when(providers.find(anyString())).thenReturn(Optional.of(provider("anthropic-messages")));
    CandidatePlanner.Plan plan = planner.plan("group/daily");
    assertTrue(plan.candidates().isEmpty());
    assertTrue(plan.skips().get(0).reason().contains("protocol"), plan.skips().get(0).reason());
  }
}
