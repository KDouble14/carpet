package io.github.kdouble.carpet.admin;

import io.github.kdouble.carpet.common.ApiException;
import io.github.kdouble.carpet.store.entity.Provider;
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
import org.springframework.web.bind.annotation.RestController;

/** /api/admin/providers —— 仅本机（AccessFilter 保证）。P0 用 curl / HTTP 文件驱动，页面在 P3。 */
@RestController
@RequestMapping("/api/admin/providers")
public class ProviderController {

  /** 管理台提交体。baseUrl 存成 base_url 列；protocol 默认 openai-chat。 */
  public record ProviderIn(String id, String name, String preset, String baseUrl, String protocol,
                           String extraHeaders, String errorRemap, Boolean enabled) {}

  private final ProviderRepository providers;

  public ProviderController(ProviderRepository providers) {
    this.providers = providers;
  }

  @GetMapping
  public List<Provider> list() {
    return providers.findAll();
  }

  @PostMapping
  public ResponseEntity<Provider> create(@RequestBody ProviderIn in) {
    String id = Admin.slug(in.id(), "id");
    if (providers.find(id).isPresent()) {
      throw ApiException.conflict("provider '" + id + "' already exists");
    }
    Provider p = fromIn(id, in, Admin.now());
    providers.insert(p);
    return ResponseEntity.status(HttpStatus.CREATED).body(p);
  }

  @PutMapping("/{id}")
  public Provider update(@PathVariable String id, @RequestBody ProviderIn in) {
    Provider old = get(id);
    Provider p = fromIn(old.id(), in, old.createdAt());
    providers.update(p);
    return p;
  }

  @DeleteMapping("/{id}")
  public ResponseEntity<Void> delete(@PathVariable String id) {
    get(id); // 级联删除由外键 ON DELETE CASCADE 完成
    providers.delete(id);
    return ResponseEntity.noContent().build();
  }

  private Provider get(String id) {
    return providers.find(id)
        .orElseThrow(() -> ApiException.notFound("provider_not_found", "provider '" + id + "' does not exist"));
  }

  private static Provider fromIn(String id, ProviderIn in, long createdAt) {
    long now = Admin.now();
    return new Provider(
        id,
        Admin.firstNonNull(Admin.blankToNull(in.name()), id),
        Admin.blankToNull(in.preset()),
        Admin.required(in.baseUrl(), "baseUrl"),
        Admin.firstNonNull(Admin.blankToNull(in.protocol()), Provider.PROTOCOL_OPENAI_CHAT),
        Admin.blankToNull(in.extraHeaders()),
        Admin.blankToNull(in.errorRemap()),
        Admin.firstNonNull(in.enabled(), Boolean.TRUE),
        createdAt,
        now);
  }
}
