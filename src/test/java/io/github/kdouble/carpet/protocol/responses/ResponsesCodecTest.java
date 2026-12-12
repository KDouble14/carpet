package io.github.kdouble.carpet.protocol.responses;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kdouble.carpet.common.Json;
import io.github.kdouble.carpet.protocol.Canonical;
import io.github.kdouble.carpet.protocol.ChatCodec;
import io.github.kdouble.carpet.usage.Usage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * Responses 入口编解码的单测。
 *
 * <p>核心断言不是「字段都在」，而是**往返等价**：Responses 请求进来，翻译成内部模型，
 * 再编成上游 chat 请求——chat 侧必须收到等价的语义（system / 消息角色 / 工具声明 / 工具调用与结果）。
 * 这是 D13 的验收线：同一个请求走三个入口，上游收到的东西必须是同一个意思。
 */
class ResponsesCodecTest {

  // ---------------------------------------------------------------- 请求解析

  @Test
  void instructionsAndStringInput() {
    JsonNode root = Json.readTree("""
        {"model":"xf/m","instructions":"你是助手","input":"你好"}
        """);
    Canonical.Req req = ResponsesCodec.parseRequest(root);
    assertEquals(1, req.system().size());
    assertEquals("你是助手", req.system().get(0));
    assertEquals(1, req.messages().size());
    assertEquals("user", req.messages().get(0).role());
    assertEquals("你好", ((Canonical.Text) req.messages().get(0).blocks().get(0)).text());
    assertFalse(req.stream());
  }

  @Test
  void functionCallRoundTrip() {
    JsonNode root = Json.readTree("""
        {"model":"xf/m","instructions":"sys","input":[
          {"type":"function_call","call_id":"call_1","name":"read_file","arguments":"{\\"path\\":\\"a\\"}"},
          {"type":"function_call_output","call_id":"call_1","output":"文件内容"}
        ]}
        """);
    Canonical.Req req = ResponsesCodec.parseRequest(root);
    assertEquals(2, req.messages().size());
    Canonical.ToolCall call = (Canonical.ToolCall) req.messages().get(0).blocks().get(0);
    assertEquals("call_1", call.id());
    assertEquals("read_file", call.name());
    assertEquals("tool", req.messages().get(1).role());
    Canonical.ToolResult result = (Canonical.ToolResult) req.messages().get(1).blocks().get(0);
    assertEquals("call_1", result.toolCallId());
    assertEquals("文件内容", result.content());
  }

  @Test
  void flatToolsBecomeNestedFunctionInChat() throws IOException {
    JsonNode root = Json.readTree("""
        {"model":"xf/m","input":"hi","tools":[
          {"type":"function","name":"read_file","description":"读文件","parameters":{"type":"object","properties":{"path":{"type":"string"}}}}
        ]}
        """);
    Canonical.Req req = ResponsesCodec.parseRequest(root);
    assertEquals(1, req.tools().size());
    assertEquals("read_file", req.tools().get(0).name());

    // 编成 chat 请求体后，必须是 chat 的嵌套 function 形态
    byte[] chatBody = ChatCodec.toUpstreamBody(req, "m");
    JsonNode chat = Json.readTree(new String(chatBody, StandardCharsets.UTF_8));
    JsonNode fn = chat.get("tools").get(0).get("function");
    assertEquals("read_file", fn.get("name").asString());
    assertEquals("读文件", fn.get("description").asString());
    assertTrue(fn.get("parameters").isObject());
  }

  @Test
  void toolChoiceForms() {
    assertEquals("auto", ResponsesCodec.parseRequest(Json.readTree(
        "{\"model\":\"m\",\"input\":\"x\",\"tool_choice\":\"auto\"}")).toolChoice());
    assertEquals("required", ResponsesCodec.parseRequest(Json.readTree(
        "{\"model\":\"m\",\"input\":\"x\",\"tool_choice\":\"required\"}")).toolChoice());
    assertEquals("tool:read_file", ResponsesCodec.parseRequest(Json.readTree(
        "{\"model\":\"m\",\"input\":\"x\",\"tool_choice\":{\"type\":\"function\",\"name\":\"read_file\"}}"))
        .toolChoice());
  }

  // ---------------------------------------------------------------- 非流式响应

  @Test
  void toResponseTextAndTools() {
    Canonical.Res res = new Canonical.Res(List.of(
        new Canonical.Text("答案"),
        new Canonical.ToolCall("call_1", "read_file", "{\"path\":\"a\"}")
    ), "tool_use", Usage.of(10, 5, 2, 1));
    Map<String, Object> out = ResponsesCodec.toResponse(res, "xf/m");
    assertEquals("completed", out.get("status"));
    assertEquals("xf/m", out.get("model"));
    assertEquals("答案", out.get("output_text"));

    @SuppressWarnings("unchecked")
    List<Map<String, Object>> output = (List<Map<String, Object>>) out.get("output");
    assertEquals(2, output.size());
    assertEquals("message", output.get(0).get("type"));
    assertEquals("function_call", output.get(1).get("type"));
    assertEquals("call_1", output.get(1).get("call_id"));

    @SuppressWarnings("unchecked")
    Map<String, Object> usage = (Map<String, Object>) out.get("usage");
    assertEquals(10L, usage.get("input_tokens"));
    assertEquals(5L, usage.get("output_tokens"));
  }

  @Test
  void incompleteStatusOnLength() {
    Canonical.Res res = new Canonical.Res(List.of(new Canonical.Text("被截断")), "length", Usage.of(1, 1, 0, 0));
    Map<String, Object> out = ResponsesCodec.toResponse(res, "m");
    assertEquals("incomplete", out.get("status"));
    @SuppressWarnings("unchecked")
    Map<String, Object> incomplete = (Map<String, Object>) out.get("incomplete_details");
    assertEquals("max_output_tokens", incomplete.get("reason"));
  }

  // ---------------------------------------------------------------- 流式

  @Test
  void streamSequence() throws IOException {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    ResponsesCodec.StreamWriter writer = ResponsesCodec.newStreamWriter(out, "xf/m");
    writer.write(new Canonical.Start("xf/m"));
    writer.write(new Canonical.TextDelta("你"));
    writer.write(new Canonical.TextDelta("好"));
    writer.write(new Canonical.Done("stop", Usage.of(1, 2, 0, 0)));

    String sse = out.toString(StandardCharsets.UTF_8);
    assertTrue(sse.contains("response.created"));
    assertTrue(sse.contains("response.output_item.added"));
    assertTrue(sse.contains("response.output_text.delta"));
    assertTrue(sse.contains("response.completed"));
    // sequence_number 必须递增
    List<Integer> seqs = extractSequenceNumbers(sse);
    for (int i = 1; i < seqs.size(); i++) {
      assertTrue(seqs.get(i) > seqs.get(i - 1), "sequence_number 不是递增的: " + seqs);
    }
  }

  @Test
  void streamToolCallArgsAccumulate() throws IOException {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    ResponsesCodec.StreamWriter writer = ResponsesCodec.newStreamWriter(out, "xf/m");
    writer.write(new Canonical.Start("xf/m"));
    writer.write(new Canonical.ToolStart(0, "call_1", "read_file"));
    writer.write(new Canonical.ToolArgsDelta(0, "{\"pa"));
    writer.write(new Canonical.ToolArgsDelta(0, "th\":\"a\"}"));
    writer.write(new Canonical.ToolEnd(0));
    writer.write(new Canonical.Done("tool_use", Usage.of(1, 2, 0, 0)));

    String sse = out.toString(StandardCharsets.UTF_8);
    assertTrue(sse.contains("response.function_call_arguments.delta"));
    assertTrue(sse.contains("response.function_call_arguments.done"));
    // .done 里的 arguments 是拼起来的整串
    String doneArgs = sse.lines()
        .filter(line -> line.startsWith("data: ") && line.contains("function_call_arguments.done"))
        .map(line -> Json.readTree(line.substring(6)).get("arguments").asString())
        .findFirst().orElse("");
    assertEquals("{\"path\":\"a\"}", doneArgs);
    assertTrue(sse.contains("response.completed"));
    // 纯工具调用：不该有文本相关事件
    assertFalse(sse.contains("response.output_text.delta"));
  }

  // ---------------------------------------------------------------- 工具

  private static List<Integer> extractSequenceNumbers(String sse) {
    return sse.lines()
        .filter(line -> line.startsWith("data: "))
        .map(line -> Json.readTree(line.substring(6)).get("sequence_number").asInt())
        .toList();
  }
}
