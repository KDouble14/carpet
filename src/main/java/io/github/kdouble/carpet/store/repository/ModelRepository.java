package io.github.kdouble.carpet.store.repository;

import io.github.kdouble.carpet.store.entity.ModelRow;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class ModelRepository {
  static final String COLS = "id, provider_id, model_id, display_name, context_window, max_output, supports_tools, "
      + "supports_vision, supports_reasoning, input_price, output_price, cache_read_price, available, source, "
      + "created_at, updated_at";
  static final RowMapper<ModelRow> MAPPER = (rs, i) -> new ModelRow(
      rs.getString("id"), rs.getString("provider_id"), rs.getString("model_id"), rs.getString("display_name"),
      Rows.intOrNull(rs, "context_window"), Rows.intOrNull(rs, "max_output"),
      rs.getInt("supports_tools") == 1, rs.getInt("supports_vision") == 1, rs.getInt("supports_reasoning") == 1,
      rs.getDouble("input_price"), rs.getDouble("output_price"), rs.getDouble("cache_read_price"),
      rs.getInt("available") == 1, rs.getString("source"),
      rs.getLong("created_at"), rs.getLong("updated_at"));

  private final JdbcClient db;

  public ModelRepository(JdbcClient db) {
    this.db = db;
  }

  public List<ModelRow> findAll() {
    return db.sql("SELECT " + COLS + " FROM model ORDER BY provider_id, model_id").query(MAPPER).list();
  }

  public List<ModelRow> findAvailable() {
    return db.sql("SELECT " + COLS + " FROM model WHERE available = 1 ORDER BY provider_id, model_id")
        .query(MAPPER).list();
  }

  public List<ModelRow> findByProvider(String providerId) {
    return db.sql("SELECT " + COLS + " FROM model WHERE provider_id = :pid ORDER BY model_id")
        .param("pid", providerId).query(MAPPER).list();
  }

  /** 裸模型名查找：可能命中多个 provider，调用方必须处理歧义。 */
  public List<ModelRow> findByModelId(String modelId) {
    return db.sql("SELECT " + COLS + " FROM model WHERE model_id = :mid ORDER BY provider_id")
        .param("mid", modelId).query(MAPPER).list();
  }

  public Optional<ModelRow> find(String id) {
    return db.sql("SELECT " + COLS + " FROM model WHERE id = :id").param("id", id).query(MAPPER).optional();
  }

  public void insert(ModelRow m) {
    db.sql("""
        INSERT INTO model (id, provider_id, model_id, display_name, context_window, max_output, supports_tools,
                           supports_vision, supports_reasoning, input_price, output_price, cache_read_price,
                           available, source, created_at, updated_at)
        VALUES (:id, :providerId, :modelId, :displayName, :contextWindow, :maxOutput, :supportsTools,
                :supportsVision, :supportsReasoning, :inputPrice, :outputPrice, :cacheReadPrice,
                :available, :source, :createdAt, :updatedAt)
        """).paramSource(source(m)).update();
  }

  public void update(ModelRow m) {
    db.sql("""
        UPDATE model
           SET display_name = :displayName, context_window = :contextWindow, max_output = :maxOutput,
               supports_tools = :supportsTools, supports_vision = :supportsVision,
               supports_reasoning = :supportsReasoning, input_price = :inputPrice, output_price = :outputPrice,
               cache_read_price = :cacheReadPrice, available = :available, source = :source, updated_at = :updatedAt
         WHERE id = :id
        """).paramSource(source(m)).update();
  }

  public void delete(String id) {
    db.sql("DELETE FROM model WHERE id = :id").param("id", id).update();
  }

  /** MODEL_GONE 时标记不可用（管理台可以再改回来）。 */
  public void setAvailable(String id, boolean available, long now) {
    db.sql("UPDATE model SET available = :av, updated_at = :now WHERE id = :id")
        .param("av", available ? 1 : 0).param("now", now).param("id", id).update();
  }

  private static MapSqlParameterSource source(ModelRow m) {
    return new MapSqlParameterSource()
        .addValue("id", m.id())
        .addValue("providerId", m.providerId())
        .addValue("modelId", m.modelId())
        .addValue("displayName", m.displayName())
        .addValue("contextWindow", m.contextWindow())
        .addValue("maxOutput", m.maxOutput())
        .addValue("supportsTools", m.supportsTools() ? 1 : 0)
        .addValue("supportsVision", m.supportsVision() ? 1 : 0)
        .addValue("supportsReasoning", m.supportsReasoning() ? 1 : 0)
        .addValue("inputPrice", m.inputPrice())
        .addValue("outputPrice", m.outputPrice())
        .addValue("cacheReadPrice", m.cacheReadPrice())
        .addValue("available", m.available() ? 1 : 0)
        .addValue("source", m.source())
        .addValue("createdAt", m.createdAt())
        .addValue("updatedAt", m.updatedAt());
  }
}
