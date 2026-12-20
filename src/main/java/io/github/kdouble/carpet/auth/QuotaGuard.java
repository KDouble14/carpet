package io.github.kdouble.carpet.auth;

import io.github.kdouble.carpet.store.entity.GatewayKey;
import io.github.kdouble.carpet.usage.RequestLogRepository;
import io.github.kdouble.carpet.usage.RequestLogRepository.SubjectUsage;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.stereotype.Component;

/**
 * 网关 Key 的日限额闸门（PLAN P5：之前「只登记不拦」，这里把拦的部分补上）。
 *
 * <p>语义：**入口检查**——请求进来时先看「今天已用了多少」；超了就直接 429，
 * 不再转发上游。在途的那笔完成与否不影响本次判断（它被放进来时还没超），
 * 但下一笔就会看到它并拦住。日边界按服务器本地时区的零点。
 *
 * <p>查询带 5 秒缓存：台账是异步落库的（最多晚 1 秒），加上缓存，
 * 限额检查看到的用量最多滞后 ~6 秒——对「日限额」这个粒度完全够用，
 * 代价是 SQLite 不用每笔请求都聚合一遍。
 */
@Component
public class QuotaGuard {

  /** 判定结果：null = 没超，不拦。 */
  public record Verdict(String kind, long usedTokens, Double usedCost, Long tokenLimit, Double costLimit) {}

  private record Cached(SubjectUsage usage, long expiresAt) {}

  private static final long CACHE_MS = 5_000;
  private static final ZoneId ZONE = ZoneId.systemDefault();

  private final RequestLogRepository logs;
  private final Map<String, Cached> cache = new ConcurrentHashMap<>();

  public QuotaGuard(RequestLogRepository logs) {
    this.logs = logs;
  }

  /** 限额检查。返回空 = 放行；返回 Verdict = 拦（429）。 */
  public Optional<Verdict> check(GatewayKey key) {
    if (key == null) return Optional.empty();
    Long tokenLimit = key.dailyTokenLimit();
    Double costLimit = key.dailyCostLimit();
    if (tokenLimit == null && costLimit == null) return Optional.empty();

    long midnight = LocalDate.now(ZONE).atStartOfDay(ZONE).toInstant().toEpochMilli();
    // 台账里的 subject 是 AccessContext.subject() = "key:" + 名字（给人看的），
    // 这里按同样的口径查。注意：改过名的话，改名前的用量就查不到了（限额会松一截）——
    // 对本地小工具可接受，要严格就得把台账 subject 换成 id。
    SubjectUsage usage = usage("key:" + key.name(), midnight);

    if (tokenLimit != null && usage.totalTokens() >= tokenLimit) {
      return Optional.of(new Verdict("daily_token_limit_exceeded", usage.totalTokens(), usage.cost(), tokenLimit, costLimit));
    }
    if (costLimit != null && usage.cost() >= costLimit) {
      return Optional.of(new Verdict("daily_cost_limit_exceeded", usage.totalTokens(), usage.cost(), tokenLimit, costLimit));
    }
    return Optional.empty();
  }

  /** 带短缓存的用量查询。 */
  private SubjectUsage usage(String subject, long midnight) {
    long now = System.currentTimeMillis();
    Cached hit = cache.get(subject);
    if (hit != null && hit.expiresAt() > now) return hit.usage();
    SubjectUsage fresh = logs.usageSince(subject, midnight);
    cache.put(subject, new Cached(fresh, now + CACHE_MS));
    return fresh;
  }
}
