package io.github.kdouble.carpet.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.github.kdouble.carpet.store.entity.GatewayKey;
import io.github.kdouble.carpet.usage.RequestLogRepository;
import io.github.kdouble.carpet.usage.RequestLogRepository.SubjectUsage;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class QuotaGuardTest {

  private static GatewayKey key(Long tokenLimit, Double costLimit) {
    return new GatewayKey("gk_1", "测试", "hash", "hint", null, true, null, tokenLimit, costLimit,
        null, 0, 0);
  }

  @Test
  void noLimitsMeansPass() {
    RequestLogRepository logs = mock(RequestLogRepository.class);
    QuotaGuard guard = new QuotaGuard(logs);
    assertThat(guard.check(key(null, null))).isEmpty();
    assertThat(guard.check(null)).isEmpty();
  }

  @Test
  void underLimitsMeansPass() {
    RequestLogRepository logs = mock(RequestLogRepository.class);
    when(logs.usageSince(anyString(), anyLong())).thenReturn(new SubjectUsage(100, 0.5));
    QuotaGuard guard = new QuotaGuard(logs);
    assertThat(guard.check(key(1000L, 10d))).isEmpty();
  }

  @Test
  void tokenLimitExceededBlocks() {
    RequestLogRepository logs = mock(RequestLogRepository.class);
    when(logs.usageSince(anyString(), anyLong())).thenReturn(new SubjectUsage(1200, 0.5));
    QuotaGuard guard = new QuotaGuard(logs);
    Optional<QuotaGuard.Verdict> v = guard.check(key(1000L, null));
    assertThat(v).isPresent();
    assertThat(v.get().kind()).isEqualTo("daily_token_limit_exceeded");
    assertThat(v.get().usedTokens()).isEqualTo(1200);
  }

  @Test
  void costLimitExceededBlocks() {
    RequestLogRepository logs = mock(RequestLogRepository.class);
    when(logs.usageSince(anyString(), anyLong())).thenReturn(new SubjectUsage(100, 1.5));
    QuotaGuard guard = new QuotaGuard(logs);
    Optional<QuotaGuard.Verdict> v = guard.check(key(null, 1.0));
    assertThat(v).isPresent();
    assertThat(v.get().kind()).isEqualTo("daily_cost_limit_exceeded");
  }

  @Test
  void exactlyAtLimitBlocks() {
    // 用量 == 上限也算超：那笔「刚好用完」的请求之后，下一笔就该被拦
    RequestLogRepository logs = mock(RequestLogRepository.class);
    when(logs.usageSince(anyString(), anyLong())).thenReturn(new SubjectUsage(1000, 0.0));
    QuotaGuard guard = new QuotaGuard(logs);
    Optional<QuotaGuard.Verdict> v = guard.check(key(1000L, null));
    assertThat(v).isPresent();
  }

  @Test
  void usageIsCachedPerSubject() {
    RequestLogRepository logs = mock(RequestLogRepository.class);
    when(logs.usageSince(anyString(), anyLong())).thenReturn(new SubjectUsage(5, 0.1));
    QuotaGuard guard = new QuotaGuard(logs);
    guard.check(key(1000L, null));
    guard.check(key(1000L, null));
    guard.check(key(1000L, null));
    // 5 秒缓存：同一个 subject 三次只查一次库
    org.mockito.Mockito.verify(logs, org.mockito.Mockito.times(1)).usageSince(anyString(), anyLong());
  }
}
