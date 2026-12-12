package io.github.kdouble.carpet.protocol;

import io.github.kdouble.carpet.router.CandidatePlanner;
import io.github.kdouble.carpet.router.RouterService;
import io.github.kdouble.carpet.router.StickyRouter;
import jakarta.servlet.http.HttpServletResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 新协议入口（Responses / Anthropic Messages）的统一转发引擎。
 *
 * <p><b>这是 P4 最重要的约束</b>：所有入口必须走同一个 {@link RouterService}——选路、故障转移、
 * 粘性、健康状态、降级链全部与协议无关。所以这里做的事只有三件：
 * <ol>
 *   <li>把规范请求编成上游认的 chat 请求体；</li>
 *   <li>交给 {@code RouterService}（和 {@code /v1/chat/completions} 一模一样那条路）；</li>
 *   <li>把结果丢回去，由入口适配器翻成自己协议的样子。</li>
 * </ol>
 *
 * <p>注意第 2 步用的是**原始请求体**：模型名由 RouterService 按候选逐个改写，
 * 所以就算降级到别的模型，这里也不需要重新编码。
 */
@Component
public class ProtocolGateway {
  private static final Logger log = LoggerFactory.getLogger(ProtocolGateway.class);

  private final CandidatePlanner planner;
  private final RouterService router;

  public ProtocolGateway(CandidatePlanner planner, RouterService router) {
    this.planner = planner;
    this.router = router;
  }

  /**
   * 一次转发的全部产出。
   * <p>{@code outcome == null} 表示候选链压根是空的（闸门挡掉了），调用方要回自己的 503 错误体。
   */
  public record Relay(CandidatePlanner.Plan plan, RouterService.Outcome outcome, boolean fallback,
                      String fallbackReason) {

    public boolean noCandidate() {
      return outcome == null;
    }
  }

  public Relay send(String traceId, String subject, String user, String requestedModel, Canonical.Req req) {
    byte[] chatBody = ChatCodec.toUpstreamBody(req, requestedModel);
    CandidatePlanner.Plan plan = planner.plan(requestedModel);
    log.info("[{}] {} -> {} ({} candidate{}) protocol-req stream={}", traceId, subject, plan.requested(),
        plan.candidates().size(), plan.candidates().size() == 1 ? "" : "s", req.stream());
    if (plan.candidates().isEmpty()) {
      return new Relay(plan, null, false, null);
    }
    String sessionId = StickyRouter.sessionId(subject, user, chatBody);
    RouterService.Outcome out = router.chat(traceId, sessionId, plan.requested(), plan.candidates(), chatBody,
        req.stream());
    String actual = out.model() == null ? null : out.model().id();
    String first = plan.candidates().get(0).model().id();
    boolean fallback = actual != null && !actual.equals(first);
    return new Relay(plan, out, fallback, fallback ? fallbackReason(out.failures(), actual) : null);
  }

  /** 降级可见性三件套（与 chat 入口一致，客户端据此判断「你以为的模型」和「实际用的模型」是否同一个）。 */
  public static void applyFallbackHeaders(HttpServletResponse res, Relay relay) {
    if (!relay.fallback()) return;
    res.setHeader("X-Fallback", "1");
    res.setHeader("X-Fallback-Reason", relay.fallbackReason());
    res.setHeader("X-Fallback-Chain", fallbackChain(relay));
  }

  private static String fallbackChain(Relay relay) {
    List<String> chain = new ArrayList<>();
    RouterService.Outcome out = relay.outcome();
    String actual = out == null || out.model() == null ? "" : out.model().id();
    for (RouterService.Candidate c : relay.plan().candidates()) {
      String id = c.model().id();
      if (id.equals(actual)) break;
      if (!chain.contains(id)) chain.add(id);
    }
    for (RouterService.Failure f : out == null ? List.<RouterService.Failure>of() : out.failures()) {
      if (!f.modelId().equals(actual) && !chain.contains(f.modelId())) chain.add(f.modelId());
    }
    chain.add(actual);
    return String.join(" > ", chain);
  }

  public static String fallbackReason(List<RouterService.Failure> failures, String actualModelId) {
    return failures.stream()
        .filter(f -> !f.modelId().equals(actualModelId))
        .map(f -> f.failureClass().name().toLowerCase(Locale.ROOT))
        .findFirst()
        .orElse("model_unavailable");
  }

  /** 候选链全灭时的失败码（取最后一个失败分类）。 */
  public static String failureCode(RouterService.Outcome out) {
    List<RouterService.Failure> failures = out.failures();
    return failures.isEmpty() ? "upstream_error"
        : failures.get(failures.size() - 1).failureClass().name().toLowerCase(Locale.ROOT);
  }

  /** 候选链是空的：把每个成员为什么不行摊开（不要回一个含糊的 "model not found"）。 */
  public static Map<String, Object> noCandidateError(CandidatePlanner.Plan plan) {
    List<Map<String, Object>> details = new ArrayList<>();
    for (CandidatePlanner.Skip skip : plan.skips()) {
      details.add(Map.of("model", skip.modelId(), "reason", skip.reason()));
    }
    return Map.of("message", "No usable candidate for '" + plan.requested() + "'",
        "code", "no_usable_candidate", "type", "server_error", "details", details);
  }
}
