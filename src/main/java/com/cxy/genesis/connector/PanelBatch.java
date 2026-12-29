package com.cxy.genesis.connector;

import java.nio.file.*;
import java.util.*;

import static com.cxy.genesis.connector.Json.*;
import static java.nio.charset.StandardCharsets.*;

/** 一次 Gateway script_run。脚本由连接器按固定模板生成，不接受平台提供的命令文本。 */
final class PanelBatch {
    final Path dir;
    private final StringBuilder script = new StringBuilder("#!/bin/csh\n");
    private int count;

    PanelBatch(Path root, String stage) throws Exception {
        dir = Files.createDirectory(root.resolve(stage));
        script.append("set report = ").append(path(dir.resolve("result")))
                .append("\nif ( -e $report ) exit 1\necho BEGIN > $report\nVOF\n");
    }

    static String path(Path file) {
        String path = file.toAbsolutePath().toString().replace('\\','/');
        check(path.matches("(?:[A-Za-z]:)?/[A-Za-z0-9_./-]+"), "CAM_UNSAFE_WORK_DIR");
        return path;
    }

    void command(String cmd) {
        check(cmd.matches("[a-zA-Z0-9_,.=$:/ -]+") && (cmd.startsWith("COM ") || cmd.equals("AUX set_group,group=$grp")),
                "CAM_INVALID_COMMAND");
        script.append("echo start").append(count).append(" >> $report\n").append(cmd)
                .append("\necho \"done").append(count++).append(" $STATUS $READANS\" >> $report\n")
                .append("if ( $STATUS != 0 ) exit 1\n");
    }

    void expect(String cmd, String answer) {
        command(cmd);
        script.append("if ( \"$READANS\" != \"").append(answer).append("\" ) exit 1\n");
    }

    void query(String name, String args) throws Exception {
        Path out = dir.resolve(name + ".info");
        Files.createDirectories(out.getParent());
        check(Files.notExists(out), "CAM_STALE_OUTPUT");
        command("COM info,out_file=" + path(out) + ",write_mode=replace,units=mm,args= " + args);
        script.append("if ( ! -e ").append(path(out)).append(" ) exit 1\n");
    }

    void edit(String job, String name, PanelLayout.Step step) {
        String group = "COM editor_group,job=" + job + ",is_step=yes,name=" + name;
        expect(group, "-1");
        command("COM open_entity,job=" + job + ",type=step,name=" + name + ",iconic=no");
        script.append("set grp = \"$READANS\"\nif ( \"$grp\" == \"\" ) exit 1\nif ( $grp < 0 ) exit 1\n");
        scoped(group,"units,type=mm");
        expect("COM get_units","mm");
        scoped(group,String.format(Locale.ROOT,"profile_rect,x1=0,y1=0,x2=%.7f,y2=%.7f",step.size().w(),step.size().h()));
        for (var row : step.rows()) {
            scoped(group,String.format(Locale.ROOT,
                    "sr_tab_add,line=0,step=%s,x=%.7f,y=%.7f,nx=1,ny=1,dx=0,dy=0,angle=%d,mirror=no,flip=no",
                    row.child(),row.anchorX(),row.anchorY(),row.clockwise()));
        }
        scoped(group,"editor_page_close");
    }

    private void scoped(String group, String operation) {
        // 组号 0 有效。每次写前确认仍是本批打开的编辑器，再显式切回该组。
        expect(group,"$grp");
        command("AUX set_group,group=$grp");
        command("COM " + operation);
    }

    List<String> run(Cam cam, String session) throws Exception {
        Path file = dir.resolve("run.csh"), report = dir.resolve("result");
        Files.writeString(file,script + "VON\necho OK >> $report\n",US_ASCII,StandardOpenOption.CREATE_NEW);
        check(session.matches("[\\w.-]+@[\\w.-]+") && session.equals(cam.run(dir,"WHO")), "CAM_SESSION_CHANGED");
        check(cam.run(dir,session,"COM script_run,name=" + path(file) + ",params=").matches("0(?:\\s.*)?"),
                "CAM_SCRIPT_FAILED");
        // 外层进程返回 0 时内部脚本可能仍在执行。缺少结束标记时禁止重放。
        for (int i = 0; i < 300; i++) {
            if (Files.isRegularFile(report, LinkOption.NOFOLLOW_LINKS)) {
                check(Files.size(report) <= 8_388_608, "CAM_REPORT_INVALID");
                var lines = Files.readAllLines(report, ISO_8859_1);
                if (!lines.isEmpty() && lines.getLast().equals("OK")) return answers(lines, count);
            }
            Thread.sleep(150);
        }
        throw new Fault("CAM_SCRIPT_INCOMPLETE");
    }

    static List<String> answers(List<String> lines, int count) {
        check(lines.size() == 2 * count + 2 && lines.getFirst().equals("BEGIN") && lines.getLast().equals("OK"),
                "CAM_SCRIPT_INCOMPLETE");
        var result = new ArrayList<String>();
        for (int i = 0; i < count; i++) {
            var parts = lines.get(2*i + 2).strip().split("\\s+",3);
            check(lines.get(2*i + 1).equals("start" + i) && parts.length >= 2
                    && parts[0].equals("done" + i) && parts[1].equals("0"), "CAM_SCRIPT_FAILED");
            result.add(parts.length == 3 ? parts[2] : "");
        }
        return result;
    }
}
