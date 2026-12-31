package com.cxy.genesis.connector;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.*;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;

import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.util.List;

import static com.cxy.genesis.connector.Json.*;

/**
 * 连接器的启动入口。Spring Boot 负责装配配置和命令行参数，实际工作从 start 开始。
 * 本程序运行在能访问 Genesis 的工作站上。在线时由它主动向平台领任务，浏览器无需直连工作站。
 * 想先了解一次取图，可从 local 读起，再跟进 {@link Poller} 和 {@link TaskRunner}。
 */
@SpringBootApplication
@EnableConfigurationProperties(Station.class)
public class ConnectorApplication {
    private static final Logger log = LoggerFactory.getLogger(ConnectorApplication.class);

    public static void main(String[] args) {
        if (List.of(args).contains("--desktop-check")) {
            DesktopApp.selfCheck();
            return;
        }
        if (Boolean.getBoolean("genesis.desktop") || List.of(args).contains("--desktop")) {
            DesktopApp.launch();
            return;
        }
        try (var context = SpringApplication.run(ConnectorApplication.class, args)) {
            start(context.getBean(Station.class), context.getBean(ApplicationArguments.class));
        } catch (Exception e) {
            log.error("连接器停止，原因 {}。请检查 application.yml 和现场环境，详见 README", reason(e));
            System.exit(1);
        }
    }

    /** 选择一次启动要做的事。无模式参数时持续轮询，--once 也走在线流程，但只处理一轮。 */
    static void start(Station station, ApplicationArguments args) throws Exception {
        var modes = List.of("activate","probe","read","preview","once").stream().filter(args::containsOption).toList();
        check(modes.size() <= 1, "CHOOSE_ONE_MODE");
        // 这里的“本地”只表示无需平台。探测和试读仍会启动现场配置的 Gateway 或适配程序。
        boolean offline = args.containsOption("probe") || args.containsOption("read") || args.containsOption("preview");
        station.validate(!offline);
        check(!station.lanDemo() || !args.containsOption("activate"), "LAN_DEMO_DISABLED_ACTIVATION");
        exclusive(station.root(), () -> {
            if (args.containsOption("activate")) {
                Device.activate(station);
                log.info("设备已激活，请使用同一 Windows 账户启动连接器");
            } else if (offline) {
                local(station, args);
            } else {
                if (station.lanDemo()) log.warn("局域网演示模式，明文传输，不使用设备凭据 {}", station.apiBase());
                CamApi api = new CamApi(station, station.lanDemo() ? null : Device.load(station));
                new Poller(station, api).serve(args.containsOption("once"));
            }
        });
    }

    @FunctionalInterface
    interface Work { void run() throws Exception; }

    // 桌面和命令行必须共用同一把工作目录锁，文件存在不代表进程仍持有锁。
    static void exclusive(Path root, Work work) throws Exception {
        Files.createDirectories(root);
        try (var channel = FileChannel.open(root.resolve("station.lock"), StandardOpenOption.CREATE,
                StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS); var lock = channel.tryLock()) {
            check(lock != null, "STATION_ALREADY_RUNNING");
            work.run();
        } catch (java.nio.channels.OverlappingFileLockException e) {
            throw new Fault("STATION_ALREADY_RUNNING");
        }
    }

    /**
     * 不经平台，先检查会话，再用命令行的 Job 和 Step 组装一份最小取图请求。
     * 现场可用这条路径区分 Genesis 读取问题和平台通信问题。
     */
    private static void local(Station s, ApplicationArguments args) throws Exception {
        Cam cam = new Cam(s);
        ObjectNode status = cam.probe();
        log.info("本地探测 {}", status);
        check(Poller.ready(status), "CAM_SESSION_UNAVAILABLE");
        // 仅探测到这里就结束。能看到会话，还不能说明有权读取某个具体工程。
        if (args.containsOption("probe")) return;
        boolean preview = args.containsOption("preview");
        var task = object().put("operation", preview ? Task.PREVIEW : "READ_PCS").put("taskId", "local").put("attemptNo", 1);
        check(status.path("operations").valueStream().anyMatch(task.path("operation")::equals), "CAM_OPERATION_NOT_SUPPORTED");
        var target = task.putObject("target");
        for (String name : List.of("job","step")) {
            var values = args.getOptionValues(name);
            check(values != null && values.size() == 1, "MISSING_" + name);
            target.put(name, Json.id(values.getFirst()));
        }
        // 本地命令没有选库参数，不能在多个库中替用户决定读取哪一个同名 Job。
        check(s.libraryIds().size() == 1, "LOCAL_READ_ONE_LIBRARY_ONLY");
        target.put("libraryId", s.libraryIds().getFirst()).put("productCode", target.path("job").asText());
        if (preview) task.set("requiredOutputs", JSON.valueToTree(Task.PREVIEW_OUTPUTS));
        else task.putArray("requiredOutputs").add("PROFILE").add("DATUM").add("MATRIX")
                .add("TOP_COPPER").add("DRILL").add("LAYER_SET");
        var dir = Files.createTempDirectory(s.root(), preview ? "preview-" : "local-");
        log.info("本地试读目录 {}", dir);
        // 与在线任务共用取数和校验。此处不上传，所以清单用 file 记录本地文件名，方便逐份核对。
        var output = cam.execute(dir, task);
        CamExport.validate(new Task(task), dir, output);
        save(dir.resolve("manifest.json"), JSON.writerWithDefaultPrettyPrinter().writeValueAsBytes(output));
        if (preview) log.info("仅供预览，未上传，提示 {}", output.path("warnings"));
        else log.info("本地试读通过，共 {} 份文件，未上传", output.path("files").size());
    }
}
