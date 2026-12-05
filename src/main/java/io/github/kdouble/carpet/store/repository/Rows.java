package io.github.kdouble.carpet.store.repository;

import java.sql.ResultSet;
import java.sql.SQLException;

/** SQLite 没有真正的 BOOLEAN / 严格类型，可空列用手动读取避免 getObject(Class) 的驱动差异。 */
final class Rows {
  private Rows() {}

  static Long longOrNull(ResultSet rs, String col) throws SQLException {
    long v = rs.getLong(col);
    return rs.wasNull() ? null : v;
  }

  static Integer intOrNull(ResultSet rs, String col) throws SQLException {
    int v = rs.getInt(col);
    return rs.wasNull() ? null : v;
  }

  static Double doubleOrNull(ResultSet rs, String col) throws SQLException {
    double v = rs.getDouble(col);
    return rs.wasNull() ? null : v;
  }
}
