package io.github.kdouble.carpet.common;

import java.util.List;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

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

  public static JsonNode readTree(String text) {
    return MAPPER.readTree(text);
  }

  /**
   * 让上游在流式响应的最后一帧附带 usage（{@code stream_options.include_usage}）。
   * <p>不加这个，流式调用就永远没有精确 token 数，只能估。已有的 {@code stream_options}
   * 会被保留，只把 {@code include_usage} 置为 true。
   */
  public static byte[] withStreamUsage(byte[] bytes) {
    JsonNode root = MAPPER.readTree(bytes);
    if (!(root instanceof ObjectNode object)) return bytes;
    JsonNode stream = object.get("stream");
    if (stream == null || !stream.asBoolean(false)) return bytes;
    JsonNode opts = object.get("stream_options");
    ObjectNode options = opts instanceof ObjectNode o ? o : MAPPER.createObjectNode();
    options.put("include_usage", true);
    object.set("stream_options", options);
    return MAPPER.writeValueAsBytes(object);
  }

  public static String write(Object value) {
    return MAPPER.writeValueAsString(value);
  }

  public static List<String> readStringList(String json) {
    if (json == null || json.isBlank()) return List.of();
    return MAPPER.readValue(json, MAPPER.getTypeFactory().constructCollectionType(List.class, String.class));
  }

  /** 读成 String→String 的小映射（如 provider.error_remap）。 */
  public static java.util.Map<String, String> readStringMap(String json) {
    if (json == null || json.isBlank()) return java.util.Map.of();
    return MAPPER.readValue(json,
        MAPPER.getTypeFactory().constructMapType(java.util.Map.class, String.class, String.class));
  }

  /**
   * 把请求体里的 model 换成上游认识的名字，其余字段原样保留。
   * <p>为什么必须有这一步：carpet 对外的模型名是 {@code provider/modelId}（如 {@code xf/deepseek-v4-pro}），
   * 而上游只认 {@code deepseek-v4-pro}。原样转发会被中转站判成「未知模型」
   * （真机上就是 503 {@code No available channel for model xf/deepseek-v4-pro}）。
   * <p>只在名字真的不同时才重新序列化；已经一致时返回原始字节，不做无谓改动。
   */
  public static byte[] withModel(byte[] bytes, String model) {
    JsonNode root = MAPPER.readTree(bytes);
    if (!(root instanceof ObjectNode object)) return bytes;
    JsonNode current = object.get("model");
    if (current != null && current.equals(MAPPER.getNodeFactory().textNode(model))) return bytes;
    object.put("model", model);
    return MAPPER.writeValueAsBytes(object);
  }
}
