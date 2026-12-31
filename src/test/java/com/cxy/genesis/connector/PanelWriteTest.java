package com.cxy.genesis.connector;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.*;
import java.util.*;

import static com.cxy.genesis.connector.Json.*;
import static org.junit.jupiter.api.Assertions.*;

class PanelWriteTest {
    @TempDir Path dir;

    @Test void sameBatchReadMayStayLoadedWithoutBeingPlaced() {
        var used = List.of("board_a","board_c");
        var excluded = Set.of("board_b");
        var opened = List.of("board_a cam@ws","board_b cam@ws","board_c cam@ws");
        var actual = PanelWriter.checkOpened(opened,"cam@ws",used,null,excluded);
        assertEquals(excluded,actual.idle());
        assertEquals(Set.copyOf(used),actual.loaded());
        assertTrue(PanelWriter.checkOpened(List.of("board_a cam@ws","aip_12345678 cam@ws"),
                "cam@ws",used,"aip_12345678",excluded).idle().isEmpty());
        assertEquals("CAM_UNRELATED_JOB_OPEN", assertThrows(Fault.class,
                () -> PanelWriter.checkOpened(opened,"cam@ws",used,null,Set.of())).getMessage());
        assertEquals("CAM_JOB_OTHER_SESSION", assertThrows(Fault.class,
                () -> PanelWriter.checkOpened(List.of("board_b other@ws"),"cam@ws",used,null,excluded)).getMessage());
        assertEquals("CAM_OPEN_LIST_INVALID", assertThrows(Fault.class,
                () -> PanelWriter.checkOpened(List.of("board_b"),"cam@ws",used,null,excluded)).getMessage());
        assertThrows(Fault.class, () -> PanelWriter.checkOpened(List.of("aip_12345678 cam@ws"),
                "cam@ws",used,null,excluded));
        PanelWriter.checkIdle("-1");
        for (String group : List.of("0","2",""))
            assertEquals("CAM_PCS_EDITOR_BUSY",assertThrows(Fault.class, () -> PanelWriter.checkIdle(group)).getMessage());
    }

    @Test void replaysAllFiveSampleSetsAndChecksFirstPcsOfEach() throws Exception {
        var sample = read(Path.of("manual-tests/genesis10-panel/example.json"));
        var panel = sample.path("panel");
        var layout = object().put("version",1).put("unit","mm").put("widthMm",panel.at("/size/0").asDouble())
                .put("heightMm",panel.at("/size/1").asDouble()).put("gapMm",panel.path("gap").asDouble());
        var models = new ArrayList<String>();
        var profiles = new ArrayList<PanelLayout.Size>();
        for (var item : sample.path("sets")) {
            models.add(item.path("model").asText());
            profiles.add(new PanelLayout.Size(item.at("/pcsSize/0").asDouble(),item.at("/pcsSize/1").asDouble()));
            var spec = layout.withArray("sets").addObject().put("widthMm",item.at("/size/0").asDouble())
                    .put("heightMm",item.at("/size/1").asDouble());
            spec.putObject("source").put("step","pcs").put("job",item.path("job").asText()).put("readId",UUID.randomUUID().toString());
            for (var p : item.path("pieces"))
                spec.withArray("pieces").addObject().put("xMm",p.get(0).asDouble()).put("yMm",p.get(1).asDouble())
                        .put("rotationDeg",p.get(2).asInt());
        }
        for (var p : panel.path("placements"))
            layout.withArray("placements").addObject().put("setIndex",models.indexOf(p.get(0).asText()))
                    .put("xMm",p.get(1).asDouble()).put("yMm",p.get(2).asDouble()).put("rotationDeg",p.get(3).asInt());
        PanelLayout plan = PanelLayout.parse(layout);
        assertEquals(38,plan.pcsCount());
        var steps = plan.steps(profiles);
        for (var row : steps.get("panel").rows()) {
            var piece = steps.get(row.child()).rows().getFirst();
            int index = Integer.parseInt(row.child().substring(4))-1;
            var expected = sample.path("sets").get(index).path("first");
            double x = piece.x() + piece.w()/2, y = piece.y() + piece.h()/2;
            double a = Math.toRadians(-row.clockwise());
            assertEquals(expected.get(0).asDouble(),row.anchorX()+x*Math.cos(a)-y*Math.sin(a),1e-7);
            assertEquals(expected.get(1).asDouble(),row.anchorY()+x*Math.sin(a)+y*Math.cos(a),1e-7);
            assertEquals(expected.get(2).asInt(),(720-row.clockwise()-piece.clockwise())%360);
        }
        var duplicate = layout.deepCopy();
        duplicate.withArray("placements").add(duplicate.at("/placements/0"));
        assertThrows(Fault.class, () -> PanelLayout.parse(duplicate).steps(profiles));
        var unsafe = layout.deepCopy();
        ((ObjectNode)unsafe.at("/sets/0/source")).put("job","test,override=yes");
        assertThrows(Fault.class, () -> PanelLayout.parse(unsafe));
        ((ObjectNode)layout.at("/sets/0/pieces/0")).put("rotationDeg",45);
        assertThrows(Fault.class, () -> PanelLayout.parse(layout).steps(profiles));
    }

    @Test void checksRotatedDatumAndBothSetsOfInfoFieldNames() throws Exception {
        var row = new PanelLayout.Row("pcs_1",3,5,10,8,270);
        assertEquals(3,row.anchorX());
        assertEquals(13,row.anchorY());
        assertEquals(90,row.clockwise());
        var step = new PanelLayout.Step(new PanelLayout.Size(30,25),List.of(row));
        Path meta = dir.resolve("step.info");
        Files.writeString(meta,"""
                set gNUM_SR = '1'
                set gDATUMx = '0'
                set gDATUMy = '0'
                set gPROF_LIMITSxmin = '0'
                set gPROF_LIMITSymin = '0'
                set gPROF_LIMITSxmax = '30'
                set gPROF_LIMITSymax = '25'
                set gSRstep = ('pcs_1')
                set gSRxa = ('3')
                set gSRya = ('13')
                set gSRangle = ('90')
                set gSRnx = ('1')
                set gSRny = ('1')
                set gSRdx = ('0')
                set gSRdy = ('0')
                set gSRmirror = ('no')
                set gREPEATmirror = ('no')
                set gSRxmin = ('3')
                set gSRymin = ('5')
                set gSRxmax = ('13')
                set gSRymax = ('13')
                """);
        var data = Gateway.fields(meta);
        PanelLayout.verify(step,data);
        data.put("gSRx",data.remove("gSRxa"));
        data.put("gSRy",data.remove("gSRya"));
        PanelLayout.verify(step,data);
        data.put("gSRx",List.of("3.02"));
        assertThrows(Fault.class, () -> PanelLayout.verify(step,data));
        data.put("gSRx",List.of("3"));
        data.put("gSRflip",List.of("yes"));
        assertThrows(Fault.class, () -> PanelLayout.verify(step,data));
    }

    @Test void cannotMistakePartialOrFailedScriptForSuccess() throws Exception {
        var batch = new PanelBatch(dir,"check");
        batch.command("COM get_units");
        String done = "BEGIN\r\nstart0\r\ndone0 0 0\r\n";
        assertEquals(List.of("0"),batch.parseReport(done + "OK\r\n"));
        assertNull(batch.parseReport(done));
        assertNull(batch.parseReport(done + "O"));
        assertEquals("CAM_COMMAND_FAILED",assertThrows(Fault.class,
                () -> batch.parseReport("BEGIN\nstart0\ndone0 30001\nOK\n")).getMessage());
        for (String bad : List.of("BEGIN\nstart0\ndone1 0\nOK\n","BEGIN\nOK\n",done + "OK\nextra",
                "BEGIN\nstart0\ndone0 bad\n","BEGIN\nstart1\ndone0 112002\n"))
            assertEquals("CAM_SCRIPT_INCOMPLETE",assertThrows(Fault.class, () -> batch.parseReport(bad)).getMessage());
    }

    @Test void recognizesFailedEditorQueryWithoutWaitingForOk() throws Exception {
        var batch = new PanelBatch(dir,"before-gate");
        batch.command("COM info");
        batch.command("COM list_open_jobs");
        batch.command("COM editor_group,job=board_a,is_step=yes,name=pcs");
        batch.command("COM editor_group,job=board_b,is_step=yes,name=pcs");
        String prefix = "BEGIN\nstart0\ndone0 0 \nstart1\ndone1 0 \nstart2\ndone2 112";
        assertNull(batch.parseReport(prefix));
        assertNull(batch.parseReport(prefix + "002 \r"));
        assertEquals("CAM_JOB_NOT_OPEN",assertThrows(Fault.class,
                () -> batch.parseReport(prefix + "002 \r\n")).getMessage());
    }

    @Test void readOnlyByDefaultAndNeverWritesAnExistingOrArbitraryTarget() throws Exception {
        dir = dir.toRealPath();
        var command = List.of(dir.resolve("e100/misc/gateway.exe").toString());
        assertFalse(new Station.Genesis(Station.Mode.GATEWAY,"cam",command,"t@a",null).panelEnabled());
        var config = new Station.Genesis(Station.Mode.GATEWAY,"cam",command,"t@a",null,"db");
        var station = new Station("id","site","ws",List.of("lib"),null,dir,null,config,true);
        var task = parse("""
                {"taskId":"aabbccdd-77ab-4b12-8cad-4d51b898cec9","target":{"job":"demo","step":"panel","libraryId":"lib"},
                 "layout":{"version":1,"unit":"mm","widthMm":40,"heightMm":40,"gapMm":1,
                 "sets":[{"source":{"job":"demo","step":"pcs","readId":"aabbccdd-77ab-4b12-8cad-4d51b898cec0"},
                 "widthMm":20,"heightMm":20,"pieces":[{"xMm":10,"yMm":10,"rotationDeg":0}]}],
                 "placements":[{"setIndex":0,"xMm":10,"yMm":10,"rotationDeg":90}]}}
                """.getBytes());
        assertThrows(Fault.class, () -> new PanelWriter(station,new Cam(station),dir,task));
        task.withObject("target").put("job","aip_aabbccdd");
        Files.createDirectories(dir.resolve("fw/jobs/aip_aabbccdd"));
        Files.createDirectories(dir.resolve("fw/jobs/demo"));
        Files.createDirectories(dir.resolve("sys"));
        Files.writeString(dir.resolve("sys/dblist"),"dbs {name=db path=" + dir.resolve("fw").toString().replace('\\','/') + " access=}");
        assertThrows(Fault.class, () -> new PanelWriter(station,new Cam(station),dir,task).execute());
        assertTrue(Files.notExists(dir.resolve("create.attempt")));
    }
}
