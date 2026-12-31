package com.cxy.genesis.connector;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.util.List;
import java.util.concurrent.*;

import static com.cxy.genesis.connector.Json.*;

/**
 * 在线工作循环。先处理未对账任务，再探测 Genesis、登记能力、领新任务。
 * 轮询线程同步等待一次任务结束。设备心跳单独调度，较长的取图或上传不会占住心跳线程。
 */
final class Poller {
    private static final Logger log = LoggerFactory.getLogger(Poller.class);
    private final Station station;
    private final CamApi api;
    private final Cam cam;
    private final TaskRunner runner;
    // 心跳与轮询共享最新的探测结果。探测完成后整体替换，避免心跳读到只填了一半的状态。
    private volatile ObjectNode availability = object().put("sessionReady", false);
    private volatile boolean registered;
    private volatile boolean connected, stopping, refresh;
    private volatile String problem = "";
    private final Semaphore wake = new Semaphore(0);
    private String profile;
    private Instant nextProbe = Instant.MIN;

    Poller(Station station, CamApi api) {
        this.station = station;
        this.api = api;
        this.cam = new Cam(station);
        this.runner = new TaskRunner(station, api, cam);
    }

    /**
     * Gateway 的 WHO 只能列出会话，因此席位状态 UNKNOWN 允许继续尝试。
     * SCRIPT 需要明确返回 seatAvailable。两种入口都要求 sessionReady。
     */
    static boolean ready(ObjectNode status) {
        return status.path("sessionReady").asBoolean(false)
                && ("UNKNOWN".equals(status.path("seatStatus").asText()) || status.path("seatAvailable").asBoolean(false));
    }

    record Status(boolean connected, boolean ready, boolean registered, boolean writable,
                  String phase, String lastResult, String problem) {}

    Status status() {
        var camStatus = availability;
        var task = runner.status();
        boolean write = camStatus.path("operations").valueStream().anyMatch(v -> Task.WRITE.equals(v.asText()));
        String code = camStatus.path("code").asText("");
        return new Status(connected, ready(camStatus), registered, registered && write,
                task.path("phase").asText(), task.path("lastResult").asText(),
                problem.isEmpty() || code.equals("CAM_PANEL_LOCKED") ? code : problem);
    }

    // 唤醒空闲轮询即可，绝不通过 interrupt 结束正在执行的 Gateway 脚本。
    void stop() {
        stopping = true;
        wake.release();
    }

    void checkConnection() {
        refresh = true;
        wake.release();
    }

    /** 常驻时处理完一单立即尝试下一单。空闲或出错时再等待，避免空转。单次模式始终只执行一轮。 */
    void serve(boolean once) throws Exception {
        try (var timer = Executors.newSingleThreadScheduledExecutor(Thread.ofVirtual().factory())) {
            timer.scheduleWithFixedDelay(() -> {
                try {
                    heartbeat();
                } catch (Exception e) {
                    registered = false;
                    connected = false;
                    problem = reason(e);
                    if (!timer.isShutdown()) log.warn("设备心跳失败 {}", reason(e));
                }
            }, 30, 30, TimeUnit.SECONDS);
            try {
                while (!stopping) {
                    try {
                        if (refresh) {
                            refresh = false;
                            registered = false;
                            nextProbe = Instant.MIN;
                        }
                        if (tick(once) && !once) continue;
                    } catch (Exception e) {
                        if (once) throw e;
                        // 某个任务失去租约时，TaskRunner 会中断当前线程。清除中断标记，让常驻进程还能休眠并进行下一轮对账。
                        Thread.interrupted();
                        registered = false;
                        connected = false;
                        problem = reason(e);
                        nextProbe = Instant.MIN;
                        log.warn("本轮暂停 {}", reason(e));
                    }
                    if (once) break;
                    wake.tryAcquire(station.pollInterval().toMillis(), TimeUnit.MILLISECONDS);
                }
            } finally {
                timer.shutdownNow();
            }
        }
    }

    /** 设备心跳告诉平台这台工作站是否可用、正在做什么。它不延长任务租约，续租见 TaskRunner.run。 */
    private void heartbeat() throws Exception {
        ObjectNode body = station.identity().put("version", version());
        body.set("genesis", availability);
        body.setAll(runner.status());
        var reply = api.post("/connectors/" + station.id() + "/heartbeat", body);
        check(reply.path("enabled").asBoolean(), "DEVICE_DISABLED");
        connected = true;
    }

    private static String version() {
        String version = Poller.class.getPackage().getImplementationVersion();
        return version == null ? "dev" : version;
    }

    boolean tick(boolean once) throws Exception {
        // 只要本轮处理过 pending.json 就返回，即使已对账成功也不在同一轮再领一单。
        if (runner.recover()) return false;
        // 回执仍可补发。写入中断时现场脚本可能尚未退出，暂停后续探测和领单，等待人工核实。
        if (java.nio.file.Files.exists(station.panelLock())) {
            if (!"CAM_PANEL_LOCKED".equals(availability.path("code").asText())) {
                registered = false;
                nextProbe = Instant.MIN;
                availability = object().put("sessionReady",false).put("code","CAM_PANEL_LOCKED");
                log.warn("工程写入状态待核查，暂停领单，请检查 {}", station.panelLock());
                heartbeat();
            }
            return false;
        }
        if (Instant.now().isAfter(nextProbe)) {
            ObjectNode probe;
            try {
                probe = cam.probe();
                // WHO 可能列出其他用户的会话。在线登记只需报告目标会话是否可用。
                probe.remove("sessions");
            } catch (Exception e) {
                probe = object().put("sessionReady", false).put("code", reason(e));
            }
            boolean changed = !probe.equals(availability);
            availability = probe;
            // 轮询和探测频率不同。空闲时可频繁领任务，避免每次领任务都启动一次外部进程。
            nextProbe = Instant.now().plusSeconds(30);
            if (changed || !registered) {
                heartbeat();
                problem = "";
                registered = false;
                if (ready(probe)) {
                    var body = station.identity().put("version", version()).put("entryRef", station.genesis().entryRef())
                            .put("executionMode", station.genesis().mode().name()).put("maxConcurrent", 1)
                            .putPOJO("libraryIds", station.libraryIds()).putPOJO("formats", List.of("GENESIS_INFO"));
                    body.setAll(probe);
                    // 保存平台分配的能力标识。后续领单带上它，再用它核对派回的任务是否匹配本次登记。
                    profile = id(required(api.post("/capabilities", body), "runtimeProfileId"));
                    registered = true;
                    log.info("工作站 {} 已登记 {}", station.stationId(), profile);
                } else {
                    String reason = probe.path("code").asText("CAM_SESSION_UNAVAILABLE");
                    if (once) throw new Fault(reason);
                    log.warn("Genesis 暂不可用 {}", reason);
                }
            }
        }
        return !stopping && registered && runner.claim(profile, availability.path("operations"));
    }
}
