package io.github.kdouble.carpet.router;

import io.github.kdouble.carpet.common.Json;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

/**
 * 把上游响应归到一个 {@link FailureClass}（PLAN §4.2）。
 * <p>顺序很重要：**先看状态码**（最可靠），再用错误码/关键词纠正几个容易误判的情况
 * （比如中转站把「模型不存在」包成 503，或把「余额不足」包成 429）。
 * 分不清的一律归 {@link FailureClass#UPSTREAM}：可重试但会计数，不会误伤 Key 到禁用（要连续失败才降级）。
 */
@Component
public class FailureClassifier {

  private static final Pattern CODE = Pattern.compile("\"(?:code|type)\"\\s*:\\s*\"([^\"]{1,80})\"");
  private static final int SNIFF_LIMIT = 4000;

  /**
   * @param status       上游 HTTP 状态码
   * @param body         上游响应体（可为 null；只会看前 4KB）
   * @param errorRemap   provider 配置的错误码重映射，形如 {"insufficient_user_quota":"QUOTA"}，可为 null
   * @return null 表示成功（2xx）
   */
  public FailureClass classify(int status, byte[] body, Map<String, FailureClass> errorRemap) {
    if (status >= 200 && status < 300) return null;

    String text = body == null ? "" : new String(body, 0, Math.min(body.length, SNIFF_LIMIT), StandardCharsets.UTF_8);
    String code = firstCode(text);

    // 1) provider 自定义映射优先（中转站的错误码五花八门，见 PLAN §4.10）
    if (errorRemap != null && code != null) {
      FailureClass mapped = errorRemap.get(code.toLowerCase(Locale.ROOT));
      if (mapped != null) return mapped;
    }

    // 2) 关键词纠正：状态码在这些情况下不可靠
    FailureClass byText = byKeywords(text, status, code);
    if (byText != null) return byText;

    // 3) 状态码兜底
    return switch (status) {
      case 400, 413, 422 -> FailureClass.REQUEST;
      case 401, 403 -> FailureClass.CREDENTIAL;
      case 402 -> FailureClass.QUOTA;
      case 404 -> FailureClass.MODEL_GONE;
      case 429 -> FailureClass.RATE_LIMIT;
      default -> status >= 500 ? FailureClass.UPSTREAM : FailureClass.REQUEST;
    };
  }

  /** 从错误体里把错误码挖出来（OpenAI 风格 {@code error.code}，也兼容顶层 {@code code}）。 */
  public String firstCode(String text) {
    if (text == null || text.isEmpty()) return null;
    Matcher m = CODE.matcher(text);
    return m.find() ? m.group(1) : null;
  }

  /**
   * 这个「模型不存在」是不是**永久性**的（可以安全地把模型标成不可用）。
   * <p>为什么要分：404 / {@code model_not_found} 是硬证据；而中转站的
   * {@code 503 No available channel for model X} 往往只是上游通道临时抽风，
   * 把这种当成永久的，会把一次抖动变成「模型永久下线」——用户再也没法用。
   */
  public boolean modelGonePermanently(int status, byte[] body) {
    if (status == 404) return true;
    String text = body == null ? "" : new String(body, 0, Math.min(body.length, SNIFF_LIMIT), StandardCharsets.UTF_8);
    String code = firstCode(text);
    String c = code == null ? "" : code.toLowerCase(Locale.ROOT);
    if (c.equals("model_not_found") || c.equals("model_not_supported") || c.equals("unknown_model")
        || c.equals("model_decommissioned") || c.equals("model_not_exist")) {
      return true;
    }
    String t = text.toLowerCase(Locale.ROOT);
    return t.contains("model not found") || t.contains("unknown model") || t.contains("no such model")
        || t.contains("模型不存在");
  }

  private static FailureClass byKeywords(String text, int status, String code) {
    String t = text.toLowerCase(Locale.ROOT);
    String c = code == null ? "" : code.toLowerCase(Locale.ROOT);

    if (c.contains("context_length_exceeded") || t.contains("context_length_exceeded")
        || t.contains("maximum context length") || t.contains("too many tokens")) {
      return FailureClass.CONTEXT_OVERFLOW;
    }
    if (c.contains("insufficient_quota") || c.contains("insufficient_user_quota") || c.contains("quota_exceeded")
        || t.contains("insufficient_quota") || t.contains("exceeded your current quota")
        || t.contains("余额不足") || t.contains("额度不足")) {
      return FailureClass.QUOTA;
    }
    if (c.contains("invalid_api_key") || c.contains("invalid_key") || c.contains("unauthorized")
        || t.contains("incorrect api key") || t.contains("invalid api key") || t.contains("令牌无效")) {
      return FailureClass.CREDENTIAL;
    }
    if (c.contains("rate_limit") || c.contains("rate_limited") || t.contains("rate limit")
        || t.contains("too many requests") || t.contains("当前分组上游负载已饱和")) {
      return FailureClass.RATE_LIMIT;
    }
    // 「模型不存在」常被中转站包成 5xx（new-api 的 "No available channel for model X" 就是 503）
    if (c.contains("model_not_found") || c.contains("model_not_supported") || c.contains("unknown_model")
        || t.contains("no available channel for model") || t.contains("model not found")
        || t.contains("unknown model") || t.contains("no such model") || t.contains("模型不存在")) {
      return FailureClass.MODEL_GONE;
    }
    // 400 里带 model 字样多半还是请求参数错（例如 max_tokens 太大），别误判成 MODEL_GONE
    if (status == 503 && t.contains("no available channel")) return FailureClass.MODEL_GONE;
    return null;
  }

  /** 解析 provider.error_remap（JSON 里的类名转成枚举）。解析失败就忽略，不让配置错误拖垮转发。 */
  public static Map<String, FailureClass> parseRemap(String json) {
    if (json == null || json.isBlank()) return null;
    try {
      Map<String, String> raw = Json.readStringMap(json);
      if (raw == null || raw.isEmpty()) return null;
      Map<String, FailureClass> out = new HashMap<>();
      raw.forEach((k, v) -> {
        try {
          out.put(k.toLowerCase(Locale.ROOT), FailureClass.valueOf(v.trim().toUpperCase(Locale.ROOT)));
        } catch (IllegalArgumentException | NullPointerException ignored) {
          // 配错的项直接跳过
        }
      });
      return out.isEmpty() ? null : out;
    } catch (RuntimeException e) {
      return null;
    }
  }
}
