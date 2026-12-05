package io.github.kdouble.carpet.config;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcOperations;
import org.springframework.jdbc.core.simple.JdbcClient;

@Configuration
public class CarpetConfig {
  private static final Logger log = LoggerFactory.getLogger(CarpetConfig.class);

  /**
   * 运行参数。刻意不用 @ConfigurationProperties：几个值而已，@Value 零依赖、够直观。
   * 这里顺带把数据目录再确保一遍（主路径在 CarpetApplication 的 initializer 里）。
   */
  @Bean
  public CarpetSettings carpetSettings(@Value("${carpet.data-dir:./data}") String dataDir,
                                       @Value("${carpet.master-key:}") String masterKeyB64) throws IOException {
    Path dir = Path.of(dataDir);
    Files.createDirectories(dir);
    log.info("data dir: {}", dir.toAbsolutePath());
    return new CarpetSettings(dataDir, masterKeyB64);
  }

  /** 显式声明，不依赖 Boot 4 的 JdbcClient 自动配置（Boot 自己的那个带 @ConditionalOnMissingBean，不会重复）。 */
  @Bean
  public JdbcClient jdbcClient(JdbcOperations jdbcOperations) {
    return JdbcClient.create(jdbcOperations);
  }
}
