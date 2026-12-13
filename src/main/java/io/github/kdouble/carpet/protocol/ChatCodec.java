package io.github.kdouble.carpet.protocol;

import io.github.kdouble.carpet.common.Json;
import io.github.kdouble.carpet.usage.Usage;
import io.github.kdouble.carpet.usage.UsageExtractor;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.JsonNode;

/**
 * OpenAI Chat Completions 编解码器（出口方向为主）。
 *
 * <p>两个方向：
 * <ul>
 *   <li><b>编码</b>：{@link Canonical.Req} → 上游认的 chat 请求体（模型名由调用方给，因为上游只认裸名字）；</li>
 *   <li><b>解码</b>：上游的 JSON 响应 / SSE 片段 → {@link Canonical.Res} / {@link Canonical.Event}。</li>
 * </ul>
 *
 * <p>注意：P0–P3 的「chat 进、chat 出」仍然走**字节透传**（见 ChatCompletionsController），
 * 不经过这里——那样上游返回的、我们不认识的字段一个都不会丢。这里只服务跨协议场景
 * （Responses / Anthropic 入口，或 provider 配成 anthropic-messages 的出口）。
 */
public final class ChatCodec {

  private ChatCodec() {}

  /** 规范请求 → 上游 chat 请求体。 */
  public static byte[] toUpstreamBody(Canonical.Req req, String upstreamModel) {
    Map<String, Object> root = new LinkedHashMap<>();
    root.put("model", upstreamModel);
    root.put("messages", encodeMessages(req));
    if (!req.tools().isEmpty()) {
      List<Object> tools = new ArrayList<>();
      for (Canonical.Tool t : req.tools()) {
        Map<String, Object> fn = new LinkedHashMap<>();
        fn.put("name", t.name());
        if (t.description() != null && !t.description().isBlank()) fn.put("description", t.description());
        fn.put("parameters", parseOrEmptyObject(t.parametersJson()));
        Map<String, Object> one = new LinkedHashMap<>();
        one.put("type", "function");
        one.put("function", fn);
        tools.add(one);
      }
      root.put("tools", tools);
      Object choice = encodeToolChoice(req.toolChoice());
      if (choice != null) root.put("tool_choice", choice);
    }
    if (req.maxTokens() != null) root.put("max_tokens", req.maxTokens());
    if (req.temperature() != null) root.put("temperature", req.temperature());
    if (req.topP() != null) root.put("top_p", req.topP());
    if (!req.stop().isEmpty()) root.put("stop", req.stop());
    if (req.stream()) root.put("stream", true);
    byte[] body = Json.write(root).getBytes(StandardCharsets.UTF_8);
    return req.stream() ? Json.withStreamUsage(body) : body;
  }

  /** {@code auto} / {@code none} / {@code required} / {@code tool:名字}。 */
  static Object encodeToolChoice(String canonicalChoice) {
    if (canonicalChoice == null || canonicalChoice.isBlank()) return null;
    if (canonicalChoice.startsWith("tool:")) {
      Map<String, Object> fn = new LinkedHashMap<>();
      fn.put("name", canonicalChoice.substring(5));
      Map<String, Object> one = new LinkedHashMap<>();
      one.put("type", "function");
      one.put("function", fn);
      return one;
    }
    return canonicalChoice;
  }

  /** 规范消息 → chat 的 messages 数组。 */
  private static List<Object> encodeMessages(Canonical.Req req) {
    List<Object> out = new ArrayList<>();
    if (!req.system().isEmpty()) {
      Map<String, Object> sys = new LinkedHashMap<>();
      sys.put("role", "system");
      sys.put("content", String.join("\n\n", req.system()));
      out.add(sys);
    }
    // 协议翻译可能拆出多条连续 assistant（reasoning 条目 + function_call 条目），
    // 但 DeepSeek 等上游要求一轮只有一条 assistant 消息——先合并
    for (Canonical.Msg msg : mergeAssistantRuns(req.messages())) {
      if ("tool".equals(msg.role())) {
        // chat 协议里工具结果必须是独立的 role=tool 消息，一条一个
        for (Canonical.Block b : msg.blocks()) {
          if (!(b instanceof Canonical.ToolResult tr)) continue;
          Map<String, Object> one = new LinkedHashMap<>();
          one.put("role", "tool");
          one.put("tool_call_id", tr.toolCallId());
          one.put("content", tr.content() == null ? "" : tr.content());
          out.add(one);
        }
        continue;
      }
      Map<String, Object> one = new LinkedHashMap<>();
      one.put("role", msg.role());
      List<Object> toolCalls = new ArrayList<>();
      StringBuilder flat = new StringBuilder();
      StringBuilder reasoning = new StringBuilder();
      List<Object> parts = new ArrayList<>();
      boolean hasImage = false;
      for (Canonical.Block b : msg.blocks()) {
        if (b instanceof Canonical.Text t) {
          flat.append(t.text());
          Map<String, Object> part = new LinkedHashMap<>();
          part.put("type", "text");
          part.put("text", t.text());
          parts.add(part);
        } else if (b instanceof Canonical.Image img) {
          hasImage = true;
          Map<String, Object> url = new LinkedHashMap<>();
          url.put("url", dataUrl(img));
          Map<String, Object> part = new LinkedHashMap<>();
          part.put("type", "image_url");
          part.put("image_url", url);
          parts.add(part);
        } else if (b instanceof Canonical.Reasoning r) {
          // DeepSeek 的思考模式：上一轮 assistant 消息里的 reasoning_content 必须带回去，
          // 否则上游报 400「The reasoning_content in the thinking mode must be passed back」
          if (r.text() != null) reasoning.append(r.text());
        } else if (b instanceof Canonical.ToolCall call) {
          Map<String, Object> fn = new LinkedHashMap<>();
          fn.put("name", call.name());
          fn.put("arguments", call.argumentsJson() == null ? "{}" : call.argumentsJson());
          Map<String, Object> tc = new LinkedHashMap<>();
          tc.put("id", call.id());
          tc.put("type", "function");
          tc.put("function", fn);
          toolCalls.add(tc);
        }
      }
      if (reasoning.length() > 0 && "assistant".equals(msg.role())) {
        one.put("reasoning_content", reasoning.toString());
      }
      one.put("content", hasImage ? parts : (flat.length() == 0 && !toolCalls.isEmpty() ? null : flat.toString()));
      if (!toolCalls.isEmpty()) one.put("tool_calls", toolCalls);
      out.add(one);
    }
    return out;
  }

  /** 把连续的 assistant 消息合成一条（reasoning_content 和 tool_calls 必须在同一条消息里，DeepSeek 的要求）。 */
  static List<Canonical.Msg> mergeAssistantRuns(List<Canonical.Msg> messages) {
    List<Canonical.Msg> out = new ArrayList<>();
    for (Canonical.Msg msg : messages) {
      if (!out.isEmpty() && "assistant".equals(msg.role()) && "assistant".equals(out.getLast().role())) {
        Canonical.Msg prev = out.removeLast();
        List<Canonical.Block> blocks = new ArrayList<>(prev.blocks());
        blocks.addAll(msg.blocks());
        out.add(new Canonical.Msg("assistant", blocks));
      } else {
        out.add(msg);
      }
    }
    return out;
  }

  private static String dataUrl(Canonical.Image img) {
    String url = img.url() == null ? "" : img.url();
    if (url.startsWith("data:") || url.startsWith("http://") || url.startsWith("https://")) return url;
    String media = img.mediaType() == null || img.mediaType().isBlank() ? "image/png" : img.mediaType();
    return "data:" + media + ";base64," + url;
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> parseOrEmptyObject(String json) {
    if (json == null || json.isBlank()) return Map.of("type", "object", "properties", Map.of());
    try {
      JsonNode node = Json.readTree(json);
      if (node != null && node.isObject()) {
        return Json.read(json, Map.class);
      }
    } catch (RuntimeException ignored) {
      // 参数 Schema 坏了也别把请求卡死，退回「空对象」Schema
    }
    return Map.of("type", "object", "properties", Map.of());
  }

  /** 上游非流式响应 → 规范结果。 */
  public static Canonical.Res parseResponseBody(byte[] body) {
    JsonNode root = Json.readTree(new String(body, StandardCharsets.UTF_8));
    List<Canonical.Block> blocks = new ArrayList<>();
    JsonNode choices = root.get("choices");
    String finish = "stop";
    if (choices != null && choices.isArray() && !choices.isEmpty()) {
      JsonNode choice = choices.get(0);
      JsonNode reason = choice.get("finish_reason");
      if (reason != null && reason.isString()) finish = normalizeFinish(reason.asString());
      JsonNode message = choice.get("message");
      if (message != null) {
        String reasoning = text(message.get("reasoning_content"));
        if (reasoning != null && !reasoning.isEmpty()) blocks.add(new Canonical.Reasoning(reasoning));
        JsonNode content = message.get("content");
        if (content != null && content.isString() && !content.asString().isEmpty()) {
          blocks.add(new Canonical.Text(content.asString()));
        } else if (content != null && content.isArray()) {
          for (JsonNode part : content) {
            String t = text(part.get("text"));
            if (t != null && !t.isEmpty()) blocks.add(new Canonical.Text(t));
          }
        }
        JsonNode calls = message.get("tool_calls");
        if (calls != null && calls.isArray()) {
          for (JsonNode call : calls) {
            JsonNode fn = call.get("function");
            blocks.add(new Canonical.ToolCall(text(call.get("id")), fn == null ? "" : text(fn.get("name")),
                fn == null ? "{}" : text(fn.get("arguments"))));
          }
        }
      }
    }
    Usage usage = UsageExtractor.fromNode(root.get("usage"));
    return new Canonical.Res(blocks, finish, usage == null ? Usage.EMPTY.asEstimated() : usage);
  }

  static String normalizeFinish(String raw) {
    return switch (raw) {
      case "tool_calls", "function_call" -> "tool_use";
      case "length", "max_tokens" -> "length";
      case "content_filter" -> "content_filter";
      default -> "stop";
    };
  }

  private static String text(JsonNode node) {
    return node == null || node.isNull() ? null : node.isString() ? node.asString() : node.toString();
  }

  /**
   * 流式解码的状态机：喂进去「data:」后面那一段 JSON，吐出来规范事件。
   * <p>为什么要有状态：工具调用的 {@code index} 只在第一次出现时带 id/name，后续只有 arguments 片段；
   * 而 finish_reason 和 usage 分别在不同的帧里到达，最后一个 Done 事件得等两样都到齐才能发。
   */
  public static final class StreamState {
    private final java.util.Set<Integer> started = new java.util.HashSet<>();
    private final java.util.concurrent.atomic.AtomicInteger synthesizedIndex =
        new java.util.concurrent.atomic.AtomicInteger();
    private String model;
    private String finishReason;
    private Usage usage;

    /** 第一次看到模型名时返回它（入口适配器用来发 Start）。 */
    public Canonical.Start takeStart() {
      return model == null ? null : new Canonical.Start(model);
    }

    public String finishReason() {
      return finishReason;
    }

    public Usage usage() {
      return usage;
    }

    /** 喂一段 {@code data:} 内容；返回这一帧产生的规范事件（可能为空）。 */
    public List<Canonical.Event> feed(String data) {
      if (data == null || data.isBlank()) return List.of();
      String trimmed = data.strip();
      if (trimmed.equals("[DONE]")) return List.of();
      if (!trimmed.startsWith("{")) return List.of();
      JsonNode chunk;
      try {
        chunk = Json.readTree(trimmed);
      } catch (RuntimeException e) {
        return List.of(); // 半截 JSON：不因为解码失败把流打断
      }
      if (model == null) {
        String m = text(chunk.get("model"));
        if (m != null && !m.isEmpty()) model = m;
      }
      Usage frameUsage = UsageExtractor.fromNode(chunk.get("usage"));
      if (frameUsage != null) usage = frameUsage;

      List<Canonical.Event> events = new ArrayList<>();
      JsonNode choices = chunk.get("choices");
      if (choices == null || !choices.isArray()) return events;
      for (JsonNode choice : choices) {
        JsonNode reason = choice.get("finish_reason");
        if (reason != null && reason.isString()) finishReason = normalizeFinish(reason.asString());
        JsonNode delta = choice.get("delta");
        if (delta == null) continue;

        String reasoning = text(delta.get("reasoning_content"));
        if (reasoning != null && !reasoning.isEmpty()) events.add(new Canonical.ReasoningDelta(reasoning));

        JsonNode content = delta.get("content");
        if (content != null && content.isString() && !content.asString().isEmpty()) {
          events.add(new Canonical.TextDelta(content.asString()));
        } else if (content != null && content.isArray()) {
          for (JsonNode part : content) {
            String t = text(part.get("text"));
            if (t != null && !t.isEmpty()) events.add(new Canonical.TextDelta(t));
          }
        }

        JsonNode calls = delta.get("tool_calls");
        if (calls != null && calls.isArray()) {
          for (JsonNode call : calls) {
            int index = call.get("index") != null && call.get("index").isNumber()
                ? call.get("index").asInt() : synthesizedIndex.getAndIncrement();
            JsonNode fn = call.get("function");
            String id = text(call.get("id"));
            String name = fn == null ? null : text(fn.get("name"));
            if (!started.contains(index)) {
              started.add(index);
              events.add(new Canonical.ToolStart(index, id, name));
            }
            String args = fn == null ? null : text(fn.get("arguments"));
            if (args != null && !args.isEmpty()) events.add(new Canonical.ToolArgsDelta(index, args));
          }
        }
      }
      return events;
    }

    /** 流结束时（收到 [DONE] 或读到 EOF）发的事件。 */
    public Canonical.Event finishEvent() {
      String reason = finishReason == null ? "stop" : finishReason;
      Usage u = usage == null ? Usage.EMPTY.asEstimated() : usage;
      return new Canonical.Done(reason, u);
    }
  }

  public static StreamState newStreamState() {
    return new StreamState();
  }
}
