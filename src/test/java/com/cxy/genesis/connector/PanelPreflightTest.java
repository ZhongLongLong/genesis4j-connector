package com.cxy.genesis.connector;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.*;
import java.util.*;

import static com.cxy.genesis.connector.Json.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 模拟 Gateway 文件协议。只检查生成的只读命令，不执行脚本，在正式采集前停止。 */
class PanelPreflightTest {
    @TempDir Path root;
    private final List<String> stages = new ArrayList<>();
    private final List<String> loaded = new ArrayList<>();
    private String initial = "", afterLoad = "board_a cam@ws\nboard_b cam@ws\n";
    private String group = "-1", matrix = "sample";
    private PanelWriter writer;

    @BeforeEach void setup() throws Exception {
        root = root.toRealPath();
        Files.createDirectories(root.resolve("sys"));
        Files.writeString(root.resolve("sys/dblist"),"dbs {name=db path=" +
                root.resolve("fw").toString().replace('\\','/') + " access=}");
        var config = new Station.Genesis(Station.Mode.GATEWAY,"cam",
                List.of(root.resolve("e100/misc/gateway.exe").toString()),"cam@ws",null,"db");
        var station = new Station("id","site","ws",List.of("lib"),null,root,null,config,true);
        var task = parse("""
                {"taskId":"aabbccdd-77ab-4b12-8cad-4d51b898cec9","target":{"job":"aip_aabbccdd","step":"panel","libraryId":"lib"},
                 "layout":{"version":1,"unit":"mm","widthMm":60,"heightMm":40,"gapMm":1,
                 "placements":[{"setIndex":0,"xMm":5,"yMm":5,"rotationDeg":0},{"setIndex":1,"xMm":30,"yMm":5,"rotationDeg":0}]}}
                """.getBytes());
        String hash = sha256(Files.writeString(root.resolve("reference"),matrix));
        for (String job : List.of("board_a","board_b")) {
            Files.createDirectories(root.resolve("fw/jobs/" + job));
            String id = UUID.randomUUID().toString();
            var spec = task.withObject("layout").withArray("sets").addObject().put("widthMm",20).put("heightMm",20);
            spec.putObject("source").put("job",job).put("step","pcs").put("readId",id);
            spec.withArray("pieces").addObject().put("xMm",10).put("yMm",10).put("rotationDeg",0);
            Path folder = Files.createDirectory(root.resolve("task-" + id + "-1"));
            var receipt = object().put("taskId",id).put("operation","READ_PCS").put("status","SUCCEEDED");
            Files.writeString(folder.resolve("receipt.json"),receipt.toString());
            var manifest = object();
            manifest.putObject("actual").put("job",job).put("step","pcs").put("libraryId","lib");
            for (String role : List.of("MATRIX","STEP","PROFILE","TOP_COPPER","BOTTOM_COPPER","DRILL","TOOL"))
                manifest.withArray("files").addObject().put("role",role).put("sha256",hash);
            Files.writeString(folder.resolve("manifest.json"),manifest.toString());
        }
        var cam = mock(Cam.class);
        when(cam.run(any(Path.class),any(String[].class))).thenAnswer(call -> {
            if ("WHO".equals(call.getArgument(1))) return "cam@ws";
            assertEquals("cam@ws",call.getArgument(1));
            return simulate(call.getArgument(0));
        });
        writer = new PanelWriter(station,cam,root,task);
    }

    private String simulate(Path dir) throws Exception {
        String stage = dir.getFileName().toString();
        stages.add(stage);
        if ("before".equals(stage)) throw new Fault("REACHED_CAPTURE");
        assertTrue(Set.of("before-scan","before-load","before-gate").contains(stage));
        var commands = Files.readAllLines(dir.resolve("run.csh")).stream()
                .filter(line -> line.startsWith("COM ")).toList();
        StringBuilder report = new StringBuilder("BEGIN\n");
        int i = 0;
        for (String cmd : commands) {
            String answer = "";
            if (cmd.endsWith("-t root -d JOBS_LIST -m SCRIPT")) {
                Files.writeString(dir.resolve("jobs.info"),"set gJOBS_LIST = ('board_a' 'board_b')\n");
            } else if (cmd.startsWith("COM list_open_jobs,")) {
                Files.writeString(dir.resolve("open.txt"),stage.equals("before-scan") ? initial : afterLoad);
            } else if (cmd.contains("-t matrix -e ")) {
                assertEquals("before-load",stage);
                String job = cmd.split("-t matrix -e ")[1].split("/")[0];
                loaded.add(job);
                Files.writeString(dir.resolve(job + "/matrix.info"),matrix);
            } else {
                assertEquals("before-gate",stage);
                assertTrue(cmd.startsWith("COM editor_group,"));
                answer = group;
            }
            report.append("start").append(i).append("\ndone").append(i++).append(" 0 ").append(answer).append('\n');
        }
        Files.writeString(dir.resolve("result"),report + "OK\n");
        return "0";
    }

    private void stopped(String code) {
        assertEquals(code,assertThrows(Fault.class,writer::execute).getMessage());
        assertTrue(Files.notExists(root.resolve("create.attempt")));
        assertTrue(Files.notExists(root.resolve("panel-write.lock")));
    }

    @Test void emptySessionLoadsBothJobsBeforeEditorChecks() {
        stopped("REACHED_CAPTURE");
        assertEquals(List.of("before-scan","before-load","before-gate","before"),stages);
        assertEquals(List.of("board_a","board_b"),loaded);
    }

    @Test void loadsOnlyMissingJobAndStillRejectsEditorZero() {
        initial = "board_b cam@ws\n";
        group = "0";
        stopped("CAM_PCS_EDITOR_BUSY");
        assertEquals(List.of("board_a"),loaded);
    }

    @Test void alreadyLoadedJobsDoNotNeedMatrixPreload() {
        initial = afterLoad;
        stopped("REACHED_CAPTURE");
        assertEquals(List.of("before-scan","before-gate","before"),stages);
    }

    @Test void unrelatedJobStopsBeforeAnyLoad() {
        initial = "unrelated cam@ws\n";
        stopped("CAM_UNRELATED_JOB_OPEN");
        assertEquals(List.of("before-scan"),stages);
    }

    @Test void differentSessionAfterLoadStopsBeforeEditorChecks() {
        afterLoad = "board_a other@ws\n";
        stopped("CAM_JOB_OTHER_SESSION");
        assertEquals(List.of("before-scan","before-load"),stages);
    }

    @Test void missingJobAfterLoadIsNeverAssumedIdle() {
        afterLoad = "board_b cam@ws\n";
        stopped("CAM_JOB_NOT_OPEN");
        assertEquals(List.of("before-scan","before-load"),stages);
    }

    @Test void changedMatrixStopsBeforeEditorChecks() {
        matrix = "changed";
        stopped("CAM_SOURCE_CHANGED");
    }
}
