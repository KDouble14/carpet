package io.github.kdouble.carpet.store.crypto;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class TokenHashTest {

  @Test
  void sha256KnownVector() {
    // NIST 的标准向量：sha256("abc")
    assertThat(TokenHash.sha256Hex("abc"))
        .isEqualTo("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad");
  }

  @Test
  void gatewayTokenShape() {
    String t = TokenHash.randomToken("cp");
    assertThat(t).startsWith("cp_").hasSize(35); // 3 + 32 个 URL 安全字符
    assertThat(t).matches("cp_[A-Za-z0-9_-]{32}");
    assertThat(TokenHash.randomToken("cp")).isNotEqualTo(t);
  }

  @Test
  void hintKeepsOnlyHeadAndTail() {
    assertThat(TokenHash.hint("sk-abcdefghij1234")).isEqualTo("sk-****1234");
    assertThat(TokenHash.hint("cp_ABCDEFGHIJKLMNOPQRSTUVWXYZ123456")).isEqualTo("cp_****3456");
    assertThat(TokenHash.hint("short")).isEqualTo("****");
  }
}
