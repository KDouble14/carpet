package io.github.kdouble.carpet.router;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class StickyRouterTest {

  private static byte[] body(String text) {
    return ("{\"messages\":[{\"role\":\"user\",\"content\":\"" + text + "\"}]}").getBytes(StandardCharsets.UTF_8);
  }

  @Test
  @DisplayName("同一会话标识稳定：同样的输入永远算出同样的键")
  void sessionIdIsStable() {
    assertEquals(StickyRouter.sessionId("cp_1", "user-a", body("hi")),
        StickyRouter.sessionId("cp_1", "user-a", body("hi")));
  }

  @Test
  @DisplayName("不同会话 / 不同网关 Key 算出来的键不同")
  void sessionIdSeparates() {
    assertNotEquals(StickyRouter.sessionId("cp_1", "user-a", body("hi")),
        StickyRouter.sessionId("cp_1", "user-b", body("hi")));
    assertNotEquals(StickyRouter.sessionId("cp_1", "user-a", body("hi")),
        StickyRouter.sessionId("cp_2", "user-a", body("hi")));
  }

  @Test
  @DisplayName("没有 user 字段时退化成请求体哈希：同样的请求仍同键，换了内容就换键")
  void fallsBackToBodyHash() {
    assertEquals(StickyRouter.sessionId("local", null, body("hi")),
        StickyRouter.sessionId("local", null, body("hi")));
    assertNotEquals(StickyRouter.sessionId("local", null, body("hi")),
        StickyRouter.sessionId("local", null, body("bye")));
  }

  @Test
  @DisplayName("绑定后可查到；Key 进 DISABLED 时必须解绑，否则会话会一直盯着坏 Key")
  void bindAndForget() {
    StickyRouter sticky = new StickyRouter();
    assertNull(sticky.keyFor("s1"));
    sticky.bind("s1", "pk_1");
    sticky.bind("s2", "pk_1");
    assertEquals("pk_1", sticky.keyFor("s1"));
    sticky.forgetKey("pk_1");
    assertNull(sticky.keyFor("s1"));
    assertNull(sticky.keyFor("s2"));
    assertEquals(0, sticky.size());
  }
}
