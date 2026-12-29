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
    private static final String ROWS = """
            set gROWname = (cmp sld drill)
            set gROWcontext = (board board board)
            set gROWlayer_type = (signal signal drill)
            set gROWpolarity = (positive positive positive)
            set gROWdrl_start = ('' '' cmp)
            set gROWdrl_end = ('' '' sld)
            """;
    private static final String PROFILE = """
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

    @BeforeEach void setup() throws Exception {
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
        int i = 0;
        for (int n = 0; n < lines.size(); n++) {
            String cmd = lines.get(n);
            if (!cmd.startsWith("COM ") && !cmd.startsWith("AUX ")) continue;
            String answer = "";
            if (cmd.startsWith("COM info,")) {
                assertFalse(last);
                Path out = Path.of(cmd.split(",")[1].substring("out_file=".length()));
                assertTrue(out.startsWith(dir));
                Files.writeString(out,info(out,stage));
            } else if (cmd.startsWith("COM list_open_jobs,")) {
                String owner = otherSession && stage.equals("close-gate") ? "other@ws" : "cam@ws";
                Files.writeString(dir.resolve("open.txt"),"board cam@ws\n" +
                        (open || last && staleList ? JOB + " " + owner + "\n" : ""));
            } else if (cmd.startsWith("COM is_job_open,")) answer = open ? "yes" : "no";
            else if (cmd.startsWith("COM editor_group,")) {
                answer = last && cmd.endsWith("name=" + busy) ? "0" : "-1";
                if (last) assertEquals("if ( \"$READANS\" != \"-1\" ) exit 1",lines.get(n + 3));
            } else if (cmd.startsWith("COM close_job,")) {
                assertEquals("COM close_job,job=" + JOB,cmd);
                closes.add(stage);
                open = last && refuseClose;
            } else if (cmd.startsWith("COM open_job,")) {
                assertEquals("reopen",stage);
                open = true;
            }
            result.append("start").append(i).append("\ndone").append(i++).append(" 0 ").append(answer).append('\n');
            if (last && lines.get(n + 3).startsWith("if ( \"$READANS\" != ") &&
                    !lines.get(n + 3).contains("\"" + answer + "\"")) {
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
            case "jobs.info" -> "set gJOBS_LIST = (board " + (open ? JOB : "") + ")\n";
            case "matrix.info" -> parent.equals("board") ? MATRIX :
                    (stage.equals("create") ? "set gROWname = ()\n" : ROWS) +
                            "set gCOLstep_name = (" + String.join(" ",steps) + ")\n";
            case "step.info", "panel.info", "set_1.info" -> {
                if (parent.equals("board") || parent.equals("pcs_1")) yield PCS;
                boolean panel = parent.endsWith("panel") || out.endsWith("panel.info");
                String child = panel ? "set_1" : "pcs_1";
                if (badPanel && out.endsWith("panel.info")) child = "unexpected";
                StringBuilder sr = new StringBuilder(PROFILE + "set gNUM_SR = 1\nset gSRstep = " + child + "\n");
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
