package io.github.kdouble.carpet.common;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class JsonTest {

  public record View(String model, Boolean stream) {}

  @Test
  void readsOnlyTheFieldsWeCareAbout() {
    String body = """
        {"model":"xf/deepseek-v4-pro","stream":true,"temperature":0.2,
         "messages":[{"role":"user","content":"hi"}],"tools":[{"type":"function"}]}
        """;
    View v = Json.read(body, View.class);
    assertThat(v.model()).isEqualTo("xf/deepseek-v4-pro");
    assertThat(v.stream()).isTrue();
  }

  @Test
  void missingFieldsBecomeNull() {
    View v = Json.read("{\"messages\":[]}", View.class);
    assertThat(v.model()).isNull();
    assertThat(v.stream()).isNull();
  }

  @Test
  void malformedJsonThrowsUnchecked() {
    assertThatThrownBy(() -> Json.read("{\"model\":", View.class)).isInstanceOf(RuntimeException.class);
  }

  @Test
  void writeAndReadStringList() {
    assertThat(Json.readStringList("[\"group/*\",\"xf/*\"]")).containsExactly("group/*", "xf/*");
    assertThat(Json.readStringList(null)).isEmpty();
    assertThat(Json.readStringList("  ")).isEmpty();
  }

  @Test
  void rewritesModelButKeepsEveryOtherField() {
    byte[] body = """
        {"model":"xf/deepseek-v4-pro","temperature":0.2,"max_tokens":16,
         "messages":[{"role":"user","content":"你好"}],"tools":[{"type":"function","function":{"name":"f"}}]}
        """.getBytes(StandardCharsets.UTF_8);

    byte[] out = Json.withModel(body, "deepseek-v4-pro");
    String text = new String(out, StandardCharsets.UTF_8);

    assertThat(text).contains("\"model\":\"deepseek-v4-pro\"");
    assertThat(text).doesNotContain("xf/deepseek-v4-pro");
    // 其它字段一个都不能丢，中文也要原样保留
    assertThat(text).contains("\"temperature\":0.2").contains("\"max_tokens\":16")
        .contains("\"messages\"").contains("你好").contains("\"tools\"");
  }

  @Test
  void leavesBodyUntouchedWhenModelAlreadyMatches() {
    byte[] body = "{\"model\":\"m1\",\"messages\":[]}".getBytes(StandardCharsets.UTF_8);
    assertThat(Json.withModel(body, "m1")).isSameAs(body);
  }

  @Test
  void nonObjectJsonIsReturnedAsIs() {
    byte[] body = "[1,2,3]".getBytes(StandardCharsets.UTF_8);
    assertThat(Json.withModel(body, "m1")).isSameAs(body);
  }
}
