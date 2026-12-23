package com.cxy.genesis.connector;

import com.fasterxml.jackson.databind.node.ObjectNode;

import java.nio.file.*;
import java.util.*;

import static com.cxy.genesis.connector.Json.*;
import static java.nio.charset.StandardCharsets.ISO_8859_1;

/** Preview metadata never changes the Genesis matrix or supplies production drill data. */
final class RawPreview {
    private static final Set<String> ELECTRICAL = Set.of("signal","mixed","power_ground");

    static List<ObjectNode> layers(Map<String,List<String>> matrix, Map<String,List<String>> step) {
        var names = step.getOrDefault("gLAYERS_LIST", List.of());
        check(!names.isEmpty(), "CAM_NO_PREVIEW_LAYERS");
        var rows = matrix.getOrDefault("gROWname", List.of());
        var layers = new ArrayList<ObjectNode>();
        for (String name : names) {
            int i = rows.indexOf(id(name));
            check(i >= 0 && i == rows.lastIndexOf(name), "CAM_INCOMPLETE_MATRIX");
            String context = field(matrix,"context",i);
            String type = field(matrix,"layer_type",i);
            String side = field(matrix,"side",i);
            String role = "RAW_LAYER";
            String origin = "MATRIX";
            if ("drill".equals(type)) {
                role = "DRILL_REFERENCE";
            } else if ("board".equals(context) && ELECTRICAL.contains(type)) {
                if ("top".equals(side)) role = "TOP_COPPER";
                if ("bottom".equals(side)) role = "BOTTOM_COPPER";
            } else if ("misc".equals(context) && ELECTRICAL.contains(type)) {
                origin = "NAME";
                role = switch (name.toLowerCase(Locale.ROOT)) {
                    case "cmp","gtl","top","top_copper" -> "TOP_COPPER";
                    case "sld","gbl","bot","bottom","bottom_copper" -> "BOTTOM_COPPER";
                    case "drl","drill" -> "DRILL_REFERENCE";
                    default -> "RAW_LAYER";
                };
            }
            layers.add(object().put("role",role).put("layerId",name).put("originalName",name)
                    .put("sequence",i+1).put("context",context).put("type",type).put("side",side)
                    .put("polarity",field(matrix,"polarity",i)).put("origin",role.equals("RAW_LAYER") ? "UNCLASSIFIED" : origin));
        }
        for (String role : List.of("TOP_COPPER","BOTTOM_COPPER")) {
            var matches = layers.stream().filter(l -> l.path("role").asText().equals(role)).toList();
            if (matches.size() > 1) matches.forEach(l -> l.put("role","RAW_LAYER").put("origin","AMBIGUOUS"));
        }
        return layers;
    }

    private static String field(Map<String,List<String>> matrix, String key, int i) {
        var values = matrix.getOrDefault("gROW"+key,List.of());
        return i < values.size() && !values.get(i).isBlank() ? values.get(i) : "unknown";
    }

    static void complete(Gateway gateway, String job, Path dir, ObjectNode export) throws Exception {
        var files = export.withArray("files");
        var warnings = new LinkedHashSet<String>();
        export.put("previewOnly",true);
        var references = new HashMap<String,Path>();
        var tools = new TreeSet<String>();
        boolean any = false;
        for (var node : files) {
            if (!node.has("layerId")) continue;
            var layer = (ObjectNode) node;
            String role = required(layer,"role");
            if ("NAME".equals(layer.path("origin").asText())) warnings.add(role+"_INFERRED");
            if ("AMBIGUOUS".equals(layer.path("origin").asText())) warnings.add("AMBIGUOUS_COPPER");
            Path path = CamExport.file(dir, layer);
            int count = 0;
            try (var in = Files.newBufferedReader(path, ISO_8859_1)) {
                for (String line; (line = in.readLine()) != null;) {
                    if (line.startsWith("#")) line = line.substring(1);
                    if (line.length()<2 || line.charAt(1)!=' ' || "PLASTB".indexOf(line.charAt(0))<0) continue;
                    count++;
                    int tool = switch (line.charAt(0)) {case 'P' -> 3; case 'L' -> 5; case 'A' -> 7; default -> -1;};
                    if (tool > 0) {
                        String[] part = line.split("\\s+",tool+2);
                        if (part.length>tool) tools.add(part[tool]);
                    }
                }
            }
            layer.put("featureCount",count);
            if (count==0) warnings.add("EMPTY_LAYER");
            else {
                any = true;
                references.putIfAbsent(role,path);
            }
        }
        check(any, "CAM_NO_PREVIEW_FEATURES");
        for (String role : List.of("TOP_COPPER","BOTTOM_COPPER")) {
            if (!references.containsKey(role)) warnings.add(role+"_MISSING");
        }
        warnings.add("NO_VERIFIED_DRILL_OR_TOOL");
        try {
            CamExport.profile(dir.resolve("profile.info"));
        } catch (Fault | NumberFormatException invalid) {
            // Keep the original local INFO for inspection. Only upload a real contour.
            for (int i=files.size()-1; i>=0; i--) {
                if ("PROFILE".equals(files.get(i).path("role").asText())) files.remove(i);
            }
            warnings.add("SOURCE_PROFILE_UNAVAILABLE");
            if (PreviewOutline.derive(references,dir)) {
                files.addObject().put("role","CANDIDATE_PROFILE").put("origin","COMMON_SEGMENTS")
                        .put("file","candidate.info").put("unit","mm").put("format","GENESIS_INFO");
                warnings.add("PROFILE_INFERRED");
            } else warnings.add("NO_UNIQUE_OUTLINE");
        }

        if (!tools.isEmpty()) {
            Path list = gateway.query("symbols", "-t job -e "+job+" -d SYMBOLS_LIST","SYMBOL_LIST");
            var symbols = Gateway.fields(list).get("gSYMBOLS_LIST");
            check(symbols != null, "CAM_MISSING_SYMBOL_LIST");
            tools.retainAll(new HashSet<>(symbols));
            int index = 0;
            for (String symbol : tools) {
                gateway.info("symbol-"+index++, "-t symbol -e "+job+"/"+id(symbol)+" -d FEATURES","SYMBOL")
                        .put("symbolName",symbol);
            }
        }
        export.set("warnings",JSON.valueToTree(warnings));
    }
}
