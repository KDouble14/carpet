package io.github.kdouble.carpet.usage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class UsageExtractorTest {

  @Test
  @DisplayName("OpenAI 风格 usage：cached / reasoning 都要单独记（缓存读是另一个价）")
  void openAiStyle() {
    Usage u = UsageExtractor.fromJson("""
        {"usage":{"prompt_tokens":1200,"completion_tokens":300,"total_tokens":1500,
                  "prompt_tokens_details":{"cached_tokens":800},
                  "completion_tokens_details":{"reasoning_tokens":50}}}
        """);
    assertEquals(1200, u.promptTokens());
    assertEquals(300, u.completionTokens());
    assertEquals(800, u.cachedTokens());
    assertEquals(50, u.reasoningTokens());
    assertEquals(1500, u.totalTokens());
    assertFalse(u.estimated(), "上游给了 usage 就不该标成估算");
  }

  @Test
  @DisplayName("Anthropic 风格字段名（input/output/cache_read）也能认")
  void anthropicStyle() {
    Usage u = UsageExtractor.fromJson("""
        {"usage":{"input_tokens":100,"output_tokens":20,"cache_read_input_tokens":60}}
        """);
    assertEquals(100, u.promptTokens());
    assertEquals(20, u.completionTokens());
    assertEquals(60, u.cachedTokens());
    assertEquals(120, u.totalTokens());
  }

  @Test
  @DisplayName("没有 usage / 空 usage → null，交给调用方去估算")
  void missingUsage() {
    assertNull(UsageExtractor.fromJson("{\"choices\":[]}"));
    assertNull(UsageExtractor.fromJson("{\"usage\":{}}"));
    assertNull(UsageExtractor.fromJson("not json at all"));
    assertNull(UsageExtractor.fromJson(null));
  }

  @Test
  @DisplayName("估算：中日韩 1 字 ≈ 1 token，英文 4 字符 ≈ 1 token")
  void estimateTokens() {
    assertEquals(4, UsageExtractor.estimateTokens("你好世界"));
    assertEquals(1, UsageExtractor.estimateTokens("abcd"));
    assertEquals(2, UsageExtractor.estimateTokens("abcde"));
    assertEquals(0, UsageExtractor.estimateTokens(""));
  }

  @Test
  @DisplayName("估算出来的用量必须带 estimated 标记（账单页要能区分「精确」和「猜的」）")
  void estimateIsMarked() {
    Usage u = UsageExtractor.estimate("{\"messages\":[{\"content\":\"你好\"}]}".getBytes(), 350);
    assertTrue(u.estimated());
    assertTrue(u.promptTokens() > 0);
    assertEquals(100, u.completionTokens(), "350 字符 / 3.5 = 100");
  }
}
