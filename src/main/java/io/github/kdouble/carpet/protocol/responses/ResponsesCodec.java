package io.github.kdouble.carpet.protocol.responses;

import io.github.kdouble.carpet.common.Json;
import io.github.kdouble.carpet.protocol.Canonical;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;

/**
 * OpenAI Responses 编解码器（入口方向）。
 *
 * <p>Codex（{@code wire_api = "responses"}）说这种方言。两个方向：
 * <ul>
 *   <li>{@link #parseRequest}：Responses 请求 → {@link Canonical.Req}；</li>
 *   <li>{@link #toResponse} / {@link StreamWriter}：规范结果 / 事件流 → Responses 形状。</li>
 * </ul>
 *
 * <p>字段丢弃原则（与 PLAN 一致）：Responses 有而内部模型没有的字段——比如 {@code reasoning.effort}、
 * 加密的 reasoning 内容、{@code metadata}——**记日志丢弃**，不报错。工具声明里非 function 类型的
 * （web_search、file_search）同样跳过：上游 chat 中转站普遍不认。
 */
public final class ResponsesCodec {
  private static final Logger log = LoggerFactory.getLogger(ResponsesCodec.class);

  private ResponsesCodec() {}

  /** 请求里的模型名。 */
  public static String modelOf(JsonNode root) {
    return str(root, "model");
  }

  /** 请求里的 user 字段（参与会话粘性）。 */
  public static String userOf(JsonNode root) {
    return str(root, "user");
  }

  // ---------------------------------------------------------------- 请求 → 规范

  public static Canonical.Req parseRequest(JsonNode root) {
    List<String> system = new ArrayList<>();
    String instructions = str(root, "instructions");
    if (instructions != null && !instructions.isBlank()) system.add(instructions);

    List<Canonical.Msg> messages = new ArrayList<>();
    JsonNode input = root.get("input");
    if (input != null && input.isString()) {
      messages.add(Canonical.Msg.text("user", input.asString()));
    } else if (input != null && input.isArray()) {
      for (JsonNode item : input) parseInputItem(item, messages);
    }

    List<Canonical.Tool> tools = new ArrayList<>();
    JsonNode toolsNode = root.get("tools");
    if (toolsNode != null && toolsNode.isArray()) {
      for (JsonNode t : toolsNode) {
        String type = str(t, "type");
        if (type != null && !type.equals("function")) {
          log.debug("responses: skip non-function tool type={} (chat 中转站不认)", type);
          continue;
        }
        String name = str(t, "name");
        if (name == null || name.isBlank()) continue;
        tools.add(new Canonical.Tool(name, str(t, "description"), t.get("parameters") == null ? null
            : Json.write(t.get("parameters"))));
      }
    }

    // reasoning.effort 记日志丢掉：内部模型没有这个字段，chat 中转站也不认
    JsonNode reasoning = root.get("reasoning");
    if (reasoning != null && reasoning.isObject()) {
      String effort = str(reasoning, "effort");
      if (effort != null) log.debug("responses: drop reasoning.effort={} (not representable)", effort);
    }

    return new Canonical.Req(system, messages, tools, toolChoiceOf(root.get("tool_choice")),
        intOrNull(root.get("max_output_tokens")), doubleOrNull(root.get("temperature")),
        doubleOrNull(root.get("top_p")), null, root.get("stream") != null && root.get("stream").asBoolean(false));
  }

  /** input 条目 → 规范消息（四种形态：message / function_call / function_call_output / 纯文本）。 */
  private static void parseInputItem(JsonNode item, List<Canonical.Msg> messages) {
    String type = str(item, "type");
    if (type == null || type.isBlank() || type.equals("message")) {
      // 普通消息（有 role）或裸字符串
      String role = str(item, "role");
      if (role == null) role = "user";
      List<Canonical.Block> blocks = new ArrayList<>();
      JsonNode content = item.get("content");
      if (content != null && content.isString()) {
        blocks.add(new Canonical.Text(content.asString()));
      } else if (content != null && content.isArray()) {
        for (JsonNode part : content) {
          String partType = str(part, "type");
          if (partType == null) continue;
          switch (partType) {
            case "input_text", "output_text", "text" -> blocks.add(new Canonical.Text(str(part, "text")));
            case "input_image", "image" -> {
              String url = str(part, "image_url");
              if (url == null && part.get("image_url") != null) url = str(part.get("image_url"), "url");
              if (url != null) blocks.add(new Canonical.Image(null, url));
            }
            default -> log.debug("responses: skip content part type={}", partType);
          }
        }
      }
      if (!blocks.isEmpty()) messages.add(new Canonical.Msg(role, blocks));
      return;
    }
    switch (type) {
      case "reasoning" -> {
        // 思考模式：模型上一轮的推理记录。DeepSeek 要求把它带回去（reasoning_content），
        // 否则多轮对话时报 400。summary 数组里每条是 {type: summary_text, text}
        StringBuilder text = new StringBuilder();
        JsonNode summary = item.get("summary");
        if (summary != null && summary.isArray()) {
          for (JsonNode s : summary) {
            String t = str(s, "text");
            if (t != null) text.append(t);
          }
        }
        // 也认 content 字段（有的客户端把全文放这里）
        if (text.length() == 0 && item.get("content") != null && item.get("content").isString()) {
          text.append(item.get("content").asString());
        }
        if (text.length() > 0) {
          messages.add(new Canonical.Msg("assistant", List.of(new Canonical.Reasoning(text.toString()))));
        }
      }
      case "function_call" -> {
        // 模型之前发起的工具调用（assistant 侧的记录）
        messages.add(new Canonical.Msg("assistant", List.of(new Canonical.ToolCall(
            str(item, "call_id"), str(item, "name"), str(item, "arguments")))));
      }
      case "function_call_output" -> {
        // 工具执行结果（user 侧的记录，但 chat 协议要求 role=tool）
        messages.add(new Canonical.Msg("tool", List.of(new Canonical.ToolResult(
            str(item, "call_id"), str(item, "output"), false))));
      }
      default -> log.debug("responses: skip input item type={}", type);
    }
  }

  /** {@code auto/none/required} 或 {@code {"type":"function","name":"x"}} → 规范的 toolChoice。 */
  private static String toolChoiceOf(JsonNode node) {
    if (node == null || node.isNull()) return null;
    if (node.isString()) return node.asString();
    if (node.isObject() && "function".equals(str(node, "type"))) return "tool:" + str(node, "name");
    return null;
  }

  // ---------------------------------------------------------------- 规范 → 非流式响应

  /** {@link Canonical.Res} → Responses 非流式响应体。 */
  public static Map<String, Object> toResponse(Canonical.Res res, String model) {
    String responseId = "resp_" + id();
    String messageId = "msg_" + id();
    long createdAt = System.currentTimeMillis() / 1000;

    List<Object> output = new ArrayList<>();
    StringBuilder flatText = new StringBuilder();
    for (Canonical.Block b : res.blocks()) {
      if (b instanceof Canonical.Text t) {
        flatText.append(t.text());
      } else if (b instanceof Canonical.ToolCall call) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("type", "function_call");
        item.put("id", "fc_" + id());
        item.put("call_id", call.id());
        item.put("name", call.name());
        item.put("arguments", call.argumentsJson() == null ? "{}" : call.argumentsJson());
        item.put("status", "completed");
        output.add(item);
      }
      // Reasoning 块在非流式响应里没有对应的输出条目（Responses 把推理藏在 response.reasoning 里，
      // 内部模型只关心它的增量，不落进 output）
    }
    if (flatText.length() > 0 || output.isEmpty()) {
      Map<String, Object> textPart = new LinkedHashMap<>();
      textPart.put("type", "output_text");
      textPart.put("text", flatText.toString());
      textPart.put("annotations", List.of());
      Map<String, Object> message = new LinkedHashMap<>();
      message.put("type", "message");
      message.put("id", messageId);
      message.put("role", "assistant");
      message.put("status", "completed");
      message.put("content", List.of(textPart));
      output.add(0, message);
    }

    String status = "length".equals(res.finishReason()) ? "incomplete" : "completed";
    Map<String, Object> incomplete = "length".equals(res.finishReason())
        ? Map.of("reason", "max_output_tokens") : null;

    Map<String, Object> payload = new LinkedHashMap<>();
    payload.put("id", responseId);
    payload.put("object", "response");
    payload.put("created_at", createdAt);
    payload.put("status", status);
    payload.put("model", model);
    payload.put("output", output);
    payload.put("output_text", flatText.toString());
    payload.put("usage", usageOf(res.usage()));
    payload.put("error", null);
    payload.put("incomplete_details", incomplete);
    payload.put("parallel_tool_calls", true);
    payload.put("tools", List.of());
    payload.put("tool_choice", "auto");
    return payload;
  }

  /** 规范 usage → Responses usage 字段名。 */
  static Map<String, Object> usageOf(io.github.kdouble.carpet.usage.Usage u) {
    if (u == null) u = io.github.kdouble.carpet.usage.Usage.EMPTY;
    Map<String, Object> usage = new LinkedHashMap<>();
    usage.put("input_tokens", u.promptTokens());
    usage.put("output_tokens", u.completionTokens());
    usage.put("total_tokens", u.totalTokens());
    usage.put("input_tokens_details", Map.of("cached_tokens", u.cachedTokens()));
    usage.put("output_tokens_details", Map.of("reasoning_tokens", u.reasoningTokens()));
    return usage;
  }

  // ---------------------------------------------------------------- 规范 → 流式事件

  /**
   * 规范事件 → Responses SSE 帧。
   *
   * <p><b>核心状态</b>：哪个 output item 当前开着（文本消息 / 推理 / 工具调用共用一套 output_index），
   * 以及 {@code sequence_number} 单调递增。工具调用的 arguments 在 {@code ToolEnd} 时把拼起来的整串
   * 发一个 {@code .done}（客户端要用完整 JSON 字符串才能执行工具）。
   */
  public static StreamWriter newStreamWriter(OutputStream out, String actualModel) {
    return new StreamWriter(out, actualModel);
  }

  public static final class StreamWriter {
    private final OutputStream out;
    private final String actualModel;
    private boolean aborted;
    private boolean responseCreated;
    private int sequence;
    private int outputIndex = -1;
    private String openType;
    private String openItemId;
    private String openCallId;
    private String openToolName;
    private Integer openToolIndex;
    private final StringBuilder textBuffer = new StringBuilder();
    private final StringBuilder reasoningBuffer = new StringBuilder();
    private final Map<Integer, StringBuilder> toolBuffers = new LinkedHashMap<>();
    /** 已完成的 output 条目（response.completed 里要带全量 output，客户端从那里读最终结果）。 */
    private final List<Object> completedOutput = new ArrayList<>();

    StreamWriter(OutputStream out, String actualModel) {
      this.out = out;
      this.actualModel = actualModel;
    }

    public boolean aborted() {
      return aborted;
    }

    public void write(Canonical.Event event) {
      if (event == null || aborted) return;
      switch (event) {
        case Canonical.Start s -> ensureResponseCreated(s);
        case Canonical.TextDelta d -> textDelta(d);
        case Canonical.ReasoningDelta d -> reasoningDelta(d);
        case Canonical.ToolStart s -> toolStart(s);
        case Canonical.ToolArgsDelta d -> toolArgsDelta(d);
        case Canonical.ToolEnd d -> toolEnd(d);
        case Canonical.Done d -> done(d);
        case Canonical.Failed f -> failed(f);
      }
    }

    private void ensureResponseCreated(Canonical.Start s) {
      if (responseCreated) return;
      responseCreated = true;
      String model = actualModel != null && !actualModel.isBlank() ? actualModel : s.model();
      Map<String, Object> response = baseResponse(model, "in_progress", null);
      event("response.created", Map.of("response", response));
    }

    private void textDelta(Canonical.TextDelta d) {
      if (d.text() == null || d.text().isEmpty()) return;
      ensureResponseCreated(null);
      ensureTextItemOpen();
      textBuffer.append(d.text());
      Map<String, Object> data = new LinkedHashMap<>();
      data.put("item_id", openItemId);
      data.put("output_index", outputIndex);
      data.put("content_index", 0);
      data.put("delta", d.text());
      event("response.output_text.delta", data);
    }

    private void reasoningDelta(Canonical.ReasoningDelta d) {
      if (d.text() == null || d.text().isEmpty()) return;
      ensureResponseCreated(null);
      ensureReasoningItemOpen();
      reasoningBuffer.append(d.text());
      event("response.reasoning_summary_text.delta", Map.of(
          "item_id", openItemId, "output_index", outputIndex, "summary_index", 0, "delta", d.text()));
    }

    /** DeepSeek 思考模式的 reasoning 必须是独立的 output 条目（type=reasoning），
     *  客户端（Codex）下一轮才会把它带回来，DeepSeek 才认。 */
    private void ensureReasoningItemOpen() {
      if ("reasoning".equals(openType)) return;
      closeCurrentItem();
      outputIndex++;
      openType = "reasoning";
      openItemId = "rs_" + id();
      Map<String, Object> item = new LinkedHashMap<>();
      item.put("type", "reasoning");
      item.put("id", openItemId);
      item.put("status", "in_progress");
      item.put("summary", List.of());
      itemAdded(outputIndex, item);
    }

    private void ensureTextItemOpen() {
      if ("message".equals(openType)) return;
      // reasoning 条目还开着的话先关掉——text 必须是自己的 message 条目
      closeCurrentItem();
      outputIndex++;
      openType = "message";
      openItemId = "msg_" + id();
      Map<String, Object> item = new LinkedHashMap<>();
      item.put("type", "message");
      item.put("id", openItemId);
      item.put("role", "assistant");
      item.put("status", "in_progress");
      item.put("content", List.of());
      itemAdded(outputIndex, item);
      event("response.content_part.added", Map.of(
          "item_id", openItemId, "output_index", outputIndex, "content_index", 0,
          "part", Map.of("type", "output_text", "text", "", "annotations", List.of())));
    }

    private void toolStart(Canonical.ToolStart s) {
      ensureResponseCreated(null);
      closeCurrentItem();
      outputIndex++;
      openType = "function_call";
      openItemId = "fc_" + id();
      openCallId = s.id();
      openToolName = s.name();
      openToolIndex = s.index();
      toolBuffers.put(s.index(), new StringBuilder());
      Map<String, Object> item = new LinkedHashMap<>();
      item.put("type", "function_call");
      item.put("id", openItemId);
      item.put("call_id", s.id());
      item.put("name", s.name());
      item.put("arguments", "");
      item.put("status", "in_progress");
      itemAdded(outputIndex, item);
    }

    private void toolArgsDelta(Canonical.ToolArgsDelta d) {
      if (d.fragment() == null || d.fragment().isEmpty()) return;
      StringBuilder buf = toolBuffers.computeIfAbsent(d.index(), k -> new StringBuilder());
      buf.append(d.fragment());
      event("response.function_call_arguments.delta", Map.of(
          "item_id", openItemId, "output_index", outputIndex, "delta", d.fragment()));
    }

    private void toolEnd(Canonical.ToolEnd d) {
      if (!"function_call".equals(openType)) return;
      StringBuilder buf = toolBuffers.getOrDefault(d.index(), new StringBuilder());
      String full = buf.toString();
      event("response.function_call_arguments.done", Map.of(
          "item_id", openItemId, "output_index", outputIndex, "arguments", full));
      closeCurrentItem();
    }

    private void done(Canonical.Done d) {
      if (aborted) return;
      closeCurrentItem();
      if (!responseCreated) ensureResponseCreated(null);
      String status = "length".equals(d.finishReason()) ? "incomplete" : "completed";
      Map<String, Object> response = baseResponse(actualModel, status, d.usage());
      // response.completed 必须带全量 output——客户端（Codex）从最终事件里读模型说了什么、
      // 叫了哪些工具，没有 output 就等于「模型什么都没干」
      response.put("output", List.copyOf(completedOutput));
      if ("incomplete".equals(status)) {
        response.put("incomplete_details", Map.of("reason", "max_output_tokens"));
      }
      event("response.completed", Map.of("response", response));
    }

    private void failed(Canonical.Failed f) {
      if (aborted) return;
      Map<String, Object> error = new LinkedHashMap<>();
      error.put("code", f.code() == null ? "upstream_error" : f.code());
      error.put("message", f.message());
      Map<String, Object> response = baseResponse(actualModel, "failed", null);
      response.put("error", error);
      event("response.failed", Map.of("response", response));
    }

    private void closeCurrentItem() {
      if (openType == null) return;
      if ("reasoning".equals(openType)) {
        String text = reasoningBuffer.toString();
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("type", "reasoning");
        item.put("id", openItemId);
        item.put("status", "completed");
        item.put("summary", List.of(Map.of("type", "summary_text", "text", text)));
        itemDone(outputIndex, item);
        completedOutput.add(item);
      } else if ("message".equals(openType)) {
        String text = textBuffer.toString();
        event("response.output_text.done", Map.of(
            "item_id", openItemId, "output_index", outputIndex, "content_index", 0, "text", text));
        event("response.content_part.done", Map.of(
            "item_id", openItemId, "output_index", outputIndex, "content_index", 0,
            "part", Map.of("type", "output_text", "text", text, "annotations", List.of())));
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("type", "message");
        item.put("id", openItemId);
        item.put("role", "assistant");
        item.put("status", "completed");
        item.put("content", List.of(Map.of("type", "output_text", "text", text, "annotations", List.of())));
        itemDone(outputIndex, item);
        completedOutput.add(item);
      } else if ("function_call".equals(openType)) {
        // function_call 的 done 条目**必须**带 call_id / name / arguments——
        // Codex 从这里读工具调用，缺了就「看不到」模型在叫它做什么
        StringBuilder buf = openToolIndex == null ? null : toolBuffers.get(openToolIndex);
        String fullArgs = buf == null ? "" : buf.toString();
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("type", "function_call");
        item.put("id", openItemId);
        item.put("call_id", openCallId);
        item.put("name", openToolName);
        item.put("arguments", fullArgs);
        item.put("status", "completed");
        itemDone(outputIndex, item);
        completedOutput.add(item);
      }
      openType = null;
      openItemId = null;
      openCallId = null;
      openToolName = null;
      openToolIndex = null;
    }

    private void itemAdded(int index, Map<String, Object> item) {
      event("response.output_item.added", Map.of("output_index", index, "item", item));
    }

    private void itemDone(int index, Map<String, Object> item) {
      event("response.output_item.done", Map.of("output_index", index, "item", item));
    }

    private Map<String, Object> baseResponse(String model, String status,
                                             io.github.kdouble.carpet.usage.Usage usage) {
      Map<String, Object> response = new LinkedHashMap<>();
      response.put("id", "resp_" + id());
      response.put("object", "response");
      response.put("created_at", System.currentTimeMillis() / 1000);
      response.put("status", status);
      response.put("model", model == null ? "" : model);
      response.put("usage", usageOf(usage));
      return response;
    }

    /** 写一条 SSE 帧（{@code event:} + {@code data:} + 空行），每条都带递增的 sequence_number。 */
    private void event(String type, Map<String, Object> data) {
      if (aborted) return;
      Map<String, Object> frame = new LinkedHashMap<>();
      frame.put("type", type);
      frame.put("sequence_number", sequence++);
      frame.putAll(data);
      try {
        out.write(("event: " + type + "\n").getBytes(StandardCharsets.UTF_8));
        out.write(("data: " + Json.write(frame) + "\n\n").getBytes(StandardCharsets.UTF_8));
        out.flush();
      } catch (IOException e) {
        aborted = true;
      }
    }
  }

  // ---------------------------------------------------------------- 工具

  static String str(JsonNode node, String field) {
    if (node == null || !node.isObject()) return null;
    JsonNode v = node.get(field);
    return v == null || v.isNull() ? null : v.isString() ? v.asString() : null;
  }

  static Integer intOrNull(JsonNode node) {
    return node == null || node.isNull() || !node.isNumber() ? null : node.asInt();
  }

  static Double doubleOrNull(JsonNode node) {
    return node == null || node.isNull() || !node.isNumber() ? null : node.asDouble();
  }

  private static String id() {
    // toHexString 的长度不稳定（前导零会被吞），补齐到 8 位再用
    return String.format("%08x", ThreadLocalRandom.current().nextInt());
  }
}
