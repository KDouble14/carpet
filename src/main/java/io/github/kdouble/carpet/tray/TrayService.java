package io.github.kdouble.carpet.tray;

import io.github.kdouble.carpet.store.entity.ProviderKey;
import io.github.kdouble.carpet.store.repository.ModelRepository;
import io.github.kdouble.carpet.store.repository.ProviderKeyRepository;
import io.github.kdouble.carpet.usage.RequestLogRepository;
import jakarta.annotation.PreDestroy;
import java.awt.Color;
import java.awt.Desktop;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.GraphicsEnvironment;
import java.awt.Image;
import java.awt.MenuItem;
import java.awt.PopupMenu;
import java.awt.RenderingHints;
import java.awt.SystemTray;
import java.awt.Toolkit;
import java.awt.TrayIcon;
import java.awt.datatransfer.StringSelection;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.geom.RoundRectangle2D;
import java.awt.image.BufferedImage;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import javax.swing.BoxLayout;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.SwingUtilities;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.ApplicationContext;
import org.springframework.context.event.EventListener;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/**
 * 系统托盘（PLAN §3.6）：悬停看今日用量与 Key 健康，点击看状态面板，右键打开管理台。
 * <p>三条硬约束：
 * <ol>
 *   <li>**绝不影响服务**：没有桌面 / 没有托盘 / 权限不足时安静跳过，网关照常跑；</li>
 *   <li>界面更新在 EDT 上做，数据查询在定时线程里做（Swing 不是线程安全的）；</li>
 *   <li>数据只读，不做任何写库动作——托盘是「看一眼」的地方，不是第二个管理台。</li>
 * </ol>
 */
@Component
public class TrayService {
  private static final Logger log = LoggerFactory.getLogger(TrayService.class);
  private static final Color BRAND = new Color(0x25, 0x63, 0xEB);
  private static final Color INK = new Color(0x1F, 0x2A, 0x37);
  private static final Color MUTED = new Color(0x6B, 0x72, 0x80);
  private static final Color OK = new Color(0x16, 0xA3, 0x4A);
  private static final Color WARN = new Color(0xD9, 0x77, 0x06);
  private static final Color BAD = new Color(0xDC, 0x26, 0x26);

  private final ProviderKeyRepository providerKeys;
  private final ModelRepository models;
  private final RequestLogRepository requestLogs;
  private final Environment env;
  private final ApplicationContext context;

  @Value("${carpet.tray.enabled:true}")
  private boolean enabled;

  private SystemTray tray;
  private TrayIcon icon;
  private JFrame panel;
  private ScheduledExecutorService timer;
  private String baseUrl = "http://127.0.0.1:8787";

  public TrayService(ProviderKeyRepository providerKeys, ModelRepository models,
                     RequestLogRepository requestLogs, Environment env, ApplicationContext context) {
    this.providerKeys = providerKeys;
    this.models = models;
    this.requestLogs = requestLogs;
    this.env = env;
    this.context = context;
  }

  @EventListener(ApplicationReadyEvent.class)
  public void start() {
    if (!enabled) {
      log.info("tray disabled (carpet.tray.enabled=false)");
      return;
    }
    if (GraphicsEnvironment.isHeadless() || !SystemTray.isSupported()) {
      log.info("tray skipped: no desktop session or system tray support (this is fine for headless runs)");
      return;
    }
    try {
      String port = env.getProperty("local.server.port", env.getProperty("server.port", "8787"));
      // 管理台只允许本机访问，所以托盘里一律用 127.0.0.1（哪怕网关监听在 0.0.0.0）
      baseUrl = "http://127.0.0.1:" + port;

      tray = SystemTray.getSystemTray();
      icon = new TrayIcon(createIcon(tray.getTrayIconSize()), "carpet", buildMenu());
      icon.setImageAutoSize(true);
      icon.addActionListener(e -> togglePanel());
      icon.addMouseListener(new MouseAdapter() {
        @Override
        public void mouseClicked(MouseEvent e) {
          if (SwingUtilities.isLeftMouseButton(e) && e.getClickCount() == 1) togglePanel();
        }
      });
      tray.add(icon);
      refresh();

      timer = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "carpet-tray");
        t.setDaemon(true);
        return t;
      });
      timer.scheduleWithFixedDelay(this::refreshQuietly, 2, 2, TimeUnit.SECONDS);
      log.info("tray icon ready; hover for today's usage, click for the status panel");
    } catch (Throwable t) {
      // 托盘是锦上添花：任何异常都只记一笔，绝不往上抛
      log.warn("tray unavailable ({}); gateway keeps running", t.toString());
      stop();
    }
  }

  private PopupMenu buildMenu() {
    PopupMenu menu = new PopupMenu();

    MenuItem open = new MenuItem("打开管理台");
    open.addActionListener(e -> browse(baseUrl + "/admin/"));

    MenuItem copy = new MenuItem("复制接入地址");
    copy.addActionListener(e -> {
      Toolkit.getDefaultToolkit().getSystemClipboard()
          .setContents(new StringSelection(baseUrl + "/v1"), null);
      icon.setToolTip("已复制：" + baseUrl + "/v1");
    });

    MenuItem refresh = new MenuItem("刷新");
    refresh.addActionListener(e -> refresh());

    MenuItem quit = new MenuItem("退出 carpet");
    quit.addActionListener(e -> {
      log.info("tray: exit requested");
      if (context instanceof org.springframework.context.ConfigurableApplicationContext c) {
        c.close();
      }
      System.exit(0);
    });

    menu.add(open);
    menu.add(copy);
    menu.add(refresh);
    menu.addSeparator();
    menu.add(quit);
    return menu;
  }

  private void browse(String url) {
    try {
      if (Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.BROWSE)) {
        Desktop.getDesktop().browse(java.net.URI.create(url));
      } else {
        log.info("no desktop browse support; open {} manually", url);
      }
    } catch (Exception e) {
      log.warn("cannot open browser: {}", e.toString());
    }
  }

  /** 定时刷新：数据查询不占用 EDT。 */
  private void refreshQuietly() {
    try {
      refresh();
    } catch (RuntimeException e) {
      log.debug("tray refresh failed: {}", e.toString());
    }
  }

  private void refresh() {
    String tip = tooltip();
    long[] totals = todayTotals();
    List<ProviderKey> keys = providerKeys.findAll();
    SwingUtilities.invokeLater(() -> {
      if (icon != null) icon.setToolTip(tip);
      if (panel != null && panel.isVisible()) fillPanel(totals, keys);
    });
  }

  private String tooltip() {
    long[] t = todayTotals();
    List<ProviderKey> keys = providerKeys.findAll();
    long usable = keys.stream().filter(k -> !ProviderKey.DISABLED.equals(k.health())).count();
    return String.format("carpet · 今日 %d 次 · %s tokens · %s%s · Key %d/%d 可用",
        t[0], human(t[1]), money(t[2]), t[3] > 0 ? " · 估算 " + t[3] + " 次" : "", usable, keys.size());
  }

  /** [请求数, tokens, 花费, 估算条数] */
  private long[] todayTotals() {
    ZoneId zone = ZoneId.systemDefault();
    long from = LocalDate.now(zone).atStartOfDay(zone).toInstant().toEpochMilli();
    RequestLogRepository.Totals t = requestLogs.totals(from, System.currentTimeMillis());
    return new long[] {t.requests(), t.totalTokens(), Math.round(t.cost() * 1_000_000), t.estimatedRequests()};
  }

  private void togglePanel() {
    SwingUtilities.invokeLater(() -> {
      if (panel == null) panel = buildPanel();
      if (panel.isVisible()) {
        panel.setVisible(false);
        return;
      }
      fillPanel(todayTotals(), providerKeys.findAll());
      panel.pack();
      panel.setLocationRelativeTo(null);
      panel.setVisible(true);
      panel.toFront();
    });
  }

  private JFrame buildPanel() {
    JFrame frame = new JFrame("carpet 状态");
    frame.setUndecorated(true);
    frame.setAlwaysOnTop(true);
    frame.setDefaultCloseOperation(JFrame.HIDE_ON_CLOSE);
    frame.setContentPane(new JScrollPane(content = new JPanel()));
    content.setLayout(new BoxLayout(content, BoxLayout.Y_AXIS));
    content.setBackground(Color.WHITE);
    content.setBorder(javax.swing.BorderFactory.createEmptyBorder(16, 18, 16, 18));
    frame.setSize(400, 460);
    frame.addWindowFocusListener(new java.awt.event.WindowAdapter() {
      @Override
      public void windowLostFocus(java.awt.event.WindowEvent e) {
        frame.setVisible(false); // 点别处就收起，像正常的托盘弹窗
      }
    });
    return frame;
  }

  private JPanel content;

  private void fillPanel(long[] totals, List<ProviderKey> keys) {
    if (content == null) return;
    content.removeAll();
    content.add(line("carpet", 18, INK, Font.BOLD));
    content.add(line(baseUrl + "/v1", 12, MUTED, Font.PLAIN));
    content.add(gap(10));
    content.add(line("今日", 13, MUTED, Font.BOLD));
    content.add(line("请求 " + totals[0] + " 次 · " + human(totals[1]) + " tokens", 13, INK, Font.PLAIN));
    content.add(line("花费 $" + money(totals[2]) + (totals[3] > 0 ? "（含 " + totals[3] + " 次估算）" : ""), 13, INK,
        Font.PLAIN));
    content.add(gap(10));
    content.add(line("上游 Key（" + keys.size() + "）", 13, MUTED, Font.BOLD));
    if (keys.isEmpty()) {
      content.add(line("还没有配 Key", 12, BAD, Font.PLAIN));
    }
    for (ProviderKey k : keys) {
      String state = switch (k.health()) {
        case ProviderKey.HEALTHY -> "正常";
        case ProviderKey.HALF_OPEN -> "探活中";
        case ProviderKey.DEGRADED -> "降级（连坏 " + k.failStreak() + " 次）";
        default -> "禁用" + (k.disabledUntil() != null && k.disabledUntil() > System.currentTimeMillis()
            ? "，还剩 " + Math.max(1, (k.disabledUntil() - System.currentTimeMillis()) / 60000) + " 分" : "");
      };
      Color color = switch (k.health()) {
        case ProviderKey.HEALTHY -> OK;
        case ProviderKey.DEGRADED, ProviderKey.HALF_OPEN -> WARN;
        default -> BAD;
      };
      content.add(line("  " + k.providerId() + " / " + k.name() + "  " + k.hint(), 12, INK, Font.PLAIN));
      content.add(line("    " + state, 12, color, Font.PLAIN));
    }
    content.add(gap(10));
    content.add(line("模型 " + models.findAll().size() + " 个（可用 "
        + models.findAvailable().size() + "）", 12, MUTED, Font.PLAIN));
    content.add(gap(6));
    content.add(line("点击别处收起 · 右键图标打开管理台", 11, MUTED, Font.PLAIN));
    content.revalidate();
    content.repaint();
  }

  private static JLabel line(String text, int size, Color color, int style) {
    JLabel label = new JLabel(text);
    label.setFont(new Font("Microsoft YaHei", style, size));
    label.setForeground(color);
    label.setAlignmentX(JPanel.LEFT_ALIGNMENT);
    return label;
  }

  private static JPanel gap(int h) {
    JPanel p = new JPanel();
    p.setPreferredSize(new java.awt.Dimension(1, h));
    p.setMaximumSize(new java.awt.Dimension(Integer.MAX_VALUE, h));
    p.setOpaque(false);
    p.setAlignmentX(JPanel.LEFT_ALIGNMENT);
    return p;
  }

  /** 程序画图标：不额外塞二进制资源，颜色跟着品牌走。 */
  private static Image createIcon(java.awt.Dimension size) {
    int s = Math.max(16, size == null ? 24 : size.width);
    BufferedImage image = new BufferedImage(s, s, BufferedImage.TYPE_INT_ARGB);
    Graphics2D g = image.createGraphics();
    g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
    g.setColor(BRAND);
    g.fill(new RoundRectangle2D.Float(0, 0, s, s, s * 0.35f, s * 0.35f));
    g.setColor(Color.WHITE);
    int stripe = Math.max(1, s / 9);
    for (int i = 0; i < 3; i++) {
      int y = (int) (s * 0.28f) + i * stripe * 2;
      g.fillRoundRect((int) (s * 0.22f), y, (int) (s * 0.56f), stripe, stripe, stripe);
    }
    g.dispose();
    return image;
  }

  private static String human(long n) {
    if (n < 1000) return String.valueOf(n);
    if (n < 1_000_000) return String.format("%.1fk", n / 1000d);
    return String.format("%.2fM", n / 1_000_000d);
  }

  /** 传入微美元整数，输出可读金额。 */
  private static String money(long micro) {
    double d = micro / 1_000_000d;
    if (d == 0) return "0";
    if (d < 0.01) return String.format("%.6f", d);
    return String.format("%.2f", d);
  }

  @PreDestroy
  public void stop() {
    if (timer != null) timer.shutdownNow();
    if (icon != null && tray != null) tray.remove(icon);
    if (panel != null) SwingUtilities.invokeLater(() -> panel.dispose());
  }
}
