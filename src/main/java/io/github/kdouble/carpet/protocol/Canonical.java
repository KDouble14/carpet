package io.github.kdouble.carpet.protocol;

import io.github.kdouble.carpet.usage.Usage;
import java.util.List;

/**
 * 统一内部模型：三种协议（OpenAI Chat Completions / Responses / Anthropic Messages）都先翻译成这里的东西，
 * 再翻译成目标协议。
 *
 * <p>为什么要有这一层：3 个协议两两互转要写 6 条路，加第 4 个就变 12 条（见 docs/PLAN.md D13）。
 * 走「协议 → 内部模型 → 协议」以后，每个协议只需要两个适配器：入口（它的请求 → 这里；这里的事件流 → 它的流）
 * 和出口（这里 → 它的请求；它的响应 → 这里）。3 个协议 = 6 个适配器，加协议只加 2 个。
 *
 * <p>几条刻意的设计：
 * <ul>
 *   <li><b>块类型只覆盖能无损表达的部分</b>：文本、图片、工具调用、工具结果、推理。遇到三种协议都没有对应物的
 *       字段（比如加密的 reasoning 内容）就地丢弃并记日志——这是 PLAN 说的「该丢的丢」。</li>
 *   <li><b>工具参数一律是原始 JSON 字符串</b>：流式里它本来就是被切片拼出来的，可能不合法，
 *       不做解析、不做美化，原样搬运。</li>
 *   <li><b>流事件是 sealed</b>：新增块类型时编译器会逼着每个适配器补 case，不会漏。</li>
 * </ul>
 */
public final class Canonical {

  private Canonical() {}

  /** 内容块。 */
  public sealed interface Block permits Text, Image, ToolCall, ToolResult, Reasoning {}

  /** 纯文本。 */
  public record Text(String text) implements Block {}

  /** 图片：{@code url} 可以是 {@code data:image/png;base64,...} 或 http(s) 链接。 */
  public record Image(String mediaType, String url) implements Block {}

  /** 模型发起的工具调用。{@code argumentsJson} 是原始字符串，可能是空串或半截 JSON。 */
  public record ToolCall(String id, String name, String argumentsJson) implements Block {}

  /** 工具执行结果。 */
  public record ToolResult(String toolCallId, String content, boolean error) implements Block {}

  /** 推理过程（DeepSeek 的 reasoning_content / Responses 的 reasoning / Anthropic 的 thinking）。 */
  public record Reasoning(String text) implements Block {}

  /** 一条消息。{@code role} 取 {@code system} / {@code user} / {@code assistant} / {@code tool}。 */
  public record Msg(String role, List<Block> blocks) {
    public static Msg text(String role, String text) {
      return new Msg(role, List.of(new Text(text == null ? "" : text)));
    }
  }

  /** 工具声明。{@code parametersJson} 是 JSON Schema 的原始字符串。 */
  public record Tool(String name, String description, String parametersJson) {}

  /** 一次请求。 */
  public record Req(List<String> system, List<Msg> messages, List<Tool> tools, String toolChoice,
                    Integer maxTokens, Double temperature, Double topP, List<String> stop, boolean stream) {

    public Req {
      system = system == null ? List.of() : List.copyOf(system);
      messages = messages == null ? List.of() : List.copyOf(messages);
      tools = tools == null ? List.of() : List.copyOf(tools);
      stop = stop == null ? List.of() : List.copyOf(stop);
    }
  }

  /** 非流式结果。 */
  public record Res(List<Block> blocks, String finishReason, Usage usage) {
    public Res {
      blocks = blocks == null ? List.of() : List.copyOf(blocks);
    }

    /** 把所有文本块拼起来（很多协议有「整段文本」的便利字段）。 */
    public String text() {
      StringBuilder sb = new StringBuilder();
      for (Block b : blocks) {
        if (b instanceof Text t) sb.append(t.text());
      }
      return sb.toString();
    }

    public List<Block> toolCalls() {
      return blocks.stream().filter(ToolCall.class::isInstance).toList();
    }
  }

  /** 流事件。 */
  public sealed interface Event permits Start, TextDelta, ReasoningDelta, ToolStart, ToolArgsDelta, ToolEnd, Done,
      Failed {}

  /** 流开始，带上游实际返回的模型名。 */
  public record Start(String model) implements Event {}

  /** 文本增量。 */
  public record TextDelta(String text) implements Event {}

  /** 推理增量。 */
  public record ReasoningDelta(String text) implements Event {}

  /** 一个工具调用开始（{@code id} / {@code name} 可能先到其一）。 */
  public record ToolStart(int index, String id, String name) implements Event {}

  /** 工具参数片段（**不是**合法 JSON，原样转发）。 */
  public record ToolArgsDelta(int index, String fragment) implements Event {}

  /** 一个工具调用结束。 */
  public record ToolEnd(int index) implements Event {}

  /** 流结束，带原因与用量。 */
  public record Done(String finishReason, Usage usage) implements Event {}

  /** 出错。 */
  public record Failed(String code, String message) implements Event {}
}
