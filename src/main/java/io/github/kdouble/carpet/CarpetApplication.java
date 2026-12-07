package io.github.kdouble.carpet;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableScheduling // 台账定时落库（UsageRecorder.flush）；P3 的用量统计依赖它
public class CarpetApplication {

  public static void main(String[] args) {
    SpringApplication app = new SpringApplication(CarpetApplication.class);
    // Spring Boot 默认把 java.awt.headless 设成 true，那样托盘永远起不来（GraphicsEnvironment 直接报 headless）。
    // 这里放开，由 TrayService 自己在没有桌面时跳过——有桌面就出图标，没桌面也不影响服务。
    app.setHeadless(false);
    // 数据目录必须在 DataSource 之前就存在：Hikari 启动时就会打开 SQLite 文件。
    // 放在 initializer 里 = 环境变量 / 命令行 / yml 都已解析完，但还没有任何 bean 被创建。
    app.addInitializers(CarpetApplication::ensureDataDir);
    app.run(args);
  }

  static void ensureDataDir(ConfigurableApplicationContext ctx) {
    String dataDir = ctx.getEnvironment().getProperty("carpet.data-dir", "./data");
    try {
      Files.createDirectories(Path.of(dataDir));
    } catch (IOException e) {
      throw new IllegalStateException("cannot create data dir: " + Path.of(dataDir).toAbsolutePath(), e);
    }
  }
}
