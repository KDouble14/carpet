package io.github.kdouble.carpet.common;

import java.util.List;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * 项目内唯一的 JSON 入口。Jackson 3（tools.jackson）是 Spring Boot 4 的默认库，
 * 异常全部是 unchecked，所以调用处不需要 try/catch 受检异常。
 */
public final class Json {
  private static final ObjectMapper MAPPER = JsonMapper.builder()
      // 客户端请求体字段很多（tools、response_format、metadata……），只取我们关心的几个
      .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
      .build();

  private Json() {}

  public static <T> T read(byte[] bytes, Class<T> type) {
    return MAPPER.readValue(bytes, type);
  }

  public static <T> T read(String text, Class<T> type) {
    return MAPPER.readValue(text, type);
  }

  public static String write(Object value) {
    return MAPPER.writeValueAsString(value);
  }

  public static List<String> readStringList(String json) {
    if (json == null || json.isBlank()) return List.of();
    return MAPPER.readValue(json, MAPPER.getTypeFactory().constructCollectionType(List.class, String.class));
  }
}
