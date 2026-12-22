package com.cxy.genesis.connector;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.util.List;
import java.util.concurrent.*;

import static com.cxy.genesis.connector.Json.*;

final class Poller {
    private static final Logger log = LoggerFactory.getLogger(Poller.class);
    private final Station station;
    private final CamApi api;
    private final Cam cam;
    private final TaskRunner runner;
    private volatile ObjectNode availability = object().put("sessionReady", false);
    private volatile boolean registered;
    private String profile;
    private Instant nextProbe = Instant.MIN;

    Poller(Station station, CamApi api) {
        this.station = station;
        this.api = api;
        this.cam = new Cam(station);
        this.runner = new TaskRunner(station, api, cam);
    }

    static boolean ready(ObjectNode status) {
        return status.path("sessionReady").asBoolean(false)
                && ("UNKNOWN".equals(status.path("seatStatus").asText()) || status.path("seatAvailable").asBoolean(false));
    }

    void serve(boolean once) throws Exception {
        try (var timer = Executors.newSingleThreadScheduledExecutor(Thread.ofVirtual().factory())) {
            timer.scheduleWithFixedDelay(() -> {
                try {
                    heartbeat();
                } catch (Exception e) {
                    registered = false;
                    if (!timer.isShutdown()) log.warn("设备心跳失败 {}", reason(e));
                }
            }, 30, 30, TimeUnit.SECONDS);
            try {
                do {
                    try {
                        tick(once);
                    } catch (Exception e) {
                        if (once) throw e;
                        Thread.interrupted();
                        registered = false;
                        log.warn("本轮暂停 {}", reason(e));
                    }
                    if (!once) Thread.sleep(station.pollInterval());
                } while (!once);
            } finally {
                timer.shutdownNow();
            }
        }
    }

    private void heartbeat() throws Exception {
        ObjectNode body = station.identity().put("version", version());
        body.set("genesis", availability);
        body.setAll(runner.status());
        var reply = api.post("/connectors/" + station.id() + "/heartbeat", body);
        check(reply.path("enabled").asBoolean(), "DEVICE_DISABLED");
    }

    private static String version() {
        String version = Poller.class.getPackage().getImplementationVersion();
        return version == null ? "dev" : version;
    }

    private void tick(boolean once) throws Exception {
        if (runner.recover()) return;
        if (Instant.now().isAfter(nextProbe)) {
            ObjectNode probe;
            try {
                probe = cam.probe();
                probe.remove("sessions");
            } catch (Exception e) {
                probe = object().put("sessionReady", false).put("code", reason(e));
            }
            boolean changed = !probe.equals(availability);
            availability = probe;
            nextProbe = Instant.now().plusSeconds(30);
            if (changed || !registered) {
                heartbeat();
                registered = false;
                if (ready(probe)) {
                    var body = station.identity().put("version", version()).put("entryRef", station.genesis().entryRef())
                            .put("executionMode", station.genesis().mode().name()).put("maxConcurrent", 1)
                            .putPOJO("libraryIds", station.libraryIds()).putPOJO("formats", List.of("GENESIS_INFO"));
                    body.setAll(probe);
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
        if (registered) runner.claim(profile, availability.path("operations"));
    }
}
