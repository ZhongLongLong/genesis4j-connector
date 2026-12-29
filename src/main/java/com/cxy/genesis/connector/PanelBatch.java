package com.cxy.genesis.connector;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.nio.file.*;
import java.util.*;

import static com.cxy.genesis.connector.Json.*;
import static java.nio.charset.StandardCharsets.*;

/** 一次 Gateway script_run。脚本由连接器按固定模板生成，不接受平台提供的命令文本。 */
final class PanelBatch {
    private static final Logger log = LoggerFactory.getLogger(PanelBatch.class);
    final Path dir;
    private final StringBuilder script = new StringBuilder("#!/bin/csh\n");
    private final List<String> commands = new ArrayList<>();
    private record Expected(String value, String code) {}
    private final Map<Integer,Expected> expected = new HashMap<>();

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

    int command(String cmd) {
        check(cmd.matches("[a-zA-Z0-9_,.=$:/ -]+") && (cmd.startsWith("COM ") || cmd.equals("AUX set_group,group=$grp")),
                "CAM_INVALID_COMMAND");
        int index = commands.size();
        commands.add(cmd.split(",",2)[0]);
        script.append("echo start").append(index).append(" >> $report\n").append(cmd)
                .append("\necho \"done").append(index).append(" $STATUS $READANS\" >> $report\n")
                .append("if ( $STATUS != 0 ) exit 1\n");
        return index;
    }

    void expect(String cmd, String answer) {
        command(cmd);
        script.append("if ( \"$READANS\" != \"").append(answer).append("\" ) exit 1\n");
    }

    // 固定应答同时在脚本内拦截、在 Java 中核对。脚本因不匹配退出时不会写 OK。
    void expect(String cmd, String answer, String code) {
        expected.put(commands.size(),new Expected(answer,code));
        expect(cmd,answer);
    }

    void query(String name, String args) throws Exception {
        Path out = dir.resolve(name + ".info");
        Files.createDirectories(out.getParent());
        check(Files.notExists(out), "CAM_STALE_OUTPUT");
        command("COM info,out_file=" + path(out) + ",write_mode=replace,units=mm,args= " + args);
        script.append("if ( ! -e ").append(path(out)).append(" ) exit 1\n");
    }

    // 只用同一份完整回执中的 open_entity 和关页后查询建立关联，不从历史文件恢复所有权。
    private int opened = -1, closed = -1;

    int edit(String job, String name, PanelLayout.Step step) {
        check(opened == -1, "CAM_INVALID_COMMAND");
        String group = "COM editor_group,job=" + job + ",is_step=yes,name=" + name;
        expect(group, "-1", "CAM_TARGET_EDITOR_BUSY");
        opened = command("COM open_entity,job=" + job + ",type=step,name=" + name + ",iconic=no");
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
        closed = command(group);
        script.append("if ( \"$READANS\" != \"-1\" && \"$READANS\" != \"$grp\" ) exit 1\n");
        return closed;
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
        boolean accepted = cam.run(dir,session,"COM script_run,name=" + path(file) + ",params=").matches("0(?:\\s.*)?");
        // 外层进程返回 0 时内部脚本可能仍在执行。缺少结束标记时禁止重放。
        long size = 0;
        for (int i = 0; i < 300; i++) {
            if (Files.isRegularFile(report, LinkOption.NOFOLLOW_LINKS)) {
                long current = Files.size(report);
                check(current >= size && current <= 8_388_608, "CAM_REPORT_INVALID");
                if (current > size) {
                    size = current;
                    var answers = parseReport(Files.readString(report, ISO_8859_1));
                    if (accepted && answers != null) return answers;
                }
            }
            check(accepted, "CAM_SCRIPT_FAILED");
            Thread.sleep(150);
        }
        throw new Fault("CAM_SCRIPT_TIMEOUT");
    }

    // 只解析已换行的记录，避免把分段写入的 112002 当成 1。返回 null 表示仍需等待。
    List<String> parseReport(String text) {
        int end = text.lastIndexOf('\n') + 1;
        if (end == 0) return null;
        var lines = text.substring(0,end).lines().toList();
        check(lines.getFirst().equals("BEGIN"), "CAM_SCRIPT_INCOMPLETE");
        var result = new ArrayList<String>();
        int pos = 1;
        for (int i = 0; i < commands.size(); i++) {
            if (pos == lines.size()) return null;
            check(lines.get(pos++).equals("start" + i), "CAM_SCRIPT_INCOMPLETE");
            if (pos == lines.size()) return null;
            var parts = lines.get(pos++).strip().split("\\s+",3);
            check(parts.length >= 2 && parts[0].equals("done" + i) && parts[1].matches("-?[0-9]+"),
                    "CAM_SCRIPT_INCOMPLETE");
            String answer = parts.length == 3 ? parts[2] : "";
            if (!parts[1].equals("0")) {
                // 原始 READANS 留在本机 result。日志只显示短数值或空值，避免泄露工程参数。
                log.warn("Genesis stage={} index={} command={} STATUS={} READANS={}",
                        dir.getFileName(),i,commands.get(i),parts[1],
                        answer.isEmpty() ? "<empty>" : answer.matches("-?[0-9]{1,10}") ? answer : "<redacted>");
                throw new Fault(parts[1].equals("112002") ? "CAM_JOB_NOT_OPEN" : "CAM_COMMAND_FAILED");
            }
            var rule = expected.get(i);
            if (rule != null) check(rule.value().equals(answer),rule.code());
            if (i == opened) check(answer.matches("0|[1-9][0-9]{0,8}"),"CAM_TARGET_EDITOR_BUSY");
            if (i > opened && i <= closed && commands.get(i).equals("COM editor_group"))
                check(answer.equals(result.get(opened)) || i == closed && "-1".equals(answer),"CAM_TARGET_EDITOR_BUSY");
            result.add(answer);
        }
        if (pos == lines.size()) return null;
        check(lines.size() == pos + 1 && lines.get(pos).equals("OK") && end == text.length(), "CAM_SCRIPT_INCOMPLETE");
        return result;
    }
}
