package com.cxy.genesis.connector;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.List;

import static com.cxy.genesis.connector.Json.*;

/** 手工验证入口。与 ConnectorApplication.local 共用真实的读取和产物校验路径。 */
public final class ReadPcs {
    static Station station(Path dir, String[] args, String mode) {
        var gateway = new Station.Genesis(Station.Mode.GATEWAY, "lab",
                List.of(args[1], args[2], mode), args[3], Duration.ofSeconds(180));
        var station = new Station(null, null, null, List.of("lab"), null, dir,
                Duration.ofSeconds(5), gateway, false);
        station.validate(false);
        return station;
    }

    public static void main(String[] args) throws Exception {
        check(args.length == 4 || args.length == 6, "LAB_ARGUMENTS");
        Path dir = Path.of(args[0]).toAbsolutePath();
        var station = station(dir, args, "--read-process");
        var cam = new Cam(station);
        if (args.length == 4) {
            check(cam.probe().path("sessionReady").asBoolean(), "WHO");
            return;
        }
        String job = id(args[4]);
        var request = object().put("operation", "READ_PCS").put("taskId", "local").put("attemptNo", 1);
        request.putObject("target").put("job", job).put("productCode", job)
                .put("step", id(args[5])).put("libraryId", station.libraryIds().getFirst());
        request.putArray("requiredOutputs").add("PROFILE").add("DATUM").add("MATRIX")
                .add("TOP_COPPER").add("DRILL").add("LAYER_SET");
        var result = cam.execute(dir, request);
        CamExport.validate(new Task(request), dir, result);
        Files.write(dir.resolve("manifest.json"), JSON.writerWithDefaultPrettyPrinter().writeValueAsBytes(result),
                StandardOpenOption.CREATE_NEW);
    }
}
