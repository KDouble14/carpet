package io.github.kdouble.carpet.tray;

import java.awt.event.MouseEvent;

/**
 * 托盘图标上的鼠标事件该怎么处理——单独拎出来是为了能被测试钉住。
 *
 * <p>这里踩过一个坑：一次点击会先后送来 {@code mousePressed} 和 {@code mouseReleased}，
 * 如果两个都响应「切换面板」，就会先显示再立刻关掉——表现就是「弹窗闪一下就没了」。
 * 所以只认 <b>松开</b> 那一次，按下什么都不做。
 */
final class TrayClicks {

  private TrayClicks() {}

  enum Action {
    /** 这次事件不用理。 */
    IGNORE,
    /** 开/关状态面板。 */
    TOGGLE_PANEL,
    /** 弹右键菜单。 */
    OPEN_MENU
  }

  static Action decide(int eventId, boolean popupTrigger, boolean leftButton) {
    // 右键（弹窗手势）在按下或松开时都可能报告，按平台而定，两边都认
    if (popupTrigger) return Action.OPEN_MENU;
    // 左键只认松开：按下时也响应会导致「一次点击 = 显示后又关掉」
    if (eventId == MouseEvent.MOUSE_RELEASED && leftButton) return Action.TOGGLE_PANEL;
    return Action.IGNORE;
  }
}
