package io.github.kdouble.carpet.store.repository;

import io.github.kdouble.carpet.store.entity.GatewayKey;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class GatewayKeyRepository {
  static final String COLS = "id, name, token_hash, token_hint, token_cipher, enabled, allowed_models, "
      + "daily_token_limit, daily_cost_limit, last_used_at, created_at, updated_at";
  static final RowMapper<GatewayKey> MAPPER = (rs, i) -> new GatewayKey(
      rs.getString("id"), rs.getString("name"), rs.getString("token_hash"), rs.getString("token_hint"),
      rs.getBytes("token_cipher"),
      rs.getInt("enabled") == 1, rs.getString("allowed_models"),
      Rows.longOrNull(rs, "daily_token_limit"), Rows.doubleOrNull(rs, "daily_cost_limit"),
      Rows.longOrNull(rs, "last_used_at"), rs.getLong("created_at"), rs.getLong("updated_at"));

  private final JdbcClient db;

  public GatewayKeyRepository(JdbcClient db) {
    this.db = db;
  }

  public List<GatewayKey> findAll() {
    return db.sql("SELECT " + COLS + " FROM gateway_key ORDER BY name").query(MAPPER).list();
  }

  public Optional<GatewayKey> find(String id) {
    return db.sql("SELECT " + COLS + " FROM gateway_key WHERE id = :id").param("id", id).query(MAPPER).optional();
  }

  public Optional<GatewayKey> findEnabledByTokenHash(String tokenHash) {
    return db.sql("SELECT " + COLS + " FROM gateway_key WHERE token_hash = :h AND enabled = 1")
        .param("h", tokenHash).query(MAPPER).optional();
  }

  public void insert(GatewayKey k) {
    db.sql("""
        INSERT INTO gateway_key (id, name, token_hash, token_hint, token_cipher, enabled, allowed_models,
                                 daily_token_limit, daily_cost_limit, last_used_at, created_at, updated_at)
        VALUES (:id, :name, :tokenHash, :tokenHint, :tokenCipher, :enabled, :allowedModels, :dailyTokenLimit,
                :dailyCostLimit, :lastUsedAt, :createdAt, :updatedAt)
        """).paramSource(source(k)).update();
  }

  public void update(GatewayKey k) {
    // token 三列（hash / hint / cipher）只在创建时写入，更新时不碰
    db.sql("""
        UPDATE gateway_key
           SET name = :name, enabled = :enabled, allowed_models = :allowedModels,
               daily_token_limit = :dailyTokenLimit, daily_cost_limit = :dailyCostLimit, updated_at = :updatedAt
         WHERE id = :id
        """).paramSource(source(k)).update();
  }

  public void touch(String id, long ts) {
    db.sql("UPDATE gateway_key SET last_used_at = :ts WHERE id = :id").param("ts", ts).param("id", id).update();
  }

  public void delete(String id) {
    db.sql("DELETE FROM gateway_key WHERE id = :id").param("id", id).update();
  }

  private static MapSqlParameterSource source(GatewayKey k) {
    return new MapSqlParameterSource()
        .addValue("id", k.id())
        .addValue("name", k.name())
        .addValue("tokenHash", k.tokenHash())
        .addValue("tokenHint", k.tokenHint())
        .addValue("tokenCipher", k.tokenCipher())
        .addValue("enabled", k.enabled() ? 1 : 0)
        .addValue("allowedModels", k.allowedModels())
        .addValue("dailyTokenLimit", k.dailyTokenLimit())
        .addValue("dailyCostLimit", k.dailyCostLimit())
        .addValue("lastUsedAt", k.lastUsedAt())
        .addValue("createdAt", k.createdAt())
        .addValue("updatedAt", k.updatedAt());
  }
}
