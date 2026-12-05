package io.github.kdouble.carpet.common;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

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
}
