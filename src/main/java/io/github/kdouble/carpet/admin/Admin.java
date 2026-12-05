package io.github.kdouble.carpet.admin;

import io.github.kdouble.carpet.common.ApiException;
import java.security.SecureRandom;
import java.util.HexFormat;

/** 管理接口的小工具：生成 ID、时间戳、参数校验与默认值。 */
final class Admin {
  private static final SecureRandom RANDOM = new SecureRandom();

  private Admin() {}

  /** 形如 pk_3f9a1c2b7d：前缀 + 10 个十六进制字符。 */
  static String newId(String prefix) {
    byte[] b = new byte[5];
    RANDOM.nextBytes(b);
    return prefix + "_" + HexFormat.of().formatHex(b);
  }

  static long now() {
    return System.currentTimeMillis();
  }

  static String required(String s, String what) {
    if (s == null || s.isBlank()) throw ApiException.badRequest("missing_" + what, what + " is required");
    return s.trim();
  }

  /** provider 的 id / model 的 model_id：小写字母、数字、-、_，最长 64，且不能含 '/'。 */
  static String slug(String s, String what) {
    String v = required(s, what).toLowerCase();
    if (!v.matches("[a-z0-9][a-z0-9_.:-]{0,63}")) {
      throw ApiException.badRequest("invalid_" + what, what + " 只能包含小写字母、数字、- _ . :，且以字母或数字开头（最长 64）");
    }
    return v;
  }

  static String blankToNull(String s) {
    return s == null || s.isBlank() ? null : s.trim();
  }

  static <T> T firstNonNull(T value, T fallback) {
    return value != null ? value : fallback;
  }
}
