package io.github.kdouble.carpet.router;

import io.github.kdouble.carpet.common.ApiException;
import io.github.kdouble.carpet.common.Json;
import io.github.kdouble.carpet.provider.ProviderClient;
import io.github.kdouble.carpet.provider.UpstreamResponse;
import io.github.kdouble.carpet.store.entity.ModelRow;
import io.github.kdouble.carpet.store.entity.Provider;
import io.github.kdouble.carpet.store.entity.ProviderKey;
import io.github.kdouble.carpet.store.repository.ModelRepository;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import io.github.kdouble.carpet.activity.ActivityTracker;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 路由核心（PLAN §4.3 分流决策表）。**所有入口都必须走这里**，不许出现第二套路由逻辑。
 * <pre>
 * for candidate in 候选链:                       # 单模型 = 1 个候选；路由组 = 多个
 *     for key in 该 provider 的可用 Key:
 *         result = call(candidate, key)
 *         SUCCESS          -> 返回
 *         CREDENTIAL/QUOTA -> 禁用这把 Key，换下一把
 *         RATE_LIMIT       -> 降级 + 短冷却，换下一把
 *         UPSTREAM         -> 降级，换下一把
 *         MODEL_GONE       -> 标记该模型不可用，换下一个候选模型
 *         REQUEST / CONTEXT_OVERFLOW -> 原样回给客户端，**不重试、不换模型**
 * return 503 + 每个 Key / 每个候选的失败摘要
 * </pre>
 * <p>「不重试」那两类是硬约束：把坏请求重试一遍，会把池子里所有 Key 依次打到禁用，
 * 一次恶意或写错的请求就能让全站瘫痪。
 */
@Component
public class RouterService {
  private static final Logger log = LoggerFactory.getLogger(RouterService.class);
  private static final int ERROR_BODY_LIMIT = 64 * 1024;

  public record Candidate(ModelRow model, Provider provider) {}

  /** 一次失败的记录，用于「全灭」时向客户端交代每个 Key 各自怎么挂的。 */
  public record Failure(String modelId, int keyIndex, String keyHint, FailureClass failureClass, int status,
                        String reason) {}

  /**
   * 路由结果，三种形态：
   * <ul>
   *   <li>流式成功：{@code upstream} 有值、{@code body} 为 null，调用方从 {@code upstream.body()} 搬字节</li>
   *   <li>缓冲成功或终态错误：{@code body} 有值（状态见 {@code upstream.status()}）</li>
   *   <li>全灭：{@code exhausted()} 为 true，调用方据此回 503 + {@code failures}</li>
   * </ul>
   */
  public record Outcome(UpstreamResponse upstream, byte[] body, ModelRow model, ProviderKey key, int keyIndex,
                        List<Failure> failures) {
    public boolean exhausted() {
      return upstream == null && body == null;
    }

    public int status() {
      return upstream == null ? 503 : upstream.status();
    }
  }

  private final KeySelector keySelector;
  private final KeyHealthService keyHealth;
  private final StickyRouter sticky;
  private final FailureClassifier classifier;
  private final ProviderClient providerClient;
  private final ModelRepository models;
  /** 可选：给管理台画流向动画用（内存里的在途状态），不在也不影响路由。 */
  private final ActivityTracker activity;

  public RouterService(KeySelector keySelector, KeyHealthService keyHealth, StickyRouter sticky,
                       FailureClassifier classifier, ProviderClient providerClient, ModelRepository models,
                       ActivityTracker activity) {
    this.keySelector = keySelector;
    this.keyHealth = keyHealth;
    this.sticky = sticky;
    this.classifier = classifier;
    this.providerClient = providerClient;
    this.models = models;
    this.activity = activity;
  }

  public Outcome chat(String traceId, String sessionId, String requestedModel, List<Candidate> chain,
                      byte[] body, boolean stream) {
    List<Failure> failures = new ArrayList<>();
    ModelRow firstModel = chain.isEmpty() ? null : chain.get(0).model();
    // 终态（MODEL_GONE）时留给客户端的最后一个上游响应：候选链走完还没有下一次机会，就把它交回去
    UpstreamResponse terminal = null;
    byte[] terminalBody = null;
    ModelRow terminalModel = null;
    ProviderKey terminalKey = null;
    int terminalIndex = 0;

    for (int c = 0; c < chain.size(); c++) {
      Candidate candidate = chain.get(c);
      ModelRow model = candidate.model();
      Provider provider = candidate.provider();
      Map<String, FailureClass> remap = FailureClassifier.parseRemap(provider.errorRemap());
      byte[] upstreamBody = Json.withModel(body, model.modelId());
      // P3 计量：让上游在流式响应的最后一帧带上 usage，否则流式请求永远只能估算
      if (stream) upstreamBody = Json.withStreamUsage(upstreamBody);
      if (!model.modelId().equals(requestedModel)) {
        log.debug("[{}] upstream model name: {} -> {}", traceId, requestedModel, model.modelId());
      }

      Set<String> tried = new HashSet<>();
      boolean nextCandidate = false;
      boolean sawModelGone = false;
      boolean gonePermanent = false;
      int index = 0;
      while (!nextCandidate) {
        KeySelector.Selected selected = keySelector.pick(provider.id(), sessionId, tried);
        if (selected == null) break;
        ProviderKey key = selected.key();
        index++;
        tried.add(key.id());

        UpstreamResponse up;
        try {
          // 管理台流向动画：此刻这条请求压在这把 Key 上、方向是「往外发」
          activity.attempt(traceId, null, requestedModel, provider.id(), key.id(), key.name(), key.hint(),
              model.id());
          up = providerClient.chat(provider.baseUrl(), selected.secret(), upstreamBody, stream);
        } catch (ApiException e) {
          // 连不上 / 读超时：归 UPSTREAM，换下一把 Key 再试（这类失败通常与 Key 无关，但换一个出口经常就好了）
          keyHealth.failure(key, FailureClass.UPSTREAM);
          sticky.forgetKey(key.id());
          failures.add(new Failure(model.id(), index, key.hint(), FailureClass.UPSTREAM, 502, safeMessage(e)));
          log.warn("[{}] key#{} UPSTREAM -> degraded ({}), trying next", traceId, index, safeMessage(e));
          continue;
        } finally {
          keySelector.releaseProbe(key.id());
        }

        // ---------- 成功 ----------
        if (up.status() >= 200 && up.status() < 300) {
          keyHealth.success(key);
          sticky.bind(sessionId, key.id());
          activity.respond(traceId); // 上游回话了，动画方向反过来
          log.info("[{}] key#{} ok ({}) {}{}", traceId, index, key.hint(), model.id(),
              c > 0 ? " [fallback #" + (c + 1) + "]" : "");
          return new Outcome(up, null, model, key, index, failures);
        }

        // ---------- 失败：分类 ----------
        byte[] err = readErrorBody(up.body());
        FailureClass cls = classifier.classify(up.status(), err, remap);
        if (cls == null) cls = FailureClass.UPSTREAM;

        if (!cls.blamesKey() && cls != FailureClass.MODEL_GONE) {
          log.warn("[{}] upstream {} for {} -> {} (not retried on this model): {}", traceId, up.status(), model.id(),
              cls, preview(err));
          // REQUEST / CONTEXT_OVERFLOW：换模型也没用，直接回给客户端
          return new Outcome(new UpstreamResponse(up.status(), up.contentType(), null), err, model, key, index,
              failures);
        }

        if (cls == FailureClass.MODEL_GONE) {
          // new-api 系中转站：「No available channel for model X under group Y」说的是**这把 Key 的分组**
          // 没有该模型的渠道，换一把 Key 很可能就有——先把池子里其他 Key 都试完再判模型的死刑。
          boolean permanent = classifier.modelGonePermanently(up.status(), err);
          terminal = up;
          terminalBody = err;
          terminalModel = model;
          terminalKey = key;
          terminalIndex = index;
          failures.add(new Failure(model.id(), index, key.hint(), cls, up.status(), preview(err)));
          sawModelGone = true;
          gonePermanent = permanent;
          log.warn("[{}] upstream {} for {} -> MODEL_GONE on key#{} ({}); trying other keys before giving up",
              traceId, up.status(), model.id(), index, key.hint());
          continue; // 回到 key 循环：pick() 返回 null（池子试完）时自然退出
        }

        ProviderKey after = keyHealth.failure(key, cls);
        if (ProviderKey.DISABLED.equals(after.health())) sticky.forgetKey(key.id());
        failures.add(new Failure(model.id(), index, key.hint(), cls, up.status(), preview(err)));
        log.warn("[{}] key#{} {} -> {} ({})", traceId, index, cls,
            ProviderKey.DISABLED.equals(after.health()) ? "disabled" : "degraded", key.hint());
      }

      if (!nextCandidate) {
        log.warn("[{}] no usable key left for {} ({} failures so far)", traceId, model.id(), failures.size());
        // 池子里的 Key 全试完了还是 MODEL_GONE → 模型确实不在这个 Provider 上，可以判死刑了
        if (sawModelGone && gonePermanent) {
          models.setAvailable(model.id(), false, System.currentTimeMillis());
          log.warn("[{}] model {} marked unavailable (ALL keys said MODEL_GONE); moving to next candidate", traceId,
              model.id());
        }
      }
    }

    if (terminal != null) {
      return new Outcome(new UpstreamResponse(terminal.status(), terminal.contentType(), null), terminalBody,
          terminalModel, terminalKey, terminalIndex, failures);
    }
    return new Outcome(null, null, firstModel, null, 0, failures);
  }

  private static byte[] readErrorBody(InputStream in) {
    try (InputStream stream = in) {
      return stream.readNBytes(ERROR_BODY_LIMIT);
    } catch (IOException e) {
      return new byte[0];
    }
  }

  private static String safeMessage(ApiException e) {
    String m = e.getMessage();
    return m == null || m.isBlank() ? e.getClass().getSimpleName() : m;
  }

  static String preview(byte[] bytes) {
    if (bytes == null || bytes.length == 0) return "<empty>";
    String s = new String(bytes, StandardCharsets.UTF_8).replace('\n', ' ');
    return s.length() > 300 ? s.substring(0, 300) + "…" : s;
  }
}
