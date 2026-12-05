package io.github.kdouble.carpet.auth;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class AccessRulesTest {

  @Test
  void bearerParsing() {
    assertThat(AccessFilter.bearer("Bearer cp_abc")).isEqualTo("cp_abc");
    assertThat(AccessFilter.bearer("bearer   cp_abc  ")).isEqualTo("cp_abc");
    assertThat(AccessFilter.bearer("Bearer ")).isNull();
    assertThat(AccessFilter.bearer("Basic dXNlcjpwYXNz")).isNull();
    assertThat(AccessFilter.bearer(null)).isNull();
  }

  @Test
  void loopbackDetection() {
    assertThat(Loopback.isLoopbackAddress("127.0.0.1")).isTrue();
    assertThat(Loopback.isLoopbackAddress("::1")).isTrue();
    assertThat(Loopback.isLoopbackAddress("0:0:0:0:0:0:0:1")).isTrue();
    assertThat(Loopback.isLoopbackAddress("::ffff:127.0.0.1")).isTrue();
    assertThat(Loopback.isLoopbackAddress("192.168.1.20")).isFalse();
    assertThat(Loopback.isLoopbackAddress("10.0.0.5")).isFalse();
    assertThat(Loopback.isLoopbackAddress(null)).isFalse();
  }

  @Test
  void hostHeaderMustBeLoopback() {
    assertThat(Loopback.isLocalHostHeader("127.0.0.1:8787")).isTrue();
    assertThat(Loopback.isLocalHostHeader("localhost:8787")).isTrue();
    assertThat(Loopback.isLocalHostHeader("[::1]:8787")).isTrue();
    assertThat(Loopback.isLocalHostHeader("evil.example.com:8787")).isFalse();
    assertThat(Loopback.isLocalHostHeader("192.168.1.5:8787")).isFalse();
    assertThat(Loopback.isLocalHostHeader(null)).isFalse();
  }
}
