package io.github.kdouble.carpet.router;

import io.github.kdouble.carpet.store.crypto.TokenHash;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.stereotype.Component;

/**
 * 粘性路由（PLAN §4.7）：同一会话尽量粘在同一把上游 Key 上。
 * <p>为什么值得做：厂商的 prompt cache 按「同一账号 + 相同前缀」命中，每轮换 Key 会让缓存全废，
 * 成本可能翻几倍。这里用最朴素的内存 TTL 表，不引入 Caffeine（少一个依赖，量级也够）。
 */
@Component
public class StickyRouter {
  static final long TTL_MS = 30 * 60_000L;
  private static final int SWEEP_AT = 1024;

  private record Entry(String keyId, long expiresAt) {}

  private final Map<String, Entry> entries = new ConcurrentHashMap<>();

  /**
   * 会话标识：网关 Key（或 "local"）+ 请求里的 user 字段；没有 user 就用请求体的哈希。
   * 两者都稳定，所以同一个会话每一轮算出来的值都一样。
   */
  public static String sessionId(String subject, String user, byte[] body) {
    String who = subject == null || subject.isBlank() ? "local" : subject;
    String tail = user == null || user.isBlank()
        ? TokenHash.sha256Hex(new String(body == null ? new byte[0] : body, StandardCharsets.UTF_8))
        : "u:" + user;
    return TokenHash.sha256Hex(who + "|" + tail).substring(0, 16);
  }

  /** 这个会话当前粘在哪把 Key 上；没有或已过期返回 null。 */
  public String keyFor(String sessionId) {
    if (sessionId == null) return null;
    Entry e = entries.get(sessionId);
    if (e == null) return null;
    if (e.expiresAt() < System.currentTimeMillis()) {
      entries.remove(sessionId);
      return null;
    }
    return e.keyId();
  }

  public void bind(String sessionId, String keyId) {
    if (sessionId == null || keyId == null) return;
    if (entries.size() > SWEEP_AT) sweep();
    entries.put(sessionId, new Entry(keyId, System.currentTimeMillis() + TTL_MS));
  }

  /** Key 挂了要立刻解绑，否则会话会一直盯着那把坏 Key。 */
  public void forgetKey(String keyId) {
    if (keyId == null) return;
    entries.values().removeIf(e -> keyId.equals(e.keyId()));
  }

  public int size() {
    return entries.size();
  }

  private void sweep() {
    long now = System.currentTimeMillis();
    entries.values().removeIf(e -> e.expiresAt() < now);
  }
}
