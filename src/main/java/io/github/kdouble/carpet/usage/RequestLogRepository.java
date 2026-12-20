package io.github.kdouble.carpet.usage;

import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

/** request_log 的写入与聚合查询。写入走 batch，别一条一条提交（SQLite 每事务 fsync 一次）。 */
@Repository
public class RequestLogRepository {

  private static final String INSERT = """
      INSERT INTO request_log (ts, trace_id, subject, route, model_actual, provider_id, key_id, key_hint, status,
                               stream, latency_ms, ttft_ms, prompt_tokens, completion_tokens, cached_tokens,
                               reasoning_tokens, total_tokens, estimated, cost, fallback_reason, error_code,
                               client_aborted)
      VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
      """;

  static final RowMapper<RequestLogRow> MAPPER = (rs, i) -> new RequestLogRow(
      rs.getLong("id"), rs.getLong("ts"), rs.getString("trace_id"), rs.getString("subject"), rs.getString("route"),
      rs.getString("model_actual"), rs.getString("provider_id"), rs.getString("key_id"), rs.getString("key_hint"),
      rs.getInt("status"), rs.getInt("stream") == 1, rs.getLong("latency_ms"),
      rs.getObject("ttft_ms") == null ? null : rs.getLong("ttft_ms"),
      rs.getLong("prompt_tokens"), rs.getLong("completion_tokens"), rs.getLong("cached_tokens"),
      rs.getLong("reasoning_tokens"), rs.getLong("total_tokens"), rs.getInt("estimated") == 1,
      rs.getDouble("cost"), rs.getString("fallback_reason"), rs.getString("error_code"),
      rs.getInt("client_aborted") == 1);

  public record Totals(long requests, long promptTokens, long completionTokens, long totalTokens, double cost,
                       long estimatedRequests, long failedRequests, long abortedRequests) {}

  /** 某个网关 Key 自某个时刻起的用量（限额检查用，只要 token 和钱）。 */
  public record SubjectUsage(long totalTokens, double cost) {}

  /** 按某个维度聚合的一行（模型 / provider / Key 共用）。 */
  public record Bucket(String name, String hint, long requests, long totalTokens, double cost) {}

  public record SeriesPoint(String date, long requests, long totalTokens, double cost) {}

  private final JdbcTemplate jdbc;

  public RequestLogRepository(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  public void insertBatch(List<RequestLogRow> rows) {
    if (rows == null || rows.isEmpty()) return;
    jdbc.batchUpdate(INSERT, rows, rows.size(), (ps, r) -> bind(ps, r));
  }

  /** 某个 subject（网关 Key id 或 "local"）自 from 起的 token / 花费合计——限额闸门用。 */
  public SubjectUsage usageSince(String subject, long from) {
    return jdbc.query("""
        SELECT COALESCE(SUM(total_tokens), 0) AS total_tokens, COALESCE(SUM(cost), 0) AS cost
          FROM request_log WHERE subject = ? AND ts >= ?
        """, (rs, i) -> new SubjectUsage(rs.getLong("total_tokens"), rs.getDouble("cost")), subject, from)
        .stream().findFirst()
        .orElse(new SubjectUsage(0, 0));
  }

  public Totals totals(long from, long to) {
    return jdbc.query("""
        SELECT COUNT(*) AS requests,
               COALESCE(SUM(prompt_tokens), 0) AS prompt_tokens,
               COALESCE(SUM(completion_tokens), 0) AS completion_tokens,
               COALESCE(SUM(total_tokens), 0) AS total_tokens,
               COALESCE(SUM(cost), 0) AS cost,
               COALESCE(SUM(estimated), 0) AS estimated_requests,
               COALESCE(SUM(CASE WHEN status >= 400 THEN 1 ELSE 0 END), 0) AS failed_requests,
               COALESCE(SUM(client_aborted), 0) AS aborted_requests
          FROM request_log WHERE ts >= ? AND ts < ?
        """, (rs, i) -> new Totals(rs.getLong("requests"), rs.getLong("prompt_tokens"),
        rs.getLong("completion_tokens"), rs.getLong("total_tokens"), rs.getDouble("cost"),
        rs.getLong("estimated_requests"), rs.getLong("failed_requests"), rs.getLong("aborted_requests")), from, to)
        .stream().findFirst()
        .orElse(new Totals(0, 0, 0, 0, 0, 0, 0, 0));
  }

  public List<Bucket> byModel(long from, long to) {
    return buckets("model_actual", "model_actual", from, to);
  }

  public List<Bucket> byProvider(long from, long to) {
    return buckets("provider_id", "provider_id", from, to);
  }

  /** 按上游 Key 看谁最费钱：key_hint 是脱敏后的样子，能直接给人看。 */
  public List<Bucket> byKey(long from, long to) {
    return buckets("key_id", "key_hint", from, to);
  }

  private List<Bucket> buckets(String groupCol, String labelCol, long from, long to) {
    return jdbc.query("SELECT " + labelCol + " AS name, " + labelCol + " AS hint, COUNT(*) AS requests, "
            + "COALESCE(SUM(total_tokens), 0) AS total_tokens, COALESCE(SUM(cost), 0) AS cost "
            + "FROM request_log WHERE ts >= ? AND ts < ? GROUP BY " + groupCol + " ORDER BY cost DESC, requests DESC",
        (rs, i) -> new Bucket(rs.getString("name"), rs.getString("hint"), rs.getLong("requests"),
            rs.getLong("total_tokens"), rs.getDouble("cost")), from, to);
  }

  /** 按本地日期分桶（时间戳是 UTC 毫秒，'localtime' 让「今天」符合用户直觉）。 */
  public List<SeriesPoint> series(long from, long to) {
    return jdbc.query("""
        SELECT date(ts / 1000, 'unixepoch', 'localtime') AS d,
               COUNT(*) AS requests,
               COALESCE(SUM(total_tokens), 0) AS total_tokens,
               COALESCE(SUM(cost), 0) AS cost
          FROM request_log WHERE ts >= ? AND ts < ?
         GROUP BY d ORDER BY d
        """, (rs, i) -> new SeriesPoint(rs.getString("d"), rs.getLong("requests"), rs.getLong("total_tokens"),
        rs.getDouble("cost")), from, to);
  }

  public List<RequestLogRow> recent(int limit) {
    return jdbc.query("SELECT * FROM request_log ORDER BY id DESC LIMIT ?", MAPPER, Math.max(1, limit));
  }

  /** 清理历史（管理台的手动动作，永不自动删）。 */
  public int purgeBefore(long ts) {
    return jdbc.update("DELETE FROM request_log WHERE ts < ?", ts);
  }

  private static void bind(PreparedStatement ps, RequestLogRow r) throws SQLException {
    ps.setLong(1, r.ts());
    ps.setString(2, r.traceId());
    ps.setString(3, r.subject());
    ps.setString(4, r.route());
    ps.setString(5, r.modelActual());
    ps.setString(6, r.providerId());
    ps.setString(7, r.keyId());
    ps.setString(8, r.keyHint());
    ps.setInt(9, r.status());
    ps.setInt(10, r.stream() ? 1 : 0);
    ps.setLong(11, r.latencyMs());
    if (r.ttftMs() == null) ps.setNull(12, java.sql.Types.INTEGER); else ps.setLong(12, r.ttftMs());
    ps.setLong(13, r.promptTokens());
    ps.setLong(14, r.completionTokens());
    ps.setLong(15, r.cachedTokens());
    ps.setLong(16, r.reasoningTokens());
    ps.setLong(17, r.totalTokens());
    ps.setInt(18, r.estimated() ? 1 : 0);
    ps.setDouble(19, r.cost());
    ps.setString(20, r.fallbackReason());
    ps.setString(21, r.errorCode());
    ps.setInt(22, r.clientAborted() ? 1 : 0);
  }
}
