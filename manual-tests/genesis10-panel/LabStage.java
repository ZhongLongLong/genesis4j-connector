package com.cxy.genesis.connector;

import java.nio.file.Path;
import static com.cxy.genesis.connector.Json.check;

/** 仅调度当前测试阶段生成的本地脚本。stage.py 还会核对摘要、授权、源快照和每条业务响应。 */
public final class LabStage {
    public static void main(String[] args) throws Exception {
        check(args.length == 4, "LAB_ARGUMENTS");
        Path dir = Path.of(args[0]).toAbsolutePath();
        check(dir.getParent().getFileName().toString().matches("aip_[0-9a-f]{6}")
                && dir.getFileName().toString().matches("[A-Za-z0-9_]+"), "LAB_PATH");
        String key = System.getenv("LAB_DIGEST");
        check(key != null && key.matches("[a-f0-9]{64}"), "LAB_DIGEST");
        var station = ReadPcs.station(dir, args, "--script-process");
        String path = dir.resolve("run.csh").toString().replace('\\', '/');
        String status = new Cam(station).run(dir, args[3], "COM script_run,name=" + path + ",params=");
        check(status.equals("0"), "STAGE_PROCESS");
    }
}
