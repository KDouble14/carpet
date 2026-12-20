package io.github.kdouble.carpet.tray;

import io.github.kdouble.carpet.admin.UpstreamQuotaService;
import io.github.kdouble.carpet.store.entity.ProviderKey;
import io.github.kdouble.carpet.store.repository.ModelRepository;
import io.github.kdouble.carpet.store.repository.ProviderKeyRepository;
import io.github.kdouble.carpet.usage.RequestLogRepository;
import jakarta.annotation.PreDestroy;
import java.awt.AWTEvent;
import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Cursor;
import java.awt.Desktop;
import java.awt.Dimension;
import java.awt.Font;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.GraphicsConfiguration;
import java.awt.GraphicsDevice;
import java.awt.GraphicsEnvironment;
import java.awt.Image;
import java.awt.IllegalComponentStateException;
import java.awt.MouseInfo;
import java.awt.Point;
import java.awt.Rectangle;
import java.awt.RenderingHints;
import java.awt.SystemTray;
import java.awt.Toolkit;
import java.awt.TrayIcon;
import java.awt.Window;
import java.awt.datatransfer.StringSelection;
import java.awt.event.ComponentAdapter;
import java.awt.event.ComponentEvent;
import java.awt.event.KeyAdapter;
import java.awt.event.KeyEvent;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.awt.geom.RoundRectangle2D;
import java.awt.image.BufferedImage;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import javax.swing.BorderFactory;
import javax.swing.Box;
import javax.swing.BoxLayout;
import javax.swing.JComponent;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JWindow;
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
 * 系统托盘（PLAN §3.6）：悬停看今日用量与 Key 健康，左键看状态面板，右键出菜单。
 *
 * <p><b>为什么全是自绘的 Swing，而不用 AWT 的 {@code PopupMenu}：</b>原生菜单由 Windows 自己渲染，
 * Java 管不到字体也管不到圆角；更要紧的是中文要经过一次平台编码转换，在 JDK 里很容易变成乱码。
 * 换成自绘之后，文字是 Java 直接画的 Unicode，圆角、颜色、悬停效果也都能控。
 *
 * <p>三条硬约束：
 * <ol>
 *   <li><b>绝不影响服务</b>：没有桌面 / 没有托盘 / 权限不足时安静跳过，网关照常跑；</li>
 *   <li>界面更新在 EDT 上做，数据查询在定时线程里做（Swing 不是线程安全的）；</li>
 *   <li>数据只读，不做任何写库动作——托盘是「看一眼」的地方，不是第二个管理台。</li>
 * </ol>
 */
@Component
public class TrayService {
  private static final Logger log = LoggerFactory.getLogger(TrayService.class);

  // ---- 配色：与管理台同一套（蓝白）----
  private static final Color BRAND = new Color(0x25, 0x63, 0xEB);
  private static final Color INK = new Color(0x1F, 0x2A, 0x37);
  private static final Color MUTED = new Color(0x6B, 0x72, 0x80);
  private static final Color OK = new Color(0x16, 0xA3, 0x4A);
  private static final Color WARN = new Color(0xD9, 0x77, 0x06);
  private static final Color BAD = new Color(0xDC, 0x26, 0x26);
  private static final Color BORDER = new Color(0xE5, 0xE9, 0xF2);
  private static final Color HOVER_BG = new Color(0xF3, 0xF6, 0xFC);

  /** 卡片圆角；阴影留白也要留够，否则圆角会被裁掉。 */
  private static final int RADIUS = 18;
  private static final int SHADOW = 10;
  private static final int PANEL_WIDTH = 400;

  /**
   * 中文字形由这个字体保证；选不到就换下一个，绝不画成方块。
   * <p>样本里刻意塞了面板上真会用到的标点和符号（× · ：，（）→）：缺哪个字就不是好字体，
   * 少一个字符就够让用户看到「乱码」。
   */
  private static final String SAMPLE_CN =
      "打开管理台退出复制地址×·：，（）→今日正常探活中降级禁用分钟请求花费模型可用拖动条收起刷新状态"
          + "还没有配上游把去管理看估算次第剩余总美元不支";
  private static final String[] FONT_CANDIDATES = {
      "Microsoft YaHei UI", "Microsoft YaHei", "微软雅黑", "SimHei", "Noto Sans CJK SC", "Dialog"
  };

  private final ProviderKeyRepository providerKeys;
  private final ModelRepository models;
  private final RequestLogRepository requestLogs;
  private final UpstreamQuotaService quotas;
  private final Environment env;
  private final ApplicationContext context;

  @Value("${carpet.tray.enabled:true}")
  private boolean enabled;

  private SystemTray tray;
  private TrayIcon icon;
  private JWindow panel;
  private JWindow menuWindow;
  private JPanel panelBody;
  /** 面板的隐形属主：无属主的 JWindow 在 Windows 上要不到焦点，失焦收起就永远不触发。 */
  private JFrame ownerFrame;
  private ScheduledExecutorService timer;
  private String baseUrl = "http://127.0.0.1:8787";
  private String uiFontName = "SansSerif";
  private boolean translucent = false;

  /** 拖动状态：拖动过程中不能被「点到外面就关」误伤。 */
  private Point dragAnchor;
  private boolean dragging;
  /** 面板/菜单刚显示的时间，用来忽略「显示它的那一次点击」本身。 */
  private long lastShownAt;
  /** 上一次处理左键的时间，用来防抖（一次点击只能切换一次）。 */
  private long lastToggleAt;
  /** 面板刚因为失焦被收起的时间点。 */
  private long hiddenByFocusAt;
  /** 上一次渲染的数据指纹：数据没变就不重建面板，避免每 2 秒闪一下。 */
  private String lastRenderSignature;

  public TrayService(ProviderKeyRepository providerKeys, ModelRepository models,
                     RequestLogRepository requestLogs, UpstreamQuotaService quotas, Environment env,
                     ApplicationContext context) {
    this.providerKeys = providerKeys;
    this.models = models;
    this.requestLogs = requestLogs;
    this.quotas = quotas;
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
      uiFontName = pickUiFont();
      translucent = supportsTranslucency();
      installOutsideClickWatcher();
      String port = env.getProperty("local.server.port", env.getProperty("server.port", "8787"));
      // 管理台只允许本机访问，所以托盘里一律用 127.0.0.1（哪怕网关监听在 0.0.0.0）
      baseUrl = "http://127.0.0.1:" + port;

      tray = SystemTray.getSystemTray();
      icon = new TrayIcon(createIcon(tray.getTrayIconSize()), "carpet");
      icon.setImageAutoSize(true);
      icon.addMouseListener(new MouseAdapter() {
        @Override
        public void mousePressed(MouseEvent e) {
          handleTrayMouse(e);
        }

        @Override
        public void mouseReleased(MouseEvent e) {
          handleTrayMouse(e); // Windows 上弹窗手势常在 released 才报告
        }
      });      tray.add(icon);
      refresh();

      timer = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "carpet-tray");
        t.setDaemon(true);
        return t;
      });
      timer.scheduleWithFixedDelay(this::refreshQuietly, 2, 2, TimeUnit.SECONDS);
      log.info("tray icon ready (font={}, rounded={}); left click = panel, right click = menu", uiFontName,
          translucent);
    } catch (Throwable t) {
      // 托盘是锦上添花：任何异常都只记一笔，绝不往上抛
      log.warn("tray unavailable ({}); gateway keeps running", t.toString());
      stop();
    }
  }

  /**
   * 托盘图标上的鼠标。判定逻辑在 {@link TrayClicks} 里（有单测），这里只负责执行。
   *
   * <p>为什么不能两个事件都切换：一次点击会先后送来 pressed 和 released，两边都响应就会
   * 「显示 → 立刻关掉」，用户看到的就是闪一下。
   */
  private void handleTrayMouse(MouseEvent e) {
    TrayClicks.Action action =
        TrayClicks.decide(e.getID(), e.isPopupTrigger(), SwingUtilities.isLeftMouseButton(e));
    switch (action) {
      case OPEN_MENU -> showMenu();
      case TOGGLE_PANEL -> {
        // 再兜一层：万一某平台把一次点击拆成多条 released，也不会来回抖
        long now = System.currentTimeMillis();
        if (now - lastToggleAt < 200) return;
        lastToggleAt = now;
        togglePanel();
      }
      default -> {
        // 按下、以及其它按钮：什么都不做
      }
    }
  }

  /**
   * 点面板外面的地方就收起。
   *
   * <p>窗口不可获焦（为了不闪），所以收不到「失焦」事件，只能自己看鼠标：AWT 的全局监听能看到
   * 本进程窗口上的点击。点别的应用的窗口这里收不到——这是 AWT 的边界，代价就是那种情况下
   * 面板会留在原地，再点一次托盘图标即可收起。宁可「偶尔要手动关」，也不要「刚开就自己关」。
   */
  private void installOutsideClickWatcher() {
    Toolkit.getDefaultToolkit().addAWTEventListener(event -> {
      if (!(event instanceof MouseEvent e) || e.getID() != MouseEvent.MOUSE_PRESSED) return;
      SwingUtilities.invokeLater(() -> {
        // 把面板弹出来的那一次点击本身不算「点在外面」
        if (System.currentTimeMillis() - lastShownAt < 250) return;
        // 拖着它移动的时候更不能关
        if (dragging) return;
        if (panel != null && panel.isVisible() && !hits(panel, e)) hidePanel("outside-click");
        if (menuWindow != null && menuWindow.isVisible() && !hits(menuWindow, e)) hideMenu("outside-click");
      });
    }, AWTEvent.MOUSE_EVENT_MASK);
  }

  private static boolean hits(Window window, MouseEvent e) {
    try {
      return window.getBounds().contains(e.getLocationOnScreen());
    } catch (IllegalComponentStateException notShowing) {
      return false;
    }
  }

  // ============================ 状态面板 ============================

  private void togglePanel() {
    SwingUtilities.invokeLater(() -> {
      if (panel == null) panel = buildPanel();
      if (panel.isVisible()) {
        hidePanel("toggle");
        return;
      }
      // 面板因为失焦刚被收起时，这次点击只是「把它点没了」，不该再打开
      if (System.currentTimeMillis() - hiddenByFocusAt < 350) return;
      hideMenu("opened-panel");
      fillPanel(todayTotals(), providerKeys.findAll());
      positionNearTray(panel);
      panel.setVisible(true);
      panel.toFront();
      panel.requestFocus();
      lastShownAt = System.currentTimeMillis();
      // 显示时强制重建一次（内容可能在这期间变了）
      lastRenderSignature = null;
      log.info("tray: show panel at {},{}", panel.getX(), panel.getY());
    });
  }

  /** 收起面板，并把「是谁收的」写进日志：万一以后又出现「闪一下」，日志能直接指认。 */
  private void hidePanel(String reason) {
    if (panel == null || !panel.isVisible()) return;
    log.info("tray: hide panel ({})", reason);
    panel.setVisible(false);
  }

  private JWindow buildPanel() {
    // 无属主的 JWindow 在 Windows 上拿不到焦点（requestFocus 静默失败），
    // 于是「点外面收起」从来不会触发——给它配一个隐形属主窗口，焦点路径才通。
    JWindow window = new JWindow(trayOwner());
    window.setAlwaysOnTop(true);
    // 可获焦：这样点桌面/别的窗口时能收到失焦事件，面板才会自己收起（用户来点 ✕ 也行）
    window.setFocusableWindowState(true);
    applyTranslucent(window);

    Card card = new Card();
    card.setLayout(new BoxLayout(card, BoxLayout.Y_AXIS));
    card.setBorder(BorderFactory.createEmptyBorder(SHADOW + 16, SHADOW + 18, SHADOW + 16, SHADOW + 18));
    card.setCursor(Cursor.getPredefinedCursor(Cursor.MOVE_CURSOR));
    attachDrag(window, card);
    card.setFocusable(true);
    card.addKeyListener(new KeyAdapter() {
      @Override
      public void keyPressed(KeyEvent e) {
        if (e.getKeyCode() == KeyEvent.VK_ESCAPE) hidePanel("esc");
      }
    });
    panelBody = card;
    window.setContentPane(card);
    attachDpiAdapt(window);

    window.addWindowFocusListener(new WindowAdapter() {
      @Override
      public void windowLostFocus(WindowEvent e) {
        maybeHideOnBlur("focus-lost");
      }
    });
    // 失焦（点别的应用窗口）之外，点桌面/任务栏不会产生「焦点转移」事件，
    // 但会让面板失去「激活」——补一个 deactivated 监听兜住这类点击。
    window.addWindowListener(new WindowAdapter() {
      @Override
      public void windowDeactivated(WindowEvent e) {
        maybeHideOnBlur("deactivated");
      }
    });
    return window;
  }

  /** 失焦/失活统一收口：带防抖和拖动保护。 */
  private void maybeHideOnBlur(String reason) {
    if (dragging) return;
    // 刚显示就报失焦时不要关：点托盘图标那一瞬间焦点还在 Shell 上，
    // 太早响应会把面板自己关掉（「闪一下」的旧症状）。给它 400ms 站稳。
    if (System.currentTimeMillis() - lastShownAt < 400) return;
    if (panel == null || !panel.isVisible()) return;
    hidePanel(reason);
    hiddenByFocusAt = System.currentTimeMillis();
  }

  /**
   * 面板的隐形属主。0×0、UTILITY 类型、不出任务栏； Swing 用它把 JWindow 挂进正常的
   * 窗口层级，requestFocus 才真的能拿到焦点。
   */
  private JFrame trayOwner() {
    if (ownerFrame == null) {
      JFrame f = new JFrame();
      f.setUndecorated(true);
      f.setType(Window.Type.UTILITY);
      f.setSize(0, 0);
      f.setLocation(-10000, -10000);
      ownerFrame = f;
    }
    return ownerFrame;
  }

  /**
   * 面板内容。每次刷新都整体重建：行数会随 Key 数量变化，重建比增量维护简单可靠。
   */
  private void fillPanel(long[] totals, List<ProviderKey> keys) {
    if (panelBody == null) return;

    // 数据没变就别重建：每 2 秒把整个面板拆了重装，肉眼看到的就是「隔几秒闪一下」
    int modelCount = models.findAll().size();
    int modelAvailable = models.findAvailable().size();
    String signature = signature(totals, keys, modelCount, modelAvailable);
    if (signature.equals(lastRenderSignature) && panelBody.getComponentCount() > 0) return;
    lastRenderSignature = signature;

    panelBody.removeAll();

    // ---- 头部：品牌点 + 标题 + 关闭 ----
    JPanel header = transparent(new BorderLayout());
    JPanel title = transparent(new BorderLayout(8, 0));
    title.add(dot(BRAND, 9), BorderLayout.WEST);
    title.add(label("carpet", 16, INK, Font.BOLD), BorderLayout.CENTER);
    header.add(title, BorderLayout.WEST);
    // 用 ×（U+00D7，所有字体都有）而不是 ✕（U+2715，雅黑里没有，会画成方块）
    JLabel close = label("×", 20, MUTED, Font.PLAIN);
    close.setBorder(BorderFactory.createEmptyBorder(0, 10, 2, 0));
    close.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
    close.addMouseListener(new MouseAdapter() {
      @Override
      public void mouseClicked(MouseEvent e) {
        hidePanel("close-button");
      }

      @Override
      public void mouseEntered(MouseEvent e) {
        close.setForeground(INK);
      }

      @Override
      public void mouseExited(MouseEvent e) {
        close.setForeground(MUTED);
      }
    });
    header.add(close, BorderLayout.EAST);
    panelBody.add(header);
    panelBody.add(vgap(4));
    panelBody.add(label("今日 · " + LocalDate.now(), 12, MUTED, Font.PLAIN));
    panelBody.add(vgap(12));

    // ---- 今日三块指标（等宽三列，避免中间那列被挤窄、数字被裁） ----
    JPanel metrics = transparent(new java.awt.GridLayout(1, 3, 8, 0));
    metrics.add(metric("请求", String.valueOf(totals[0]), ""));
    metrics.add(metric("tokens", human(totals[1]), ""));
    metrics.add(metric("花费", money(totals[2]), totals[3] > 0 ? "估算 " + totals[3] + " 次" : ""));
    panelBody.add(metrics);
    panelBody.add(vgap(14));
    panelBody.add(divider());
    panelBody.add(vgap(12));

    // ---- 上游 Key ----
    panelBody.add(sectionTitle("上游 Key", keys.size()));
    for (int i = 0; i < keys.size() && i < 8; i++) {
      ProviderKey k = keys.get(i);
      panelBody.add(vgap(8));
      panelBody.add(keyRow(k));
    }
    if (keys.isEmpty()) {
      panelBody.add(vgap(6));
      panelBody.add(label("还没有配上游 Key", 12, BAD, Font.PLAIN));
    } else if (keys.size() > 8) {
      panelBody.add(vgap(6));
      panelBody.add(label("还有 " + (keys.size() - 8) + " 把，去管理台看", 12, MUTED, Font.PLAIN));
    }

    panelBody.add(vgap(14));
    panelBody.add(divider());
    panelBody.add(vgap(10));

    // ---- 底部：模型数 + 操作提示 ----
    JPanel footer = transparent(new BorderLayout());
    footer.add(label("模型 " + modelCount + " 个 · 可用 " + modelAvailable + " 个", 12, MUTED, Font.PLAIN),
        BorderLayout.WEST);
    footer.add(label(baseUrl.replace("http://", ""), 12, MUTED, Font.PLAIN), BorderLayout.EAST);
    panelBody.add(footer);
    panelBody.add(vgap(6));
    panelBody.add(label("拖动可移动 · 点外面或 × 收起", 12, MUTED, Font.PLAIN));

    panelBody.revalidate();
    panelBody.repaint();
    if (panel != null) {
      // 别用 pack()：pack 会重新映射可见窗口，肉眼看就是「闪一下」。
      // 高度按内容的首选高度重设，宽度固定。
      int height = panel.getPreferredSize().height;
      if (panel.getWidth() != PANEL_WIDTH || panel.getHeight() != height) {
        panel.setSize(PANEL_WIDTH, height);
        panel.validate();
      }
    }
  }

  /** 数据指纹：只有它变了才重建面板内容（额度也参与，刷到新余额会自然出现在面板上）。 */
  private String signature(long[] totals, List<ProviderKey> keys, int modelCount, int availableCount) {
    StringBuilder sb = new StringBuilder(64);
    sb.append(totals[0]).append('/').append(totals[1]).append('/').append(totals[2]).append('/')
        .append(totals[3]).append('|').append(modelCount).append('/').append(availableCount).append('|');
    for (ProviderKey k : keys) {
      sb.append(k.providerId()).append(':').append(k.name()).append(':').append(k.health()).append(':')
          .append(k.failStreak()).append(':').append(k.disabledUntil()).append(':');
      UpstreamQuotaService.Quota q = quotas.cached(k.id());
      if (q != null) {
        sb.append(q.remainingUsd()).append('/').append(q.totalUsd());
      }
      sb.append(';');
    }
    return sb.toString();
  }

  /** 一个指标：上面是大数字，下面是说明。 */
  private JComponent metric(String caption, String value, String note) {
    JPanel box = transparent(null);
    box.setLayout(new BoxLayout(box, BoxLayout.Y_AXIS));
    JLabel v = label(value, 19, INK, Font.BOLD);
    box.add(v);
    box.add(vgap(2));
    box.add(label(caption, 11, MUTED, Font.PLAIN));
    if (note != null && !note.isEmpty()) {
      box.add(vgap(2));
      box.add(label(note, 10, WARN, Font.PLAIN));
    }
    box.setAlignmentY(JComponent.TOP_ALIGNMENT);
    return box;
  }

  /** 一行 Key：状态点 + provider/名字 + 余额，右侧是健康状态文字。 */
  private JComponent keyRow(ProviderKey k) {
    JPanel row = transparent(new BorderLayout(8, 0));
    Color color = stateColor(k);
    JPanel left = transparent(new BorderLayout(8, 0));
    left.add(dot(color, 8), BorderLayout.WEST);
    JPanel text = transparent(null);
    text.setLayout(new BoxLayout(text, BoxLayout.Y_AXIS));
    text.add(label(k.providerId() + " / " + k.name(), 12, INK, Font.PLAIN));
    text.add(label(quotaHintLine(k), 11, MUTED, Font.PLAIN));
    left.add(text, BorderLayout.CENTER);
    row.add(left, BorderLayout.CENTER);
    JLabel state = label(stateText(k), 11, color, Font.PLAIN);
    row.add(state, BorderLayout.EAST);
    return row;
  }

  /** Key 的第二行：提示 + 剩余额度（new-api 系 billing 接口给的）。 */
  private String quotaHintLine(ProviderKey k) {
    UpstreamQuotaService.Quota q = quotas.cached(k.id());
    if (q == null) return k.hint();
    if (q.remainingUsd() != null) {
      return k.hint() + " · 剩 $" + String.format("%.2f", q.remainingUsd());
    }
    if (q.totalUsd() != null) {
      return k.hint() + " · 总 $" + String.format("%.2f", q.totalUsd());
    }
    return k.hint();
  }

  private String stateText(ProviderKey k) {
    return switch (k.health()) {
      case ProviderKey.HEALTHY -> "正常";
      case ProviderKey.HALF_OPEN -> "探活中";
      case ProviderKey.DEGRADED -> "降级 " + k.failStreak() + " 次";
      default -> {
        Long until = k.disabledUntil();
        long rest = until == null ? 0 : until - System.currentTimeMillis();
        yield rest > 0 ? "禁用 " + Math.max(1, rest / 60000) + " 分" : "禁用";
      }
    };
  }

  private static Color stateColor(ProviderKey k) {
    return switch (k.health()) {
      case ProviderKey.HEALTHY -> OK;
      case ProviderKey.HALF_OPEN, ProviderKey.DEGRADED -> WARN;
      default -> BAD;
    };
  }

  // ============================ 右键菜单 ============================

  private void showMenu() {
    SwingUtilities.invokeLater(() -> {
      if (panel != null) hidePanel("opened-menu");
      if (menuWindow == null) menuWindow = buildMenu();
      menuWindow.pack();
      menuWindow.setSize(menuWindow.getPreferredSize());

      Point p = MouseInfo.getPointerInfo() == null ? null : MouseInfo.getPointerInfo().getLocation();
      Rectangle screen = GraphicsEnvironment.getLocalGraphicsEnvironment().getMaximumWindowBounds();
      int x = p == null ? screen.x + screen.width - menuWindow.getWidth() - 12 : p.x - menuWindow.getWidth() / 2;
      int y = p == null ? screen.y + screen.height - menuWindow.getHeight() - 12 : p.y - menuWindow.getHeight() - 8;
      x = Math.max(screen.x + 8, Math.min(x, screen.x + screen.width - menuWindow.getWidth() - 8));
      y = Math.max(screen.y + 8, Math.min(y, screen.y + screen.height - menuWindow.getHeight() - 8));
      menuWindow.setLocation(x, y);
      menuWindow.setVisible(true);
      menuWindow.toFront();
      lastShownAt = System.currentTimeMillis();
      log.info("tray: show menu at {},{}", x, y);
    });
  }

  private void hideMenu(String reason) {
    if (menuWindow == null || !menuWindow.isVisible()) return;
    log.info("tray: hide menu ({})", reason);
    menuWindow.setVisible(false);
  }

  private JWindow buildMenu() {
    JWindow window = new JWindow();
    window.setAlwaysOnTop(true);
    window.setFocusableWindowState(false);
    window.setAutoRequestFocus(false);
    applyTranslucent(window);

    Card card = new Card();
    card.setLayout(new BoxLayout(card, BoxLayout.Y_AXIS));
    card.setBorder(BorderFactory.createEmptyBorder(SHADOW + 8, SHADOW + 8, SHADOW + 8, SHADOW + 8));
    card.add(menuItem("打开管理台", this::openAdmin));
    card.add(menuItem("复制接入地址", this::copyBaseUrl));
    card.add(menuGap());
    card.add(menuItem("刷新状态", this::refresh));
    card.add(menuGap());
    card.add(menuItem("退出 carpet", this::exitApp));
    window.setContentPane(card);
    return window;
  }

  private JComponent menuItem(String text, Runnable action) {
    JPanel item = new JPanel(new BorderLayout()) {
      private boolean hover;

      {
        setOpaque(false);
        addMouseListener(new MouseAdapter() {
          @Override
          public void mouseEntered(MouseEvent e) {
            hover = true;
            repaint();
          }

          @Override
          public void mouseExited(MouseEvent e) {
            hover = false;
            repaint();
          }

          @Override
          public void mouseReleased(MouseEvent e) {
            if (!SwingUtilities.isLeftMouseButton(e)) return;
            hideMenu("item-click");
            action.run();
          }
        });
        setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
      }

      @Override
      protected void paintComponent(Graphics g0) {
        if (!hover) return;
        Graphics2D g = (Graphics2D) g0.create();
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setColor(HOVER_BG);
        g.fill(new RoundRectangle2D.Float(0, 0, getWidth(), getHeight(), 10, 10));
        g.dispose();
      }
    };
    item.setBorder(BorderFactory.createEmptyBorder(8, 12, 8, 12));
    item.add(label(text, 13, INK, Font.PLAIN), BorderLayout.CENTER);
    return item;
  }

  private JComponent menuGap() {
    JPanel line = transparent(new BorderLayout());
    line.setBorder(BorderFactory.createEmptyBorder(5, 6, 5, 6));
    line.add(divider(), BorderLayout.CENTER);
    return line;
  }

  // ============================ 动作 ============================

  private void openAdmin() {
    browse(baseUrl + "/admin/");
  }

  private void copyBaseUrl() {
    Toolkit.getDefaultToolkit().getSystemClipboard().setContents(new StringSelection(baseUrl + "/v1"), null);
    if (icon != null) icon.setToolTip("已复制：" + baseUrl + "/v1");
  }

  private void exitApp() {
    log.info("tray: exit requested");
    if (context instanceof org.springframework.context.ConfigurableApplicationContext c) {
      c.close();
    }
    System.exit(0);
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

  // ============================ 数据 ============================

  private void refreshQuietly() {
    try {
      refresh();
    } catch (RuntimeException e) {
      log.debug("tray refresh failed: {}", e.toString());
    }
  }

  private void refresh() {
    long[] totals = todayTotals();
    List<ProviderKey> keys = providerKeys.findAll();
    String tip = tooltip(totals, keys);
    SwingUtilities.invokeLater(() -> {
      if (icon != null) icon.setToolTip(tip);
      if (panel != null && panel.isVisible()) fillPanel(totals, keys);
    });
  }

  private String tooltip(long[] t, List<ProviderKey> keys) {
    long usable = keys.stream().filter(k -> !ProviderKey.DISABLED.equals(k.health())).count();
    return String.format("carpet · 今日 %d 次 · %s tokens · %s%s · Key %d/%d 可用",
        t[0], human(t[1]), money(t[2]), t[3] > 0 ? " · 估算 " + t[3] + " 次" : "", usable, keys.size());
  }

  /** [请求数, tokens, 花费（微单位）, 估算条数] */
  private long[] todayTotals() {
    ZoneId zone = ZoneId.systemDefault();
    long from = LocalDate.now(zone).atStartOfDay(zone).toInstant().toEpochMilli();
    RequestLogRepository.Totals t = requestLogs.totals(from, System.currentTimeMillis());
    return new long[] {t.requests(), t.totalTokens(), Math.round(t.cost() * 1_000_000), t.estimatedRequests()};
  }

  // ============================ 组件小工具 ============================

  private JLabel label(String text, int size, Color color, int style) {
    JLabel label = new JLabel(text);
    label.setFont(new Font(uiFontName, style, size));
    label.setForeground(color);
    label.setAlignmentX(JComponent.LEFT_ALIGNMENT);
    return label;
  }

  private JLabel sectionTitle(String text, int count) {
    JLabel label = label(text + (count > 0 ? "（" + count + "）" : ""), 11, MUTED, Font.BOLD);
    label.setAlignmentX(JComponent.LEFT_ALIGNMENT);
    return label;
  }

  private JPanel transparent(java.awt.LayoutManager layout) {
    JPanel p = new JPanel(layout);
    p.setOpaque(false);
    p.setAlignmentX(JComponent.LEFT_ALIGNMENT);
    return p;
  }

  private JComponent vgap(int h) {
    return (JComponent) Box.createRigidArea(new Dimension(1, h));
  }

  private JComponent divider() {
    JPanel line = new JPanel() {
      @Override
      protected void paintComponent(Graphics g) {
        g.setColor(BORDER);
        g.fillRect(0, getHeight() / 2, getWidth(), 1);
      }
    };
    line.setOpaque(false);
    line.setPreferredSize(new Dimension(1, 1));
    line.setMaximumSize(new Dimension(Integer.MAX_VALUE, 1));
    line.setAlignmentX(JComponent.LEFT_ALIGNMENT);
    return line;
  }

  /** 小圆点：状态色 */
  private JComponent dot(Color color, int size) {
    JPanel d = new JPanel() {
      @Override
      protected void paintComponent(Graphics g0) {
        Graphics2D g = (Graphics2D) g0.create();
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setColor(color);
        g.fillOval(0, 0, size, size);
        g.dispose();
      }
    };
    d.setOpaque(false);
    d.setPreferredSize(new Dimension(size, size));
    d.setMaximumSize(new Dimension(size, size));
    d.setMinimumSize(new Dimension(size, size));
    return d;
  }

  /**
   * 跨显示器 DPI 适配：窗口从缩放比例 A 的显示器拖到缩放比例 B 的显示器时，
   * AWT 会保留物理像素尺寸但换用新的逻辑坐标系——原来的 400 逻辑像素在 150% 屏上
   * 只剩 267 逻辑像素宽，内容右、下两边直接被裁掉。
   * 修法：窗口所在 GraphicsConfiguration 变了（换屏了）就按逻辑尺寸重新 setSize，
   * AWT 会自己把逻辑尺寸换算成新屏幕的物理像素。
   */
  private void attachDpiAdapt(Window window) {
    window.addComponentListener(new ComponentAdapter() {
      private GraphicsConfiguration lastConfig;

      @Override
      public void componentMoved(ComponentEvent e) {
        GraphicsConfiguration gc = window.getGraphicsConfiguration();
        if (gc == null || gc.equals(lastConfig)) return;
        boolean first = lastConfig == null;
        lastConfig = gc;
        if (first) return; // 初始定位不算「换屏」
        Dimension pref = window.getPreferredSize();
        if (pref.width <= 0 || pref.height <= 0) return;
        SwingUtilities.invokeLater(() -> {
          if (!window.isShowing()) return;
          window.setSize(pref.width, pref.height);
          window.validate();
          window.repaint();
          log.debug("dpi adapt: re-sized to {}x{} on monitor change", pref.width, pref.height);
        });
      }
    });
  }

  /** 可拖动：按住卡片任意空白处移动窗口。 */
  private void attachDrag(Window window, JComponent handle) {    MouseAdapter adapter = new MouseAdapter() {
      @Override
      public void mousePressed(MouseEvent e) {
        dragAnchor = e.getPoint();
        dragging = true;
      }

      @Override
      public void mouseDragged(MouseEvent e) {
        if (dragAnchor == null) return;
        Point origin = window.getLocation();
        window.setLocation(origin.x + e.getX() - dragAnchor.x, origin.y + e.getY() - dragAnchor.y);
      }

      @Override
      public void mouseReleased(MouseEvent e) {
        dragAnchor = null;
        // 松手后再允许「失焦即关」，否则拖动结束时窗口会被自己关掉
        SwingUtilities.invokeLater(() -> dragging = false);
      }
    };
    handle.addMouseListener(adapter);
    handle.addMouseMotionListener(adapter);
  }

  /** 圆角白卡片 + 投影。窗口本身透明，圆角外面才是真的透明。 */
  static final class Card extends JPanel {
    Card() {
      setOpaque(false);
    }

    @Override
    protected void paintComponent(Graphics g0) {
      Graphics2D g = (Graphics2D) g0.create();
      g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
      float x = SHADOW;
      float y = SHADOW;
      float w = getWidth() - 2f * SHADOW;
      float h = getHeight() - 2f * SHADOW;
      // 投影：沿卡片边缘一圈圈往外扩散，越远越淡。
      // 关键是要跟着卡片的圆角走（半径同步变大），否则外圈就是一个方角暗块——看起来会像「没做圆角」。
      // 扩散只到 SHADOW-2，最外面 2px 什么都不画，窗口四角才是真透明。
      for (int k = SHADOW - 2; k >= 1; k--) {
        int alpha = Math.max(2, 7 - k / 2);
        g.setColor(new Color(15, 24, 40, alpha));
        g.fill(new RoundRectangle2D.Float(x - k, y - k + 1, w + 2f * k, h + 2f * k, RADIUS + 2f * k,
            RADIUS + 2f * k));
      }
      g.setColor(Color.WHITE);
      g.fill(new RoundRectangle2D.Float(x, y, w, h, RADIUS, RADIUS));
      g.setColor(BORDER);
      g.draw(new RoundRectangle2D.Float(x + .5f, y + .5f, w - 1, h - 1, RADIUS, RADIUS));
      g.dispose();
    }
  }

  // ============================ 环境适配 ============================

  /** 选一个真的能显示中文的字体：画成方块或乱码都不算过关。 */
  private static String pickUiFont() {
    for (String name : FONT_CANDIDATES) {
      Font font = new Font(name, Font.PLAIN, 12);
      // getFontName 会回落到别的字体（比如 Dialog），那种情况直接跳过
      if (!font.getFamily().equalsIgnoreCase(name) && !font.getName().equalsIgnoreCase(name)) continue;
      if (font.canDisplayUpTo(SAMPLE_CN) == -1) return name;
    }
    log.warn("no CJK-capable UI font found; falling back to Dialog (tray text may show boxes)");
    return Font.DIALOG;
  }

  private static boolean supportsTranslucency() {
    try {
      GraphicsDevice device = GraphicsEnvironment.getLocalGraphicsEnvironment().getDefaultScreenDevice();
      return device.isWindowTranslucencySupported(GraphicsDevice.WindowTranslucency.PERPIXEL_TRANSLUCENT);
    } catch (Throwable t) {
      return false;
    }
  }

  /** 支持逐像素透明才有真圆角；不支持就退回白底方角（能看清就行，不能崩）。 */
  private void applyTranslucent(Window window) {
    if (!translucent) return;
    try {
      window.setBackground(new Color(0, 0, 0, 0));
    } catch (Throwable t) {
      translucent = false;
      log.debug("per-pixel translucency rejected: {}", t.toString());
    }
  }

  /** 面板出现在托盘图标附近（鼠标位置），并夹在可视区域内。 */
  private void positionNearTray(Window window) {
    Point p = MouseInfo.getPointerInfo() == null ? null : MouseInfo.getPointerInfo().getLocation();
    Rectangle screen = GraphicsEnvironment.getLocalGraphicsEnvironment().getMaximumWindowBounds();
    int w = window.getWidth();
    int h = window.getHeight();
    int x = p == null ? screen.x + screen.width - w - 12 : p.x - w + 24;
    int y = p == null ? screen.y + screen.height - h - 12 : p.y - h - 10;
    x = Math.max(screen.x + 8, Math.min(x, screen.x + screen.width - w - 8));
    y = Math.max(screen.y + 8, Math.min(y, screen.y + screen.height - h - 8));
    window.setLocation(x, y);
  }

  /** 程序画图标：不额外塞二进制资源，颜色跟着品牌走。 */
  private static Image createIcon(Dimension size) {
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

  /** 传入微单位金额（百万分之一），输出可读金额。 */
  private static String money(long micro) {
    double d = micro / 1_000_000d;
    if (d == 0) return "0";
    if (d < 0.01) return String.format("%.4f", d);
    return String.format("%.2f", d);
  }

  @PreDestroy
  public void stop() {
    // 没启动过就什么都不做：哪怕只是一句 SwingUtilities.invokeLater，也会把 AWT/EDT 拉起来，
    // 然后在 JVM 关机钩子里拖住退出（测试里就是白等 30 秒被 Surefire 强杀）
    if (timer == null && icon == null && panel == null && menuWindow == null) return;
    if (timer != null) timer.shutdownNow();
    if (icon != null && tray != null) tray.remove(icon);
    SwingUtilities.invokeLater(() -> {
      if (panel != null) panel.dispose();
      if (menuWindow != null) menuWindow.dispose();
    });
  }
}
