package io.github.kdouble.carpet.usage;

import jakarta.annotation.PreDestroy;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 台账写入器：进内存队列，定时批量落库（PLAN §6.2 的「异步批量写入」）。
 * <p>为什么不在请求线程里直接写库：SQLite 每次事务提交都要 fsync，200 并发时这会把响应时间拖垮；
 * 而台账**不是**业务主数据，晚 1 秒落库完全可接受。代价是进程被强杀（kill -9 / 断电）会丢最后一批，
 * 优雅停机（Ctrl-C、Spring 关闭）会 {@link #drain()} 干净。
 */
@Component
public class UsageRecorder {
  private static final Logger log = LoggerFactory.getLogger(UsageRecorder.class);
  private static final int FLUSH_AT = 200;
  private static final int MAX_BATCH = 500;

  private final ConcurrentLinkedQueue<RequestLogRow> queue = new ConcurrentLinkedQueue<>();
  private final AtomicInteger pending = new AtomicInteger();
  private final RequestLogRepository repository;

  public UsageRecorder(RequestLogRepository repository) {
    this.repository = repository;
  }

  public void record(RequestLogRow row) {
    if (row == null) return;
    queue.add(row);
    if (pending.incrementAndGet() >= FLUSH_AT) flush();
  }

  /** 定时落库；队列空的时候直接返回，不做无意义的轮询开销。 */
  @Scheduled(fixedDelay = 1000L, initialDelay = 1000L)
  public void flush() {
    List<RequestLogRow> batch = new ArrayList<>();
    RequestLogRow row;
    while (batch.size() < MAX_BATCH && (row = queue.poll()) != null) {
      pending.decrementAndGet();
      batch.add(row);
    }
    if (batch.isEmpty()) return;
    try {
      repository.insertBatch(batch);
      log.debug("flushed {} request_log rows", batch.size());
    } catch (RuntimeException e) {
      // 落库失败不能把请求也搞坏：记下来，把这些行放回队列下次再试
      log.error("failed to flush {} request_log rows, will retry: {}", batch.size(), e.toString());
      queue.addAll(batch);
      pending.addAndGet(batch.size());
    }
  }

  /** 优雅停机时把队列清空（PLAN P3 验收 5）。 */
  @PreDestroy
  public void drain() {
    int rounds = 0;
    while ((!queue.isEmpty() || pending.get() > 0) && rounds++ < 100) {
      flush();
    }
    if (!queue.isEmpty()) {
      log.warn("{} request_log rows still queued at shutdown", queue.size());
    } else {
      log.info("request_log queue drained");
    }
  }

  public int pending() {
    return pending.get();
  }
}
