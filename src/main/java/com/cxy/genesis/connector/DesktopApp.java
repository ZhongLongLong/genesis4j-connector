package com.cxy.genesis.connector;

import com.sun.jna.Native;
import com.sun.jna.Platform;
import com.sun.jna.platform.win32.Crypt32Util;
import com.sun.jna.platform.win32.Kernel32;
import com.sun.jna.platform.win32.WinError;
import org.slf4j.LoggerFactory;
import org.springframework.boot.SpringApplication;

import javax.swing.*;
import javax.swing.border.EmptyBorder;
import java.awt.*;
import java.awt.event.*;
import java.awt.image.BufferedImage;
import java.nio.file.*;
import java.util.Arrays;

import static com.cxy.genesis.connector.Json.*;

/** Windows 交互用户会话中的连接器。桌面和命令行使用相同的 Poller、设备身份和工作目录锁。 */
final class DesktopApp {
    private static final String TITLE = "拼板助手 · Genesis 连接器";
    private static final Color GREEN = new Color(0x087C68), BLUE = new Color(0x2467C2),
            AMBER = new Color(0x975600), RED = new Color(0xB53333);
    private final Path config, logFile;
    private final JFrame window = new JFrame(TITLE);
    private final DesktopForm form = new DesktopForm();
    private final JButton detect = new JButton("检测环境"), connect = new JButton("保存并连接");
    private final JLabel headline = new JLabel(), detail = new JLabel();
    private final Timer refresh = new Timer(650, e -> updateStatus());
    private TrayIcon tray;
    private Poller poller;
    private boolean busy, stopping, exiting;
    private DesktopSettings saved;

    // 打包机直接运行生成的 EXE，验证私有 JVM、Swing 与 JNA。只加密一段测试数据，不接触现场配置。
    static void selfCheck() {
        try {
            check(Platform.isWindows() && Runtime.version().feature() == 21 && Boolean.getBoolean("genesis.desktop"),
                    "INVALID_DESKTOP_RUNTIME");
            byte[] sample = {1, 2, 3};
            check(Arrays.equals(sample, Crypt32Util.cryptUnprotectData(Crypt32Util.cryptProtectData(sample))),
                    "DPAPI_TEST_FAILED");
            SwingUtilities.invokeAndWait(() -> new DesktopForm().fill(DesktopSettings.defaults(Path.of("."))));
        } catch (Exception | LinkageError e) {
            System.err.println("Desktop check failed: " + e.getClass().getSimpleName());
            System.exit(1);
        }
        System.exit(0);
    }

    static void launch() {
        try {
            check(Platform.isWindows(), "WINDOWS_REQUIRED");
            // 安装器也检查此互斥量，避免更新时结束正在操作工程的进程。
            var mutex = Kernel32.INSTANCE.CreateMutex(null, false, "Local\\Zacye.GenesisConnector");
            int error = Native.getLastError();
            check(mutex != null, "DESKTOP_MUTEX_FAILED");
            check(error != WinError.ERROR_ALREADY_EXISTS, "DESKTOP_ALREADY_RUNNING");
            Runtime.getRuntime().addShutdownHook(new Thread(() -> Kernel32.INSTANCE.CloseHandle(mutex)));
            Path home = Path.of(System.getenv("LOCALAPPDATA"), "Zacye", "GenesisConnectorData");
            Files.createDirectories(home.resolve("logs"));
            var boot = new SpringApplication(ConnectorApplication.class);
            boot.setHeadless(false);
            // 避免从快捷方式的工作目录加载别的 application.yml。
            boot.run("--spring.config.location=classpath:/application.yml",
                    "--logging.file.name=" + home.resolve("logs/connector.log"),
                    "--logging.logback.rollingpolicy.max-history=14",
                    "--logging.logback.rollingpolicy.max-file-size=5MB",
                    "--logging.logback.rollingpolicy.total-size-cap=70MB");
            SwingUtilities.invokeAndWait(() -> {
                try {
                    UIManager.setLookAndFeel(UIManager.getSystemLookAndFeelClassName());
                } catch (ReflectiveOperationException | UnsupportedLookAndFeelException ignored) {
                    // Windows 主题不可用时保留 Swing 默认主题。
                }
                new DesktopApp(home).open(home);
            });
        } catch (Exception | LinkageError e) {
            String msg = e instanceof Exception x ? message(reason(x)) : "Windows 组件加载失败，请核对系统架构。";
            if (!GraphicsEnvironment.isHeadless()) JOptionPane.showMessageDialog(null, msg, TITLE, JOptionPane.ERROR_MESSAGE);
            System.err.println(msg);
            System.exit(1);
        }
    }

    private DesktopApp(Path home) {
        config = home.resolve("settings.json");
        logFile = home.resolve("logs/connector.log");
        window.setDefaultCloseOperation(WindowConstants.DO_NOTHING_ON_CLOSE);
        window.addWindowListener(new WindowAdapter() {
            @Override public void windowClosing(WindowEvent e) {
                if (tray == null) exit();
                else window.setVisible(false);
            }
        });
        var body = new JPanel(new BorderLayout(0, 8));
        body.setBorder(new EmptyBorder(14, 16, 10, 16));
        var banner = new JPanel(new GridLayout(2, 1, 0, 4));
        banner.setBackground(Color.WHITE);
        banner.setBorder(new EmptyBorder(10, 12, 10, 12));
        headline.setFont(headline.getFont().deriveFont(Font.BOLD, 17f));
        banner.add(headline);
        banner.add(detail);
        body.add(banner, BorderLayout.NORTH);
        var scroll = new JScrollPane(form, JScrollPane.VERTICAL_SCROLLBAR_AS_NEEDED,
                JScrollPane.HORIZONTAL_SCROLLBAR_NEVER);
        scroll.setBorder(null);
        scroll.getVerticalScrollBar().setUnitIncrement(18);
        body.add(scroll, BorderLayout.CENTER);

        var actions = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 0));
        actions.add(button("任务目录", this::openWork));
        actions.add(button("查看日志", () -> reveal(logFile)));
        detect.addActionListener(e -> checkConnection());
        connect.addActionListener(e -> {
            if (poller != null) stop();
            else start(form.settings(), false);
        });
        actions.add(detect);
        actions.add(connect);
        actions.add(button("退出", this::exit));
        body.add(actions, BorderLayout.SOUTH);
        window.setContentPane(body);
        window.setIconImage(icon(GREEN));
        window.pack();
        var bounds = GraphicsEnvironment.getLocalGraphicsEnvironment().getMaximumWindowBounds();
        window.setSize(Math.min(744, bounds.width), Math.min(window.getHeight() + 20, bounds.height));
        window.setLocationRelativeTo(null);
        installTray();
    }

    private void open(Path home) {
        try {
            if (Files.exists(config)) {
                saved = DesktopSettings.load(config);
                form.fill(saved);
                if (tray == null) show();
                start(saved, true);
            } else {
                form.fill(DesktopSettings.defaults(home));
                status(AMBER, "首次设置", "确认 Gateway 和工作目录，点击「检测环境」，再填写平台地址及工作站信息。");
                show();
                Thread.startVirtualThread(() -> {
                    String file = DesktopSettings.findGateway();
                    SwingUtilities.invokeLater(() -> form.suggestGateway(file));
                });
            }
        } catch (Exception e) {
            JOptionPane.showMessageDialog(window, "配置无法读取，已保留原文件。请检查 " + config, TITLE, JOptionPane.ERROR_MESSAGE);
            quit();
        }
    }

    private void show() {
        window.setVisible(true);
        window.setState(Frame.NORMAL);
        window.toFront();
    }

    private static JButton button(String title, Runnable action) {
        var b = new JButton(title);
        b.addActionListener(e -> action.run());
        return b;
    }

    private static MenuItem item(String title, Runnable action) {
        var i = new MenuItem(title);
        i.addActionListener(e -> action.run());
        return i;
    }

    private void installTray() {
        if (!SystemTray.isSupported()) return;
        var menu = new PopupMenu();
        menu.add(item("连接状态与配置", this::show));
        menu.add(item("检查连接", this::checkConnection));
        menu.add(item("打开任务目录", this::openWork));
        menu.add(item("查看日志", () -> reveal(logFile)));
        menu.addSeparator();
        menu.add(item("安全退出", this::exit));
        tray = new TrayIcon(icon(AMBER), TITLE, menu);
        tray.setImageAutoSize(true);
        tray.addActionListener(e -> show());
        try {
            SystemTray.getSystemTray().add(tray);
        } catch (AWTException e) {
            tray = null; // 无托盘时保留主窗口，防止隐藏后无法退出。
        }
    }

    private static BufferedImage icon(Color color) {
        var image = new BufferedImage(32, 32, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = image.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setColor(color);
        g.fillRoundRect(1, 1, 30, 30, 10, 10);
        g.setColor(Color.WHITE);
        for (int y = 7; y <= 21; y += 7) g.fillRoundRect(7, y, 18, 4, 3, 3);
        g.dispose();
        return image;
    }

    private void status(Color color, String title, String text) {
        if (tray != null) {
            if (!color.equals(headline.getForeground())) tray.setImage(icon(color));
            tray.setToolTip(TITLE + "\n" + title + "\n" + text);
        }
        headline.setForeground(color);
        headline.setText(title);
        detail.setText(text);
        detail.setToolTipText(text);
    }

    private void updateStatus() {
        if (poller == null || stopping) return;
        var state = poller.status();
        String line = saved.stationId() + "    ·    AI " + (state.connected() ? "已连接" : "未连接") +
                "    ·    Genesis " + (state.ready() ? "已连接" : "等待会话") +
                "    ·    " + (state.writable() ? "已登记回写" : "只读") +
                "    ·    上次回执 " + state.lastResult();
        if (!state.problem().isBlank()) {
            status(RED, message(state.problem()), line);
        } else if (!state.phase().equals("IDLE")) {
            String phase = switch (state.phase()) {
                case "UPLOADING" -> "正在上传图层";
                case "REPORTING" -> "正在提交任务结果";
                default -> "正在处理 Genesis 任务";
            };
            status(BLUE, phase, line);
        } else if (state.registered()) {
            status(GREEN, "工作站就绪 · 等待任务", line);
        } else {
            status(AMBER, state.ready() ? "正在登记工作站" : "等待 Genesis 登录并匹配会话", line);
        }
    }

    private void controls(boolean working) {
        busy = working;
        form.edit(!busy && poller == null);
        detect.setEnabled(!busy);
        connect.setEnabled(!busy);
        detect.setText(poller == null ? "检测环境" : "检查连接");
        connect.setText(poller == null ? "保存并连接" : "暂停并修改");
    }

    private void checkConnection() {
        show();
        if (busy) return;
        if (poller != null) {
            poller.checkConnection();
            status(BLUE, "已请求检查", "当前任务结束后复查 Gateway 和平台连接。");
            return;
        }
        var input = form.settings();
        controls(true);
        status(BLUE, "正在检查 Genesis", "查询会话及物理库，不会修改工程或领取任务。");
        Thread.startVirtualThread(() -> {
            try {
                var result = input.detect();
                SwingUtilities.invokeLater(() -> {
                    form.detected(result);
                    controls(false);
                    boolean match = result.sessions().contains(form.settings().session());
                    status(match ? GREEN : AMBER, match ? "已匹配 Genesis 会话" : "请登录 Genesis 或选择正确的会话",
                            "检测到 " + result.sessions().size() + " 个会话。"
                            + (result.database().isEmpty() ? "未识别到受支持的单库，仅可取图。" : "请核对物理库，回写需单独勾选。")
                            + "保存后验证 AI 连接。");
                });
            } catch (Exception e) { failed(e); }
        });
    }

    private void start(DesktopSettings next, boolean automatic) {
        if (!automatic && (next.demo() || !next.panelDatabase().isBlank()) && !next.equals(saved)) {
            String note = (next.demo() ? "演示模式使用明文 HTTP，仅限隔离网络。\n" : "")
                    + (!next.panelDatabase().isBlank() ? "允许按平台任务在 " + next.panelDatabase() + " 库新建拼板工程。\n" : "");
            if (JOptionPane.showConfirmDialog(window, note + "确认使用以上设置？", TITLE,
                    JOptionPane.OK_CANCEL_OPTION, JOptionPane.WARNING_MESSAGE) != JOptionPane.OK_OPTION) return;
        }
        char[] code = form.takeCode();
        controls(true);
        status(BLUE, "正在启动", "核对工作站配置和设备凭据…");
        Thread.ofPlatform().name("desktop-connector").start(() -> {
            try {
                Station station = next.online();
                ConnectorApplication.exclusive(station.root(), () -> {
                    next.checkTransition(config);
                    if (code.length > 0) {
                        check(Files.notExists(station.root().resolve("device.dpapi")), "ALREADY_ACTIVATED");
                        check(!DesktopSettings.unresolved(station.root()), "CAM_UNRESOLVED_TASK");
                        Device.activate(station, code);
                    }
                    var api = new CamApi(station, station.lanDemo() ? null : Device.load(station));
                    if (!automatic) next.saveConfig(config);
                    var active = new Poller(station, api);
                    SwingUtilities.invokeLater(() -> {
                        saved = next;
                        poller = active;
                        controls(false);
                        refresh.start();
                        updateStatus();
                    });
                    active.serve(false);
                });
                SwingUtilities.invokeLater(() -> {
                    idle();
                    if (exiting) quit();
                    else status(AMBER, "已暂停", "修改后点击「保存并连接」。下次启动时将按保存的配置自动连接。");
                });
            } catch (Exception e) {
                failed(e);
            } finally {
                Arrays.fill(code, '\0');
            }
        });
    }

    private void idle() {
        refresh.stop();
        stopping = false;
        poller = null;
        controls(false);
    }

    private void failed(Exception e) {
        String reason = reason(e);
        LoggerFactory.getLogger(DesktopApp.class).warn("工作站操作失败 {}", reason);
        SwingUtilities.invokeLater(() -> {
            idle();
            exiting = false;
            status(RED, message(reason), "操作未完成 · " + reason + "    请核对配置或查看日志。");
            show();
        });
    }

    private static String message(String code) {
        return switch (code) {
            case "DESKTOP_ALREADY_RUNNING" -> "连接器已启动，请双击任务栏托盘图标。";
            case "CONFIGURE_GENESIS_COMMAND" -> "请选择 Genesis 10 的 gateway.exe";
            case "CONFIGURE_HTTPS_API_BASE", "IllegalArgumentException" -> "请填写完整的 HTTPS 接口地址";
            case "CONFIGURE_LAN_DEMO_API_BASE" -> "请核对演示地址、端口和接口路径";
            case "INVALID_ID", "CONFIGURE_LIBRARY" -> "请核对四个平台标识";
            case "CAM_SESSION_UNAVAILABLE" -> "请先检测并选择 Genesis 登录会话";
            case "CAM_UNSAFE_WORK_DIR" -> "工作目录须为独立的本地英文路径，不能有空格";
            case "CAM_DATABASE_MISMATCH" -> "请重新检测物理库，或取消回写";
            case "RUN_ACTIVATE_FIRST" -> "请填写本工作站的一次性激活码";
            case "ALREADY_ACTIVATED" -> "此目录已有凭据，请将激活码留空";
            case "STATION_ALREADY_RUNNING" -> "工作目录正被其他连接器占用";
            case "CAM_PANEL_LOCKED", "CAM_UNRESOLVED_TASK" -> "尚有待核查的任务，请保留原目录和锁，联系现场负责人";
            case "Win32Exception" -> "请核对 Windows 登录账户、平台地址和设备绑定";
            case "CAM_HTTP_403", "DEVICE_UNAUTHORIZED" -> "请核对激活码、设备身份或演示 IP 授权";
            case "CAM_HTTP_409" -> "平台状态冲突，请核对是否已经激活或有待对账的任务";
            case "CAM_PROCESS_FAILED", "CAM_TIMEOUT" -> "请检查 Genesis 是否已登录、Gateway 是否可用";
            case "ConnectException", "HttpConnectTimeoutException", "HttpTimeoutException" -> "无法连接拼板助手，请核对地址和网络";
            default -> "连接异常 · " + code;
        };
    }

    private void stop() {
        stopping = true;
        controls(true);
        status(AMBER, "等待安全停止", "当前操作完成后释放工作目录，请勿强制结束进程。");
        poller.stop();
    }

    private void exit() {
        if (busy) {
            show();
            return;
        }
        if (poller == null) quit();
        else {
            exiting = true;
            stop();
        }
    }

    private void quit() {
        if (tray != null) SystemTray.getSystemTray().remove(tray);
        window.dispose();
        System.exit(0);
    }

    private void openWork() {
        try {
            Path dir = Path.of(form.settings().work());
            if (!dir.isAbsolute() || !Files.isDirectory(dir)) throw new IllegalArgumentException();
            reveal(dir);
        } catch (IllegalArgumentException e) {
            status(AMBER, "请核对工作目录", "查找任务时请使用取图时的工作目录。");
        }
    }

    private void reveal(Path path) {
        try {
            if (!Files.exists(path)) throw new java.io.FileNotFoundException();
            Desktop.getDesktop().open(path.toFile());
        } catch (Exception e) {
            JOptionPane.showMessageDialog(window, "无法打开，请核对路径\n" + path, TITLE, JOptionPane.INFORMATION_MESSAGE);
        }
    }
}
