package com.cxy.genesis.connector;

import java.nio.file.Files;
import java.nio.file.Path;

// 只用于离线测试。模拟独立的工作站进程，不依赖客户安装包。
public class FakeGenesis {
    public static void main(String[] args) throws Exception {
        if (args[0].equals("WHO")) {
            System.out.println("demo@ws.0");
            return;
        }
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
        System.out.println("0");
    }
}
