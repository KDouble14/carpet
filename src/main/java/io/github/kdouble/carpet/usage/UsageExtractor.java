package io.github.kdouble.carpet.usage;

import io.github.kdouble.carpet.common.Json;
import java.nio.charset.StandardCharsets;
import tools.jackson.databind.JsonNode;

/** 从上游响应里把 usage 挖出来；挖不到就老实估算并标记。 */
public final class UsageExtractor {

  private UsageExtractor() {}

  /**
   * 从一段 JSON（非流式响应体，或流式里的一个 chunk）里取 usage。
   *
   * @return 没有 usage 字段时返回 null
   */
  public static Usage fromJson(String json) {
    if (json == null || json.isBlank()) return null;
    try {
      return fromNode(Json.readTree(json).get("usage"));
    } catch (RuntimeException e) {
      // 上游有时会回一个 HTML 错误页（状态码却是 200）。这不是计量该操心的事，估个值就好。
      return null;
    }
  }

  public static Usage fromNode(JsonNode usage) {
    if (usage == null || !usage.isObject()) return null;
    long prompt = longOr(usage, "prompt_tokens", longOr(usage, "input_tokens", 0));
    long completion = longOr(usage, "completion_tokens", longOr(usage, "output_tokens", 0));
    long total = longOr(usage, "total_tokens", prompt + completion);
    if (prompt == 0 && completion == 0 && total == 0) return null;

    // OpenAI: prompt_tokens_details.cached_tokens；Anthropic 风格: cache_read_input_tokens
    JsonNode pd = usage.get("prompt_tokens_details");
    long cached = Math.max(longOr(pd, "cached_tokens", 0), longOr(usage, "cache_read_input_tokens", 0));
    // 推理 token 通常已经算在 completion 里，单独记一份只为看比例
    JsonNode cd = usage.get("completion_tokens_details");
    long reasoning = longOr(cd, "reasoning_tokens", 0);

    return new Usage(prompt, completion, cached, reasoning, total, false);
  }

  /**
   * 估算：中日韩字符按 1 token/字，其余按 4 字符/token（业界常用的粗估）。
   * <p>为什么不用真正的分词器：那要引一个几 MB 的词表模型，而这里的用途只是「让账目不空白」，
   * 精确的账靠上游 usage，估算的部分一律带 {@code estimated=true}。
   */
  public static long estimateTokens(String text) {
    if (text == null || text.isEmpty()) return 0;
    long cjk = 0;
    long other = 0;
    for (int i = 0; i < text.length(); i++) {
      char c = text.charAt(i);
      if (c >= 0x2E80 && c <= 0x9FFF || c >= 0xF900 && c <= 0xFAFF || c >= 0xFF00 && c <= 0xFF60) {
        cjk++;
      } else {
        other++;
      }
    }
    return cjk + (other + 3) / 4;
  }

  /** 上游没给 usage 时的兜底：提示词按请求体估算，输出按搬运的字符量估算。 */
  public static Usage estimate(byte[] requestBody, long outputChars) {
    long prompt = Math.max(1, estimateTokens(requestBody == null ? "" : new String(requestBody, StandardCharsets.UTF_8)));
    long completion = outputChars <= 0 ? 0 : Math.max(1, Math.round(outputChars / 3.5));
    return new Usage(prompt, completion, 0, 0, prompt + completion, true);
  }

  private static long longOr(JsonNode node, String field, long fallback) {
    if (node == null || !node.isObject()) return fallback;
    JsonNode v = node.get(field);
    return v == null || !v.isNumber() ? fallback : v.asLong();
  }
}
