package io.github.kdouble.carpet.protocol;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.function.Consumer;

/**
 * 把上游的 chat SSE 流读成规范事件流。
 *
 * <p>入口适配器（Responses / Anthropic）不需要自己解析 SSE：它们只要把规范事件翻成自己协议的帧。
 * 这样「怎么读上游」只有一份实现，两个入口不会各自踩一遍半截 JSON、[DONE]、EOF 的坑。
 */
public final class ChatSsePump {

  private ChatSsePump() {}

  /**
   * 读完整条流，边读边把事件交给 {@code sink}。顺序固定：先一个 {@link Canonical.Start}，
   * 中间若干增量，最后恰好一个 {@link Canonical.Done}（即使上游中途断了也会发，保证下游能收尾）。
   *
   * @return 是否正常收尾（false = 上游断了）
   */
  public static boolean pump(InputStream upstream, Consumer<Canonical.Event> sink) throws IOException {
    ChatCodec.StreamState state = ChatCodec.newStreamState();
    boolean startSent = false;
    boolean clean = false;
    ByteArrayOutputStream line = new ByteArrayOutputStream(512);
    byte[] buf = new byte[8192];
    try (upstream) {
      int n;
      while ((n = upstream.read(buf)) != -1) {
        for (int i = 0; i < n; i++) {
          line.write(buf[i]);
          if (buf[i] != '\n') continue;
          String text = line.toString(StandardCharsets.UTF_8);
          line.reset();
          String data = dataOf(text);
          if (data == null) continue;
          if (data.strip().equals("[DONE]")) {
            clean = true;
            continue;
          }
          List<Canonical.Event> events = state.feed(data);
          if (!startSent) {
            Canonical.Start start = state.takeStart();
            if (start != null) {
              sink.accept(start);
              startSent = true;
            }
          }
          for (Canonical.Event e : events) sink.accept(e);
        }
      }
    } catch (IOException e) {
      clean = false;
    }
    if (!startSent) sink.accept(new Canonical.Start(null));
    sink.accept(state.finishEvent());
    return clean;
  }

  /** 从一行 SSE 里抠出 {@code data:} 后面那段；不是数据行就返回 null。 */
  private static String dataOf(String line) {
    if (line == null) return null;
    String t = line.strip();
    if (!t.startsWith("data:")) return null;
    String data = t.substring(5).strip();
    return data.isEmpty() ? null : data;
  }
}
