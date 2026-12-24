package com.cxy.genesis.connector;

import java.nio.file.Files;
import java.nio.file.Path;

/**
 * 测试里的模拟 Genesis，由 Cam.run 作为独立 Java 进程启动。只使用下方构造的数据，不需要客户安装包。
 * WHO 模拟会话探测，request.json 模拟 SCRIPT，其余命令按 Gateway 查询生成 INFO。
 */
public class FakeGenesis {
    public static void main(String[] args) throws Exception {
        if (args[0].equals("WHO")) {
            System.out.println("demo@ws.0");
            return;
        }
        // 复核流程故意返回 REJECT，用于验证连接器会原样保留工程师的驳回意见。
        if (args[0].endsWith("request.json")) {
            var req = Json.read(Path.of(args[0]));
            var result = req.retain("callId","taskId","attemptNo","operation","planId")
                    .put("status", "SUCCEEDED").put("sessionReady", true).put("seatAvailable", true);
            result.putArray("operations").add("VERIFY_PANEL");
            result.put("reviewer","test-user").put("verdict","REJECT").put("note","孔位需核对");
            Files.writeString(Path.of(args[1]), result.toString());
            return;
        }
        if (!args[0].equals("demo@ws.0") || !args[1].startsWith("COM info,out_file=")) System.exit(3);
        String name = args[1].split(",")[1].split("=")[1];
        String query = args[1].split("units=mm,args= ")[1];
        String content = switch (query) {
            // original/raw 只有 misc 图层，板框文件也只有标题。三层包含相同矩形，供预览推断候选轮廓。
            case "-t matrix -e original/matrix" -> """
                set gCOLstep_name = ('raw')
                set gROWname = ('cmp' 'drl' 'sld' 'unused')
                set gROWcontext = (misc misc misc misc)
                set gROWlayer_type = (signal signal signal signal)
                set gROWpolarity = (positive positive positive positive)
                set gROWside = (none none none none)
                """;
            case "-t step -e original/raw" -> """
                set gDATUMx = 1
                set gDATUMy = 2
                set gLAYERS_LIST = ('sld' 'cmp' 'drl')
                """;
            case "-t step -e original/raw -d PROF" -> "### Step profile data - raw ###\n";
            case "-t job -e original -d SYMBOLS_LIST" -> "set gSYMBOLS_LIST = ('custom1' 'unused')\n";
            case "-t symbol -e original/custom1 -d FEATURES" -> "#P 0 0 r100 P 0 0 N\n";
            case "-t layer -e original/raw/cmp -d FEATURES", "-t layer -e original/raw/sld -d FEATURES",
                 "-t layer -e original/raw/drl -d FEATURES" -> """
                #L 0 0 3 0 r100 P 11
                #L 0 2 3 2 r100 P 11
                #L 3 0 3 2 r100 P 11
                #L 0 2 0 0 r100 P 11
                """ + (query.contains("/cmp ") ? "#P 1 1 custom1 P 0 0 N\n" : "");
            // sample/pcs 有正式板层、弧形外框、钻孔和工具表。基准点取非零值，方便检查平移方向。
            case "-t matrix -e sample/matrix" -> """
                set gCOLstep_name = ('pcs')
                set gROWname = ('top' 'bot' 'drill')
                set gROWcontext = (board board board)
                set gROWtype = (layer layer layer)
                set gROWlayer_type = (signal signal drill)
                set gROWpolarity = (positive positive positive)
                set gROWdrl_start = ('' '' top)
                set gROWdrl_end = ('' '' bot)
                """;
            case "-t step -e sample/pcs" -> "set gDATUMx = 12.5\nset gDATUMy = 4\nset gSRstep = ()\n";
            case "-t step -e sample/pcs -d PROF" -> "#OB 0 0 I\n#OS 4 0\n#OS 4 2\n#OC 0 2 2 2 N\n#OS 0 0\n#OE\n";
            case "-t layer -e sample/pcs/top -d FEATURES" -> "#P 1 2 r100 P 0 0 N\n";
            case "-t layer -e sample/pcs/bot -d FEATURES" -> "#P 2 2 r100 P 0 0 N\n";
            case "-t layer -e sample/pcs/drill -d FEATURES" -> "#P 1 2 r50 P 0 0 N\n";
            case "-t layer -e sample/pcs/drill -d TOOL" -> "set gTOOLtype = (plated)\nset gTOOLdrill_size = (50)\n";
            default -> throw new IllegalArgumentException();
        };
        Files.writeString(Path.of(name), content);
        // 匹配真实查询的两处输出。文件保存图层数据，标准输出报告命令状态。
        System.out.println("0");
    }
}
