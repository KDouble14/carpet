package io.github.kdouble.carpet.store.migration;

import io.github.kdouble.carpet.config.CarpetSettings;
import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.core.io.support.ResourcePatternResolver;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.stereotype.Component;

/**
 * 极简 SQL 迁移器（约 60 行）。Flyway 没有 SQLite 模块，所以自己来：
 * classpath:db/sqlite/V{version}__{name}.sql 按版本号顺序执行，执行过的记进 schema_migrations。
 * 已执行过的脚本若内容变了只告警、不重跑——要改表结构请追加新的 V 脚本。
 */
@Component
public class SchemaMigrator implements InitializingBean {
  private static final Logger log = LoggerFactory.getLogger(SchemaMigrator.class);
  private static final Pattern SCRIPT = Pattern.compile("V(\\d+)__(.+)\\.sql");
  private static final String LOCATION = "classpath*:db/sqlite/V*.sql";

  private final JdbcClient db;
  private final DataSource dataSource;
  private final ResourcePatternResolver resolver = new PathMatchingResourcePatternResolver();

  // CarpetSettings 放在第一个参数：Spring 按声明顺序解析构造参数，它创建时会把数据目录建出来，
  // 而 SQLite 打开文件之前目录必须存在（main 里的 initializer 也会建，这里是给测试等入口兜底）
  public SchemaMigrator(CarpetSettings settings, JdbcClient db, DataSource dataSource) {
    this.db = db;
    this.dataSource = dataSource;
  }

  @Override
  public void afterPropertiesSet() throws IOException {
    migrate();
  }

  void migrate() throws IOException {
    db.sql("""
        CREATE TABLE IF NOT EXISTS schema_migrations (
          version      INTEGER PRIMARY KEY,
          name         TEXT NOT NULL,
          checksum     TEXT NOT NULL,
          installed_at INTEGER NOT NULL
        )""").update();

    List<Script> scripts = new ArrayList<>();
    for (Resource r : resolver.getResources(LOCATION)) {
      String file = r.getFilename();
      Matcher m = file == null ? null : SCRIPT.matcher(file);
      if (m == null || !m.matches()) continue;
      scripts.add(new Script(Integer.parseInt(m.group(1)), m.group(2), r, checksum(r)));
    }
    scripts.sort(Comparator.comparingInt(Script::version));

    for (Script s : scripts) {
      Optional<String> applied = db.sql("SELECT checksum FROM schema_migrations WHERE version = :v")
          .param("v", s.version()).query(String.class).optional();
      if (applied.isPresent()) {
        if (!applied.get().equals(s.checksum())) {
          log.warn("V{}__{} 已执行过但脚本内容变了（{} != {}），不会重新执行；要改表结构请追加新的 V 脚本",
              s.version(), s.name(), applied.get(), s.checksum());
        }
        continue;
      }
      ResourceDatabasePopulator populator = new ResourceDatabasePopulator();
      populator.addScript(s.resource());
      populator.execute(dataSource);
      db.sql("INSERT INTO schema_migrations (version, name, checksum, installed_at) VALUES (:v, :n, :c, :t)")
          .param("v", s.version()).param("n", s.name()).param("c", s.checksum())
          .param("t", System.currentTimeMillis()).update();
      log.info("applied migration V{}__{}", s.version(), s.name());
    }
  }

  private static String checksum(Resource r) throws IOException {
    try (InputStream in = r.getInputStream()) {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(in.readAllBytes()));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  private record Script(int version, String name, Resource resource, String checksum) {}
}
