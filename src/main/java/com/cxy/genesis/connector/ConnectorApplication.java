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

@SpringBootApplication
@EnableConfigurationProperties(Station.class)
public class ConnectorApplication {
    private static final Logger log = LoggerFactory.getLogger(ConnectorApplication.class);

    public static void main(String[] args) {
        try (var context = SpringApplication.run(ConnectorApplication.class, args)) {
            start(context.getBean(Station.class), context.getBean(ApplicationArguments.class));
        } catch (Exception e) {
            log.error("连接器停止，原因 {}。请检查 application.yml 和现场环境，详见 README", reason(e));
            System.exit(1);
        }
    }

    static void start(Station station, ApplicationArguments args) throws Exception {
        var modes = List.of("activate","probe","read","preview","once").stream().filter(args::containsOption).toList();
        check(modes.size() <= 1, "CHOOSE_ONE_MODE");
        boolean offline = args.containsOption("probe") || args.containsOption("read") || args.containsOption("preview");
        station.validate(!offline);
        check(!station.lanDemo() || !args.containsOption("activate"), "LAN_DEMO_DISABLED_ACTIVATION");
        Files.createDirectories(station.root());
        try (var channel = FileChannel.open(station.root().resolve("station.lock"), StandardOpenOption.CREATE,
                StandardOpenOption.WRITE); var lock = channel.tryLock()) {
            check(lock != null, "STATION_ALREADY_RUNNING");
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
        }
    }

    private static void local(Station s, ApplicationArguments args) throws Exception {
        Cam cam = new Cam(s);
        ObjectNode status = cam.probe();
        log.info("本地探测 {}", status);
        check(Poller.ready(status), "CAM_SESSION_UNAVAILABLE");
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
        check(s.libraryIds().size() == 1, "LOCAL_READ_ONE_LIBRARY_ONLY");
        target.put("libraryId", s.libraryIds().getFirst()).put("productCode", target.path("job").asText());
        if (preview) task.set("requiredOutputs", JSON.valueToTree(Task.PREVIEW_OUTPUTS));
        else task.putArray("requiredOutputs").add("PROFILE").add("DATUM").add("MATRIX")
                .add("TOP_COPPER").add("DRILL").add("LAYER_SET");
        var dir = Files.createTempDirectory(s.root(), preview ? "preview-" : "local-");
        log.info("本地试读目录 {}", dir);
        var output = cam.execute(dir, task);
        CamExport.validate(new Task(task), dir, output);
        save(dir.resolve("manifest.json"), JSON.writerWithDefaultPrettyPrinter().writeValueAsBytes(output));
        if (preview) log.info("仅供预览，未上传，提示 {}", output.path("warnings"));
        else log.info("本地试读通过，共 {} 份文件，未上传", output.path("files").size());
    }
}
