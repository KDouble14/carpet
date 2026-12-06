package io.github.kdouble.carpet.store.repository;

import io.github.kdouble.carpet.store.entity.ProviderKey;
import java.sql.Types;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class ProviderKeyRepository {
  static final String COLS = "id, provider_id, name, secret_cipher, hint, fingerprint, weight, priority, health, "
      + "fail_streak, disabled_until, disabled_reason, last_used_at, created_at, updated_at";
  static final RowMapper<ProviderKey> MAPPER = (rs, i) -> new ProviderKey(
      rs.getString("id"), rs.getString("provider_id"), rs.getString("name"), rs.getBytes("secret_cipher"),
      rs.getString("hint"), rs.getString("fingerprint"), rs.getInt("weight"), rs.getInt("priority"),
      rs.getString("health"), rs.getInt("fail_streak"),
      Rows.longOrNull(rs, "disabled_until"), rs.getString("disabled_reason"), Rows.longOrNull(rs, "last_used_at"),
      rs.getLong("created_at"), rs.getLong("updated_at"));

  private final JdbcClient db;

  public ProviderKeyRepository(JdbcClient db) {
    this.db = db;
  }

  public List<ProviderKey> findAll() {
    return db.sql("SELECT " + COLS + " FROM provider_key ORDER BY provider_id, priority, id").query(MAPPER).list();
  }

  public List<ProviderKey> findByProvider(String providerId) {
    return db.sql("SELECT " + COLS + " FROM provider_key WHERE provider_id = :pid ORDER BY priority, id")
        .param("pid", providerId).query(MAPPER).list();
  }

  public Optional<ProviderKey> find(String id) {
    return db.sql("SELECT " + COLS + " FROM provider_key WHERE id = :id").param("id", id).query(MAPPER).optional();
  }

  public Optional<ProviderKey> findByFingerprint(String fingerprint) {
    return db.sql("SELECT " + COLS + " FROM provider_key WHERE fingerprint = :fp").param("fp", fingerprint)
        .query(MAPPER).optional();
  }

  public void insert(ProviderKey k) {
    db.sql("""
        INSERT INTO provider_key (id, provider_id, name, secret_cipher, hint, fingerprint, weight, priority, health,
                                  fail_streak, disabled_until, disabled_reason, last_used_at, created_at, updated_at)
        VALUES (:id, :providerId, :name, :secretCipher, :hint, :fingerprint, :weight, :priority, :health,
                :failStreak, :disabledUntil, :disabledReason, :lastUsedAt, :createdAt, :updatedAt)
        """).paramSource(source(k)).update();
  }

  public void update(ProviderKey k) {
    db.sql("""
        UPDATE provider_key
           SET name = :name, secret_cipher = :secretCipher, hint = :hint, fingerprint = :fingerprint,
               weight = :weight, priority = :priority, health = :health, fail_streak = :failStreak,
               disabled_until = :disabledUntil, disabled_reason = :disabledReason, last_used_at = :lastUsedAt,
               updated_at = :updatedAt
         WHERE id = :id
        """).paramSource(source(k)).update();
  }

  public void delete(String id) {
    db.sql("DELETE FROM provider_key WHERE id = :id").param("id", id).update();
  }

  /**
   * 记一次失败：{@code fail_streak} 在 SQL 里自增，避免并发下「读-加-写」丢计数（PLAN §P1）。
   * 状态、冷却时间由调用方按状态机算好传进来。
   */
  public void recordFailure(String id, String health, Long disabledUntil, String disabledReason, long now) {
    db.sql("""
        UPDATE provider_key
           SET fail_streak = fail_streak + 1, health = :health, disabled_until = :until,
               disabled_reason = :reason, updated_at = :now
         WHERE id = :id
        """)
        .param("health", health).param("until", disabledUntil).param("reason", disabledReason)
        .param("now", now).param("id", id).update();
  }

  /** 记一次成功：清零，回到 HEALTHY。 */
  public void clearFailure(String id, long now) {
    db.sql("""
        UPDATE provider_key
           SET health = 'HEALTHY', fail_streak = 0, disabled_until = NULL, disabled_reason = NULL, updated_at = :now
         WHERE id = :id
        """).param("now", now).param("id", id).update();
  }

  /** 记录「刚用过」，供管理台看活跃度。 */
  public void touch(String id, long now) {
    db.sql("UPDATE provider_key SET last_used_at = :now WHERE id = :id").param("now", now).param("id", id).update();
  }

  /** 冷却到期、开始探活：状态标成 HALF_OPEN（不改 fail_streak，探活结果会决定它的去向）。 */
  public void markHalfOpen(String id, long now) {
    db.sql("UPDATE provider_key SET health = 'HALF_OPEN', updated_at = :now WHERE id = :id AND health = 'DISABLED'")
        .param("now", now).param("id", id).update();
  }

  private static MapSqlParameterSource source(ProviderKey k) {
    return new MapSqlParameterSource()
        .addValue("id", k.id())
        .addValue("providerId", k.providerId())
        .addValue("name", k.name())
        .addValue("secretCipher", k.secretCipher(), Types.BLOB)
        .addValue("hint", k.hint())
        .addValue("fingerprint", k.fingerprint())
        .addValue("weight", k.weight())
        .addValue("priority", k.priority())
        .addValue("health", k.health())
        .addValue("failStreak", k.failStreak())
        .addValue("disabledUntil", k.disabledUntil())
        .addValue("disabledReason", k.disabledReason())
        .addValue("lastUsedAt", k.lastUsedAt())
        .addValue("createdAt", k.createdAt())
        .addValue("updatedAt", k.updatedAt());
  }
}
