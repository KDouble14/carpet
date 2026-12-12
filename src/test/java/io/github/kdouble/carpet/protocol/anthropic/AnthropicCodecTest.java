package io.github.kdouble.carpet.protocol.anthropic;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kdouble.carpet.common.Json;
import io.github.kdouble.carpet.protocol.Canonical;
import io.github.kdouble.carpet.protocol.ChatCodec;
import io.github.kdouble.carpet.usage.Usage;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * {@link AnthropicCodec} 的纯单元测试：不启 Spring、不碰网络。
 * <p>断言都落在「客户端实际能看到的东西」上：Canonical 里的字段、chat 侧请求体、SSE 帧的顺序与 index。
 */
class AnthropicCodecTest {

  // ------------------------------------------------------------------ 请求映射

  @Test
  @DisplayName("顶层 system：字符串与块数组都进 Canonical.Req.system")
  void systemStringAndBlocks() {
    Canonical.Req fromString = parse("""
        {"model":"xf/m","max_tokens":100,"system":"你是助手","messages":[]}
        """);
    assertEquals(List.of("你是助手"), fromString.system());

    Canonical.Req fromBlocks = parse("""
        {"model":"xf/m","max_tokens":100,
         "system":[{"type":"text","text":"规则一"},{"type":"text","text":"规则二"}],
         "messages":[]}
        """);
    assertEquals(List.of("规则一", "规则二"), fromBlocks.system());
    assertTrue(fromBlocks.messages().isEmpty());
  }

  @Test
  @DisplayName("user 里的 tool_result 拆成 role=tool 消息；content 支持字符串与文本块数组")
  void toolResultBecomesToolMessage() {
    Canonical.Req stringContent = parse("""
        {"model":"xf/m","max_tokens":100,"messages":[
          {"role":"user","content":[{"type":"tool_result","tool_use_id":"toolu_1","content":"文件内容"}]}
        ]}
        """);
    assertEquals(1, stringContent.messages().size());
    Canonical.Msg msg = stringContent.messages().get(0);
    assertEquals("tool", msg.role());
    Canonical.ToolResult result = (Canonical.ToolResult) msg.blocks().get(0);
    assertEquals("toolu_1", result.toolCallId());
    assertEquals("文件内容", result.content());
    assertFalse(result.error());

    Canonical.Req arrayContent = parse("""
        {"model":"xf/m","max_tokens":100,"messages":[
          {"role":"user","content":[{"type":"tool_result","tool_use_id":"toolu_2","is_error":true,
            "content":[{"type":"text","text":"第一段"},{"type":"text","text":"第二段"}]}]}
        ]}
        """);
    Canonical.Msg msg2 = arrayContent.messages().get(0);
    assertEquals("tool", msg2.role());
    Canonical.ToolResult result2 = (Canonical.ToolResult) msg2.blocks().get(0);
    assertEquals("toolu_2", result2.toolCallId());
    assertEquals("第一段\n第二段", result2.content());
    assertTrue(result2.error());
  }

  @Test
  @DisplayName("assistant 的 tool_use → ToolCall，input 对象序列化成 JSON 字符串")
  void toolUseBecomesToolCall() {
    Canonical.Req req = parse("""
        {"model":"xf/m","max_tokens":100,"messages":[
          {"role":"assistant","content":[
            {"type":"text","text":"先读文件"},
            {"type":"tool_use","id":"toolu_1","name":"read_file","input":{"path":"a","limit":10}}]}
        ]}
        """);
    Canonical.Msg msg = req.messages().get(0);
    assertEquals("assistant", msg.role());
    assertEquals("先读文件", ((Canonical.Text) msg.blocks().get(0)).text());

    Canonical.ToolCall call = (Canonical.ToolCall) msg.blocks().get(1);
    assertEquals("toolu_1", call.id());
    assertEquals("read_file", call.name());
    JsonNode input = Json.readTree(call.argumentsJson());
    assertEquals("a", input.get("path").asString());
    assertEquals(10, input.get("limit").asInt());
  }

  @Test
  @DisplayName("tools[].input_schema → parametersJson，chat 侧是嵌套 function 形态")
  void toolsMapToFunctionShape() {
    Canonical.Req req = parse("""
        {"model":"xf/m","max_tokens":100,"messages":[{"role":"user","content":"hi"}],
         "tools":[{"name":"read_file","description":"读文件",
                   "input_schema":{"type":"object","properties":{"path":{"type":"string"}},"required":["path"]}}]}
        """);
    assertEquals(1, req.tools().size());
    Canonical.Tool tool = req.tools().get(0);
    assertEquals("read_file", tool.name());
    assertEquals("读文件", tool.description());
    JsonNode schema = Json.readTree(tool.parametersJson());
    assertEquals("string", schema.get("properties").get("path").get("type").asString());

    // ChatCodec 负责把 parametersJson 塞回嵌套 function 形态
    String chatJson = new String(ChatCodec.toUpstreamBody(req, "deepseek-v4-pro"), StandardCharsets.UTF_8);
    JsonNode chat = Json.readTree(chatJson);
    JsonNode one = chat.get("tools").get(0);
    assertEquals("function", one.get("type").asString());
    JsonNode fn = one.get("function");
    assertEquals("read_file", fn.get("name").asString());
    assertEquals("读文件", fn.get("description").asString());
    assertEquals("object", fn.get("parameters").get("type").asString());
    assertTrue(fn.get("parameters").get("required").isArray());
    assertEquals("deepseek-v4-pro", chat.get("model").asString());
  }

  @Test
  @DisplayName("tool_choice 四种形态：auto / any / tool / none")
  void toolChoiceMapping() {
    assertEquals("auto", choiceOf("{\"type\":\"auto\"}"));
    assertEquals("required", choiceOf("{\"type\":\"any\"}"));
    assertEquals("tool:read_file", choiceOf("{\"type\":\"tool\",\"name\":\"read_file\"}"));
    assertEquals("none", choiceOf("{\"type\":\"none\"}"));
    assertNull(choiceOf(null));
  }

  // ------------------------------------------------------------------ 非流式响应

  @Test
  @DisplayName("toResponse：文本 + 工具混排、坏参数给空 input、usage 带缓存字段")
  void toResponseMixedBlocks() {
    Canonical.Res res = new Canonical.Res(List.of(
        new Canonical.Text("我先看看"),
        new Canonical.ToolCall("toolu_1", "read_file", "{\"path\":\"a\"}"),
        new Canonical.ToolCall("toolu_2", "broken", "{半截")), "tool_use", Usage.of(11, 7, 3, 0));

    JsonNode body = Json.readTree(Json.write(AnthropicCodec.toResponse(res, "xf/deepseek-v4-pro")));
    assertTrue(body.get("id").asString().startsWith("msg_"));
    assertEquals("message", body.get("type").asString());
    assertEquals("assistant", body.get("role").asString());
    assertEquals("xf/deepseek-v4-pro", body.get("model").asString());

    JsonNode content = body.get("content");
    assertEquals(3, content.size());
    assertEquals("text", content.get(0).get("type").asString());
    assertEquals("我先看看", content.get(0).get("text").asString());
    assertEquals("tool_use", content.get(1).get("type").asString());
    assertEquals("toolu_1", content.get(1).get("id").asString());
    assertEquals("read_file", content.get(1).get("name").asString());
    assertEquals("a", content.get(1).get("input").get("path").asString());
    // 半截 JSON → 空对象，而不是把整个响应搞崩
    assertTrue(content.get(2).get("input").isObject());
    assertEquals(0, content.get(2).get("input").size());

    assertEquals("tool_use", body.get("stop_reason").asString());
    assertTrue(body.get("stop_sequence").isNull());

    JsonNode usage = body.get("usage");
    assertEquals(11, usage.get("input_tokens").asInt());
    assertEquals(7, usage.get("output_tokens").asInt());
    assertEquals(3, usage.get("cache_read_input_tokens").asInt());
    assertEquals(0, usage.get("cache_creation_input_tokens").asInt());
  }

  @Test
  @DisplayName("stop_reason 映射：stop→end_turn，length→max_tokens，tool_use→tool_use，content_filter→end_turn")
  void stopReasonMapping() {
    assertEquals("end_turn", stopReasonOf("stop"));
    assertEquals("max_tokens", stopReasonOf("length"));
    assertEquals("tool_use", stopReasonOf("tool_use"));
    assertEquals("end_turn", stopReasonOf("content_filter"));
  }

  // ------------------------------------------------------------------ 流式响应

  @Test
  @DisplayName("流式：Start → TextDelta×2 → Done 的帧顺序与 index")
  void streamTextSequence() {
    String sse = streamText("xf/model-x",
        new Canonical.Start("deepseek-v4-pro"),
        new Canonical.TextDelta("你"),
        new Canonical.TextDelta("好"),
        new Canonical.Done("stop", Usage.of(10, 5, 0, 0)));

    List<String[]> frames = frames(sse);
    assertEquals(List.of("message_start", "content_block_start", "content_block_delta", "content_block_delta",
        "content_block_stop", "message_delta", "message_stop"), names(frames));

    JsonNode start = Json.readTree(frames.get(0)[1]);
    assertEquals("message_start", start.get("type").asString());
    // 降级后客户端看到的必须是真正被调用的模型 id（路由用的那个），不是上游的裸名字
    assertEquals("xf/model-x", start.get("message").get("model").asString());
    assertEquals("assistant", start.get("message").get("role").asString());
    assertEquals(0, start.get("message").get("content").size());
    assertTrue(start.get("message").get("stop_reason").isNull());

    JsonNode blockStart = Json.readTree(frames.get(1)[1]);
    assertEquals(0, blockStart.get("index").asInt());
    assertEquals("text", blockStart.get("content_block").get("type").asString());

    JsonNode delta1 = Json.readTree(frames.get(2)[1]);
    JsonNode delta2 = Json.readTree(frames.get(3)[1]);
    assertEquals(0, delta1.get("index").asInt());
    assertEquals(0, delta2.get("index").asInt());
    assertEquals("text_delta", delta1.get("delta").get("type").asString());
    assertEquals("你", delta1.get("delta").get("text").asString());
    assertEquals("好", delta2.get("delta").get("text").asString());

    assertEquals(0, Json.readTree(frames.get(4)[1]).get("index").asInt());

    JsonNode messageDelta = Json.readTree(frames.get(5)[1]);
    assertEquals("end_turn", messageDelta.get("delta").get("stop_reason").asString());
    assertTrue(messageDelta.get("delta").get("stop_sequence").isNull());
    assertEquals(5, messageDelta.get("usage").get("output_tokens").asInt());
    assertEquals("message_stop", Json.readTree(frames.get(6)[1]).get("type").asString());
  }

  @Test
  @DisplayName("流式：文本块之后来 ToolStart，文本先被关掉、工具块 index 递增")
  void streamTextThenToolIndexes() {
    String sse = streamText("xf/model-x",
        new Canonical.Start("xf/model-x"),
        new Canonical.TextDelta("我查一下"),
        new Canonical.ToolStart(0, "toolu_1", "read_file"),
        new Canonical.ToolArgsDelta(0, "{\"path\":\"a\"}"),
        new Canonical.ToolEnd(0),
        new Canonical.Done("tool_use", Usage.of(10, 5, 0, 0)));

    List<String[]> frames = frames(sse);
    assertEquals(List.of("message_start", "content_block_start", "content_block_delta", "content_block_stop",
        "content_block_start", "content_block_delta", "content_block_stop", "message_delta", "message_stop"),
        names(frames));

    // 文本块 index 0，工具块 index 1：两者共用一套连续递增的 index
    JsonNode textStart = Json.readTree(frames.get(1)[1]);
    assertEquals(0, textStart.get("index").asInt());
    assertEquals("text", textStart.get("content_block").get("type").asString());

    // ToolStart 到达时文本块还开着 → 先关掉它（同 index 0）
    JsonNode textStop = Json.readTree(frames.get(3)[1]);
    assertEquals(0, textStop.get("index").asInt());

    JsonNode toolStart = Json.readTree(frames.get(4)[1]);
    assertEquals(1, toolStart.get("index").asInt());
    assertEquals("tool_use", toolStart.get("content_block").get("type").asString());
    assertEquals("toolu_1", toolStart.get("content_block").get("id").asString());
    assertEquals("read_file", toolStart.get("content_block").get("name").asString());

    JsonNode argsDelta = Json.readTree(frames.get(5)[1]);
    assertEquals(1, argsDelta.get("index").asInt());
    assertEquals("input_json_delta", argsDelta.get("delta").get("type").asString());
    assertEquals("{\"path\":\"a\"}", argsDelta.get("delta").get("partial_json").asString());

    assertEquals(1, Json.readTree(frames.get(6)[1]).get("index").asInt());
    assertEquals("tool_use", Json.readTree(frames.get(7)[1]).get("delta").get("stop_reason").asString());

    // 每个 content_block_start 都有配对的 content_block_stop
    List<Integer> started = new ArrayList<>();
    List<Integer> stopped = new ArrayList<>();
    for (String[] frame : frames) {
      if ("content_block_start".equals(frame[0])) started.add(Json.readTree(frame[1]).get("index").asInt());
      if ("content_block_stop".equals(frame[0])) stopped.add(Json.readTree(frame[1]).get("index").asInt());
    }
    assertEquals(List.of(0, 1), started);
    assertEquals(List.of(0, 1), stopped);
  }

  // ------------------------------------------------------------------ 工具方法

  private static Canonical.Req parse(String json) {
    return AnthropicCodec.parseRequest(Json.readTree(json));
  }

  private static String choiceOf(String toolChoiceJson) {
    return parse("{\"model\":\"xf/m\",\"max_tokens\":10,\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]"
        + (toolChoiceJson == null ? "" : ",\"tool_choice\":" + toolChoiceJson) + "}").toolChoice();
  }

  private static String stopReasonOf(String finishReason) {
    Canonical.Res res = new Canonical.Res(List.of(new Canonical.Text("x")), finishReason, Usage.of(1, 1, 0, 0));
    return String.valueOf(AnthropicCodec.toResponse(res, "m").get("stop_reason"));
  }

  /** 喂一串规范事件，拿回写出的 SSE 文本。 */
  private static String streamText(String actualModel, Canonical.Event... events) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    AnthropicCodec.StreamWriter writer = AnthropicCodec.newStreamWriter(out, actualModel);
    for (Canonical.Event e : events) writer.write(e);
    assertFalse(writer.aborted());
    return out.toString(StandardCharsets.UTF_8);
  }

  /** 把 SSE 文本拆成 {@code [event 名, data 的 JSON]}。 */
  private static List<String[]> frames(String sse) {
    List<String[]> frames = new ArrayList<>();
    for (String block : sse.split("\n\n")) {
      String event = null;
      String data = null;
      for (String line : block.split("\n")) {
        if (line.startsWith("event: ")) event = line.substring(7);
        else if (line.startsWith("data: ")) data = line.substring(6);
      }
      if (event != null) frames.add(new String[]{event, data});
    }
    return frames;
  }

  private static List<String> names(List<String[]> frames) {
    List<String> out = new ArrayList<>();
    for (String[] f : frames) out.add(f[0]);
    return out;
  }
}
