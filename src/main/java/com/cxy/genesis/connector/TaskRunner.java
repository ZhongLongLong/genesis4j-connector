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

/**
 * 负责单个在线任务从领取到对账的全过程。一个工作目录同时只处理一笔未完成的任务。
 * pending.json 记录当前进度，task-任务号-尝试号目录保存本次文件和最终回执。
 * 进程中断后先看 recover。能否继续取决于平台的租约状态和本地已经保存的进度。
 */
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

    /** 供设备心跳读取。phase 是本机正在做的事，lastResult 是最近一次已对账的结果。 */
    ObjectNode status() {
        return object().put("phase", phase).put("lastResult", lastResult);
    }

    /** 当前任务完成对账后返回 true，可以继续领单。平台返回 HTTP 204 时等待下一次轮询。 */
    boolean claim(String profile, JsonNode operations) throws Exception {
        check(Files.notExists(pending), "CAM_UNRESOLVED_TASK");
        var claim = station.identity().put("runtimeProfileId", profile).put("freeSlots", 1)
                .putPOJO("libraryIds", station.libraryIds()).putPOJO("executionModes", List.of(station.genesis().mode()));
        claim.set("operations", operations);
        var data = api.post("/tasks/claim", claim);
        if (data == null) return false;
        Task task = new Task(data);
        task.validate(station, profile, operations);
        Instant expiry = Task.expiry(data);
        check(expiry.isAfter(Instant.now()), "CAM_LEASE_EXPIRED");
        String name = id("task-" + id(required(data, "taskId")) + "-" + data.path("attemptNo").asInt());
        Path dir = station.root().resolve(name);
        // 同一尝试的目录不可复用，以免把上次遗留的 INFO 当成本次输出。平台重派要增加 attemptNo。
        check(!Files.exists(dir), "CAM_DUPLICATE_ATTEMPT");
        Files.createDirectory(dir);
        var state = object().put("dir", dir.getFileName().toString()).put("base", station.apiBase().toString());
        // 调用 Genesis 之前先留下任务和平台地址。即使取图中断，重启时也知道应该找哪个平台对账。
        state.set("task", data);
        checkpoint(state);
        run(task, state, dir, expiry, false);
        return true;
    }

    /** 先问平台这一次任务到了哪一步。返回 true 表示本轮处理过旧任务，轮询器应等到下一轮再领单。 */
    boolean recover() throws Exception {
        if (Files.notExists(pending)) return false;
        ObjectNode state = read(pending);
        Task task = new Task((ObjectNode) state.required("task"));
        check(station.apiBase().toString().equals(required(state, "base")), "CAM_STORAGE_BINDING_MISMATCH");
        task.validate(station, required(task.data(), "runtimeProfileId"),
                JSON.valueToTree(List.of("READ_PCS", Task.PREVIEW, "VERIFY_PANEL", Task.WRITE)));
        Path dir = station.root().resolve(id(required(state, "dir")));
        check(Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS), "CAM_WORK_DIR_MISSING");
        ObjectNode remote = api.get(task.path());
        check(required(task.data(), "taskId").equals(required(remote, "taskId"))
                && remote.path("attemptNo").isInt() && remote.hasNonNull("status"), "CAM_RECEIPT_MISMATCH");
        // 平台已收结果但回执在途中丢失时，只补记回执。租约过期或任务已重派时，在本地标记旧尝试结束。
        if (remote.hasNonNull("receiptId") && task.data().path("attemptNo").equals(remote.path("attemptNo"))) {
            finish(dir, remote);
        } else if (!task.current(remote) || !Task.expiry(remote).isAfter(Instant.now())) {
            finish(dir, object().put("status", "STALE_ATTEMPT"));
        } else {
            run(task, state, dir, Task.expiry(remote), true);
        }
        return true;
    }

    /**
     * 新任务和恢复任务共用这条路径。按已有进度跳过已完成的步骤，依次处理取图、上传、提交结果。
     * export 代表校验过的文件清单，uploaded 记录已传文件，result 是待提交的最终报文。
     */
    private void run(Task task, ObjectNode state, Path dir, Instant expiry, boolean recovery) throws Exception {
        log.info("工作站 {} 批次 {} 任务 {} 尝试 {} 恢复 {}", station.stationId(), task.data().path("batchId").asText(),
                task.path(), task.data().path("attemptNo").asInt(), recovery);
        phase = "RUNNING";
        try (var timers = Executors.newScheduledThreadPool(2, Thread.ofVirtual().factory())) {
            Thread worker = Thread.currentThread();
            // 续租和到期提醒分别调度。即使网络请求一直在等响应，到期提醒仍能向执行线程发出中断信号。
            class Lease {
                ScheduledFuture<?> alarm;
                synchronized void arm(Instant deadline) {
                    // 平台给出新的截止时间后，取消旧提醒，避免任务续租成功却在原来的时间被打断。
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
                        // 网络异常或平台 5xx 不会延长租约，原到期提醒仍有效。明确的业务拒绝则立即请求中断。
                        if (e instanceof Fault && !e.getMessage().startsWith("CAM_HTTP_5")) worker.interrupt();
                    }
                }
            }
            Lease lease = new Lease();
            lease.arm(expiry);
            timers.scheduleWithFixedDelay(lease::renew, 20, 20, TimeUnit.SECONDS);
            try {
                if (!state.has("result") && !state.has("export")) {
                    // 恢复时若只剩原任务，无法确认现场程序是否执行过，交给人工核实，避免重复调用。
                    if (recovery) waiting(task, state, "CAM_EXECUTION_UNCERTAIN");
                    else execute(task, dir, state);
                    checkpoint(state);
                }
                // 复核结论和等候人工处理的错误已是完整结果，可以跳过附件上传。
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

    /** 把平台任务交给现场入口。取图成功后先校验文件，复核成功后直接保留人工结论。 */
    private void execute(Task task, Path dir, ObjectNode state) throws Exception {
        ObjectNode input = task.data().deepCopy();
        if (task.review()) {
            // 复核前校对方案号、快照列表和坐标引用，防止工程师看到另一版拼板位置。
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
            if (task.writePanel()) {
                var result = task.ticket().put("status", "SUCCEEDED");
                result.set("actual", output);
                state.set("result", result);
            } else if (task.review()) {
                state.set("result", task.reviewResult(output));
            } else {
                CamExport.validate(task, dir, output);
                // 只保存回传需要的字段。预览标记和告警要一路保留到清单及最终结果。
                var validated = output.deepCopy().retain("actual","files","sourceInstances","sourceToPcs");
                if (task.preview()) {
                    validated.put("previewOnly", true);
                    validated.set("warnings", output.required("warnings"));
                }
                state.set("export", validated);
            }
        } catch (InterruptedException e) {
            // 租约到期或平台要求停止时，退出这一轮交给后续对账，避免当作普通读图失败上报。
            throw e;
        } catch (Exception e) {
            waiting(task, state, e instanceof Fault ? reason(e) : task.writePanel() ? "CAM_WRITE_FAILED" : "CAM_READ_FAILED");
            if (task.writePanel() && Files.notExists(dir.resolve("create.attempt")))
                ((ObjectNode) state.get("result")).put("beforeCreate", true);
            if (output != null && output.get("actual") instanceof ObjectNode actual) {
                ((ObjectNode) state.get("result")).set("actual", actual.retain("libraryId", "job", "step"));
            }
        }
    }

    /** 产生一个可上报的业务结果。平台根据 code 提示现场人员核实数据，工作线程无需在这里等待点击。 */
    private void waiting(Task task, ObjectNode state, String code) {
        log.warn("任务 {} 等待现场处理 {}", task.path(), code);
        state.set("result", task.ticket().put("status", "WAITING_OPERATOR").put("code", code));
    }

    /** 先上传各份 INFO，再上传引用这些文件的清单，最后由 run 提交清单引用和摘要。 */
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
        // 在副本里把本地文件名 file 换成平台标识 fileRef。保留原始文件名供中断后定位和复查。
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
            // 结果只额外提供板框、顶铜和首个钻孔文件的快捷引用。底铜及其余图层要在清单 files 中按 role 查找。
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

    /** 按本次任务内的文件名记录上传进度。一个角色可能有多份文件，例如多个钻孔层，不能只按角色去重。 */
    private String transfer(Task task, Path file, String role, String sum, ObjectNode state) throws Exception {
        var refs = state.withObject("uploaded");
        String name = file.getFileName().toString();
        // 恢复时只复用摘要一致的文件引用，防止修改后的文件与旧清单混用。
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

    /** 每完成一个可恢复的步骤就原子替换进度文件。断线后从最近一次成功保存的位置继续。 */
    private void checkpoint(ObjectNode state) throws Exception {
        save(pending, JSON.writeValueAsBytes(state));
    }

    /** 先保存回执，再删除待处理记录。若写回执时失败，下一轮仍能找到原任务并再次对账。 */
    private void finish(Path dir, ObjectNode receipt) throws Exception {
        save(dir.resolve("receipt.json"), JSON.writeValueAsBytes(receipt));
        Files.delete(pending);
        lastResult = receipt.path("status").asText("RECEIVED");
        log.info("任务已对账 {} {}", dir.getFileName(), lastResult);
    }
}
