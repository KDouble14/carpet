package io.github.kdouble.carpet.admin;

import io.github.kdouble.carpet.common.ApiException;
import io.github.kdouble.carpet.store.entity.RoutingGroup;
import io.github.kdouble.carpet.store.entity.RoutingGroupMember;
import io.github.kdouble.carpet.store.repository.ModelRepository;
import io.github.kdouble.carpet.store.repository.RoutingGroupRepository;
import java.util.ArrayList;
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
import org.springframework.web.bind.annotation.RestController;

/**
 * /api/admin/routing-groups —— 路由组（跨模型降级链）。见 PLAN §4.5。
 * <p>成员用字符串数组表达，数组下标就是 position：越小越优先。
 */
@RestController
@RequestMapping("/api/admin/routing-groups")
public class RoutingGroupController {

  public record In(String id, String description, String mode, Boolean requireTools, Integer minContext,
                   Double maxPriceRatio, Boolean enabled, List<String> members) {}

  public record MemberView(String modelId, int position, boolean enabled) {}

  public record View(String id, String description, String mode, boolean requireTools, Integer minContext,
                     Double maxPriceRatio, boolean enabled, List<MemberView> members) {}

  private final RoutingGroupRepository groups;
  private final ModelRepository models;

  public RoutingGroupController(RoutingGroupRepository groups, ModelRepository models) {
    this.groups = groups;
    this.models = models;
  }

  @GetMapping
  public List<View> list() {
    return groups.findAll().stream().map(this::view).toList();
  }

  @GetMapping("/{id}")
  public View get(@PathVariable String id) {
    return view(find(id));
  }

  @PostMapping
  public ResponseEntity<View> create(@RequestBody In in) {
    String id = Admin.required(in.id(), "id");
    if (groups.find(id).isPresent()) {
      throw ApiException.conflict("routing group '" + id + "' already exists");
    }
    long now = Admin.now();
    RoutingGroup group = new RoutingGroup(id, Admin.blankToNull(in.description()),
        modeOrDefault(in.mode()), Boolean.TRUE.equals(in.requireTools()), in.minContext(), in.maxPriceRatio(),
        in.enabled() == null || in.enabled(), now, now);
    groups.insert(group);
    groups.replaceMembers(id, membersOf(id, in.members()));
    return ResponseEntity.status(HttpStatus.CREATED).body(view(group));
  }

  @PutMapping("/{id}")
  public View update(@PathVariable String id, @RequestBody In in) {
    RoutingGroup old = find(id);
    RoutingGroup group = new RoutingGroup(id,
        Admin.firstNonNull(Admin.blankToNull(in.description()), old.description()),
        Admin.firstNonNull(Admin.blankToNull(in.mode()), old.mode()),
        in.requireTools() == null ? old.requireTools() : in.requireTools(),
        in.minContext() == null ? old.minContext() : in.minContext(),
        in.maxPriceRatio() == null ? old.maxPriceRatio() : in.maxPriceRatio(),
        in.enabled() == null ? old.enabled() : in.enabled(),
        old.createdAt(), Admin.now());
    groups.update(group);
    if (in.members() != null) {
      groups.replaceMembers(id, membersOf(id, in.members()));
    }
    return view(group);
  }

  @DeleteMapping("/{id}")
  public ResponseEntity<Void> delete(@PathVariable String id) {
    find(id);
    groups.delete(id);
    return ResponseEntity.noContent().build();
  }

  private RoutingGroup find(String id) {
    return groups.find(id).orElseThrow(() -> ApiException.notFound("group_not_found",
        "routing group '" + id + "' does not exist"));
  }

  private View view(RoutingGroup g) {
    List<MemberView> members = groups.members(g.id()).stream()
        .map(m -> new MemberView(m.modelId(), m.position(), m.enabled()))
        .toList();
    return new View(g.id(), g.description(), g.mode(), g.requireTools(), g.minContext(), g.maxPriceRatio(),
        g.enabled(), members);
  }

  /** 成员必须已经注册过，否则降级链里会埋一个永远命不中的名字。 */
  private List<RoutingGroupMember> membersOf(String groupId, List<String> modelIds) {
    List<RoutingGroupMember> out = new ArrayList<>();
    if (modelIds == null) return out;
    int position = 0;
    for (String raw : modelIds) {
      String modelId = Admin.required(raw, "members[]");
      if (models.find(modelId).isEmpty()) {
        throw ApiException.badRequest("model_not_found",
            "model '" + modelId + "' is not registered; create it first (POST /api/admin/models)");
      }
      out.add(new RoutingGroupMember(Admin.newId("rgm"), groupId, modelId, position++, true));
    }
    return out;
  }

  private static String modeOrDefault(String mode) {
    String m = Admin.blankToNull(mode);
    if (m == null) return RoutingGroup.MODE_ORDER;
    if (!RoutingGroup.MODE_ORDER.equals(m)) {
      throw ApiException.badRequest("invalid_mode",
          "mode '" + m + "' is not supported yet; only '" + RoutingGroup.MODE_ORDER + "' is implemented");
    }
    return m;
  }
}
