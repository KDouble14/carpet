package io.github.kdouble.carpet.protocol.anthropic;

import io.github.kdouble.carpet.common.Json;
import io.github.kdouble.carpet.protocol.Canonical;
import io.github.kdouble.carpet.usage.Usage;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;

/**
 * Anthropic Messages 编解码器（**入口方向**）：客户端说的 Anthropic 话 ↔ 内部统一模型。
 *
 * <p>两个方向：
 * <ul>
 *   <li><b>解码请求</b>：{@link #parseRequest(JsonNode)} 把 {@code POST /v1/messages} 的请求体翻成
 *       {@link Canonical.Req}（上游永远是 chat，编码那一步由 {@code ChatCodec} 负责）；</li>
 *   <li><b>编码响应</b>：{@link #toResponse(Canonical.Res, String)} 出非流式消息体，
 *       {@link StreamWriter} 出 SSE 事件流。</li>
 * </ul>
 *
 * <p>几条刻意的取舍：
 * <ul>
 *   <li><b>Anthropic 的块数组比内部模型细</b>：{@code thinking} 块要带 signature 才能回传，我们造不出真签名，
 *       所以入口丢弃（记 debug 日志），出口也不生成；{@code document} 等块同理。</li>
 *   <li><b>工具结果在 Anthropic 里挂在 user 消息里，chat 里必须是独立的 role=tool 消息</b>，
 *       所以拆消息发生在这一层（见 {@link #parseMessages(JsonNode)}）。</li>
 *   <li><b>工具参数一律原样搬字符串</b>，不做解析/美化；只有非流式出口为了凑 {@code input} 对象才尝试解析一次，
 *       解析不了就给 {@code {}}（Claude 对半截 JSON 会直接报错，给空对象至少还能继续）。</li>
 * </ul>
 */
public final class AnthropicCodec {
  private static final Logger log = LoggerFactory.getLogger(AnthropicCodec.class);

  /** {@code max_tokens} 在 Anthropic 协议里是必填；客户端偶尔漏掉，兜底 4k 并记一条警告。 */
  static final int DEFAULT_MAX_TOKENS = 4096;

  private AnthropicCodec() {}

  // ------------------------------------------------------------------ 请求 → Canonical

  /** 客户端写的模型名。{@link Canonical.Req} 不带模型名（路由要单独拿），所以单独取一下。 */
  public static String modelOf(JsonNode root) {
    return str(root, "model");
  }

  /** Anthropic Messages 请求体 → 规范请求。 */
  public static Canonical.Req parseRequest(JsonNode root) {
    Integer maxTokens = DEFAULT_MAX_TOKENS;
    JsonNode maxNode = root == null ? null : root.get("max_tokens");
    if (maxNode != null && maxNode.isNumber() && maxNode.asInt() > 0) {
      maxTokens = maxNode.asInt();
    } else {
      log.warn("anthropic request without a usable max_tokens, falling back to {}", DEFAULT_MAX_TOKENS);
    }
    return new Canonical.Req(
        parseSystem(root == null ? null : root.get("system")),
        parseMessages(root == null ? null : root.get("messages")),
        parseTools(root == null ? null : root.get("tools")),
        parseToolChoice(root == null ? null : root.get("tool_choice")),
        maxTokens,
        dbl(root, "temperature"),
        dbl(root, "top_p"),
        parseStop(root == null ? null : root.get("stop_sequences")),
        bool(root == null ? null : root.get("stream")));
  }

  /** 顶层 {@code system}：字符串或块数组；多个块一个条目一块（{@code ChatCodec} 再用 \n\n 连起来）。 */
  private static List<String> parseSystem(JsonNode node) {
    List<String> out = new ArrayList<>();
    if (node == null || node.isNull()) return out;
    if (node.isString()) {
      if (!node.asString().isBlank()) out.add(node.asString());
      return out;
    }
    if (!node.isArray()) return out;
    for (JsonNode part : node) {
      String text = str(part, "text");
      if (text == null || text.isBlank()) continue;
      out.add(text);
    }
    return out;
  }

  /**
   * 消息列表。只有 user 消息里的 {@code tool_result} 需要变形：chat 协议要求一次工具结果是一条独立的
   * {@code role=tool} 消息。一条 user 消息里如果结果和正文混在一起，按「先结果、后正文」拆成两条。
   */
  private static List<Canonical.Msg> parseMessages(JsonNode node) {
    List<Canonical.Msg> out = new ArrayList<>();
    if (node == null || !node.isArray()) return out;
    for (JsonNode m : node) {
      String role = str(m, "role");
      role = role == null || role.isBlank() ? "user" : role;
      List<Canonical.Block> blocks = parseContent(m.get("content"));
      if (blocks.isEmpty()) continue;
      if (!"user".equals(role)) {
        out.add(new Canonical.Msg(role, blocks));
        continue;
      }
      List<Canonical.Block> results = new ArrayList<>();
      List<Canonical.Block> others = new ArrayList<>();
      for (Canonical.Block b : blocks) {
        if (b instanceof Canonical.ToolResult) results.add(b);
        else others.add(b);
      }
      if (!results.isEmpty()) out.add(new Canonical.Msg("tool", results));
      if (!others.isEmpty()) out.add(new Canonical.Msg("user", others));
    }
    return out;
  }

  /** 一条消息的 {@code content}：字符串或块数组。 */
  private static List<Canonical.Block> parseContent(JsonNode content) {
    List<Canonical.Block> blocks = new ArrayList<>();
    if (content == null || content.isNull()) return blocks;
    if (content.isString()) {
      blocks.add(new Canonical.Text(content.asString()));
      return blocks;
    }
    if (!content.isArray()) return blocks;
    for (JsonNode part : content) {
      String type = str(part, "type");
      if (type == null) type = part != null && part.has("text") ? "text" : "";
      switch (type) {
        case "text" -> {
          String text = str(part, "text");
          if (text != null) blocks.add(new Canonical.Text(text));
        }
        case "image" -> {
          Canonical.Image image = imageOf(part.get("source"));
          if (image != null) blocks.add(image);
        }
        case "tool_use" -> {
          String id = str(part, "id");
          String name = str(part, "name");
          blocks.add(new Canonical.ToolCall(id == null ? "" : id, name == null ? "" : name,
              argumentsOf(part.get("input"))));
        }
        case "tool_result" -> {
          String toolUseId = str(part, "tool_use_id");
          blocks.add(new Canonical.ToolResult(toolUseId == null ? "" : toolUseId,
              contentText(part.get("content")), bool(part.get("is_error"))));
        }
        // thinking / redacted_thinking / document 等：内部模型没有能无损表达的对应物，就地丢弃
        default -> log.debug("drop anthropic content block of type '{}'", type);
      }
    }
    return blocks;
  }

  /** {@code image.source}：base64 给 (mediaType, data)，url 给 (null, url)——拼 data URL 是 {@code ChatCodec} 的事。 */
  private static Canonical.Image imageOf(JsonNode source) {
    String type = str(source, "type");
    if ("base64".equals(type)) {
      return new Canonical.Image(str(source, "media_type"), str(source, "data"));
    }
    if ("url".equals(type)) {
      return new Canonical.Image(null, str(source, "url"));
    }
    log.debug("drop anthropic image source of type '{}'", type);
    return null;
  }

  /** {@code tool_use.input} 是个对象，原样序列化成字符串（流式场景下它本来就是片段拼出来的）。 */
  private static String argumentsOf(JsonNode input) {
    if (input == null || input.isNull()) return "{}";
    return Json.write(input);
  }

  /** {@code tool_result.content}：字符串，或 {@code [{"type":"text","text":"..."}]} 数组。 */
  private static String contentText(JsonNode content) {
    if (content == null || content.isNull()) return "";
    if (content.isString()) return content.asString();
    if (!content.isArray()) return content.toString();
    StringBuilder sb = new StringBuilder();
    for (JsonNode part : content) {
      String text = str(part, "text");
      if (text == null) continue;
      if (sb.length() > 0) sb.append('\n');
      sb.append(text);
    }
    return sb.toString();
  }

  private static List<Canonical.Tool> parseTools(JsonNode node) {
    List<Canonical.Tool> tools = new ArrayList<>();
    if (node == null || !node.isArray()) return tools;
    for (JsonNode t : node) {
      String name = str(t, "name");
      if (name == null || name.isBlank()) continue;
      JsonNode schema = t.get("input_schema");
      // 空着就交给 ChatCodec 兜成「空对象 Schema」，不在这里替客户端编一个
      String parameters = schema == null || schema.isNull() ? null : Json.write(schema);
      tools.add(new Canonical.Tool(name, str(t, "description"), parameters));
    }
    return tools;
  }

  /** {@code auto} / {@code any→required} / {@code tool→tool:名字} / {@code none}。 */
  private static String parseToolChoice(JsonNode node) {
    String type = str(node, "type");
    if (type == null) return null;
    return switch (type) {
      case "auto" -> "auto";
      case "any" -> "required";
      case "none" -> "none";
      case "tool" -> {
        String name = str(node, "name");
        yield name == null || name.isBlank() ? null : "tool:" + name;
      }
      default -> null;
    };
  }

  private static List<String> parseStop(JsonNode node) {
    List<String> stop = new ArrayList<>();
    if (node == null || !node.isArray()) return stop;
    for (JsonNode s : node) {
      if (s != null && s.isString() && !s.asString().isEmpty()) stop.add(s.asString());
    }
    return stop;
  }

  // ------------------------------------------------------------------ Canonical → 非流式响应

  /** 规范结果 → Anthropic 非流式消息体（调用方用 {@code Json.write} 落成字节）。 */
  public static Map<String, Object> toResponse(Canonical.Res res, String model) {
    List<Object> content = new ArrayList<>();
    for (Canonical.Block b : res.blocks()) {
      if (b instanceof Canonical.Text t) {
        if (t.text() == null || t.text().isEmpty()) continue;
        Map<String, Object> block = new LinkedHashMap<>();
        block.put("type", "text");
        block.put("text", t.text());
        content.add(block);
      } else if (b instanceof Canonical.ToolCall call) {
        Map<String, Object> block = new LinkedHashMap<>();
        block.put("type", "tool_use");
        block.put("id", call.id() == null ? "" : call.id());
        block.put("name", call.name() == null ? "" : call.name());
        block.put("input", inputOf(call.argumentsJson()));
        content.add(block);
      } else if (b instanceof Canonical.Reasoning) {
        // Anthropic 的 thinking 块必须带 signature，造不出来就不给（宁可少一块，也不要给个假签名）
        log.debug("drop reasoning block: anthropic thinking needs a signature we cannot forge");
      }
    }
    // 一个块都没有时给个空文本块：严格客户端（Claude Code）不认 content 为空的 assistant 消息
    if (content.isEmpty()) {
      Map<String, Object> block = new LinkedHashMap<>();
      block.put("type", "text");
      block.put("text", "");
      content.add(block);
    }

    Map<String, Object> body = new LinkedHashMap<>();
    body.put("id", messageId());
    body.put("type", "message");
    body.put("role", "assistant");
    body.put("model", model);
    body.put("content", content);
    body.put("stop_reason", stopReason(res.finishReason()));
    body.put("stop_sequence", null);
    body.put("usage", usageOf(res.usage()));
    return body;
  }

  /** 规范结束原因 → Anthropic {@code stop_reason}（{@code content_filter} 这类归到 end_turn）。 */
  static String stopReason(String finishReason) {
    if (finishReason == null) return "end_turn";
    return switch (finishReason) {
      case "length", "max_tokens" -> "max_tokens";
      case "tool_use", "tool_calls" -> "tool_use";
      case "stop_sequence" -> "stop_sequence";
      default -> "end_turn";
    };
  }

  /** {@code input} 必须是对象；参数是半截 JSON 时给 {@code {}}，别把整个响应搞崩。 */
  private static Object inputOf(String argumentsJson) {
    if (argumentsJson == null || argumentsJson.isBlank()) return Map.of();
    try {
      JsonNode node = Json.readTree(argumentsJson);
      if (node != null && node.isObject()) return node;
    } catch (RuntimeException e) {
      log.debug("tool arguments are not valid JSON, sending empty input: {}", e.toString());
    }
    return Map.of();
  }

  private static Map<String, Object> usageOf(Usage u) {
    Usage v = u == null ? Usage.EMPTY : u;
    Map<String, Object> usage = new LinkedHashMap<>();
    usage.put("input_tokens", v.promptTokens());
    usage.put("output_tokens", v.completionTokens());
    usage.put("cache_read_input_tokens", v.cachedTokens());
    // 我们没有「写缓存」的通道（客户端直接连中转站），如实报 0
    usage.put("cache_creation_input_tokens", 0);
    return usage;
  }

  private static String messageId() {
    return "msg_" + UUID.randomUUID().toString().replace("-", "");
  }

  // ------------------------------------------------------------------ Canonical → 流式响应

  /** 建一个 SSE 写出器；{@code actualModel} 是本次真正被调用的模型 id（降级后要被客户端看到）。 */
  public static StreamWriter newStreamWriter(OutputStream out, String actualModel) {
    return new StreamWriter(out, actualModel);
  }

  /**
   * 规范事件 → Anthropic SSE 帧。**状态只有一件**：哪个块当前开着。
   *
   * <p>块 index 由 {@code nextIndex} 单调分配，文本 / 推理 / 工具共用同一套（客户端就是这么理解的）；
   * 任何新块开始前先把旧块 {@code content_block_stop} 掉，所以同一时刻最多一个块开着，
   * {@code Done} 里一次兜底关闭就够了。
   *
   * <p>写失败（客户端断开）不抛：标记 {@code aborted}，后续写入全部丢弃。
   */
  public static final class StreamWriter {
    private final OutputStream out;
    private final String actualModel;
    private boolean aborted;
    private boolean messageStarted;
    private boolean messageFinished;
    private String model;
    private String messageId;
    private int nextIndex;
    private int openIndex = -1;
    private String openType;
    /** 规范里的工具序号 → 输出里的块 index。 */
    private final Map<Integer, Integer> toolBlocks = new LinkedHashMap<>();

    StreamWriter(OutputStream out, String actualModel) {
      this.out = out;
      this.actualModel = actualModel;
    }

    /** 客户端是不是已经走了（控制器据此记 499 / aborted）。 */
    public boolean aborted() {
      return aborted;
    }

    public void write(Canonical.Event event) {
      if (event == null || aborted || messageFinished) return;
      switch (event) {
        case Canonical.Start s -> start(s);
        case Canonical.TextDelta d -> text(d);
        case Canonical.ReasoningDelta d -> reasoning(d);
        case Canonical.ToolStart s -> toolStart(s);
        case Canonical.ToolArgsDelta d -> toolArgs(d);
        case Canonical.ToolEnd d -> toolEnd(d);
        case Canonical.Done d -> done(d);
        case Canonical.Failed f -> failed(f);
      }
    }

    private void start(Canonical.Start s) {
      model = actualModel != null && !actualModel.isBlank() ? actualModel : s.model();
      ensureMessageStart();
    }

    private void text(Canonical.TextDelta d) {
      if (d.text() == null || d.text().isEmpty()) return;
      ensureMessageStart();
      Map<String, Object> block = new LinkedHashMap<>();
      block.put("type", "text");
      block.put("text", "");
      int index = openBlock("text", block);
      Map<String, Object> delta = new LinkedHashMap<>();
      delta.put("type", "text_delta");
      delta.put("text", d.text());
      blockDelta(index, delta);
    }

    private void reasoning(Canonical.ReasoningDelta d) {
      if (d.text() == null || d.text().isEmpty()) return;
      ensureMessageStart();
      Map<String, Object> block = new LinkedHashMap<>();
      block.put("type", "thinking");
      block.put("thinking", "");
      int index = openBlock("thinking", block);
      Map<String, Object> delta = new LinkedHashMap<>();
      delta.put("type", "thinking_delta");
      delta.put("thinking", d.text());
      blockDelta(index, delta);
    }

    private void toolStart(Canonical.ToolStart s) {
      ensureMessageStart();
      // 文本块还开着就先关掉：新块要有自己的 index，不能借旧块的
      closeOpen();
      Map<String, Object> block = new LinkedHashMap<>();
      block.put("type", "tool_use");
      block.put("id", s.id() == null ? "" : s.id());
      block.put("name", s.name() == null ? "" : s.name());
      block.put("input", Map.of());
      int index = nextIndex++;
      openIndex = index;
      openType = "tool_use";
      toolBlocks.put(s.index(), index);
      Map<String, Object> payload = new LinkedHashMap<>();
      payload.put("index", index);
      payload.put("content_block", block);
      sse("content_block_start", payload);
    }

    private void toolArgs(Canonical.ToolArgsDelta d) {
      if (d.fragment() == null || d.fragment().isEmpty()) return;
      ensureMessageStart();
      Integer index = toolBlocks.get(d.index());
      if (index == null) {
        // 没见过 ToolStart（上游只发片段）：补一个空块，至少片段有归属
        closeOpen();
        index = nextIndex++;
        openIndex = index;
        openType = "tool_use";
        toolBlocks.put(d.index(), index);
        Map<String, Object> block = new LinkedHashMap<>();
        block.put("type", "tool_use");
        block.put("id", "");
        block.put("name", "");
        block.put("input", Map.of());
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("index", index);
        payload.put("content_block", block);
        sse("content_block_start", payload);
      } else if (index != openIndex) {
        // 已关掉的块不能再追加（Anthropic 的 delta 只能落在当前开着的块上）
        log.debug("drop tool args for closed block #{}", index);
        return;
      }
      Map<String, Object> delta = new LinkedHashMap<>();
      delta.put("type", "input_json_delta");
      delta.put("partial_json", d.fragment());
      blockDelta(index, delta);
    }

    private void toolEnd(Canonical.ToolEnd e) {
      Integer index = toolBlocks.remove(e.index());
      if (index != null && index == openIndex) closeOpen();
    }

    private void done(Canonical.Done d) {
      ensureMessageStart();
      closeOpen(); // 兜底：没收到 ToolEnd 的工具块也在这里关掉
      Map<String, Object> delta = new LinkedHashMap<>();
      delta.put("stop_reason", stopReason(d.finishReason()));
      delta.put("stop_sequence", null);
      Map<String, Object> usage = new LinkedHashMap<>();
      usage.put("output_tokens", d.usage() == null ? 0 : d.usage().completionTokens());
      Map<String, Object> payload = new LinkedHashMap<>();
      payload.put("type", "message_delta");
      payload.put("delta", delta);
      payload.put("usage", usage);
      sse("message_delta", payload);
      Map<String, Object> stop = new LinkedHashMap<>();
      stop.put("type", "message_stop");
      sse("message_stop", stop);
      messageFinished = true;
    }

    private void failed(Canonical.Failed f) {
      Map<String, Object> error = new LinkedHashMap<>();
      error.put("type", "api_error");
      error.put("message", f.message() == null || f.message().isBlank() ? "upstream error" : f.message());
      Map<String, Object> payload = new LinkedHashMap<>();
      payload.put("type", "error");
      payload.put("error", error);
      sse("error", payload);
      messageFinished = true;
    }

    private void ensureMessageStart() {
      if (messageStarted) return;
      messageStarted = true;
      if (model == null || model.isBlank()) model = actualModel == null || actualModel.isBlank() ? "unknown" : actualModel;
      if (messageId == null) messageId = AnthropicCodec.messageId();
      Map<String, Object> usage = new LinkedHashMap<>();
      usage.put("input_tokens", 0);
      usage.put("output_tokens", 0);
      Map<String, Object> message = new LinkedHashMap<>();
      message.put("id", messageId);
      message.put("type", "message");
      message.put("role", "assistant");
      message.put("model", model);
      message.put("content", List.of());
      message.put("stop_reason", null);
      message.put("stop_sequence", null);
      message.put("usage", usage);
      Map<String, Object> payload = new LinkedHashMap<>();
      payload.put("type", "message_start");
      payload.put("message", message);
      sse("message_start", payload);
    }

    /** 拿同类型块的 index；类型不同就先关旧块、开新块。 */
    private int openBlock(String type, Map<String, Object> blockContent) {
      if (openIndex >= 0 && type.equals(openType)) return openIndex;
      closeOpen();
      int index = nextIndex++;
      openIndex = index;
      openType = type;
      Map<String, Object> payload = new LinkedHashMap<>();
      payload.put("index", index);
      payload.put("content_block", blockContent);
      sse("content_block_start", payload);
      return index;
    }

    private void closeOpen() {
      if (openIndex < 0) return;
      Map<String, Object> payload = new LinkedHashMap<>();
      payload.put("index", openIndex);
      sse("content_block_stop", payload);
      openIndex = -1;
      openType = null;
    }

    private void blockDelta(int index, Map<String, Object> delta) {
      Map<String, Object> payload = new LinkedHashMap<>();
      payload.put("index", index);
      payload.put("delta", delta);
      sse("content_block_delta", payload);
    }

    /** 一帧 = {@code event:} + {@code data:} + 空行，写完立刻 flush（客户端要逐字显示）。 */
    private void sse(String event, Object payload) {
      if (aborted) return;
      String frame = "event: " + event + "\ndata: " + Json.write(payload) + "\n\n";
      try {
        out.write(frame.getBytes(StandardCharsets.UTF_8));
        out.flush();
      } catch (IOException e) {
        // 客户端断开：停发，别把异常往上抛（上层还有台账要记）
        aborted = true;
        log.warn("anthropic stream write failed, client likely gone: {}", e.toString());
      }
    }
  }

  // ------------------------------------------------------------------ 小工具

  static String str(JsonNode node, String field) {
    if (node == null || !node.isObject()) return null;
    return text(node.get(field));
  }

  private static String text(JsonNode node) {
    if (node == null || node.isNull()) return null;
    return node.isString() ? node.asString() : node.toString();
  }

  private static Double dbl(JsonNode node, String field) {
    if (node == null || !node.isObject()) return null;
    JsonNode v = node.get(field);
    return v == null || !v.isNumber() ? null : v.asDouble();
  }

  private static boolean bool(JsonNode node) {
    return node != null && node.isBoolean() && node.asBoolean();
  }
}
