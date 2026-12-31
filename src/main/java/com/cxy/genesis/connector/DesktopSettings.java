package com.cxy.genesis.connector;

import java.net.URI;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;

import static com.cxy.genesis.connector.Json.*;

/** 只保存桌面表单中的非敏感字段。激活码和设备密钥不能进入此记录。 */
record DesktopSettings(String api, String connector, String site, String stationId, String library,
                       String gateway, String session, String work, boolean demo, String panelDatabase) {
    static DesktopSettings defaults(Path home) {
        return new DesktopSettings("", "C-01", "SITE-01", "WS-01", "LIB-A",
                "", "", home.resolve("work").toString(), false, "");
    }

    static DesktopSettings load(Path file) throws Exception {
        return JSON.treeToValue(read(file), DesktopSettings.class);
    }

    // 只建议标准安装目录。多套安装时由操作员选择，不自动执行搜索到的程序。
    static String findGateway() {
        var roots = new LinkedHashSet<Path>();
        for (String key : List.of("GENESIS_DIR", "GENESIS_EDIR")) {
            String value = System.getenv(key);
            if (value != null && !value.isBlank()) {
                try {
                    Path p = Path.of(value);
                    if (p.isAbsolute()) roots.add(p.endsWith("e100") ? p.getParent() : p);
                } catch (InvalidPathException ignored) { /* 仍可手动选择 */ }
            }
        }
        for (String disk : List.of("C:/", "D:/", "E:/", "F:/")) {
            for (String folder : List.of("genesis", "genesis10")) roots.add(Path.of(disk, folder));
        }
        var matches = roots.stream().map(p -> p.resolve("e100/misc/gateway.exe").normalize())
                .distinct().filter(Files::isRegularFile).toList();
        return matches.size() == 1 ? matches.getFirst().toString() : "";
    }

    Path executable() {
        Path exe = Path.of(gateway).normalize();
        check(exe.isAbsolute() && !exe.toString().startsWith("\\\\") && exe.getFileName() != null
                && "gateway.exe".equalsIgnoreCase(exe.getFileName().toString())
                && Files.isRegularFile(exe), "CONFIGURE_GENESIS_COMMAND");
        return exe;
    }

    Path directory() {
        Path path = Path.of(work).normalize();
        check(path.isAbsolute() && !path.toString().startsWith("\\\\") && path.getParent() != null, "CAM_UNSAFE_WORK_DIR");
        PanelBatch.path(path);
        Path exe = executable();
        if (exe.endsWith("e100/misc/gateway.exe")) {
            Path root = exe.getParent().getParent().getParent();
            check(!path.startsWith(root.resolve("fw")) && !path.startsWith(root.resolve("e100"))
                    && !path.startsWith(root.resolve("sys")), "CAM_UNSAFE_WORK_DIR");
        }
        return path;
    }

    private String database() throws Exception {
        Path exe = executable();
        check(exe.endsWith("e100/misc/gateway.exe"), "CAM_DATABASE_MISMATCH");
        return PanelWriter.databaseName(exe.getParent().getParent().getParent());
    }

    private Station build(URI base, String db, int timeout) {
        var genesis = new Station.Genesis(Station.Mode.GATEWAY, "genesis10-read",
                List.of(executable().toString()), session, Duration.ofSeconds(timeout), db);
        return new Station(connector, site, stationId, List.of(library), base, directory(),
                Duration.ofSeconds(5), genesis, demo);
    }

    Station online() throws Exception {
        check(session.matches("[\\w.-]+@[\\w.-]+"), "CAM_SESSION_UNAVAILABLE");
        String db = panelDatabase.isEmpty() ? null : panelDatabase;
        if (db != null) check(db.equals(database()), "CAM_DATABASE_MISMATCH");
        Station result = build(URI.create(api), db, 120);
        result.validate(true);
        return result;
    }

    record Detection(List<String> sessions, String database) {}

    // WHO 不写工程，也不向 AI 服务器上报其他人的会话。未识别到单库时仍允许取图。
    Detection detect() throws Exception {
        Station local = build(null, null, 12);
        local.validate(false);
        List<String> sessions = new ArrayList<>();
        ConnectorApplication.exclusive(local.root(), () -> {
            check(!unresolved(local.root()), "CAM_UNRESOLVED_TASK");
            new Cam(local).probe().path("sessions").forEach(name -> sessions.add(name.asText()));
        });
        String name;
        try {
            name = database();
        } catch (java.io.IOException | Fault e) {
            name = "";
        }
        return new Detection(sessions, name);
    }

    static boolean unresolved(Path dir) {
        return !Files.notExists(dir.resolve("pending.json")) || !Files.notExists(dir.resolve("panel-write.lock"));
    }

    // 持有目标工作目录锁时调用。不能改目录绕过未完成任务，也不能把待对账任务切到另一套配置。
    void checkTransition(Path file) throws Exception {
        if (Files.exists(file)) {
            DesktopSettings old = load(file);
            if (old.equals(this)) return;
            check(!unresolved(Path.of(old.work)), "CAM_UNRESOLVED_TASK");
        }
        check(!unresolved(directory()), "CAM_UNRESOLVED_TASK");
    }

    void saveConfig(Path file) throws Exception {
        checkTransition(file);
        save(file, JSON.writerWithDefaultPrettyPrinter().writeValueAsBytes(this));
    }
}
