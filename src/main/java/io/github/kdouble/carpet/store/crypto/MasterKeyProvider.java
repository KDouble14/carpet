package io.github.kdouble.carpet.store.crypto;

import io.github.kdouble.carpet.config.CarpetSettings;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.Base64;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * AES-GCM 主密钥（32 字节）。来源优先级：环境变量 CARPET_MASTER_KEY（Base64）> data/master.key。
 * 首次启动自动生成 master.key。换了主密钥，已保存的上游 Key 就解不开——所以它绝不能进 git。
 */
@Component
public class MasterKeyProvider {
  private static final Logger log = LoggerFactory.getLogger(MasterKeyProvider.class);
  private final byte[] key;

  public MasterKeyProvider(CarpetSettings settings) {
    String fromEnv = settings.masterKeyB64();
    if (fromEnv != null && !fromEnv.isBlank()) {
      byte[] k;
      try {
        k = Base64.getDecoder().decode(fromEnv.trim());
      } catch (IllegalArgumentException e) {
        throw new IllegalStateException("CARPET_MASTER_KEY 不是合法的 Base64", e);
      }
      if (k.length != 32) throw new IllegalStateException("CARPET_MASTER_KEY 必须是 Base64 编码的 32 字节");
      key = k;
      log.info("master key: from CARPET_MASTER_KEY");
      return;
    }
    Path file = Path.of(settings.dataDir(), "master.key");
    try {
      if (Files.exists(file)) {
        byte[] k = Files.readAllBytes(file);
        if (k.length != 32) {
          throw new IllegalStateException("master.key 损坏（长度 " + k.length + "）。删除后重启会重新生成，"
              + "但已保存的上游 Key 将无法解密，需要重新录入");
        }
        key = k;
        log.info("master key: loaded {}", file.toAbsolutePath());
      } else {
        byte[] k = new byte[32];
        new SecureRandom().nextBytes(k);
        Files.write(file, k);
        key = k;
        log.info("master key: generated {}", file.toAbsolutePath());
      }
    } catch (IOException e) {
      throw new IllegalStateException("无法读写主密钥文件 " + file.toAbsolutePath(), e);
    }
  }

  public byte[] key() {
    return key.clone();
  }
}
