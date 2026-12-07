package io.github.kdouble.carpet.usage;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * /api/admin/usage —— 用量与成本查询（P3）。
 * <p>「今天 / 7 天 / 30 天」用 {@code days} 表达，边界按**本地日**切：
 * 用户说「今天」指的是自己日历上的今天，不是 UTC 的今天。
 */
@RestController
@RequestMapping("/api/admin/usage")
public class UsageController {

  private final RequestLogRepository logs;

  public UsageController(RequestLogRepository logs) {
    this.logs = logs;
  }

  @GetMapping("/summary")
  public Map<String, Object> summary(@RequestParam(defaultValue = "7") int days) {
    int d = Math.min(Math.max(days, 1), 365);
    ZoneId zone = ZoneId.systemDefault();
    long to = System.currentTimeMillis();
    long from = LocalDate.now(zone).minusDays(d - 1L).atStartOfDay(zone).toInstant().toEpochMilli();

    Map<String, Object> out = new LinkedHashMap<>();
    out.put("from", Instant.ofEpochMilli(from).toString());
    out.put("to", Instant.ofEpochMilli(to).toString());
    out.put("days", d);
    out.put("totals", logs.totals(from, to));
    out.put("byModel", logs.byModel(from, to));
    out.put("byProvider", logs.byProvider(from, to));
    out.put("byKey", logs.byKey(from, to));
    out.put("series", logs.series(from, to));
    return out;
  }

  @GetMapping("/recent")
  public List<RequestLogRow> recent(@RequestParam(defaultValue = "50") int limit) {
    return logs.recent(Math.min(Math.max(limit, 1), 500));
  }

  /** 手动清理历史（只删 {@code before} 之前的；永不自动执行）。 */
  @DeleteMapping
  public Map<String, Object> purge(@RequestParam long before) {
    int removed = logs.purgeBefore(before);
    return Map.of("removed", removed);
  }
}
