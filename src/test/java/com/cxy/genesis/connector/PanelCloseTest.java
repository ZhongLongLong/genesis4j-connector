package com.cxy.genesis.connector;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.*;
import java.util.*;

import static com.cxy.genesis.connector.Json.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 单板、SET、Panel 各一份。只模拟文件回执，绝不执行生成的脚本。 */
class PanelCloseTest {
    private static final String JOB = "aip_aabbccdd", READ = "aabbccdd-77ab-4b12-8cad-4d51b898cec0";
    private static final String OLD = "aip_0123abcd", ID = "0123abcd-77ab-4b12-8cad-4d51b898cec1";
    private static final String ROWS = """
            set gROWname = (cmp sld drill)
            set gROWcontext = (board board board)
            set gROWlayer_type = (signal signal drill)
            set gROWpolarity = (positive positive positive)
            set gROWdrl_start = ('' '' cmp)
            set gROWdrl_end = ('' '' sld)
            """;
    private static final String PROFILE = """
            set gIS_CHANGED = no
            set gDATUMx = 0
            set gDATUMy = 0
            set gPROF_LIMITSxmin = 0
            set gPROF_LIMITSymin = 0
            set gPROF_LIMITSxmax = 10
            set gPROF_LIMITSymax = 10
            set gATTRname = ()
            set gATTRval = ()
            set gPROF_LENGTH = 40
            """;
    private static final String PCS = PROFILE + "set gNUM_SR = 0\n";
    private static final String MATRIX = ROWS + "set gCOLstep_name = (pcs)\n";
    @TempDir Path root;
    private PanelWriter writer;
    private final List<String> stages = new ArrayList<>();
    private final List<String> steps = new ArrayList<>();
    private final List<String> closes = new ArrayList<>();
    private boolean open, changed, staleList, refuseClose, otherSession, wrongLock, badPanel;
    private String busy = "";
    private final Map<String,String> groups = new HashMap<>();
    private boolean release, duplicate, dirty, changedAfterSave;
    private String overrideStage = "", overrideStep = "set_1", overrideGroup = "7";
    private Path history;
    private String historicalOwner = "cam@ws", busyStage = "", busyStep = "panel", changedInfo = "";
    private String jobInfo = "set gIS_CHANGED = no\nset gSTEPS_LIST = (pcs_1 set_1 panel)\n";
    private boolean late, disappeared;

    @BeforeEach void setup() throws Exception {
        root = root.toRealPath();
        Files.createDirectories(root.resolve("fw/jobs/board"));
        Files.createDirectory(root.resolve("sys"));
        Files.writeString(root.resolve("sys/dblist"),"dbs {name=db path=" +
                root.resolve("fw").toString().replace('\\','/') + " access=}");
        var config = new Station.Genesis(Station.Mode.GATEWAY,"cam",List.of(
                root.resolve("e100/misc/gateway.exe").toString()),"cam@ws",null,"db");
        var station = new Station("id","site","ws",List.of("lib"),null,root,null,config,true);
        var task = parse("""
                {"taskId":"aabbccdd-77ab-4b12-8cad-4d51b898cec9","target":{"job":"aip_aabbccdd","step":"panel","libraryId":"lib"},
                 "layout":{"version":1,"unit":"mm","widthMm":10,"heightMm":10,"gapMm":0,
                 "sets":[{"source":{"job":"board","step":"pcs","readId":"aabbccdd-77ab-4b12-8cad-4d51b898cec0"},
                 "widthMm":10,"heightMm":10,"pieces":[{"xMm":5,"yMm":5,"rotationDeg":0}]}],
                 "placements":[{"setIndex":0,"xMm":0,"yMm":0,"rotationDeg":0}]}}
                """.getBytes());
        Path read = Files.createDirectory(root.resolve("task-" + READ + "-1"));
        var receipt = object().put("taskId",READ).put("operation","READ_PCS").put("status","SUCCEEDED");
        Files.writeString(read.resolve("receipt.json"),receipt.toString());
        var manifest = object();
        manifest.putObject("actual").put("job","board").put("step","pcs").put("libraryId","lib");
        for (String role : List.of("MATRIX","STEP","PROFILE","TOP_COPPER","BOTTOM_COPPER","DRILL","TOOL")) {
            String text = role.equals("MATRIX") ? MATRIX : role.equals("STEP") ? PCS : "feature";
            String hash = sha256(Files.writeString(read.resolve(role),text));
            manifest.withArray("files").addObject().put("role",role).put("sha256",hash);
        }
        Files.writeString(read.resolve("manifest.json"),manifest.toString());
        var cam = mock(Cam.class);
        when(cam.run(any(Path.class),any(String[].class))).thenAnswer(call -> {
            if ("WHO".equals(call.getArgument(1))) return "cam@ws";
            return simulate(call.getArgument(0));
        });
        writer = new PanelWriter(station,cam,root,task);
    }

    private String simulate(Path dir) throws Exception {
        String stage = dir.getFileName().toString();
        stages.add(stage);
        boolean last = stage.equals("close");
        if (stage.equals("create")) {
            Files.createDirectory(root.resolve("fw/jobs/" + JOB));
            open = true;
        }
        if (stage.equals("copy-pcs_1")) steps.add("pcs_1");
        if (stage.startsWith("add-")) steps.add(stage.substring(4));
        if (stage.equals("close-gate") && wrongLock) Files.writeString(root.resolve("panel-write.lock"),"other");
        var lines = Files.readAllLines(dir.resolve("run.csh"));
        var result = new StringBuilder("BEGIN\n");
        String editing = "", grp = "";
        boolean pageClosed = false;
        int i = 0;
        for (int n = 0; n < lines.size(); n++) {
            String cmd = lines.get(n);
            if (!cmd.startsWith("COM ") && !cmd.startsWith("AUX ")) continue;
            String answer = "";
            if (cmd.contains(OLD)) {
                // 历史工程只接受占用查询和 INFO，不能打开、编辑、保存或关闭。
                if (cmd.equals("COM is_job_open,job=" + OLD)) answer = "yes";
                else if (cmd.startsWith("COM editor_group,job=" + OLD + ",")) {
                    assertEquals("if ( \"$READANS\" != \"-1\" ) exit 1",lines.get(n + 3));
                    answer = busyStage.equals(stage) && cmd.endsWith("name=" + busyStep) ? "0" : "-1";
                } else {
                    assertTrue(cmd.startsWith("COM info,") && (cmd.contains(" -e " + OLD + "/")
                            || cmd.endsWith("-t job -e " + OLD)),cmd);
                    Path out = Path.of(cmd.split(",")[1].substring("out_file=".length()));
                    Path key = dir.resolve(OLD).relativize(out);
                    String data = key.endsWith("job.info") ? jobInfo : Files.readString(history.resolve("reopen").resolve(key));
                    if (out.endsWith(changedInfo) && !changedInfo.isEmpty()) data += "modified";
                    Files.writeString(out,data);
                }
            } else if (cmd.startsWith("COM info,")) {
                assertFalse(last);
                Path out = Path.of(cmd.split(",")[1].substring("out_file=".length()));
                assertTrue(out.startsWith(dir));
                Files.writeString(out,info(out,stage));
            } else if (cmd.startsWith("COM list_open_jobs,")) {
                String owner = otherSession && stage.equals("close-gate") ? "other@ws" : "cam@ws";
                boolean listed = history != null && !(late && stage.equals("before-scan")) && !(last && disappeared);
                Files.writeString(dir.resolve("open.txt"),"board cam@ws\n" +
                        (listed ? OLD + " " + historicalOwner + "\n" : "") +
                        (open || last && staleList ? JOB + " " + owner + "\n" : ""));
            } else if (cmd.startsWith("COM is_job_open,")) answer = open ? "yes" : "no";
            else if (cmd.startsWith("COM open_entity,")) {
                editing = stage.substring(4);
                assertTrue(cmd.contains(",name=" + editing + ","));
                grp = editing.equals("set_1") || duplicate ? "0" : "1";
                answer = grp;
                groups.put(editing,grp);
            } else if (cmd.equals("COM editor_page_close")) {
                pageClosed = true;
                if (release) groups.remove(editing);
            } else if (cmd.startsWith("COM editor_group,")) {
                String step = cmd.substring(cmd.lastIndexOf('=')+1);
                answer = groups.getOrDefault(step,"-1");
                if (last && step.equals(busy)) answer = "0";
                if (stage.equals(overrideStage) && step.equals(overrideStep) &&
                        (!stage.startsWith("add-") || pageClosed)) answer = overrideGroup;
                if (last || stage.equals("reopen")) {
                    boolean released = overrideStage.equals("gate-panel") && overrideGroup.equals("-1")
                            && step.equals(overrideStep);
                    String expected = last || released ? "-1" : groups.getOrDefault(step,"-1");
                    assertEquals("if ( \"$READANS\" != \"" + expected + "\" ) exit 1",lines.get(n + 3));
                }
            } else if (cmd.startsWith("COM close_job,")) {
                assertEquals("COM close_job,job=" + JOB,cmd);
                closes.add(stage);
                groups.clear();
                open = last && refuseClose;
            } else if (cmd.startsWith("COM open_job,")) {
                assertEquals("reopen",stage);
                open = true;
            }
            result.append("start").append(i).append("\ndone").append(i++).append(" 0 ").append(answer).append('\n');
            String condition = lines.get(n + 3).replace("$grp",grp);
            if (cmd.startsWith("COM editor_group,") && pageClosed)
                assertTrue(condition.contains("&&") && condition.contains("\"-1\""));
            if ((last || cmd.startsWith("COM editor_group,")) && condition.startsWith("if ( \"$READANS\" != ") &&
                    !condition.contains("\"" + answer + "\"")) {
                Files.writeString(dir.resolve("result"),result);
                return "0";
            }
        }
        Files.writeString(dir.resolve("result"),result + "OK\n");
        return "0";
    }

    private String info(Path out, String stage) {
        String parent = out.getParent().getFileName().toString();
        return switch (out.getFileName().toString()) {
            case "jobs.info" -> "set gJOBS_LIST = (board " + (history == null ? "" : OLD + " ") + (open ? JOB : "") + ")\n";
            case "matrix.info" -> parent.equals("board") ? MATRIX :
                    (stage.equals("create") ? "set gROWname = ()\n" : ROWS) +
                            "set gCOLstep_name = (" + String.join(" ",steps) + ")\n";
            case "step.info", "panel.info", "set_1.info" -> {
                if (parent.equals("board") || parent.equals("pcs_1")) yield PCS;
                boolean panel = parent.equals("add-panel") || out.endsWith("panel.info");
                String child = panel ? "set_1" : "pcs_1";
                if (badPanel && stage.equals("reopen") && out.endsWith("panel.info")) child = "unexpected";
                StringBuilder sr = new StringBuilder(PROFILE + "set gNUM_SR = 1\nset gSRstep = " + child + "\n");
                if (dirty && parent.equals("add-set_1")) sr = new StringBuilder(sr.toString().replace("= no","= yes"));
                if (changedAfterSave && stage.equals("reopen-gate")) sr.append("set gATTRval = modified\n");
                for (String key : List.of("SRxa","SRya","SRangle","SRdx","SRdy","SRxmin","SRymin"))
                    sr.append("set g").append(key).append(" = 0\n");
                yield sr + "set gSRnx = 1\nset gSRny = 1\nset gSRmirror = no\nset gREPEATmirror = no\n" +
                        "set gSRxmax = 10\nset gSRymax = 10\n";
            }
            default -> changed && stage.equals("after") ? "changed" : "feature";
        };
    }

    @Test void closesOnlyVerifiedTargetAndReleasesLock() throws Exception {
        assertTrue(writer.execute().path("reopened").asBoolean());
        assertEquals(List.of("reopen","close"),closes);
        assertEquals(List.of("after","close-gate","close"),stages.subList(stages.size()-3,stages.size()));
        assertFalse(open);
        assertTrue(Files.notExists(root.resolve("panel-write.lock")));
    }

    @Test void immediateReleaseStillWorks() throws Exception {
        release = true;
        assertTrue(writer.execute().path("reopened").asBoolean());
        assertEquals(List.of("reopen","close"),closes);
    }

    private void previousPanel() throws Exception {
        history = Files.createDirectory(root.resolve("task-" + ID + "-1"));
        Path attempt = Files.createFile(history.resolve("create.attempt"));
        // 模拟先发起写入、再建工程。部分文件系统的创建时间精度低于修改时间。
        Files.setLastModifiedTime(attempt, java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis() - 5000));
        Path folder = Files.createDirectories(root.resolve("fw/jobs/" + OLD + "/matrix"));
        Files.writeString(folder.resolve("matrix"),"saved");
        for (String step : List.of("pcs_1","set_1","panel"))
            Files.writeString(Files.createDirectories(folder.getParent().resolve("steps/" + step)).resolve("stephdr"),step);
        Files.writeString(Files.createDirectory(history.resolve("create")).resolve("run.csh"),
                "COM create_entity,job=,is_fw=no,type=job,name=" + OLD + ",db=db,fw_type=form\n");
        Files.writeString(history.resolve("layout.json"),"""
                {"set_1":{"size":{"w":10,"h":10},"rows":[{"child":"pcs_1","x":0,"y":0,"w":10,"h":10,"angle":0}]},
                 "panel":{"size":{"w":10,"h":10},"rows":[{"child":"set_1","x":0,"y":0,"w":10,"h":10,"angle":0}]}}
                """);
        Path saved = Files.createDirectory(history.resolve("reopen"));
        Path pcs = Files.createDirectory(saved.resolve("pcs_1"));
        Files.writeString(pcs.resolve("matrix.info"),ROWS + "set gCOLstep_name = (pcs_1 set_1 panel)\n");
        Files.writeString(pcs.resolve("step.info"),PCS);
        for (String k : List.of("profile","layer-0","layer-1","layer-2","tools-2"))
            Files.writeString(pcs.resolve(k + ".info"),"feature");
        for (String step : List.of("set_1","panel")) {
            var file = saved.resolve(step + ".info");
            Files.writeString(file,info(file,"reopen"));
        }
        Files.writeString(saved.resolve("result"),"BEGIN\nOK\n");
        Files.writeString(history.resolve("receipt.json"),object().put("taskId",ID).put("attemptNo",1)
                .put("operation","WRITE_PANEL").put("status","SUCCEEDED").put("receiptId","old-receipt").toString());
    }

    private void preflightFails(String code) {
        assertEquals(code,assertThrows(Fault.class,writer::execute).getMessage());
        assertFalse(stages.contains("create"));
        assertTrue(Files.notExists(root.resolve("create.attempt")));
        assertTrue(Files.notExists(root.resolve("panel-write.lock")));
        assertTrue(closes.isEmpty());
    }

    @Test void retainedPanelSurvivesBothCloses() throws Exception {
        previousPanel();
        assertTrue(writer.execute().path("reopened").asBoolean());
        assertEquals(List.of("reopen","close"),closes);
        assertTrue(Files.readString(root.resolve("close/open.txt")).contains(OLD));
        assertTrue(Files.notExists(root.resolve("panel-write.lock")));
        assertTrue(Files.isRegularFile(root.resolve("close-gate-excluded/" + OLD + "/pcs_1/tools-2.info")));
    }

    @ParameterizedTest @ValueSource(strings={"pcs_1","set_1","panel"})
    void anyHistoricalEditorIncludingZeroBlocks(String step) throws Exception {
        previousPanel();
        busyStage = "before-gate-excluded";
        busyStep = step;
        preflightFails("CAM_HISTORY_EDITOR_BUSY");
    }

    @ParameterizedTest @ValueSource(strings={"matrix.info","profile.info","layer-0.info","tools-2.info","panel.info","step.info"})
    void driftInHistoricalDataBlocks(String key) throws Exception {
        previousPanel();
        changedInfo = key;
        preflightFails("CAM_HISTORY_CHANGED");
    }

    @ParameterizedTest @ValueSource(strings={"missing","ambiguous","wrong-id","wrong-attempt","wrong-operation",
            "unconfirmed","wrong-db","missing-layer","dirty","bad-layout","incomplete"})
    void untrustedHistoryIsNotAnExceptionToOpenList(String kind) throws Exception {
        previousPanel();
        var receipt = history.resolve("receipt.json");
        var r = read(receipt);
        switch (kind) {
            case "missing" -> Files.delete(receipt);
            case "ambiguous" -> Files.createFile(Files.createDirectory(root.resolve("task-" + ID + "-2")).resolve("create.attempt"));
            case "wrong-id" -> Files.writeString(receipt,r.put("taskId",READ).toString());
            case "wrong-attempt" -> Files.writeString(receipt,r.put("attemptNo",2).toString());
            case "wrong-operation" -> Files.writeString(receipt,r.put("operation","READ_PCS").toString());
            case "unconfirmed" -> Files.writeString(receipt,r.put("status","WAITING_OPERATOR").toString());
            case "wrong-db" -> Files.writeString(history.resolve("create/run.csh"),"db=other");
            case "missing-layer" -> Files.delete(history.resolve("reopen/pcs_1/layer-0.info"));
            case "dirty" -> Files.writeString(history.resolve("reopen/pcs_1/step.info"),PCS.replace("= no","= yes"));
            case "bad-layout" -> Files.writeString(history.resolve("layout.json"),"{}");
            case "incomplete" -> Files.writeString(history.resolve("reopen/result"),"BEGIN\n");
        }
        preflightFails("CAM_UNRELATED_JOB_OPEN");
    }

    @Test void anotherSessionCannotRetainPanel() throws Exception {
        previousPanel();
        historicalOwner = "someone@else";
        preflightFails("CAM_JOB_OTHER_SESSION");
    }

    @Test void savedAfterVerificationNotTrusted() throws Exception {
        previousPanel();
        Files.setLastModifiedTime(root.resolve("fw/jobs/" + OLD + "/matrix/matrix"),
                java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis() + 10_000));
        preflightFails("CAM_UNRELATED_JOB_OPEN");
    }

    @ParameterizedTest @ValueSource(strings={"","set gIS_CHANGED = yes\nset gSTEPS_LIST = (pcs_1 set_1 panel)\n",
            "set gIS_CHANGED = no\nset gSTEPS_LIST = (pcs_1 set_1 panel extra)\n"})
    void onlyCleanJobsWithExactlyTheRecordedStepsCanStayLoaded(String data) throws Exception {
        previousPanel();
        jobInfo = data;
        preflightFails("CAM_HISTORY_CHANGED");
    }

    @Test void missingPersistedStepNotTrusted() throws Exception {
        previousPanel();
        Files.delete(root.resolve("fw/jobs/" + OLD + "/steps/panel/stephdr"));
        preflightFails("CAM_UNRELATED_JOB_OPEN");
    }

    @Test void noNewHistoryAfterScan() throws Exception {
        previousPanel();
        late = true;
        preflightFails("CAM_UNRELATED_JOB_OPEN");
    }

    @Test void historicalEditorAppearsJustBeforeFinalClose() throws Exception {
        previousPanel();
        busyStage = "close";
        blocked("CAM_HISTORY_EDITOR_BUSY",false);
    }

    @Test void historyMustStillBeListedAfterClose() throws Exception {
        previousPanel();
        disappeared = true;
        blocked("CAM_HISTORY_CHANGED",true);
    }

    private void blockedBeforeReopen() {
        assertEquals("CAM_TARGET_EDITOR_BUSY",assertThrows(Fault.class,writer::execute).getMessage());
        assertTrue(closes.isEmpty());
        assertTrue(open && Files.exists(root.resolve("panel-write.lock")));
    }

    @ParameterizedTest @ValueSource(strings={"add-set_1","gate-panel","reopen-gate","reopen"})
    void unexpectedGroupNeverCloses(String stage) {
        overrideStage = stage;
        blockedBeforeReopen();
    }

    @Test void zeroOnPcsNeverBelongsToWriter() {
        overrideStage = "reopen";
        overrideStep = "pcs_1";
        overrideGroup = "0";
        blockedBeforeReopen();
    }

    @Test void releasedAndReusedGroupIsNotOurs() {
        overrideStage = "gate-panel";
        overrideGroup = "-1";
        blockedBeforeReopen();
    }

    @Test void duplicateGroupFailsClosed() {
        duplicate = true;
        blockedBeforeReopen();
    }

    @Test void dirtyStepFailsClosed() {
        dirty = true;
        blockedBeforeReopen();
    }

    @Test void changedStepWithSameGroupFailsClosed() {
        changedAfterSave = true;
        blockedBeforeReopen();
    }

    private void blocked(String code, boolean attemptedClose) {
        assertEquals(code,assertThrows(Fault.class,writer::execute).getMessage());
        assertEquals(attemptedClose ? List.of("reopen","close") : List.of("reopen"),closes);
        assertTrue(Files.exists(root.resolve("panel-write.lock")));
    }

    @ParameterizedTest @ValueSource(strings={"pcs_1","set_1","panel"})
    void busyTargetPreservesJob(String step) {
        busy = step;
        blocked("CAM_TARGET_EDITOR_BUSY",false);
    }

    @Test void driftStopsBeforeFinalClose() {
        changed = true;
        blocked("CAM_SOURCE_CHANGED",false);
    }

    @Test void invalidReopenedPanelIsLeftOpen() {
        badPanel = true;
        blocked("CAM_PANEL_VERIFY",false);
        assertTrue(open);
    }

    @Test void anotherSessionStopsClose() {
        otherSession = true;
        blocked("CAM_JOB_OTHER_SESSION",false);
    }

    @Test void changedLockStopsClose() {
        wrongLock = true;
        blocked("CAM_PANEL_LOCKED",false);
    }

    @Test void closeNotConfirmedKeepsLock() {
        refuseClose = true;
        blocked("CAM_TARGET_CLOSE_FAILED",true);
    }

    @Test void stillListedKeepsLock() {
        staleList = true;
        blocked("CAM_TARGET_CLOSE_FAILED",true);
    }
}
