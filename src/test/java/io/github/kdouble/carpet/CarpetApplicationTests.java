package io.github.kdouble.carpet;

import io.github.kdouble.carpet.store.repository.ModelRepository;
import io.github.kdouble.carpet.store.repository.ProviderRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import static org.assertj.core.api.Assertions.assertThat;

/** 上下文能起来、迁移器把表建好了——这是 P0 最低限度的冒烟测试。 */
@SpringBootTest(properties = {
    "carpet.data-dir=target/test-data/app",
    "spring.datasource.hikari.maximum-pool-size=1",
    "logging.file.name=target/test-data/app/test.log",
    // 测试里不要真的建托盘图标：AWT 的线程会让 Surefire 的 fork 退不出去（白等 30 秒），
    // 而且每次 mvn test 都会在桌面上闪一下图标
    "carpet.tray.enabled=false"
})
class CarpetApplicationTests {

  @Autowired ProviderRepository providers;
  @Autowired ModelRepository models;

  @Test
  void contextStartsAndSchemaIsMigrated() {
    // 四张表都在（任意一张缺了，下面两行会抛异常）
    assertThat(providers.findAll()).isEmpty();
    assertThat(models.findAvailable()).isEmpty();
  }
}
