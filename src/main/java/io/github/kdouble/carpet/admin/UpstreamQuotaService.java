package io.github.kdouble.carpet.admin;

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
import java.time.LocalDate;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

/**
 * 上游 Key 的额度查询（new-api / one-api 系中转站）。
 *
 * <p>走的是 OpenAI 兼容的 billing 两个接口（中转站普遍实现了它们）：
 * <ul>
 *   <li>{@code GET /dashboard/billing/subscription} → {@code hard_limit_usd}：**总额度**（美元）。
 *       实测 new-api：它是总额度而不是剩余——剩余要自己减</li>
 *   <li>{@code GET /dashboard/billing/usage?start_date=&end_date=} → {@code total_usage}：
 *       窗口内**已用**（OpenAI 惯例是美分，除 100）</li>
 *   <li>剩余 = 总额度 − 已用</li>
 * </ul>
 *
 * <p>结果存内存缓存（{@code keyId → Quota}），两处消费：管理台的 Key 列表 + 手动刷新。
 * 定时每 5 分钟全量刷一遍；中转站不认这两个接口（404/400）就记 error、显示「不支持」，
 * 不影响任何请求路径——额度是纯展示信息。
 */
@Component
public class UpstreamQuotaService {
  private static final Logger log = LoggerFactory.getLogger(UpstreamQuotaService.class);

  /** null 字段 = 拿不到。remaining = total - used；used 拿不到时 remaining 也算不了。 */
  public record Quota(Double totalUsd, Double usedUsd, Double remainingUsd, long checkedAt, String error) {}

  private final HttpClient http = HttpClient.newBuilder()
      .version(HttpClient.Version.HTTP_1_1)
      .connectTimeout(Duration.ofSeconds(10))
      .followRedirects(HttpClient.Redirect.NORMAL)
      .build();

  private final ProviderRepository providers;
  private final ProviderKeyRepository keys;
  private final CryptoService crypto;
  private final Map<String, Quota> cache = new ConcurrentHashMap<>();

  public UpstreamQuotaService(ProviderRepository providers, ProviderKeyRepository keys, CryptoService crypto) {
    this.providers = providers;
    this.keys = keys;
    this.crypto = crypto;
  }

  public Quota cached(String keyId) {
    return cache.get(keyId);
  }

  /** 立刻刷某一把 Key 的额度（管理台手动按钮）。 */
  public Quota refresh(String keyId) {
    ProviderKey k = keys.find(keyId).orElse(null);
    if (k == null) {
      cache.remove(keyId);
      return null;
    }
    Provider p = providers.find(k.providerId()).orElse(null);
    if (p == null) return cache.get(keyId);
    Quota q = fetch(p, k);
    cache.put(keyId, q);
    return q;
  }

  /** 定时刷新（5 分钟）。失败的保留旧值（error 会说明这轮没刷成）。 */
  @Scheduled(initialDelay = 8_000, fixedDelay = 300_000)
  public void refreshAll() {
    for (ProviderKey k : keys.findAll()) {
      try {
        refresh(k.id());
      } catch (RuntimeException e) {
        log.debug("quota refresh failed for {}: {}", k.id(), e.toString());
      }
    }
  }

  private Quota fetch(Provider p, ProviderKey k) {
    String secret = crypto.decrypt(k.secretCipher());
    String base = p.baseUrl().trim();
    while (base.endsWith("/")) base = base.substring(0, base.length() - 1);

    Double total = null;
    Double used = null;
    String error = null;

    // subscription：一次请求就够判断「支不支持」
    SubResult sub = getJson(base + "/dashboard/billing/subscription", secret);
    if (sub.status() == 200 && sub.body() != null) {
      total = firstPositive(sub.body(), "hard_limit_usd", "system_hard_limit_usd", "soft_limit_usd");
      if (total == null) error = "billing 响应里没有 hard_limit_usd";
    } else {
      error = "中转站不支持 billing 接口（HTTP " + sub.status() + "）";
    }

    // usage：拿「已用」——剩余必须用它减出来
    if (total != null) {
      LocalDate end = LocalDate.now();
      LocalDate start = end.minusDays(30);
      String usageUrl = base + "/dashboard/billing/usage?start_date=" + start + "&end_date=" + end;
      SubResult usage = getJson(usageUrl, secret);
      if (usage.status() == 200 && usage.body() != null) {
        JsonNode totalUsage = usage.body().get("total_usage");
        if (totalUsage != null && totalUsage.isNumber()) {
          // OpenAI 惯例：total_usage 是美分
          used = totalUsage.asDouble() / 100.0;
        }
      }
    }

    // 剩余 = 总额度 − 已用（实测：hard_limit_usd 是总额度，不是剩余）
    Double remaining = total != null && used != null ? total - used : null;

    return new Quota(total, used, remaining, System.currentTimeMillis(), error);
  }

  private record SubResult(int status, JsonNode body) {}

  private SubResult getJson(String url, String secret) {
    try {
      HttpRequest request = HttpRequest.newBuilder(URI.create(url))
          .timeout(Duration.ofSeconds(15))
          .header("Authorization", "Bearer " + secret)
          .header("Accept", "application/json")
          .GET()
          .build();
      HttpResponse<String> resp = http.send(request, HttpResponse.BodyHandlers.ofString());
      JsonNode body = null;
      if (resp.statusCode() == 200 && resp.body() != null && !resp.body().isBlank()) {
        try {
          body = Json.readTree(resp.body());
        } catch (RuntimeException ignored) {
          // 非 JSON 响应：当没拿到
        }
      }
      return new SubResult(resp.statusCode(), body);
    } catch (Exception e) {
      return new SubResult(-1, null);
    }
  }

  private static Double firstPositive(JsonNode node, String... fields) {
    for (String f : fields) {
      JsonNode v = node.get(f);
      if (v != null && v.isNumber() && v.asDouble() > 0) {
        return v.asDouble();
      }
    }
    // hard_limit_usd = 0 也是合法值（额度用光）——单独补一个 0 的判断
    for (String f : fields) {
      JsonNode v = node.get(f);
      if (v != null && v.isNumber()) {
        return v.asDouble();
      }
    }
    return null;
  }
}
