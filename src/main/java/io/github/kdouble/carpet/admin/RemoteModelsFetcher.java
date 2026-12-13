package io.github.kdouble.carpet.admin;

import io.github.kdouble.carpet.common.ApiException;
import io.github.kdouble.carpet.common.Json;
import io.github.kdouble.carpet.store.crypto.CryptoService;
import io.github.kdouble.carpet.store.entity.Provider;
import io.github.kdouble.carpet.store.entity.ProviderKey;
import io.github.kdouble.carpet.store.repository.ProviderKeyRepository;
import io.github.kdouble.carpet.store.repository.ProviderRepository;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

/** 去上游中转站拉一把「能用什么模型」（GET {base_url}/models），管理台导入模型用。 */
@Component
public class RemoteModelsFetcher {

  private final HttpClient http = HttpClient.newBuilder()
      .version(HttpClient.Version.HTTP_1_1)
      .connectTimeout(Duration.ofSeconds(10))
      .followRedirects(HttpClient.Redirect.NORMAL)
      .build();

  private final ProviderRepository providers;
  private final ProviderKeyRepository providerKeys;
  private final CryptoService crypto;

  public RemoteModelsFetcher(ProviderRepository providers, ProviderKeyRepository providerKeys, CryptoService crypto) {
    this.providers = providers;
    this.providerKeys = providerKeys;
    this.crypto = crypto;
  }

  /** 拉上游的模型清单。返回 id 列表（已排序）。哪个 Key 去拉的也一并告诉前端（排查用）。 */
  public Fetched fetch(String providerId) {
    Provider p = providers.find(providerId)
        .orElseThrow(() -> ApiException.notFound("provider_not_found", "provider '" + providerId + "' does not exist"));
    List<ProviderKey> keys = providerKeys.findByProvider(p.id()).stream()
        .filter(ProviderKey::usable)
        .sorted((a, b) -> Integer.compare(a.priority(), b.priority()))
        .toList();
    if (keys.isEmpty()) {
      throw ApiException.badRequest("no_key", "这个 Provider 还没有可用的 Key，先去 Providers 页录一把");
    }
    ProviderKey k = keys.get(0);
    String secret = crypto.decrypt(k.secretCipher());

    String base = p.baseUrl().trim();
    while (base.endsWith("/")) base = base.substring(0, base.length() - 1);
    String url = base + "/models";
    HttpRequest request = HttpRequest.newBuilder(URI.create(url))
        .timeout(Duration.ofSeconds(30))
        .header("Authorization", "Bearer " + secret)
        .header("Accept", "application/json")
        .GET()
        .build();
    String body;
    int status;
    try {
      HttpResponse<String> resp = http.send(request, HttpResponse.BodyHandlers.ofString());
      status = resp.statusCode();
      body = resp.body();
    } catch (Exception e) {
      throw ApiException.upstream("upstream_unreachable", "拉不到 " + url + "：" + e.getMessage());
    }
    if (status != 200) {
      String message = body;
      if (body != null && body.length() > 300) message = body.substring(0, 300);
      throw ApiException.upstream("upstream_error", "上游返回 " + status + "：" + message);
    }
    List<String> ids = new ArrayList<>();
    try {
      JsonNode root = Json.readTree(body);
      JsonNode data = root == null ? null : root.get("data");
      if (data != null && data.isArray()) {
        for (JsonNode m : data) {
          JsonNode id = m.get("id");
          if (id != null && !id.asString().isBlank()) ids.add(id.asString());
        }
      }
    } catch (RuntimeException e) {
      throw ApiException.upstream("bad_response", "上游响应解析不了（" + e.getMessage() + "）");
    }
    ids.sort(String.CASE_INSENSITIVE_ORDER);
    return new Fetched(ids, k.name() == null ? k.id() : k.name());
  }

  public record Fetched(List<String> models, String keyName) {}
}
