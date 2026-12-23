package com.cxy.genesis.connector;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;

import static com.cxy.genesis.connector.Json.*;

// 工作站串行执行。每次只允许一个未对账的任务。
final class TaskRunner {
    private static final Logger log = LoggerFactory.getLogger(TaskRunner.class);
    private final Station station;
    private final CamApi api;
    private final Cam cam;
    private final Path pending;
    private volatile String phase = "IDLE";
    private volatile String lastResult = "NONE";

    TaskRunner(Station station, CamApi api, Cam cam) {
        this.station = station;
        this.cam = cam;
        this.api = api;
        pending = station.root().resolve("pending.json");
    }

    ObjectNode status() {
        return object().put("phase", phase).put("lastResult", lastResult);
    }

    void claim(String profile, JsonNode operations) throws Exception {
        check(Files.notExists(pending), "CAM_UNRESOLVED_TASK");
        var claim = station.identity().put("runtimeProfileId", profile).put("freeSlots", 1)
                .putPOJO("libraryIds", station.libraryIds()).putPOJO("executionModes", List.of(station.genesis().mode()));
        claim.set("operations", operations);
        var data = api.post("/tasks/claim", claim);
        if (data == null) return;
        Task task = new Task(data);
        task.validate(station, profile, operations);
        Instant expiry = Task.expiry(data);
        check(expiry.isAfter(Instant.now()), "CAM_LEASE_EXPIRED");
        String name = id("task-" + id(required(data, "taskId")) + "-" + data.path("attemptNo").asInt());
        Path dir = station.root().resolve(name);
        check(!Files.exists(dir), "CAM_DUPLICATE_ATTEMPT");
        Files.createDirectory(dir);
        var state = object().put("dir", dir.getFileName().toString()).put("base", station.apiBase().toString());
        state.set("task", data);
        checkpoint(state);
        run(task, state, dir, expiry, false);
    }

    boolean recover() throws Exception {
        if (Files.notExists(pending)) return false;
        ObjectNode state = read(pending);
        Task task = new Task((ObjectNode) state.required("task"));
        check(station.apiBase().toString().equals(required(state, "base")), "CAM_STORAGE_BINDING_MISMATCH");
        task.validate(station, required(task.data(), "runtimeProfileId"),
                JSON.valueToTree(List.of("READ_PCS", Task.PREVIEW, "VERIFY_PANEL")));
        Path dir = station.root().resolve(id(required(state, "dir")));
        check(Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS), "CAM_WORK_DIR_MISSING");
        ObjectNode remote = api.get(task.path());
        check(required(task.data(), "taskId").equals(required(remote, "taskId"))
                && remote.path("attemptNo").isInt() && remote.hasNonNull("status"), "CAM_RECEIPT_MISMATCH");
        if (remote.hasNonNull("receiptId") && task.data().path("attemptNo").equals(remote.path("attemptNo"))) {
            finish(dir, remote);
        } else if (!task.current(remote) || !Task.expiry(remote).isAfter(Instant.now())) {
            finish(dir, object().put("status", "STALE_ATTEMPT"));
        } else {
            run(task, state, dir, Task.expiry(remote), true);
        }
        return true;
    }

    private void run(Task task, ObjectNode state, Path dir, Instant expiry, boolean recovery) throws Exception {
        log.info("工作站 {} 批次 {} 任务 {} 尝试 {} 恢复 {}", station.stationId(), task.data().path("batchId").asText(),
                task.path(), task.data().path("attemptNo").asInt(), recovery);
        phase = "RUNNING";
        try (var timers = Executors.newScheduledThreadPool(2, Thread.ofVirtual().factory())) {
            Thread worker = Thread.currentThread();
            class Lease {
                ScheduledFuture<?> alarm;
                synchronized void arm(Instant deadline) {
                    if (alarm != null) alarm.cancel(false);
                    long delay = Duration.between(Instant.now(), deadline).toMillis();
                    alarm = timers.schedule(worker::interrupt, delay, TimeUnit.MILLISECONDS);
                }
                void renew() {
                    try {
                        var answer = api.post(task.path() + "/heartbeat", task.ticket().put("phase", phase));
                        if (answer.path("stop").asBoolean()) worker.interrupt();
                        else arm(Task.expiry(answer));
                    } catch (Exception e) {
                        if (timers.isShutdown()) return;
                        log.warn("续租失败 {}", reason(e));
                        if (e instanceof Fault && !e.getMessage().startsWith("CAM_HTTP_5")) worker.interrupt();
                    }
                }
            }
            Lease lease = new Lease();
            lease.arm(expiry);
            timers.scheduleWithFixedDelay(lease::renew, 20, 20, TimeUnit.SECONDS);
            try {
                if (!state.has("result") && !state.has("export")) {
                    if (recovery) waiting(task, state, "CAM_EXECUTION_UNCERTAIN");
                    else execute(task, dir, state);
                    checkpoint(state);
                }
                if (!state.has("result")) {
                    phase = "UPLOADING";
                    try {
                        state.set("result", upload(task, dir, state));
                    } catch (Fault e) {
                        if (!Set.of("CAM_ARTIFACT_CHANGED","CAM_INVALID_ARTIFACT").contains(e.getMessage())) throw e;
                        waiting(task, state, "CAM_ARTIFACT_CHANGED");
                    }
                    checkpoint(state);
                }
                phase = "REPORTING";
                ObjectNode reply = api.post(task.path() + "/result", (ObjectNode) state.required("result"));
                id(required(reply, "receiptId"));
                finish(dir, reply);
            } finally {
                timers.shutdownNow();
            }
        } finally {
            phase = "IDLE";
        }
    }

    private void execute(Task task, Path dir, ObjectNode state) throws Exception {
        ObjectNode input = task.data().deepCopy();
        if (task.review()) {
            ObjectNode placements = api.get(task.path() + "/placements/" + required(input, "placementRef"));
            for (String key : List.of("planId","camSnapshotIds","placementRef")) {
                check(input.path(key).equals(placements.path(key)), "CAM_PLAN_MISMATCH");
            }
            check(placements.path("items").isArray() && !placements.path("items").isEmpty(), "CAM_PLACEMENTS_MISSING");
            input.set("placements", placements);
        }
        ObjectNode output = null;
        try {
            output = cam.execute(dir, input);
            if (task.review()) {
                state.set("result", task.reviewResult(output));
            } else {
                CamExport.validate(task, dir, output);
                var validated = output.deepCopy().retain("actual","files","sourceInstances","sourceToPcs");
                if (task.preview()) {
                    validated.put("previewOnly", true);
                    validated.set("warnings", output.required("warnings"));
                }
                state.set("export", validated);
            }
        } catch (InterruptedException e) {
            throw e;
        } catch (Exception e) {
            waiting(task, state, e instanceof Fault ? reason(e) : "CAM_READ_FAILED");
            if (output != null && output.get("actual") instanceof ObjectNode actual) {
                ((ObjectNode) state.get("result")).set("actual", actual.retain("libraryId", "job", "step"));
            }
        }
    }

    private void waiting(Task task, ObjectNode state, String code) {
        log.warn("任务 {} 等待现场处理 {}", task.path(), code);
        state.set("result", task.ticket().put("status", "WAITING_OPERATOR").put("code", code));
    }

    private ObjectNode upload(Task task, Path dir, ObjectNode state) throws Exception {
        ObjectNode export = (ObjectNode) state.required("export");
        var result = task.ticket().put("status", "SUCCEEDED");
        check(task.preview() == export.path("previewOnly").asBoolean(false), "CAM_MODE_MISMATCH");
        if (task.preview()) {
            result.put("previewOnly", true);
            result.set("warnings", export.required("warnings"));
        }
        result.set("actual", export.get("actual"));
        result.set("sourceToPcs", export.get("sourceToPcs"));
        result.set("sourceInstances", export.get("sourceInstances"));
        ObjectNode manifest = export.deepCopy();
        for (var node : manifest.path("files")) {
            var entry = (ObjectNode) node;
            Path file = CamExport.file(dir, entry);
            String checksum = sha256(file);
            check(checksum.equals(required(entry, "sha256")), "CAM_ARTIFACT_CHANGED");
            String role = required(entry, "role");
            String ref = transfer(task, file, role, checksum, state);
            entry.remove("file");
            entry.put("fileRef", ref);
            if (task.preview()) continue;
            switch (role) {
                case "PROFILE" -> result.put("profileRef", ref);
                case "TOP_COPPER" -> result.put("topCopperRef", ref);
                case "DRILL" -> { if (!result.has("drillRef")) result.put("drillRef", ref); }
            }
        }
        Path file = dir.resolve("manifest.json");
        save(file, JSON.writeValueAsBytes(manifest));
        String sum = sha256(file);
        return result.put("manifestRef", transfer(task, file, "MANIFEST", sum, state)).put("manifestSha256", sum);
    }

    private String transfer(Task task, Path file, String role, String sum, ObjectNode state) throws Exception {
        var refs = state.withObject("uploaded");
        String name = file.getFileName().toString();
        if (refs.has(name)) {
            check(sum.equals(required(refs.path(name), "sha256")), "CAM_ARTIFACT_CHANGED");
            return required(refs.path(name), "fileRef");
        }
        var ticket = task.ticket().put("role", role).put("artifactKey", name).put("size", Files.size(file)).put("sha256", sum);
        String ref = api.upload(task.path() + "/artifacts", ticket, file);
        refs.putObject(name).put("fileRef", ref).put("sha256", sum);
        checkpoint(state);
        return ref;
    }

    private void checkpoint(ObjectNode state) throws Exception {
        save(pending, JSON.writeValueAsBytes(state));
    }

    private void finish(Path dir, ObjectNode receipt) throws Exception {
        save(dir.resolve("receipt.json"), JSON.writeValueAsBytes(receipt));
        Files.delete(pending);
        lastResult = receipt.path("status").asText("RECEIVED");
        log.info("任务已对账 {} {}", dir.getFileName(), lastResult);
    }
}
