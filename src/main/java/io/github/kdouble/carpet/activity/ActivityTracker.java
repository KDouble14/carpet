package io.github.kdouble.carpet.activity;

import java.util.ArrayList;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.stereotype.Component;

/**
 * 内存里的「现在正在发生什么」——给管理台的流向动画和最近请求列表用。
 *
 * <p>为什么不直接查台账：台账是异步批量落库的（最多晚 1 秒），画不出「此刻这条请求正卡在
 * 哪个 Key 上、是在去还是回」。所以这里只放内存，请求结束时顺手留一份最近记录。
 *
 * <p>三条约束：
 * <ol>
 *   <li><b>绝不影响请求</b>：所有方法都是非阻塞的内存操作，异常一律吞掉；</li>
 *   <li>只保留有限条目（在途不受限，但有过期兜底；已完成为环形缓冲）；</li>
 *   <li>读接口给出去的都是不可变快照，调用方拿到的不可能是活对象。</li>
 * </ol>
 */
@Component
public class ActivityTracker {

  /** 请求的两个方向，对应动画的水流方向。 */
  public enum Phase {
    /** 已经把请求发往上游，正等着（水往外流）。 */
    SENDING,
    /** 上游已经回话，正在把内容送回客户端（水往回、再流向用户）。 */
    RECEIVING
  }

  /** 在途请求快照。{@code model} 可能还没确定（还没选到 Key）。 */
  public record InFlight(String traceId, String subject, String requested, String providerId, String keyId,
                         String keyName, String keyHint, String model, String phase, long startedAt,
                         long elapsedMs) {}

  /** 已经结束的请求（最近 N 条，新的在前）。 */
  public record Finished(String traceId, String subject, String requested, String providerId, String keyName,
                         String keyHint, String model, int status, boolean ok, long latencyMs, long finishedAt,
                         String errorCode) {}

  /** 一次查询的完整结果。 */
  public record Snapshot(long now, List<InFlight> inFlight, List<Finished> recent) {}

  /** 在途请求最多留 5 分钟：正常请求不会这么久，超过基本是异常退出没来得及收尾。 */
  private static final long STALE_MS = 5 * 60_000L;
  private static final int RECENT_CAP = 50;

  private static final class Live {
    String subject;
    String requested;
    String providerId;
    String keyId;
    String keyName;
    String keyHint;
    String model;
    Phase phase = Phase.SENDING;
    final long startedAt;

    Live(long startedAt) {
      this.startedAt = startedAt;
    }
  }

  private final Map<String, Live> live = new ConcurrentHashMap<>();
  private final Deque<Finished> recent = new ArrayDeque<>();
  private final Object recentLock = new Object();

  /** 请求进入网关（还不知道会落到哪把 Key）。 */
  public void begin(String traceId, String subject, String requested) {
    if (traceId == null || traceId.isBlank()) return;
    try {
      Live entry = new Live(System.currentTimeMillis());
      entry.subject = subject;
      entry.requested = requested;
      entry.model = requested;
      live.put(traceId, entry);
    } catch (RuntimeException ignored) {
      // 观测数据，宁可丢也不能影响请求
    }
  }

  /** 选中了候选模型 + 一把 Key，请求即将发出。 */
  public void attempt(String traceId, String subject, String requested, String providerId, String keyId,
                      String keyName, String keyHint, String model) {
    if (traceId == null || traceId.isBlank()) return;
    try {
      Live entry = live.computeIfAbsent(traceId, id -> new Live(System.currentTimeMillis()));
      entry.subject = subject != null ? subject : entry.subject;
      entry.requested = requested != null ? requested : entry.requested;
      entry.providerId = providerId;
      entry.keyId = keyId;
      entry.keyName = keyName;
      entry.keyHint = keyHint;
      entry.model = model;
      entry.phase = Phase.SENDING;
    } catch (RuntimeException ignored) {
      // 同上
    }
  }

  /** 上游回话了，方向反过来（水往回走）。 */
  public void respond(String traceId) {
    Live entry = traceId == null ? null : live.get(traceId);
    if (entry != null) entry.phase = Phase.RECEIVING;
  }

  /** 请求结束（成功或失败都算）。 */
  public void finish(String traceId, int status) {
    if (traceId == null) return;
    try {
      Live entry = live.remove(traceId);
      long now = System.currentTimeMillis();
      Finished finished = new Finished(traceId, entry == null ? null : entry.subject,
          entry == null ? null : entry.requested, entry == null ? null : entry.providerId,
          entry == null ? null : entry.keyName, entry == null ? null : entry.keyHint,
          entry == null ? null : entry.model, status,
          status >= 200 && status < 400, entry == null ? 0 : now - entry.startedAt, now,
          status >= 400 ? "http_" + status : null);
      synchronized (recentLock) {
        recent.addFirst(finished);
        while (recent.size() > RECENT_CAP) recent.removeLast();
      }
    } catch (RuntimeException ignored) {
      // 同上
    }
  }

  /** 给管理台读的快照。 */
  public Snapshot snapshot(int recentLimit) {
    long now = System.currentTimeMillis();
    List<InFlight> current = new ArrayList<>();
    for (Map.Entry<String, Live> e : live.entrySet()) {
      Live v = e.getValue();
      long age = now - v.startedAt;
      if (age > STALE_MS) {
        live.remove(e.getKey(), v); // 异常退出留下的幽灵，顺手清掉
        continue;
      }
      current.add(new InFlight(e.getKey(), v.subject, v.requested, v.providerId, v.keyId, v.keyName, v.keyHint,
          v.model, v.phase.name(), v.startedAt, age));
    }
    // 新的在前，动画和列表都更好读
    current.sort((a, b) -> Long.compare(b.startedAt(), a.startedAt()));
    List<Finished> done = new ArrayList<>();
    synchronized (recentLock) {
      int limit = Math.max(0, recentLimit);
      int i = 0;
      for (Finished f : recent) {
        if (i++ >= limit) break;
        done.add(f);
      }
    }
    return new Snapshot(now, List.copyOf(current), List.copyOf(done));
  }
}
