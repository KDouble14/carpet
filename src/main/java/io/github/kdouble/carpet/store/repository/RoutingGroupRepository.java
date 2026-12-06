package io.github.kdouble.carpet.store.repository;

import io.github.kdouble.carpet.store.entity.RoutingGroup;
import io.github.kdouble.carpet.store.entity.RoutingGroupMember;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class RoutingGroupRepository {
  static final String COLS = "id, description, mode, require_tools, min_context, max_price_ratio, enabled, "
      + "created_at, updated_at";
  static final RowMapper<RoutingGroup> MAPPER = (rs, i) -> new RoutingGroup(
      rs.getString("id"), rs.getString("description"), rs.getString("mode"), rs.getInt("require_tools") == 1,
      Rows.intOrNull(rs, "min_context"),
      rs.getObject("max_price_ratio") == null ? null : rs.getDouble("max_price_ratio"),
      rs.getInt("enabled") == 1, rs.getLong("created_at"), rs.getLong("updated_at"));

  static final RowMapper<RoutingGroupMember> MEMBER_MAPPER = (rs, i) -> new RoutingGroupMember(
      rs.getString("id"), rs.getString("group_id"), rs.getString("model_id"), rs.getInt("position"),
      rs.getInt("enabled") == 1);

  private final JdbcClient db;

  public RoutingGroupRepository(JdbcClient db) {
    this.db = db;
  }

  public List<RoutingGroup> findAll() {
    return db.sql("SELECT " + COLS + " FROM routing_group ORDER BY id").query(MAPPER).list();
  }

  public Optional<RoutingGroup> find(String id) {
    return db.sql("SELECT " + COLS + " FROM routing_group WHERE id = :id").param("id", id).query(MAPPER).optional();
  }

  /** 组内成员，按 position 升序（首选在前）。 */
  public List<RoutingGroupMember> members(String groupId) {
    return db.sql("SELECT id, group_id, model_id, position, enabled FROM routing_group_member "
        + "WHERE group_id = :gid ORDER BY position, id")
        .param("gid", groupId).query(MEMBER_MAPPER).list();
  }

  public void insert(RoutingGroup g) {
    db.sql("""
        INSERT INTO routing_group (id, description, mode, require_tools, min_context, max_price_ratio, enabled,
                                   created_at, updated_at)
        VALUES (:id, :description, :mode, :requireTools, :minContext, :maxPriceRatio, :enabled, :createdAt, :updatedAt)
        """).paramSource(source(g)).update();
  }

  public void update(RoutingGroup g) {
    db.sql("""
        UPDATE routing_group
           SET description = :description, mode = :mode, require_tools = :requireTools, min_context = :minContext,
               max_price_ratio = :maxPriceRatio, enabled = :enabled, updated_at = :updatedAt
         WHERE id = :id
        """).paramSource(source(g)).update();
  }

  public void delete(String id) {
    db.sql("DELETE FROM routing_group WHERE id = :id").param("id", id).update();
  }

  /** 整体替换成员：先删后插，语义最简单，也不会留孤儿。 */
  public void replaceMembers(String groupId, List<RoutingGroupMember> members) {
    db.sql("DELETE FROM routing_group_member WHERE group_id = :gid").param("gid", groupId).update();
    int pos = 0;
    for (RoutingGroupMember m : members) {
      db.sql("INSERT INTO routing_group_member (id, group_id, model_id, position, enabled) "
          + "VALUES (:id, :gid, :mid, :pos, :enabled)")
          .param("id", m.id()).param("gid", groupId).param("mid", m.modelId())
          .param("pos", m.position() != 0 ? m.position() : pos)
          .param("enabled", m.enabled() ? 1 : 0).update();
      pos++;
    }
  }

  private static MapSqlParameterSource source(RoutingGroup g) {
    return new MapSqlParameterSource()
        .addValue("id", g.id())
        .addValue("description", g.description())
        .addValue("mode", g.mode())
        .addValue("requireTools", g.requireTools() ? 1 : 0)
        .addValue("minContext", g.minContext())
        .addValue("maxPriceRatio", g.maxPriceRatio())
        .addValue("enabled", g.enabled() ? 1 : 0)
        .addValue("createdAt", g.createdAt())
        .addValue("updatedAt", g.updatedAt());
  }
}
