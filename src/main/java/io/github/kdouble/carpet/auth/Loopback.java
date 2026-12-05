package io.github.kdouble.carpet.auth;

import jakarta.servlet.http.HttpServletRequest;

/** 访问边界的三条判定，见 PLAN §4.9。 */
public final class Loopback {
  private Loopback() {}

  /** 请求是否来自本机（IPv4 / IPv6 回环，含 ::ffff:127.0.0.1）。 */
  public static boolean isLoopbackAddress(String addr) {
    if (addr == null) return false;
    String a = addr.trim().toLowerCase();
    return a.equals("::1") || a.equals("0:0:0:0:0:0:0:1") || a.startsWith("127.") || a.endsWith(":127.0.0.1");
  }

  /** Host 头是否指向本机（防 DNS rebinding：别的域名解析到 127.0.0.1 也进不来）。 */
  public static boolean isLocalHostHeader(String hostHeader) {
    if (hostHeader == null) return false;
    String h = hostHeader.trim().toLowerCase();
    String host;
    if (h.startsWith("[")) {
      int end = h.indexOf(']');
      host = end > 0 ? h.substring(0, end + 1) : h;
    } else {
      int colon = h.indexOf(':');
      host = colon >= 0 ? h.substring(0, colon) : h;
    }
    return host.equals("127.0.0.1") || host.equals("localhost") || host.equals("[::1]") || host.equals("::1");
  }

  /** 浏览器带了 Origin 时，Origin 必须就是 carpet 自己（防别的网页跨站调管理接口）。 */
  public static boolean originMatches(HttpServletRequest req) {
    String origin = req.getHeader("Origin");
    if (origin == null) return true;
    String expected = req.getScheme() + "://" + req.getHeader("Host");
    return origin.trim().equalsIgnoreCase(expected);
  }
}
