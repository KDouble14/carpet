package io.github.kdouble.carpet.protocol;

import io.github.kdouble.carpet.store.entity.ModelRow;
import io.github.kdouble.carpet.store.entity.ProviderKey;
import io.github.kdouble.carpet.usage.PriceBook;
import io.github.kdouble.carpet.usage.RequestLogRow;
import io.github.kdouble.carpet.usage.Usage;
import io.github.kdouble.carpet.usage.UsageRecorder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 新协议入口的台账写入。
 *
 * <p>为什么独立成一个组件而不是照抄 chat 控制器里那段：P4 之后有四个入口，审计字段（含
 * {@code estimated} 标记与降级原因）必须**一字不差**地一致，否则三个入口的用量对不上账。
 */
@Component
public class GatewayRecorder {
  private static final Logger log = LoggerFactory.getLogger(GatewayRecorder.class);

  private final UsageRecorder usage;

  public GatewayRecorder(UsageRecorder usage) {
    this.usage = usage;
  }

  /** 台账失败绝不影响请求本身——统计是副产品。 */
  public void record(String traceId, String subject, String requested, ModelRow model, ProviderKey key,
                     int status, boolean stream, long startedAt, Usage u, boolean aborted, String errorCode,
                     String fallbackReason, Long ttftMs) {
    try {
      Usage usageValue = u == null ? Usage.EMPTY : u;
      usage.record(new RequestLogRow(null, startedAt, traceId, subject, requested,
          model == null ? null : model.id(), model == null ? null : model.providerId(),
          key == null ? null : key.id(), key == null ? null : key.hint(), status, stream,
          System.currentTimeMillis() - startedAt, ttftMs, usageValue.promptTokens(), usageValue.completionTokens(),
          usageValue.cachedTokens(), usageValue.reasoningTokens(), usageValue.totalTokens(), usageValue.estimated(),
          PriceBook.cost(model, usageValue), fallbackReason, errorCode, aborted));
    } catch (RuntimeException e) {
      log.warn("[{}] failed to enqueue usage row: {}", traceId, e.toString());
    }
  }
}
