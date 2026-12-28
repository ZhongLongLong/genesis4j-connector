package com.cxy.genesis.connector;

import com.fasterxml.jackson.databind.node.ObjectNode;

import java.nio.file.*;
import java.util.*;
import java.util.regex.Pattern;

import static com.cxy.genesis.connector.Json.*;

/**
 * 把一次单板取图拆成一组只读 INFO 查询。每个任务创建一个 Gateway，所有输出都写进该任务目录。
 * Genesis 的矩阵描述整个 Job 的层与 Step。Step 表示其中一份具体图形，例如原稿 raw 或单板 pcs。
 */
final class Gateway {
    private final Cam cam;
    private final Path dir;
    private final String session;
    private final ObjectNode export = object();

    Gateway(Cam cam, Path dir, String session) {
        this.cam = cam;
        this.dir = dir;
        this.session = session;
    }

    /** 输入是已经筛选的任务请求。返回的 export 包含工程信息、文件清单和源阵列，交给 CamExport 再校验。 */
    ObjectNode read(ObjectNode request) throws Exception {
        var target = request.path("target");
        String job = id(required(target, "job"));
        String step = id(required(target, "step"));
        String entity = job + "/" + step;
        // 先读矩阵确认 Step 存在，再查该 Step 的数据。这样能区分选错 Step 和后续缺图层。
        info("matrix", "-t matrix -e " + job + "/matrix", "MATRIX");
        var matrix = fields(dir.resolve("matrix.info"));
        check(matrix.getOrDefault("gCOLstep_name", List.of()).contains(step), "CAM_STEP_NOT_FOUND");
        info("step", "-t step -e " + entity, "STEP");
        var meta = fields(dir.resolve("step.info"));
        // DATUM 是工程基准点，两项都用毫米。它可以偏离外框左下角，后续坐标转换要保留这个偏移。
        double x = Double.parseDouble(at(meta, "gDATUMx", 0));
        double y = Double.parseDouble(at(meta, "gDATUMy", 0));
        var actual = export.putObject("actual").put("libraryId", required(target, "libraryId"))
                .put("job", job).put("step", step).put("sourceUnit", "mm");
        actual.putArray("datumMm").add(x).add(y);
        // PROF 是 Step 自带的板框。两种取图都先请求它，原稿中可能只有文件头而没有有效轮廓。
        info("profile", "-t step -e " + entity + " -d PROF", "PROFILE");
        boolean preview = new Task(request).preview();
        // 生产严格按矩阵识别板层。原稿只看选中 Step 的实际图层，并记录按名称推断的候选角色。
        var layers = preview ? RawPreview.layers(matrix, meta) : layers(matrix);
        for (var layer : layers) {
            String name = required(layer, "layerId");
            // sequence 从 1 开始，对应矩阵原始行号。文件名从 0 开始，跳过非板层时编号可能不连续。
            int i = layer.path("sequence").asInt() - 1;
            String arg = "-t layer -e " + entity + "/" + name;
            String role = required(layer, "role");
            // FEATURES 给出实际图元。生产钻孔还要单独查询 TOOL，才能把钻孔图形与相应刀具表关联。
            info("layer-" + i, arg + " -d FEATURES", role).setAll(layer);
            if (role.equals("DRILL")) info("tools-" + i, arg + " -d TOOL", "TOOL").put("forLayer", name);
        }
        if (preview) RawPreview.complete(this, job, dir, export);
        // gSR 开头的各列共同描述源工程中已有的子 Step 排列。按同一行取位置、间距、数量、角度和镜像，
        // 保留原始阵列供平台使用，这里不生成新的拼板方案。
        var instances = export.putArray("sourceInstances");
        for (int i = 0; i < meta.getOrDefault("gSRstep", List.of()).size(); i++) {
            var row = instances.addObject().put("step", at(meta, "gSRstep", i)).put("mirror", at(meta, "gSRmirror", i));
            for (String key : List.of("x","y","dx","dy","angle")) {
                String field = "gSR" + key;
                if (("x".equals(key) || "y".equals(key)) && meta.containsKey(field + "a")) field += "a";
                row.put(key, Double.parseDouble(at(meta, field, i)));
            }
            for (String key : List.of("nx","ny")) row.put(key, Integer.parseInt(at(meta, "gSR" + key, i)));
        }
        return export;
    }

    /**
     * 生产模式假定矩阵中的电气层从顶到底排列。先找出所有 board 电气层，再按原行号分配角色。
     * 只有一个电气层时它归为顶铜。图层名称由客户定义，不能仅凭名称认定为生产铜层。
     */
    static List<ObjectNode> layers(Map<String,List<String>> matrix) {
        var result = new ArrayList<ObjectNode>();
        var rows = matrix.get("gROWname");
        check(rows != null && !rows.isEmpty(), "CAM_MATRIX_MISSING");
        var contexts = matrix.getOrDefault("gROWcontext", List.of());
        check(contexts.size() == rows.size(), "CAM_INCOMPLETE_MATRIX");
        var copper = new ArrayList<Integer>();
        for (int i = 0; i < rows.size(); i++) {
            if ("board".equals(contexts.get(i))
                    && Set.of("signal","power_ground","mixed").contains(at(matrix, "gROWlayer_type", i))) copper.add(i);
        }
        check(!copper.isEmpty(), "CAM_TOP_COPPER_MISSING");
        for (int i = 0; i < rows.size(); i++) {
            if (!"board".equals(contexts.get(i))) continue;
            if (matrix.containsKey("gROWtype") && !"layer".equals(at(matrix, "gROWtype", i))) continue;
            String name = id(rows.get(i));
            String kind = at(matrix, "gROWlayer_type", i);
            String role = switch (kind) {
                case "signal", "power_ground", "mixed" -> i == copper.getFirst() ? "TOP_COPPER"
                        : i == copper.getLast() ? "BOTTOM_COPPER" : "INNER_COPPER";
                case "drill" -> "DRILL";
                default -> id(kind).toUpperCase(Locale.ROOT);
            };
            ObjectNode file = object().put("role", role);
            file.put("layerId", name).put("originalName", name).put("sequence", i + 1)
                    .put("polarity", at(matrix, "gROWpolarity", i)).put("type", kind);
            var sides = matrix.getOrDefault("gROWside", List.of());
            // 矩阵没有侧别时按层序补充。若明确给出的侧别与顶铜冲突，停止取图，交给现场确认。
            String side = i < sides.size() && !sides.get(i).isBlank() ? sides.get(i)
                    : role.equals("TOP_COPPER") ? "top" : role.equals("BOTTOM_COPPER") ? "bottom" : "unknown";
            file.put("side", side);
            check(!role.equals("TOP_COPPER") || "top".equals(side), "CAM_TOP_COPPER_AMBIGUOUS");
            if (role.equals("DRILL")) {
                // 起止层描述孔贯穿的范围，例如从顶层到底层。孔位图形本身无法提供这个信息。
                file.put("startLayer", at(matrix, "gROWdrl_start", i))
                        .put("endLayer", at(matrix, "gROWdrl_end", i));
            }
            result.add(file);
        }
        return result;
    }

    /** 查询成功后把文件登记到清单。只在本机辅助判断的查询可直接调用 query，例如自定义光圈名称列表。 */
    ObjectNode info(String name, String query, String role) throws Exception {
        Path path = query(name, query, role);
        return export.withArray("files").addObject().put("role", role).put("file", path.getFileName().toString())
                .put("unit", "mm").put("format", "GENESIS_INFO");
    }

    /**
     * 执行一条固定结构的 COM info，指定输出文件和毫米单位。进程退出码由 Cam.run 检查，
     * 这里还要检查 Gateway 返回的业务状态和实际文件，三项都成立才算查询成功。
     */
    Path query(String name, String query, String role) throws Exception {
        Path path = dir.resolve(name + ".info");
        // 输出路径会嵌入 Gateway 命令，统一分隔符并限制字符。每次查询都要求新文件，不能误用旧输出。
        String dest = path.toString().replace('\\','/');
        check(dest.matches("(?:[A-Za-z]:)?/[a-zA-Z0-9_./-]+"), "CAM_UNSAFE_WORK_DIR");
        check(!Files.exists(path), "CAM_STALE_OUTPUT");
        String status = cam.run(dir, session, "COM info,out_file=" + dest + ",write_mode=replace,units=mm,args= " + query);
        check(status.matches("0(?:\\s.*)?"), "CAM_INFO_FAILED_" + role);
        check(Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) && Files.size(path) > 0, "CAM_MISSING_" + role);
        return path;
    }

    private static String at(Map<String,List<String>> data, String key, int index) {
        var values = data.get(key);
        check(values != null && values.size() > index && !values.get(index).isBlank(), "CAM_MISSING_" + key);
        return values.get(index);
    }

    // INFO 看起来像 C shell 赋值语句。只按文本提取 set g... 的值，绝不执行其中的语句。
    private static final Pattern FIELD = Pattern.compile("(?m)^\\s*set\\s+(g\\w+)\\s*=\\s*(\\([^)]*\\)|[^\\r\\n]*)");
    private static final Pattern VALUE = Pattern.compile("'([^']*)'|\"([^\"]*)\"|([^\\s()]+)");

    /**
     * 把单值和数组都解析成列表，合并跨行内容。引号中的空字符串也占一列，
     * 例如某行没有钻孔起始层时，丢掉空值会使后面的钻孔数据与层名错位。
     */
    static Map<String,List<String>> fields(Path path) throws Exception {
        check(Files.size(path) <= 8_388_608, "CAM_INFO_TOO_LARGE");
        var fields = new HashMap<String,List<String>>();
        var lines = FIELD.matcher(Files.readString(path, java.nio.charset.StandardCharsets.ISO_8859_1)
                .replaceAll("\\\\\\R", " "));
        while (lines.find()) {
            var tokens = VALUE.matcher(lines.group(2));
            var values = new ArrayList<String>();
            while (tokens.find()) {
                values.add(tokens.group(1) != null ? tokens.group(1) : tokens.group(2) != null ? tokens.group(2) : tokens.group(3));
            }
            fields.put(lines.group(1), values);
        }
        return fields;
    }
}
