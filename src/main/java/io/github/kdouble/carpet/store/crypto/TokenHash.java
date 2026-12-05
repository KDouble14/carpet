package io.github.kdouble.carpet.store.crypto;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;

public final class TokenHash {
  private static final SecureRandom RANDOM = new SecureRandom();

  private TokenHash() {}

  public static String sha256Hex(String text) {
    try {
      MessageDigest md = MessageDigest.getInstance("SHA-256");
      return HexFormat.of().formatHex(md.digest(text.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  /** 生成一把网关 Key：前缀 + 32 个 URL 安全随机字符（24 字节熵）。 */
  public static String randomToken(String prefix) {
    byte[] raw = new byte[24];
    RANDOM.nextBytes(raw);
    return prefix + "_" + Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
  }

  /** 只给展示用的提示：cp_****abcd / sk-****1234。 */
  public static String hint(String token) {
    if (token == null) return "";
    String t = token.trim();
    if (t.length() <= 8) return "****";
    return t.substring(0, 3) + "****" + t.substring(t.length() - 4);
  }
}
