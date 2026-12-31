package com.cxy.genesis.connector;

import com.fasterxml.jackson.databind.node.ObjectNode;

import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;

import static com.cxy.genesis.connector.Json.*;

/**
 * 连接器与现场程序之间的入口。先通过 probe 确认会话和支持的操作，再由 execute 发起具体任务。
 * Gateway 每次接收一条查询，SCRIPT 适配程序一次接收整份请求。两种入口都在本机单独的进程中运行。
 */
final class Cam {
    private final Station station;
    private final Station.Genesis config;

    Cam(Station station) {
        this.station = station;
        this.config = station.genesis();
    }

    /** 本地探测与在线能力登记复用此方法。每次都创建临时目录，避免读到上次探测的输出。 */
    ObjectNode probe() throws Exception {
        Path dir = Files.createTempDirectory(station.root(), "probe-");
        try {
            ObjectNode status;
            if (config.mode() == Station.Mode.GATEWAY) {
                // WHO 返回当前可见的会话名。要与配置逐字匹配，不能看到任意会话就开始读取。
                String who = run(dir, "WHO");
                var sessions = Arrays.stream(who.split("\\s+"))
                        .filter(s -> s.matches("[\\w.-]+@[\\w.-]+")).toList();
                boolean ready = config.session() != null && sessions.contains(config.session());
                status = object().put("sessionReady", ready).put("seatStatus", "UNKNOWN");
                status.set("sessions", JSON.valueToTree(sessions));
                status.putArray("operations").add("READ_PCS").add(Task.PREVIEW);
                if (config.panelEnabled() && ready && sessions.size() == 1 && Files.notExists(station.panelLock()))
                    status.withArray("operations").add(Task.WRITE);
            } else {
                // SCRIPT 由现场程序报告席位和能力，只保留登记所需字段。原稿预览目前只由 Gateway 提供。
                status = script(dir, object().put("operation", "PROBE"));
                status.retain("sessionReady", "seatAvailable", "operations", "build");
            }
            var ops = status.path("operations");
            check(ops.isArray() && !ops.isEmpty(), "CAM_NO_OPERATION");
            if (config.mode() == Station.Mode.SCRIPT)
                ops.forEach(op -> check(Set.of("READ_PCS", "VERIFY_PANEL").contains(op.asText()), "CAM_BAD_OPERATION"));
            return status;
        } finally {
            // 探测目录由本进程新建，只有约定的探测文件。
            for (String name : List.of("stdout", "request.json", "response.json")) Files.deleteIfExists(dir.resolve(name));
            Files.deleteIfExists(dir);
        }
    }

    /** 按任务类型挑选现场程序需要的字段。设备令牌和平台租约不需要传到 Genesis。 */
    ObjectNode execute(Path dir, ObjectNode task) throws Exception {
        if (new Task(task).writePanel()) {
            check(config.panelEnabled(), "CAM_OPERATION_NOT_SUPPORTED");
            return new PanelWriter(station, this, dir, task).execute();
        }
        ObjectNode req = task.deepCopy().retain("taskId", "attemptNo", "operation", "target", "requiredOutputs",
                "planId", "camSnapshotIds", "placementRef", "placements", "traceId");
        boolean preview = new Task(req).preview();
        check(!preview || config.mode() == Station.Mode.GATEWAY, "CAM_OPERATION_NOT_SUPPORTED");
        // 取图只需知道去哪读、要读什么。复核只需方案、快照和拼板坐标。
        if (preview || "READ_PCS".equals(req.path("operation").asText())) {
            req.remove(List.of("planId", "camSnapshotIds", "placementRef", "placements"));
            ((ObjectNode) req.get("target")).retain("libraryId", "job", "step", "productCode");
        } else {
            req.remove(List.of("target", "requiredOutputs"));
        }
        if (config.mode() == Station.Mode.GATEWAY) {
            check(preview || "READ_PCS".equals(req.path("operation").asText()), "CAM_OPERATION_NOT_SUPPORTED");
            check(config.session() != null && config.session().matches("[\\w.-]+@[\\w.-]+"), "CAM_SESSION_UNAVAILABLE");
            return new Gateway(this, dir, config.session()).read(req);
        }
        return script(dir, req);
    }

    /** 约定在固定命令末尾追加请求和响应文件的路径。程序退出成功后还要核对响应内容。 */
    private ObjectNode script(Path dir, ObjectNode request) throws Exception {
        Path input = dir.resolve("request.json");
        Path output = dir.resolve("response.json");
        // callId 标识这一次进程调用，探测也有。业务调用再核对任务号、尝试号和操作，防止读取串单的响应。
        String call = UUID.randomUUID().toString();
        Files.write(input, JSON.writeValueAsBytes(request.put("callId", call)), StandardOpenOption.CREATE_NEW);
        run(dir, input.toString(), output.toString());
        ObjectNode result = Json.read(output);
        check(call.equals(result.path("callId").asText()), "CAM_CALL_MISMATCH");
        if (!"PROBE".equals(request.path("operation").asText())) {
            for (String key : List.of("taskId","attemptNo","operation")) {
                check(request.path(key).equals(result.path(key)), "CAM_TASK_MISMATCH");
            }
        }
        String status = required(result, "status");
        if (!status.equals("SUCCEEDED")) {
            String code = result.path("code").asText();
            // 只把双方约定的错误码传回平台。其他文本可能包含本机路径或客户工程信息。
            throw new Fault(Set.of("CAM_SESSION_UNAVAILABLE", "CAM_MAPPING_AMBIGUOUS", "CAM_LAYER_MISSING",
                    "CAM_LICENSE_UNAVAILABLE", "CAM_JOB_BUSY", "CAM_REVIEW_PENDING").contains(code)
                    ? code : "CAM_SCRIPT_FAILED");
        }
        return result;
    }

    /**
     * 启动一次本地命令。可执行程序和固定参数来自工作站配置，其余参数由连接器按协议构造。
     * 返回的是本次标准输出。Gateway 的详细图层数据写在各自的 INFO 文件里。
     */
    String run(Path dir, String... args) throws Exception {
        check(!Thread.currentThread().isInterrupted(), "CAM_INTERRUPTED");
        var command = new ArrayList<>(config.command());
        command.addAll(List.of(args));
        Path out = dir.resolve("stdout");
        check(!Files.isSymbolicLink(out), "CAM_INVALID_OUTPUT_PATH");
        // 同一任务多次调用会覆盖 stdout，排查历史查询要看对应的 .info 文件。
        ProcessBuilder builder = new ProcessBuilder(command).directory(dir.toFile())
                .redirectOutput(out.toFile()).redirectError(ProcessBuilder.Redirect.DISCARD);
        Process process = builder.start();
        try {
            process.getOutputStream().close();
            check(process.waitFor(config.timeout().toMillis(), TimeUnit.MILLISECONDS), "CAM_TIMEOUT");
            check(process.exitValue() == 0, "CAM_PROCESS_FAILED");
            check(Files.size(out) < 65536, "CAM_OUTPUT_TOO_LARGE");
            return Files.readString(out, java.nio.charset.StandardCharsets.ISO_8859_1).trim();
        } finally {
            // 等待超时或执行线程被中断时，尽量结束本次启动的进程及其子进程，避免它们继续写文件。
            if (process.isAlive()) {
                process.descendants().forEach(ProcessHandle::destroyForcibly);
                process.destroyForcibly();
            }
        }
    }
}
