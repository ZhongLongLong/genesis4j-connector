package com.cxy.genesis.connector;

import com.fasterxml.jackson.databind.node.ObjectNode;

import java.nio.file.*;
import java.util.*;
import java.util.regex.Pattern;

import static com.cxy.genesis.connector.Json.*;

// 仅向已登记的会话发出只读 INFO 请求，绝不执行返回的 C shell 赋值语句。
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

    ObjectNode read(ObjectNode request) throws Exception {
        var target = request.path("target");
        String job = id(required(target, "job"));
        String step = id(required(target, "step"));
        String entity = job + "/" + step;
        info("matrix", "-t matrix -e " + job + "/matrix", "MATRIX");
        var matrix = fields(dir.resolve("matrix.info"));
        check(matrix.getOrDefault("gCOLstep_name", List.of()).contains(step), "CAM_STEP_NOT_FOUND");
        info("step", "-t step -e " + entity, "STEP");
        var meta = fields(dir.resolve("step.info"));
        double x = Double.parseDouble(at(meta, "gDATUMx", 0));
        double y = Double.parseDouble(at(meta, "gDATUMy", 0));
        var actual = export.putObject("actual").put("libraryId", required(target, "libraryId"))
                .put("job", job).put("step", step).put("sourceUnit", "mm");
        actual.putArray("datumMm").add(x).add(y);
        info("profile", "-t step -e " + entity + " -d PROF", "PROFILE");
        boolean preview = new Task(request).preview();
        var layers = preview ? RawPreview.layers(matrix, meta) : layers(matrix);
        for (var layer : layers) {
            String name = required(layer, "layerId");
            int i = layer.path("sequence").asInt() - 1;
            String arg = "-t layer -e " + entity + "/" + name;
            String role = required(layer, "role");
            info("layer-" + i, arg + " -d FEATURES", role).setAll(layer);
            if (role.equals("DRILL")) info("tools-" + i, arg + " -d TOOL", "TOOL").put("forLayer", name);
        }
        if (preview) RawPreview.complete(this, job, dir, export);
        var instances = export.putArray("sourceInstances");
        for (int i = 0; i < meta.getOrDefault("gSRstep", List.of()).size(); i++) {
            var row = instances.addObject().put("step", at(meta, "gSRstep", i)).put("mirror", at(meta, "gSRmirror", i));
            for (String key : List.of("x","y","dx","dy","angle")) {
                row.put(key, Double.parseDouble(at(meta, "gSR" + key, i)));
            }
            for (String key : List.of("nx","ny")) row.put(key, Integer.parseInt(at(meta, "gSR" + key, i)));
        }
        return export;
    }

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
            String side = i < sides.size() && !sides.get(i).isBlank() ? sides.get(i)
                    : role.equals("TOP_COPPER") ? "top" : role.equals("BOTTOM_COPPER") ? "bottom" : "unknown";
            file.put("side", side);
            check(!role.equals("TOP_COPPER") || "top".equals(side), "CAM_TOP_COPPER_AMBIGUOUS");
            if (role.equals("DRILL")) {
                file.put("startLayer", at(matrix, "gROWdrl_start", i))
                        .put("endLayer", at(matrix, "gROWdrl_end", i));
            }
            result.add(file);
        }
        return result;
    }

    ObjectNode info(String name, String query, String role) throws Exception {
        Path path = query(name, query, role);
        return export.withArray("files").addObject().put("role", role).put("file", path.getFileName().toString())
                .put("unit", "mm").put("format", "GENESIS_INFO");
    }

    Path query(String name, String query, String role) throws Exception {
        Path path = dir.resolve(name + ".info");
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

    private static final Pattern FIELD = Pattern.compile("(?m)^\\s*set\\s+(g\\w+)\\s*=\\s*(\\([^)]*\\)|[^\\r\\n]*)");
    private static final Pattern VALUE = Pattern.compile("'([^']*)'|\"([^\"]*)\"|([^\\s()]+)");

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
