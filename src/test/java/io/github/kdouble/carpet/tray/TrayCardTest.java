package io.github.kdouble.carpet.tray;

import static org.assertj.core.api.Assertions.assertThat;

import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import org.junit.jupiter.api.Test;

/**
 * 托盘卡片的圆角是「画」出来的，不是标准窗口边框——所以这里把它离屏画一遍，直接验像素：
 * 四个角必须是全透明的（真圆角），中间必须是白底（内容区）。
 *
 * <p>这条测试的意义在于：圆角一旦被谁改坏（比如有人把窗口设回不透明、或者把阴影留白去掉），
 * 眼睛不一定看得出来，但这里会立刻红。
 */
class TrayCardTest {

  private static BufferedImage render(int w, int h) {
    TrayService.Card card = new TrayService.Card();
    card.setSize(w, h);
    BufferedImage image = new BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB);
    Graphics2D g = image.createGraphics();
    card.paint(g);
    g.dispose();
    return image;
  }

  @Test
  void cornersAreTransparentSoTheCardLooksRounded() {
    BufferedImage image = render(360, 220);

    // 四个角：什么都没有画，alpha 必须是 0
    assertThat(alpha(image, 0, 0)).as("左上角应为透明").isZero();
    assertThat(alpha(image, 359, 0)).as("右上角应为透明").isZero();
    assertThat(alpha(image, 0, 219)).as("左下角应为透明").isZero();
    assertThat(alpha(image, 359, 219)).as("右下角应为透明").isZero();

    // 再往里一点仍然是透明的（说明不是只削了一个像素）
    assertThat(alpha(image, 4, 4)).as("左上角内侧仍透明").isZero();
  }

  @Test
  void centerIsOpaqueWhiteWithABorder() {
    BufferedImage image = render(360, 220);

    assertThat(alpha(image, 180, 110)).as("中心应不透明").isEqualTo(255);
    Color center = new Color(image.getRGB(180, 110), true);
    assertThat(center.getRed() + center.getGreen() + center.getBlue()).as("中心应为白底").isEqualTo(255 * 3);

    // 边框：卡片边缘那一圈是 #e5e9f2，比纯白暗
    Color edge = new Color(image.getRGB(180, 10), true);
    assertThat(edge.getRed() + edge.getGreen() + edge.getBlue()).as("上边框应比白底暗").isLessThan(255 * 3);
  }

  private static int alpha(BufferedImage image, int x, int y) {
    return (image.getRGB(x, y) >>> 24) & 0xFF;
  }
}
