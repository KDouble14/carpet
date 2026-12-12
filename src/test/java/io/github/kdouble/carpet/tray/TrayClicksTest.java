package io.github.kdouble.carpet.tray;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertAll;

import java.awt.event.MouseEvent;
import org.junit.jupiter.api.Test;

/**
 * 钉住「一次点击只能切换一次」：按下不响应、松开才切换。
 *
 * <p>这就是「托盘弹窗闪一下就没了」的那个 bug——两个事件都切换，于是显示完立刻关掉。
 */
class TrayClicksTest {

  @Test
  void pressDoesNothingAndReleaseToggles() {
    assertAll(
        () -> assertThat(TrayClicks.decide(MouseEvent.MOUSE_PRESSED, false, true))
            .as("按下不能切换，否则一次点击会显示后又关掉")
            .isEqualTo(TrayClicks.Action.IGNORE),
        () -> assertThat(TrayClicks.decide(MouseEvent.MOUSE_RELEASED, false, true))
            .as("松开才切换")
            .isEqualTo(TrayClicks.Action.TOGGLE_PANEL));
  }

  @Test
  void popupGestureOpensMenuOnEitherEvent() {
    assertAll(
        () -> assertThat(TrayClicks.decide(MouseEvent.MOUSE_PRESSED, true, false))
            .as("右键在按下时报告弹窗手势")
            .isEqualTo(TrayClicks.Action.OPEN_MENU),
        () -> assertThat(TrayClicks.decide(MouseEvent.MOUSE_RELEASED, true, false))
            .as("右键在松开时报告弹窗手势")
            .isEqualTo(TrayClicks.Action.OPEN_MENU));
  }

  @Test
  void middleButtonIsIgnored() {
    assertThat(TrayClicks.decide(MouseEvent.MOUSE_RELEASED, false, false))
        .as("中键/右键松开（非弹窗手势）不应切换面板")
        .isEqualTo(TrayClicks.Action.IGNORE);
  }

  @Test
  void aFullClickSequenceTogglesExactlyOnce() {
    // 模拟 Windows 上一次完整的左键点击：pressed → released（可能还有 clicked）
    TrayClicks.Action[] sequence = {
        TrayClicks.decide(MouseEvent.MOUSE_PRESSED, false, true),
        TrayClicks.decide(MouseEvent.MOUSE_RELEASED, false, true),
        TrayClicks.decide(MouseEvent.MOUSE_CLICKED, false, true),
    };
    long toggles = java.util.Arrays.stream(sequence)
        .filter(action -> action == TrayClicks.Action.TOGGLE_PANEL)
        .count();
    assertThat(toggles).as("一次点击只能产生一次切换").isEqualTo(1);
  }
}
