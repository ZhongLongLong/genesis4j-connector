package com.cxy.genesis.connector;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.nio.file.*;
import java.util.*;
import java.util.regex.Pattern;

import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static com.cxy.genesis.connector.Json.*;

/**
 * 本地试读和在线上传共用的导出校验。先确认工程、坐标和阵列，再逐份检查文件，最后回查矩阵。
 * 通过后会在原 JSON 上补充文件大小、摘要和坐标变换。实际渲染和覆铜率计算由下游完成。
 */
final class CamExport {
    private static final Pattern FEATURE = Pattern.compile("^#?(?:P|A|L|S|OB)\\s+.*");
    private static final Set<String> META = Set.of("PROFILE", "MATRIX", "STEP", "TOOL");

    /** 清单只能引用当前任务目录内的普通 INFO 文件。即使来自本机适配程序，也要检查文件名和真实父目录。 */
    static Path file(Path dir, JsonNode entry) throws Exception {
        String name = id(required(entry, "file"));
        Path path = dir.resolve(name);
        check(name.matches("[a-zA-Z0-9_-]+\\.info") && Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)
                && path.toRealPath().getParent().equals(dir.toRealPath()) && Files.size(path) > 0, "CAM_INVALID_ARTIFACT");
        return path;
    }

    /**
     * 用请求 target 核对返回的 actual，避免把其他 Job 或 Step 的图形交给本任务。
     * 校验不通过会抛出异常，本地命令停止，在线取图由 TaskRunner 转成等待现场处理的结果。
     */
    static void validate(Task task, Path dir, ObjectNode output) throws Exception {
        var actual = output.path("actual");
        var target = task.data().path("target");
        for (String key : List.of("libraryId", "job", "step")) {
            check(required(target, key).equals(required(actual, key)), "CAM_MISMATCH_" + key);
        }
        check(Set.of("mm","inch").contains(required(actual, "sourceUnit")), "CAM_BAD_UNIT");
        var datum = actual.path("datumMm");
        check(datum.isArray() && datum.size() == 2 && datum.valueStream().allMatch(n ->
                n.isNumber() && Double.isFinite(n.asDouble())), "CAM_BAD_DATUM");
        // 单片工程可以没有源阵列。只有任务明确要求 SOURCE_INSTANCES 时才必须至少有一行。
        var instances = output.path("sourceInstances");
        check(instances.isArray() && (!task.needs("SOURCE_INSTANCES") || !instances.isEmpty()), "CAM_MISSING_INSTANCES");
        for (var row : instances) {
            id(required(row, "step"));
            for (String k : List.of("x","y","dx","dy","angle")) {
                check(Double.isFinite(row.path(k).asDouble(Double.NaN)), "CAM_BAD_INSTANCE");
            }
            check(row.path("nx").isInt() && row.path("ny").isInt() && row.path("nx").asInt() > 0
                    && row.path("ny").asInt() > 0 && row.hasNonNull("mirror"), "CAM_BAD_INSTANCE");
        }
        var files = output.path("files");
        check(files.isArray() && !files.isEmpty(), "CAM_NO_FILES");
        // 分别检查文件名、工程图层 ID 和业务角色。例如一个工程可有多个 DRILL 层，但每层都要能独立定位。
        var names = new HashSet<String>();
        var roles = new HashSet<String>();
        var layers = new HashMap<String,ObjectNode>();
        Path matrixFile = null, stepFile = null;
        boolean preview = task.preview();
        if (preview) check(output.path("previewOnly").asBoolean() && output.path("warnings").isArray(),
                "CAM_MODE_MISMATCH");
        var tools = new HashSet<String>();
        var drill = new HashSet<String>();
        for (var node : files) {
            check(node instanceof ObjectNode, "CAM_BAD_FILE");
            var entry = (ObjectNode) node;
            Path path = file(dir, entry);
            check(names.add(path.getFileName().toString().toLowerCase(Locale.ROOT)), "CAM_DUPLICATE_FILE");
            check("mm".equals(required(entry, "unit")) && "GENESIS_INFO".equals(required(entry, "format")), "CAM_BAD_FORMAT");
            String role = id(required(entry, "role"));
            check(roles.add(role) || !Set.of("PROFILE", "MATRIX", "TOP_COPPER").contains(role), "CAM_DUPLICATE_" + role);
            if ("PROFILE".equals(role)) profile(path);
            if ("MATRIX".equals(role)) matrixFile = path;
            if ("STEP".equals(role)) stepFile = path;
            boolean symbol = preview && role.equals("SYMBOL");
            boolean candidate = preview && role.equals("CANDIDATE_PROFILE");
            if (candidate) profile(path);
            if (symbol) id(required(entry,"symbolName"));
            // 刀具表必须含有工具数据，并通过 forLayer 指向具体钻孔层。稍后还会逐个检查钻孔层有没有配套表。
            if ("TOOL".equals(role)) {
                check(Gateway.fields(path).entrySet().stream().anyMatch(field ->
                        field.getKey().startsWith("gTOOL") && !field.getValue().isEmpty()), "CAM_EMPTY_TOOL");
                tools.add(required(entry, "forLayer"));
            }
            // 板框、矩阵、工具表等不是普通图层。候选板框和光圈定义也不参与矩阵图层逐行比对。
            if (!META.contains(role) && !candidate && !symbol) {
                String layer = id(required(entry, "layerId"));
                check(layers.put(layer, entry) == null && entry.path("sequence").asInt() > 0, "CAM_BAD_LAYER");
                for (String k : List.of("originalName","polarity","side")) required(entry, k);
                if ("DRILL".equals(role)) {
                    drill.add(layer);
                    required(entry, "startLayer");
                    required(entry, "endLayer");
                }
                // 仅确认文件中出现了图元记录，避免把只有标题的文件当成有效数据。精确图形和面积由下游解析。
                if (!preview && ("DRILL".equals(role) || "TOP_COPPER".equals(role))) {
                    try (var lines = Files.lines(path, ISO_8859_1)) {
                        check(lines.map(String::strip).anyMatch(l -> FEATURE.matcher(l).matches()), "CAM_EMPTY_" + role);
                    }
                }
            }
            // 以校验时的内容为准记录摘要，上传或断线续传前再算一次，发现变动时停止复用。
            entry.put("size", Files.size(path)).put("sha256", sha256(path));
        }
        // 先检查最低要求，再按矩阵检查每一层。底铜虽未列为固定必需项，只要矩阵声明了就不能漏传。
        var mandatory = preview ? List.of("MATRIX","STEP") : List.of("PROFILE","MATRIX","TOP_COPPER","DRILL");
        for (String role : mandatory) {
            check(roles.contains(role), "CAM_MISSING_" + role);
        }
        check(tools.containsAll(drill), "CAM_MISSING_TOOL");
        var matrix = Gateway.fields(matrixFile);
        check(matrix.getOrDefault("gCOLstep_name", List.of()).contains(required(actual, "step")), "CAM_STEP_NOT_FOUND");
        // 从实际 INFO 重新推导应有的层。每匹配一层就从已导出的集合移除，最后剩下的就是多报的层。
        var expectedLayers = preview ? RawPreview.layers(matrix, Gateway.fields(stepFile)) : Gateway.layers(matrix);
        for (var expected : expectedLayers) {
            var entry = layers.remove(required(expected, "layerId"));
            check(entry != null, "CAM_LAYER_MISSING_" + required(expected, "layerId"));
            for (String key : List.of("role","sequence","polarity","startLayer","endLayer")) {
                check(entry.path(key).equals(expected.path(key)), "CAM_LAYER_MISMATCH_" + key);
            }
        }
        check(layers.isEmpty(), "CAM_UNEXPECTED_LAYER");
        // 从源坐标到单板坐标，先把源单位换成毫米，再减去毫米基准点。
        // 例如源坐标为 (15, 6) mm，基准为 (12.5, 4) mm，得到 (2.5, 2) mm。已按 mm 导出的 INFO 不要重复换算。
        double scale = required(actual, "sourceUnit").equals("inch") ? 25.4 : 1;
        output.set("sourceToPcs", JSON.valueToTree(new double[][] {
                {scale,0,-datum.get(0).asDouble()}, {0,scale,-datum.get(1).asDouble()}, {0,0,1}}));
    }

    /**
     * 检查 PROF 中的闭合轮廓。OB 开始一条环，I 表示实体外环，H 表示挖空的内环。
     * OS 画直线，OC 画弧，OE 结束当前环。逐环检查闭合并保留原文件中的弧段、内孔和槽。
     */
    static void profile(Path path) throws Exception {
        boolean open = false, outer = false, curved = false;
        int edges = 0;
        double x0 = 0, y0 = 0, x = 0, y = 0;
        try (var reader = Files.newBufferedReader(path, ISO_8859_1)) {
            for (String line; (line = reader.readLine()) != null;) {
                String[] p = line.strip().replaceFirst("^#", "").split("\\s+");
                switch (p[0]) {
                    case "OB" -> {
                        check(!open && p.length >= 4 && Set.of("I","H").contains(p[3]), "CAM_INVALID_PROFILE");
                        outer |= p[3].equals("I");
                        open = true;
                        x0 = x = Double.parseDouble(p[1]);
                        y0 = y = Double.parseDouble(p[2]);
                        curved = false;
                        edges = 0;
                    }
                    case "OS", "OC" -> {
                        check(open && p.length >= (p[0].equals("OC") ? 6 : 3), "CAM_INVALID_PROFILE");
                        if (p[0].equals("OC")) {
                            double radius = Math.hypot(x - Double.parseDouble(p[3]), y - Double.parseDouble(p[4]));
                            check(Double.isFinite(radius) && radius > 0 && Set.of("Y","N").contains(p[5]), "CAM_INVALID_ARC");
                            curved = true;
                        }
                        x = Double.parseDouble(p[1]);
                        y = Double.parseDouble(p[2]);
                        check(Double.isFinite(x) && Double.isFinite(y), "CAM_INVALID_PROFILE");
                        edges++;
                    }
                    case "OE" -> {
                        // 纯直线环至少三条边，含弧时边数可能更少。终点到起点距离需小于百万分之一毫米。
                        check(open && (curved || edges >= 3) && Math.hypot(x - x0, y - y0) < 0.000001, "CAM_OPEN_PROFILE");
                        open = false;
                    }
                    default -> check(!open || p[0].isBlank(), "CAM_INVALID_PROFILE");
                }
            }
        }
        check(outer && !open, "CAM_INVALID_PROFILE");
    }
}
