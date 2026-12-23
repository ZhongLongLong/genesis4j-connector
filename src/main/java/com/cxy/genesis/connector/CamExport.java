package com.cxy.genesis.connector;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.nio.file.*;
import java.util.*;
import java.util.regex.Pattern;

import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static com.cxy.genesis.connector.Json.*;

final class CamExport {
    private static final Pattern FEATURE = Pattern.compile("^#?(?:P|A|L|S|OB)\\s+.*");
    private static final Set<String> META = Set.of("PROFILE", "MATRIX", "STEP", "TOOL");

    static Path file(Path dir, JsonNode entry) throws Exception {
        String name = id(required(entry, "file"));
        Path path = dir.resolve(name);
        check(name.matches("[a-zA-Z0-9_-]+\\.info") && Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)
                && path.toRealPath().getParent().equals(dir.toRealPath()) && Files.size(path) > 0, "CAM_INVALID_ARTIFACT");
        return path;
    }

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
            if ("TOOL".equals(role)) {
                check(Gateway.fields(path).entrySet().stream().anyMatch(field ->
                        field.getKey().startsWith("gTOOL") && !field.getValue().isEmpty()), "CAM_EMPTY_TOOL");
                tools.add(required(entry, "forLayer"));
            }
            if (!META.contains(role) && !candidate && !symbol) {
                String layer = id(required(entry, "layerId"));
                check(layers.put(layer, entry) == null && entry.path("sequence").asInt() > 0, "CAM_BAD_LAYER");
                for (String k : List.of("originalName","polarity","side")) required(entry, k);
                if ("DRILL".equals(role)) {
                    drill.add(layer);
                    required(entry, "startLayer");
                    required(entry, "endLayer");
                }
                if (!preview && ("DRILL".equals(role) || "TOP_COPPER".equals(role))) {
                    try (var lines = Files.lines(path, ISO_8859_1)) {
                        check(lines.map(String::strip).anyMatch(l -> FEATURE.matcher(l).matches()), "CAM_EMPTY_" + role);
                    }
                }
            }
            entry.put("size", Files.size(path)).put("sha256", sha256(path));
        }
        var mandatory = preview ? List.of("MATRIX","STEP") : List.of("PROFILE","MATRIX","TOP_COPPER","DRILL");
        for (String role : mandatory) {
            check(roles.contains(role), "CAM_MISSING_" + role);
        }
        check(tools.containsAll(drill), "CAM_MISSING_TOOL");
        var matrix = Gateway.fields(matrixFile);
        check(matrix.getOrDefault("gCOLstep_name", List.of()).contains(required(actual, "step")), "CAM_STEP_NOT_FOUND");
        var expectedLayers = preview ? RawPreview.layers(matrix, Gateway.fields(stepFile)) : Gateway.layers(matrix);
        for (var expected : expectedLayers) {
            var entry = layers.remove(required(expected, "layerId"));
            check(entry != null, "CAM_LAYER_MISSING_" + required(expected, "layerId"));
            for (String key : List.of("role","sequence","polarity","startLayer","endLayer")) {
                check(entry.path(key).equals(expected.path(key)), "CAM_LAYER_MISMATCH_" + key);
            }
        }
        check(layers.isEmpty(), "CAM_UNEXPECTED_LAYER");
        double scale = required(actual, "sourceUnit").equals("inch") ? 25.4 : 1;
        output.set("sourceToPcs", JSON.valueToTree(new double[][] {
                {scale,0,-datum.get(0).asDouble()}, {0,scale,-datum.get(1).asDouble()}, {0,0,1}}));
    }

    // PROF 保留内环和弧段，校验每个 OB 起点和末段终点，不以外包框代替真实轮廓。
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
