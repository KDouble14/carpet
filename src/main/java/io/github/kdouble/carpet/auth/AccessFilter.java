package io.github.kdouble.carpet.auth;

import io.github.kdouble.carpet.common.ApiError;
import io.github.kdouble.carpet.common.Json;
import io.github.kdouble.carpet.store.crypto.TokenHash;
import io.github.kdouble.carpet.store.entity.GatewayKey;
import io.github.kdouble.carpet.store.repository.GatewayKeyRepository;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.UUID;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * 访问边界（PLAN §4.9）：
 *  - /api/admin/**  只允许本机，且 Host 必须是回环地址、Origin 存在时必须等于自身
 *  - /v1/**        本机不带 Key 也放行；带了 Key 必须有效；非本机必须带有效 Key
 * 顺手给每个请求发一个 traceId 放进 MDC，日志里就能把一次请求串起来。
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 20)
public class AccessFilter extends OncePerRequestFilter {
  public static final String ATTR_ACCESS = "carpet.access";
  public static final String ATTR_TRACE = "carpet.traceId";

  private final GatewayKeyRepository gatewayKeys;
  private final QuotaGuard quotas;

  public AccessFilter(GatewayKeyRepository gatewayKeys, QuotaGuard quotas) {
    this.gatewayKeys = gatewayKeys;
    this.quotas = quotas;
  }

  @Override
  protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain)
      throws ServletException, IOException {
    String traceId = UUID.randomUUID().toString().substring(0, 8);
    req.setAttribute(ATTR_TRACE, traceId);
    MDC.put("traceId", traceId);
    try {
      String path = req.getRequestURI();
      boolean loopback = Loopback.isLoopbackAddress(req.getRemoteAddr());

      if (path.startsWith("/api/admin/")) {
        if (!loopback) {
          reject(res, 403, "forbidden", "管理接口只允许在本机访问");
          return;
        }
        if (!Loopback.isLocalHostHeader(req.getHeader("Host"))) {
          reject(res, 403, "forbidden", "Host header must be a loopback address");
          return;
        }
        if (!Loopback.originMatches(req)) {
          reject(res, 403, "forbidden", "cross-origin requests to the admin API are not allowed");
          return;
        }
      } else if (path.startsWith("/v1/")) {
        String token = bearer(req.getHeader("Authorization"));
        // Anthropic 客户端（Claude Code 等）用 x-api-key 而不是 Authorization: Bearer。
        // 两个都认，谁先有值用谁——否则 /v1/messages 在局域网里永远 401。
        if (token == null) token = bearerPlain(req.getHeader("x-api-key"));
        GatewayKey key = null;
        if (token != null) {
          key = gatewayKeys.findEnabledByTokenHash(TokenHash.sha256Hex(token)).orElse(null);
          if (key == null) {
            reject(res, 401, "invalid_api_key", "Incorrect API key provided.");
            return;
          }
        } else if (!loopback) {
          reject(res, 401, "invalid_api_key",
              "Missing API key. Remote callers must send 'Authorization: Bearer cp_...' or 'x-api-key: cp_...'.");
          return;
        }
        // 日限额（P5）：超了就直接 429，不打上游。本机（无 Key）不检查。
        if (key != null) {
          QuotaGuard.Verdict verdict = quotas.check(key).orElse(null);
          if (verdict != null) {
            rejectQuota(res, key, verdict);
            return;
          }
        }
        req.setAttribute(ATTR_ACCESS, new AccessContext(loopback, key));
      }

      chain.doFilter(req, res);
    } finally {
      MDC.remove("traceId");
    }
  }

  static String bearer(String header) {
    if (header == null) return null;
    String h = header.trim();
    if (!h.regionMatches(true, 0, "Bearer ", 0, 7)) return null;
    String token = h.substring(7).trim();
    return token.isEmpty() ? null : token;
  }

  /** {@code x-api-key} 的值就是裸 token（没有 Bearer 前缀）。 */
  static String bearerPlain(String header) {
    if (header == null) return null;
    String token = header.trim();
    return token.isEmpty() ? null : token;
  }

  private static void reject(HttpServletResponse res, int status, String code, String message) throws IOException {
    res.setStatus(status);
    res.setContentType("application/json;charset=UTF-8");
    res.getWriter().write(Json.write(ApiError.of("invalid_request_error", code, message)));
  }

  /** 限额拒绝：429 + OpenAI 风格的报错体（type 用 rate_limit_error，客户端好分类）。 */
  private static void rejectQuota(HttpServletResponse res, GatewayKey key, QuotaGuard.Verdict v) throws IOException {
    res.setStatus(429);
    res.setContentType("application/json;charset=UTF-8");
    String detail = "daily_token_limit_exceeded".equals(v.kind())
        ? String.format("Key「%s」今日 token 已用 %d / 上限 %d，明天零点（本地时区）重置。", key.name(), v.usedTokens(), v.tokenLimit())
        : String.format("Key「%s」今日花费已用 $%.4f / 上限 $%.4f，明天零点（本地时区）重置。", key.name(), v.usedCost(), v.costLimit());
    res.getWriter().write(Json.write(ApiError.of("rate_limit_error", v.kind(), detail)));
  }
}
