package io.github.kdouble.carpet.router;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class FailureClassifierTest {
  private final FailureClassifier classifier = new FailureClassifier();

  private FailureClass classify(int status, String body) {
    return classifier.classify(status, body == null ? null : body.getBytes(StandardCharsets.UTF_8), null);
  }

  @Test
  @DisplayName("2xx 不算失败")
  void successIsNull() {
    assertNull(classify(200, "{\"ok\":true}"));
    assertNull(classify(204, null));
  }

  @Test
  @DisplayName("400 参数错 → REQUEST（绝不重试）")
  void badRequest() {
    assertEquals(FailureClass.REQUEST, classify(400, "{\"error\":{\"code\":\"empty_array\"}}"));
    assertEquals(FailureClass.REQUEST, classify(422, "{}"));
  }

  @Test
  @DisplayName("401/403 → CREDENTIAL")
  void credential() {
    assertEquals(FailureClass.CREDENTIAL, classify(401, "{\"error\":{\"code\":\"invalid_api_key\"}}"));
    assertEquals(FailureClass.CREDENTIAL, classify(403, "{\"error\":{\"message\":\"Forbidden\"}}"));
    // 状态码是 400 但文案是 Key 不对：照样归 CREDENTIAL（真实中转站经常这么干）
    assertEquals(FailureClass.CREDENTIAL, classify(400, "{\"error\":{\"message\":\"Incorrect API key provided\"}}"));
  }

  @Test
  @DisplayName("402 / insufficient_quota → QUOTA，哪怕上游写的是 429")
  void quota() {
    assertEquals(FailureClass.QUOTA, classify(402, "{\"error\":{\"code\":\"insufficient_quota\"}}"));
    assertEquals(FailureClass.QUOTA, classify(429, "{\"error\":{\"code\":\"insufficient_quota\"}}"));
    assertEquals(FailureClass.QUOTA, classify(403, "{\"error\":{\"message\":\"余额不足\"}}"));
  }

  @Test
  @DisplayName("429 → RATE_LIMIT")
  void rateLimit() {
    assertEquals(FailureClass.RATE_LIMIT, classify(429, "{\"error\":{\"code\":\"rate_limit_exceeded\"}}"));
    assertEquals(FailureClass.RATE_LIMIT, classify(503, "{\"error\":{\"message\":\"当前分组上游负载已饱和\"}}"));
  }

  @Test
  @DisplayName("404 / model_not_found → MODEL_GONE")
  void modelGone() {
    assertEquals(FailureClass.MODEL_GONE, classify(404, "{\"error\":{\"code\":\"model_not_found\"}}"));
    // 真机现场：中转站把「这个模型没有可用通道」包成 503
    assertEquals(FailureClass.MODEL_GONE, classify(503,
        "{\"error\":{\"message\":\"No available channel for model deepseek-v4-pro under group default\",\"type\":\"new_api_error\"}}"));
  }

  @Test
  @DisplayName("5xx / 连不上 → UPSTREAM")
  void upstream() {
    assertEquals(FailureClass.UPSTREAM, classify(500, "{\"error\":{\"code\":\"internal_error\"}}"));
    assertEquals(FailureClass.UPSTREAM, classify(502, null));
    assertEquals(FailureClass.UPSTREAM, classify(504, "{}"));
  }

  @Test
  @DisplayName("context_length_exceeded → CONTEXT_OVERFLOW（换 Key 没用，得换窗口更大的模型）")
  void contextOverflow() {
    assertEquals(FailureClass.CONTEXT_OVERFLOW,
        classify(400, "{\"error\":{\"code\":\"context_length_exceeded\",\"message\":\"maximum context length is 8192\"}}"));
  }

  @Test
  @DisplayName("provider 自定义错误码映射优先于状态码")
  void remapWins() {
    Map<String, FailureClass> remap = FailureClassifier.parseRemap("{\"my_weird_code\":\"REQUEST\"}");
    assertEquals(FailureClass.REQUEST,
        classifier.classify(500, "{\"error\":{\"code\":\"my_weird_code\"}}".getBytes(StandardCharsets.UTF_8), remap));
  }

  @Test
  @DisplayName("映射配置写错不炸：解析失败返回 null，转发照旧")
  void brokenRemapIsIgnored() {
    assertNull(FailureClassifier.parseRemap("not json"));
    assertNull(FailureClassifier.parseRemap("{}"));
    assertNull(FailureClassifier.parseRemap("{\"x\":\"NOT_A_CLASS\"}"));
  }

  @Test
  @DisplayName("能从错误体里挖出错误码")
  void extractsCode() {
    assertEquals("insufficient_quota", classifier.firstCode("{\"error\":{\"code\":\"insufficient_quota\"}}"));
    assertEquals("new_api_error", classifier.firstCode("{\"error\":{\"type\":\"new_api_error\"}}"));
    assertNull(classifier.firstCode("{}"));
    assertNull(classifier.firstCode(null));
  }
}
