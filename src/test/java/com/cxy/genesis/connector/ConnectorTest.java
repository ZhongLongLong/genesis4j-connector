package com.cxy.genesis.connector;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.DefaultApplicationArguments;

import java.net.*;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

import static com.cxy.genesis.connector.Json.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 离线联调测试。当前进程的回环 HTTP 服务扮演平台，FakeGenesis 子进程扮演现场程序。
 * 第一次调试可从 lanDemoDoesNotUseDeviceOrTokenAndUploads 开始，跟进一次完整的取图和回传。
 */
class ConnectorTest {
    @TempDir Path root;
    HttpServer server;
    Station station;
    CamApi api;
    final AtomicInteger tokens = new AtomicInteger();
    final AtomicInteger reports = new AtomicInteger();
    final Map<String,String> checksums = new HashMap<>();
    volatile ObjectNode reported;
    volatile Throwable mockError;
    volatile boolean loseReceipt, failUpload, deny, review, empty, stale, wrongStep;
    String runtime = "CAM-01";
    boolean preview;
    volatile ObjectNode uploadedManifest;

    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", this::respond);
        server.start();
        configure(false);
    }

    /** 用运行测试的 Java 启动 FakeGenesis，沿用真实的进程和文件交互方式。verify 决定模拟哪个入口。 */
    void configure(boolean verify) {
        review = verify;
        String java = ProcessHandle.current().info().command().orElseThrow();
        var command = List.of(java, "-cp", System.getProperty("java.class.path"), FakeGenesis.class.getName());
        var genesis = new Station.Genesis(verify ? Station.Mode.SCRIPT : Station.Mode.GATEWAY,
                "cam", command, "demo@ws.0", Duration.ofSeconds(8));
        station = new Station("C-01","S-01","WS-01", List.of("LIB-A"),
                URI.create("http://127.0.0.1:" + server.getAddress().getPort()), root, Duration.ofSeconds(5), genesis, false);
        api = new CamApi(station, new Device("client", "test-only"));
    }

    @AfterEach
    void stop() {
        if (server != null) server.stop(0);
        if (mockError != null) throw new AssertionError(mockError);
    }

    /** 模拟平台派单。默认返回 sample/pcs 生产任务，按测试需要改为方案复核或 original/raw 原稿预览。 */
    ObjectNode task() {
        var task = station.identity().put("runtimeProfileId", runtime).put("taskId","t1").put("attemptNo",1)
                .put("leaseId", "lease").put("leaseExpiresAt", Instant.now().plusSeconds(90).toString())
                .put("executionMode", review ? "SCRIPT" : "GATEWAY").put("operation", review ? "VERIFY_PANEL" : "READ_PCS")
                .put("revision",1).put("batchId","b").put("itemKey","A").put("traceId","tr");
        if (review) {
            task.put("planId","plan").put("placementRef","placements").putArray("camSnapshotIds").add("a").add("b");
        } else {
            task.putObject("target").put("job","sample").put("step",wrongStep ? "other" : "pcs")
                    .put("libraryId","LIB-A").put("productCode","A");
            task.putArray("requiredOutputs").add("PROFILE").add("DATUM").add("MATRIX")
                    .add("TOP_COPPER").add("LAYER_SET").add("DRILL");
        }
        if (preview) {
            task.put("operation", "PREVIEW_PCS");
            task.putObject("target").put("job","original").put("step","raw").put("libraryId","LIB-A");
            task.putArray("requiredOutputs").add("DATUM").add("MATRIX").add("LAYER_SET");
        }
        return task;
    }

    /** 模拟 HTTP 协议。测试用开关制造 401、上传中断、回执丢失等情况，检查下一轮如何恢复。 */
    void respond(HttpExchange exchange) {
        try (exchange) {
            String path = exchange.getRequestURI().getPath();
            var bytes = exchange.getRequestBody().readAllBytes();
            var auth = exchange.getRequestHeaders().getFirst("Authorization");
            if (path.equals("/activate")) {
                assertNull(auth);
                assertEquals("one-time", parse(bytes).path("activationCode").asText());
                send(exchange,200,station.identity().put("clientId","client").put("clientSecret","test-only"));
                return;
            }
            if (path.equals("/token")) {
                assertNull(auth);
                assertEquals("test-only",parse(bytes).path("clientSecret").asText());
                send(exchange,200,object().put("accessToken","test-" + tokens.incrementAndGet()).put("expiresIn",1800));
                return;
            }
            if (station.lanDemo()) {
                assertNull(auth);
                assertTrue(path.startsWith("/api/ai/genesis-demo/v1/"));
                path = path.substring("/api/ai/genesis-demo/v1".length());
            } else assertEquals("Bearer test-" + tokens.get(), auth);
            // 正式认证分支故意拒绝第一个令牌，确认连接器刷新一次后能继续。演示分支没有令牌。
            if (deny || tokens.get() == 1) {
                send(exchange,401,object());
                return;
            }
            if (exchange.getRequestMethod().equals("PUT")) {
                String name = path.substring(path.lastIndexOf('/')+1);
                var sum = HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes));
                assertEquals(checksums.get(name), sum);
                // 仅中断第一次板框上传。第二轮应复用之前已确认的文件，继续上传余下内容。
                if (failUpload && name.equals("profile.info")) {
                    failUpload = false;
                    send(exchange,503,object());
                    return;
                }
                if ("manifest.json".equals(name)) {
                    var manifest = parse(bytes);
                    uploadedManifest = manifest;
                    for (var entry : manifest.path("files")) {
                        assertFalse(entry.has("file"));
                        assertTrue(entry.has("fileRef"));
                    }
                }
                send(exchange,200,object().put("fileRef","ref-" + name).put("sha256",sum));
                return;
            }
            ObjectNode reply = switch (path) {
                case "/connectors/C-01/heartbeat" -> object().put("enabled",true);
                case "/capabilities" -> object().put("runtimeProfileId",runtime);
                case "/tasks/claim" -> task();
                case "/tasks/t1/placements/placements" -> {
                    var coordinates = task().retain("placementRef","planId","camSnapshotIds");
                    coordinates.putArray("items").addObject().put("xMm", 10).put("yMm", 20);
                    yield coordinates;
                }
                case "/tasks/t1/artifacts" -> {
                    var file = parse(bytes);
                    String name = required(file,"artifactKey");
                    assertEquals("lease",required(file,"leaseId"));
                    assertTrue(file.path("size").asLong()>0);
                    checksums.put(name,required(file,"sha256"));
                    yield object().put("uploadId",name);
                }
                case "/tasks/t1/result" -> {
                    // 先模拟平台保存结果，再由 loseReceipt 决定是否让客户端收到成功响应，模拟回执途中丢失。
                    reported = parse(bytes);
                    reports.incrementAndGet();
                    yield object().put("receiptId","r1").put("status",reported.path("status").asText());
                }
                case "/tasks/t1" -> stale ? task().put("status","RUNNING").put("leaseExpiresAt", Instant.EPOCH.toString())
                        : reported == null ? task().put("status","RUNNING")
                        : task().put("receiptId","r1").put("status","SUCCEEDED");
                default -> throw new AssertionError(path);
            };
            if (path.equals("/tasks/claim") && empty) exchange.sendResponseHeaders(204, -1);
            else send(exchange, loseReceipt && path.endsWith("/result") ? 503 : 200, reply);
        } catch (Throwable t) {
            mockError = t;
        }
    }

    void send(HttpExchange x, int code, ObjectNode response) throws Exception {
        byte[] bytes = JSON.writeValueAsBytes(response);
        x.sendResponseHeaders(code,bytes.length);
        x.getResponseBody().write(bytes);
    }

    private Station demo(String url) {
        return new Station(station.id(),station.siteId(),station.stationId(),station.libraryIds(),
                URI.create(url),root,station.pollInterval(),station.genesis(),true);
    }

    @Test void lanDemoDoesNotUseDeviceOrTokenAndUploads() throws Exception {
        station = demo(station.apiBase()+"/api/ai/genesis-demo/v1");
        assertThrows(Fault.class, () -> ConnectorApplication.start(station, new DefaultApplicationArguments("--activate")));
        ConnectorApplication.start(station, new DefaultApplicationArguments("--once"));
        assertEquals(0,tokens.get());
        assertEquals("SUCCEEDED",reported.path("status").asText());
        assertEquals(8, checksums.size());
        assertFalse(Files.exists(root.resolve("device.dpapi")));
    }

    @Test void pollAgainOnlyAfterTaskIsAcknowledged() throws Exception {
        var poller = new Poller(station, api);
        assertTrue(poller.tick(false));
        assertTrue(Files.exists(root.resolve("task-t1-1/receipt.json")));
        assertFalse(Files.exists(root.resolve("pending.json")));
        empty = true;
        assertFalse(poller.tick(false));
        assertEquals(1, reports.get());
    }

    @Test void desktopStopDrainsClaimAlreadyInFlightWithoutTakingAnother() {
        var poller = new Poller(station, api);
        var claims = new AtomicInteger();
        server.createContext("/tasks/claim", exchange -> {
            try (exchange) {
                claims.incrementAndGet();
                poller.stop();
                send(exchange,200,task());
            } catch (Exception e) {
                mockError = e;
            }
        });
        assertTimeoutPreemptively(Duration.ofSeconds(15), () -> poller.serve(false));
        assertEquals(1,claims.get());
        assertEquals(1,reports.get());
        assertTrue(Files.exists(root.resolve("task-t1-1/receipt.json")));
        assertEquals("SUCCEEDED",poller.status().lastResult());
    }

    @Test void desktopReportsRealRegistrationAndWriteLock() throws Exception {
        empty = true;
        var poller = new Poller(station, api);
        assertFalse(poller.status().connected());
        assertFalse(poller.tick(false));
        assertTrue(poller.status().registered());
        assertTrue(poller.status().ready());
        assertFalse(poller.status().writable());
        Files.createFile(station.panelLock());
        assertFalse(poller.tick(false));
        assertFalse(poller.status().registered());
        assertEquals("CAM_PANEL_LOCKED",poller.status().problem());
    }

    @Test void lanDemoIsLimitedToLocalDemoEndpoint() {
        String url = "http://192.168.1.10:20010/api/ai/genesis-demo/v1";
        demo(url).validate(true);
        for (String other : List.of(url.replace("192.168.1.10","example.org"),
                url.replace("192.168.1.10","203.0.113.1"),url+"/activate",url+"?q=1",
                url.replace("genesis-demo","other"),url.replace("http:","https:"))) {
            assertThrows(Fault.class, () -> demo(other).validate(true));
        }
    }

    @Test void simulateGatewayAndRecoverLostReceipt() throws Exception {
        var device = new CamApi(station,null).activate("one-time");
        api = new CamApi(station,device);
        loseReceipt = true;
        assertThrows(Fault.class, () -> new Poller(station,api).serve(true));
        assertEquals(2,tokens.get());
        assertEquals("SUCCEEDED", reported.path("status").asText());
        assertEquals("ref-layer-0.info",reported.path("topCopperRef").asText());
        assertEquals("ref-layer-2.info",reported.path("drillRef").asText());
        assertEquals("ref-profile.info",reported.path("profileRef").asText());
        assertEquals("ref-manifest.json",reported.path("manifestRef").asText());
        assertEquals(12.5,reported.path("actual").path("datumMm").get(0).asDouble());
        assertEquals(-12.5,reported.at("/sourceToPcs/0/2").asDouble());
        assertEquals(8, checksums.size());
        assertTrue(Files.exists(root.resolve("pending.json")));
        new Poller(station,api).serve(true);
        assertFalse(Files.exists(root.resolve("pending.json")));
        assertEquals(1,reports.get());
    }

    @Test void resumeAfterInterruptedUpload() throws Exception {
        failUpload = true;
        var error = assertThrows(Fault.class, () -> new Poller(station,api).serve(true));
        assertEquals("CAM_HTTP_503", error.getMessage());
        assertNull(reported);
        new Poller(station,api).serve(true);
        assertEquals("SUCCEEDED", reported.path("status").asText());
        assertEquals(8, checksums.size());
    }

    @Test void expiredAttemptCannotResumeUpload() throws Exception {
        failUpload = true;
        assertThrows(Fault.class, () -> new Poller(station,api).serve(true));
        stale = true;
        new Poller(station,api).serve(true);
        assertNull(reported);
        assertFalse(Files.exists(root.resolve("pending.json")));
        assertEquals("STALE_ATTEMPT", read(root.resolve("task-t1-1/receipt.json")).path("status").asText());
    }

    // 只留下领取记录，模拟进程来不及记下取图结果就退出。恢复时不得再次调用现场程序。
    @Test void restartAfterCrashNeverInvokesCamAgain() throws Exception {
        Path dir = Files.createDirectory(root.resolve("task-t1-1"));
        var state = object().put("dir", dir.getFileName().toString()).put("base",station.apiBase().toString());
        state.set("task",task());
        save(root.resolve("pending.json"),JSON.writeValueAsBytes(state));
        new Poller(station,api).serve(true);
        assertEquals("CAM_EXECUTION_UNCERTAIN",reported.path("code").asText());
        assertFalse(Files.exists(dir.resolve("matrix.info")));
        assertTrue(checksums.isEmpty());
    }

    @Test void wrongStepStopsBeforeUpload() throws Exception {
        wrongStep = true;
        new Poller(station,api).serve(true);
        assertEquals("WAITING_OPERATOR", reported.path("status").asText());
        assertEquals("CAM_STEP_NOT_FOUND", reported.path("code").asText());
        assertTrue(checksums.isEmpty());
    }

    @Test void unfinishedPanelReportsUncertaintyAndLocksOutFurtherClaims() throws Exception {
        Path dir = Files.createDirectory(root.resolve("task-t1-1"));
        var state = object().put("dir",dir.getFileName().toString()).put("base",station.apiBase().toString());
        state.set("task",task().put("operation",Task.WRITE).put("planId","plan-1"));
        save(root.resolve("pending.json"),JSON.writeValueAsBytes(state));
        Files.writeString(station.panelLock(),"aip_01234567");
        var poller = new Poller(station,api);
        assertFalse(poller.tick(true));
        assertEquals("CAM_EXECUTION_UNCERTAIN",reported.path("code").asText());
        assertEquals("plan-1",reported.path("planId").asText());
        assertFalse(reported.has("beforeCreate"));
        assertFalse(poller.tick(true));
        assertEquals(1,reports.get());
        assertTrue(Files.exists(station.panelLock()));
    }

    @Test void changedFileIsNotResubmitted() throws Exception {
        failUpload = true;
        assertThrows(Fault.class, () -> new Poller(station,api).serve(true));
        Files.writeString(root.resolve("task-t1-1/profile.info"), "changed");
        new Poller(station,api).serve(true);
        assertEquals("CAM_ARTIFACT_CHANGED",reported.path("code").asText());
        assertEquals("WAITING_OPERATOR",reported.path("status").asText());
    }

    @Test void scriptReviewRetainsRejection() throws Exception {
        configure(true);
        new Poller(station,api).serve(true);
        assertEquals("REJECT",reported.path("verdict").asText());
        assertEquals("test-user",reported.path("reviewer").asText());
        assertEquals("plan",reported.path("planId").asText());
        assertFalse(reported.has("profileRef"));
    }

    @Test void noTask() throws Exception {
        empty = true;
        new Poller(station,api).serve(true);
        assertNull(reported);
        assertFalse(Files.exists(root.resolve("pending.json")));
    }

    @Test void authFailureOnlyRetriesOnce() {
        deny = true;
        assertThrows(Fault.class, () -> api.get("/tasks/t1"));
        assertEquals(2, tokens.get());
        assertThrows(Fault.class, () -> station.validate(true)); // 正常启动拒绝测试使用的明文 HTTP
    }

    @Test void rejectCrossStationAndCommandInjection() {
        var ops = JSON.createArrayNode().add("READ_PCS");
        var task = task();
        assertThrows(Fault.class, () -> new Task(task().put("stationId","other")).validate(station,runtime,ops));
        ((ObjectNode)task.get("target")).put("libraryId","other");
        assertThrows(Fault.class, () -> new Task(task).validate(station,runtime,ops));
        ((ObjectNode)task.get("target")).put("libraryId","LIB-A").put("job","a,cmd=bad");
        assertThrows(Fault.class, () -> new Task(task).validate(station,runtime,ops));
        assertFalse(new Task(task).current(task().put("attemptNo",2).put("status","RUNNING")));
    }

    @Test void invalidGeometryAndTraversal() throws Exception {
        var f = Files.writeString(root.resolve("broken.info"), "#OB 0 0 I\n#OS 1 2\n#OE\n");
        assertThrows(Fault.class, () -> CamExport.profile(f));
        assertThrows(Fault.class, () -> CamExport.file(root,object().put("file","../x.info")));
        assertThrows(Fault.class, () -> CamExport.validate(new Task(task()),root,object().putObject("actual")));
    }

    // 同时核对清单和回报的预览标记。即使预览成功，也不能给它附上生产用的板框或钻孔快捷引用。
    @Test void rawPreviewUploadsAndRecoversWithoutProductionReferences() throws Exception {
        preview = true;
        loseReceipt = true;
        station = demo(station.apiBase()+"/api/ai/genesis-demo/v1");
        var poller = new Poller(station,new CamApi(station,null));
        assertThrows(Fault.class, () -> poller.serve(true));
        assertEquals("SUCCEEDED",reported.path("status").asText());
        assertEquals(Task.PREVIEW,reported.path("operation").asText());
        assertTrue(reported.path("previewOnly").asBoolean());
        assertTrue(uploadedManifest.path("previewOnly").asBoolean());
        assertEquals(uploadedManifest.path("warnings"),reported.path("warnings"));
        assertTrue(reported.path("warnings").toString().contains("NO_VERIFIED_DRILL_OR_TOOL"));
        assertFalse(reported.has("profileRef") || reported.has("drillRef") || reported.has("topCopperRef"));
        var roles = new HashSet<String>();
        uploadedManifest.path("files").forEach(f -> roles.add(f.path("role").asText()));
        assertEquals(Set.of("MATRIX","STEP","CANDIDATE_PROFILE","TOP_COPPER","BOTTOM_COPPER","DRILL_REFERENCE","SYMBOL"),roles);
        assertEquals(8,checksums.size());
        assertFalse(checksums.containsKey("profile.info"));
        new Poller(station,new CamApi(station,null)).serve(true);
        assertFalse(Files.exists(root.resolve("pending.json")));
        assertEquals(1,reports.get());
    }

    @Test void rawJobCannotPassProductionAndModesAreExclusive() {
        var error = assertThrows(Fault.class, () -> ConnectorApplication.start(station,
                new DefaultApplicationArguments("--read","--job=original","--step=raw")));
        assertEquals("CAM_TOP_COPPER_MISSING",error.getMessage());
        assertEquals("CHOOSE_ONE_MODE",assertThrows(Fault.class, () -> ConnectorApplication.start(station,
                new DefaultApplicationArguments("--read","--preview"))).getMessage());
        preview = true;
        var data = task();
        data.withArray("requiredOutputs").add("DRILL");
        assertThrows(Fault.class, () -> new Task(data).validate(station,runtime,JSON.createArrayNode().add(Task.PREVIEW)));
    }

    // 本地试读不向平台申请令牌。修改内存中的清单模拟缺失数据，验证校验器能根据矩阵找出漏掉的底铜。
    @Test void localCommandWritesOnlyLocalManifest() throws Exception {
        ConnectorApplication.start(station,new DefaultApplicationArguments("--read","--job=sample","--step=pcs"));
        assertEquals(0,tokens.get());
        try (var walk = Files.walk(root)) {
            Path manifest = walk.filter(path -> path.endsWith("manifest.json")).findFirst().orElseThrow();
            var output = read(manifest);
            var arrayTask = task();
            arrayTask.withArray("requiredOutputs").add("SOURCE_INSTANCES");
            var missing = assertThrows(Fault.class, () -> CamExport.validate(new Task(arrayTask),manifest.getParent(),output));
            assertEquals("CAM_MISSING_INSTANCES",missing.getMessage());
            output.withArray("files").remove(4); // 从矩阵中漏传底铜
            var failure = assertThrows(Fault.class, () -> CamExport.validate(new Task(task()),manifest.getParent(),output));
            assertEquals("CAM_LAYER_MISSING_bot",failure.getMessage());
        }
    }
}
