package com.cxy.genesis.connector;

import com.fasterxml.jackson.databind.*;
import java.util.*;

import static com.cxy.genesis.connector.Json.*;

/** 任务只描述几何和已读取的源，禁止接收脚本、目标 Step 名或数据库路径。所有长度均为毫米。 */
record PanelLayout(int version, String unit, double widthMm, double heightMm, double gapMm,
                   List<SetSpec> sets, List<Placement> placements) {
    record Source(UUID readId, String job, String step) {
        Source {
            check(readId != null && job != null && job.matches("[a-z0-9][a-z0-9_]{0,30}")
                    && !job.startsWith("aip_") && "pcs".equals(step), INVALID);
        }
    }
    record Piece(double xMm, double yMm, int rotationDeg) {}
    record SetSpec(Source source, double widthMm, double heightMm, List<Piece> pieces) {}
    record Placement(int setIndex, double xMm, double yMm, int rotationDeg) {}
    record Size(double w, double h) {}
    record Step(Size size, List<Row> rows) {}

    private static final String INVALID = "CAM_LAYOUT_INVALID";
    private static final ObjectMapper STRICT = JSON.copy()
            .enable(DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES)
            .enable(DeserializationFeature.FAIL_ON_NULL_CREATOR_PROPERTIES)
            .enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
            .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT);

    static PanelLayout parse(JsonNode node) {
        try {
            var plan = STRICT.treeToValue(node, PanelLayout.class);
            check(plan.version == 1 && "mm".equals(plan.unit) && plan.gapMm >= 0 && plan.gapMm <= 2000
                    && !plan.sets.isEmpty() && plan.sets.size() <= 20 && !plan.placements.isEmpty()
                    && plan.placements.size() <= 1000, INVALID);
            var sources = new HashSet<String>();
            int count = plan.placements.size();
            for (var set : plan.sets) {
                var src = set.source;
                check(sources.add(src.job) && !set.pieces.isEmpty(), INVALID);
                count += set.pieces.size();
            }
            check(count <= 5000, INVALID);
            var used = new HashSet<Integer>();
            for (var p : plan.placements) {
                check(p.setIndex >= 0 && p.setIndex < plan.sets.size(), INVALID);
                used.add(p.setIndex);
            }
            check(used.size() == plan.sets.size(), INVALID);
            return plan;
        } catch (Exception e) {
            throw new Fault(INVALID);
        }
    }

    static String pcs(int i) { return "pcs_" + (i + 1); }
    static String set(int i) { return "set_" + (i + 1); }

    int pcsCount() {
        return placements.stream().mapToInt(p -> sets.get(p.setIndex).pieces.size()).sum();
    }

    /** x/y 是旋转后外接框左下角。Gateway 需要的是子 Step 的 Datum 在父坐标系中的位置。 */
    record Row(String child, double x, double y, double w, double h, int angle) {
        double anchorX() { return x + (angle == 90 || angle == 180 ? w : 0); }
        double anchorY() { return y + (angle == 180 || angle == 270 ? h : 0); }
        int clockwise() { return (360 - angle) % 360; }
    }

    private static void add(Step parent, String child, Size size, double x, double y, int a, boolean center, double gap) {
        check(a == 0 || a == 90 || a == 180 || a == 270, INVALID);
        double w = a % 180 == 0 ? size.w : size.h, h = a % 180 == 0 ? size.h : size.w;
        if (center) { x -= w / 2; y -= h / 2; }
        // 现场 PDF 存在约 0.0002 mm 的舍入误差，不改变输入的实际片位。
        double eps = center ? .01 : .00001;
        check(w > eps && h > eps && x >= -eps && y >= -eps && x + w <= parent.size.w + eps
                && y + h <= parent.size.h + eps, INVALID);
        for (var r : parent.rows) {
            double dx = Math.max(x - r.x - r.w, r.x - x - w);
            double dy = Math.max(y - r.y - r.h, r.y - y - h);
            check(Math.max(dx,dy) >= -eps && Math.hypot(Math.max(0,dx), Math.max(0,dy)) >= gap - eps, INVALID);
        }
        parent.rows.add(new Row(child, x, y, w, h, a));
    }

    Map<String,Step> steps(List<Size> profiles) {
        check(widthMm > 0 && widthMm <= 3000 && heightMm > 0 && heightMm <= 3000, INVALID);
        var result = new LinkedHashMap<String,Step>();
        for (int i = 0; i < sets.size(); i++) {
            var spec = sets.get(i);
            var step = new Step(new Size(spec.widthMm,spec.heightMm), new ArrayList<>());
            for (var p : spec.pieces) add(step, pcs(i), profiles.get(i), p.xMm, p.yMm, p.rotationDeg, true, 0);
            result.put(set(i), step);
        }
        var panel = new Step(new Size(widthMm, heightMm), new ArrayList<>());
        for (var p : placements) {
            String name = set(p.setIndex);
            add(panel, name, result.get(name).size, p.xMm, p.yMm, p.rotationDeg, false, gapMm);
        }
        result.put("panel", panel);
        return result;
    }

    static double number(Map<String,List<String>> data, String field, int i) {
        var values = data.getOrDefault("g" + field, List.of());
        check(i < values.size(), "CAM_PANEL_VERIFY");
        double n = Double.parseDouble(values.get(i));
        check(Double.isFinite(n), "CAM_PANEL_VERIFY");
        return n;
    }

    /** 回读可能重排行。按 Step、锚点和角度逐个消耗，额外、缺失或翻转的实例一律失败。 */
    static void verify(Step step, Map<String,List<String>> data) {
        String error = "CAM_PANEL_VERIFY";
        var actual = data.getOrDefault("gSRstep",List.of());
        check(number(data,"NUM_SR",0) == step.rows.size() && actual.size() == step.rows.size()
                && number(data,"DATUMx",0) == 0 && number(data,"DATUMy",0) == 0
                && number(data,"PROF_LIMITSxmin",0) == 0 && number(data,"PROF_LIMITSymin",0) == 0
                && Math.abs(number(data,"PROF_LIMITSxmax",0) - step.size.w) <= .01
                && Math.abs(number(data,"PROF_LIMITSymax",0) - step.size.h) <= .01, error);
        var remaining = new ArrayList<>(step.rows);
        for (int i = 0; i < actual.size(); i++) {
            double x = number(data,data.containsKey("gSRxa") ? "SRxa" : "SRx",i);
            double y = number(data,data.containsKey("gSRya") ? "SRya" : "SRy",i);
            double angle = number(data,"SRangle",i);
            String name = actual.get(i);
            check(number(data,"SRnx",i) == 1 && number(data,"SRny",i) == 1
                    && number(data,"SRdx",i) == 0 && number(data,"SRdy",i) == 0
                    && "no".equals(data.get("gSRmirror").get(i)) && "no".equals(data.get("gREPEATmirror").get(i))
                    && (!data.containsKey("gSRflip") || "no".equals(data.get("gSRflip").get(i))), error);
            var r = remaining.stream().filter(row -> row.child.equals(name) && row.clockwise() == angle
                    && Math.abs(row.anchorX()-x) <= .01 && Math.abs(row.anchorY()-y) <= .01)
                    .findFirst().orElseThrow(() -> new Fault(error));
            remaining.remove(r);
            check(Math.abs(number(data,"SRxmin",i)-r.x) <= .01 && Math.abs(number(data,"SRymin",i)-r.y) <= .01
                    && Math.abs(number(data,"SRxmax",i)-r.x-r.w) <= .01
                    && Math.abs(number(data,"SRymax",i)-r.y-r.h) <= .01, error);
        }
    }
}
