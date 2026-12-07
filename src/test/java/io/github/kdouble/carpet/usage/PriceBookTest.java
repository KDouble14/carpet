package io.github.kdouble.carpet.usage;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.kdouble.carpet.store.entity.ModelRow;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class PriceBookTest {

  private static ModelRow model(double input, double output, double cacheRead) {
    return new ModelRow("xf/m", "xf", "m", "m", 128000, null, true, false, false,
        input, output, cacheRead, true, "manual", 0, 0);
  }

  @Test
  @DisplayName("单价是「每百万 token」：1000 输入 + 500 输出 = 1 美元")
  void perMillion() {
    Usage u = Usage.of(1000, 500, 0, 0);
    assertEquals(1.0, PriceBook.cost(model(500, 1000, 0), u), 1e-9);
  }

  @Test
  @DisplayName("缓存命中按缓存价算，且不重复算普通输入价")
  void cachedTokensAreNotChargedTwice() {
    // 1000 提示词里 800 命中缓存：200*1 + 800*0.5 + 0 = 600 → /1e6
    Usage u = Usage.of(1000, 0, 800, 0);
    assertEquals(600 / 1_000_000d, PriceBook.cost(model(1, 10, 0.5), u), 1e-12);
  }

  @Test
  @DisplayName("没配缓存价 → 回退普通输入价（宁可算贵，也别让缓存部分凭空免费）")
  void missingCachePriceFallsBackToInput() {
    Usage u = Usage.of(1000, 0, 1000, 0);
    assertEquals(1000 / 1_000_000d, PriceBook.cost(model(1, 10, 0), u), 1e-12);
  }

  @Test
  @DisplayName("缓存标记比提示词还多时按提示词封顶（脏数据不能算出负数）")
  void cachedCannotExceedPrompt() {
    Usage u = Usage.of(100, 0, 500, 0);
    assertEquals(100 / 1_000_000d, PriceBook.cost(model(1, 10, 1), u), 1e-12);
  }

  @Test
  @DisplayName("价格全为 0 / 模型为空 时不炸")
  void zeroPrices() {
    assertEquals(0d, PriceBook.cost(model(0, 0, 0), Usage.of(1000, 1000, 0, 0)));
    assertEquals(0d, PriceBook.cost(null, Usage.of(1, 1, 0, 0)));
  }
}
