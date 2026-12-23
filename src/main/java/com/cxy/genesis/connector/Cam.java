package com.cxy.genesis.connector;

import com.fasterxml.jackson.databind.node.ObjectNode;

import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;

import static com.cxy.genesis.connector.Json.*;

final class Cam {
    private final Station station;
    private final Station.Genesis config;

    Cam(Station station) {
        this.station = station;
        this.config = station.genesis();
    }

    ObjectNode probe() throws Exception {
        Path dir = Files.createTempDirectory(station.root(), "probe-");
        try {
            ObjectNode status;
            if (config.mode() == Station.Mode.GATEWAY) {
                String who = run(dir, "WHO");
                var sessions = Arrays.stream(who.split("\\s+"))
                        .filter(s -> s.matches("[\\w.-]+@[\\w.-]+")).toList();
                boolean ready = config.session() != null && sessions.contains(config.session());
                status = object().put("sessionReady", ready).put("seatStatus", "UNKNOWN").putPOJO("sessions", sessions);
                status.putArray("operations").add("READ_PCS").add(Task.PREVIEW);
            } else {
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

    ObjectNode execute(Path dir, ObjectNode task) throws Exception {
        ObjectNode req = task.deepCopy().retain("taskId", "attemptNo", "operation", "target", "requiredOutputs",
                "planId", "camSnapshotIds", "placementRef", "placements", "traceId");
        boolean preview = new Task(req).preview();
        check(!preview || config.mode() == Station.Mode.GATEWAY, "CAM_OPERATION_NOT_SUPPORTED");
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

    private ObjectNode script(Path dir, ObjectNode request) throws Exception {
        Path input = dir.resolve("request.json");
        Path output = dir.resolve("response.json");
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
            throw new Fault(Set.of("CAM_SESSION_UNAVAILABLE", "CAM_MAPPING_AMBIGUOUS", "CAM_LAYER_MISSING",
                    "CAM_LICENSE_UNAVAILABLE", "CAM_JOB_BUSY", "CAM_REVIEW_PENDING").contains(code)
                    ? code : "CAM_SCRIPT_FAILED");
        }
        return result;
    }

    String run(Path dir, String... args) throws Exception {
        check(!Thread.currentThread().isInterrupted(), "CAM_INTERRUPTED");
        var command = new ArrayList<>(config.command());
        command.addAll(List.of(args));
        Path out = dir.resolve("stdout");
        check(!Files.isSymbolicLink(out), "CAM_INVALID_OUTPUT_PATH");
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
            if (process.isAlive()) {
                process.descendants().forEach(ProcessHandle::destroyForcibly);
                process.destroyForcibly();
            }
        }
    }
}
