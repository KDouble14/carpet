package io.github.kdouble.carpet.store.repository;

import io.github.kdouble.carpet.store.entity.Provider;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class ProviderRepository {
  static final String COLS =
      "id, name, preset, base_url, protocol, extra_headers, error_remap, enabled, created_at, updated_at";
  static final RowMapper<Provider> MAPPER = (rs, i) -> new Provider(
      rs.getString("id"), rs.getString("name"), rs.getString("preset"), rs.getString("base_url"),
      rs.getString("protocol"), rs.getString("extra_headers"), rs.getString("error_remap"),
      rs.getInt("enabled") == 1, rs.getLong("created_at"), rs.getLong("updated_at"));

  private final JdbcClient db;

  public ProviderRepository(JdbcClient db) {
    this.db = db;
  }

  public List<Provider> findAll() {
    return db.sql("SELECT " + COLS + " FROM provider ORDER BY id").query(MAPPER).list();
  }

  public Optional<Provider> find(String id) {
    return db.sql("SELECT " + COLS + " FROM provider WHERE id = :id").param("id", id).query(MAPPER).optional();
  }

  public void insert(Provider p) {
    db.sql("""
        INSERT INTO provider (id, name, preset, base_url, protocol, extra_headers, error_remap, enabled, created_at, updated_at)
        VALUES (:id, :name, :preset, :baseUrl, :protocol, :extraHeaders, :errorRemap, :enabled, :createdAt, :updatedAt)
        """)
        .param("id", p.id()).param("name", p.name()).param("preset", p.preset()).param("baseUrl", p.baseUrl())
        .param("protocol", p.protocol()).param("extraHeaders", p.extraHeaders()).param("errorRemap", p.errorRemap())
        .param("enabled", p.enabled() ? 1 : 0).param("createdAt", p.createdAt()).param("updatedAt", p.updatedAt())
        .update();
  }

  public void update(Provider p) {
    db.sql("""
        UPDATE provider
           SET name = :name, preset = :preset, base_url = :baseUrl, protocol = :protocol,
               extra_headers = :extraHeaders, error_remap = :errorRemap, enabled = :enabled, updated_at = :updatedAt
         WHERE id = :id
        """)
        .param("id", p.id()).param("name", p.name()).param("preset", p.preset()).param("baseUrl", p.baseUrl())
        .param("protocol", p.protocol()).param("extraHeaders", p.extraHeaders()).param("errorRemap", p.errorRemap())
        .param("enabled", p.enabled() ? 1 : 0).param("updatedAt", p.updatedAt())
        .update();
  }

  public void delete(String id) {
    db.sql("DELETE FROM provider WHERE id = :id").param("id", id).update();
  }
}
