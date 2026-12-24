package com.cxy.genesis.connector;

import java.awt.geom.Line2D;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;

import static java.nio.charset.StandardCharsets.ISO_8859_1;

/**
 * 从顶铜、底铜和钻孔参考图中寻找唯一的公共直线闭环，作为原稿预览的候选板框。
 * 缺层、无法闭合或存在多个候选时就放弃推断，不用外接矩形替代实际板框。
 */
final class PreviewOutline {
    private record Point(double x, double y) {
        String xy() { return x+" "+y; }
    }
    private record Edge(Point a, Point b) {
        // 统一端点顺序。两个图层分别从 A 画到 B、从 B 画到 A，也算同一条边。坐标仍需精确一致。
        static Edge of(Point a, Point b) {
            return a.x < b.x || a.x == b.x && a.y < b.y ? new Edge(a,b) : new Edge(b,a);
        }
    }

    /** 成功时在任务目录写出 candidate.info。返回 false 表示没有可靠候选，调用方仍可显示原始图层。 */
    static boolean derive(Map<String,Path> layers, Path dir) throws IOException {
        Set<Edge> common = null;
        for (String role : List.of("DRILL_REFERENCE","TOP_COPPER","BOTTOM_COPPER")) {
            Path path = layers.get(role);
            if (path == null) return false;
            Set<Edge> matches = new LinkedHashSet<>();
            try (var in = Files.newBufferedReader(path, ISO_8859_1)) {
                for (String line; (line=in.readLine())!=null;) {
                    // 只比较正极性的直线图元，不将圆弧近似成线段，也不跨越缺口补线。
                    if (!(line.startsWith("#L ") || line.startsWith("L "))) continue;
                    String[] t=line.split("\\s+",8);
                    if (t.length<7 || !"P".equals(t[6])) continue;
                    Point a = new Point(Double.parseDouble(t[1]),Double.parseDouble(t[2]));
                    Point b = new Point(Double.parseDouble(t[3]),Double.parseDouble(t[4]));
                    if (!Double.isFinite(a.x+a.y+b.x+b.y)) return false;
                    Edge edge = Edge.of(a,b);
                    if (!a.equals(b) && (common==null || common.contains(edge))) matches.add(edge);
                    if (matches.size()>100_000) return false;
                }
            } catch (NumberFormatException malformed) {
                return false;
            }
            if (matches.size()<3) return false;
            // 第一层建立候选边集合，后面每读一层就取一次交集。最终只保留三个图层都有的线段。
            common = matches;
        }
        // 后续检查自交需要两两比较边，先限制规模，避免复杂原稿耗尽预览时间。
        if (common.size()>4096) return false;
        // 把端点作为节点，记录每个端点可沿哪些线段走到相邻点。这样无需假设原始线段已按顺序排列。
        var graph = new LinkedHashMap<Point,List<Point>>();
        for (Edge edge : common) {
            graph.computeIfAbsent(edge.a,k -> new ArrayList<>()).add(edge.b);
            graph.computeIfAbsent(edge.b,k -> new ArrayList<>()).add(edge.a);
        }
        List<Point> loop = null;
        var seen = new HashSet<Point>();
        for (Point start : graph.keySet()) {
            if (!seen.add(start)) continue;
            var component = new ArrayList<Point>();
            component.add(start);
            boolean cycle = true;
            for (int i=0; i<component.size(); i++) {
                var neighbors=graph.get(component.get(i));
                if (neighbors.size()!=2) cycle=false;
                for (Point next:neighbors) if (seen.add(next)) component.add(next);
            }
            // 同一组连通线段中，每个点都恰好连接两条边才可能成环。有第二个环就无法唯一确定板框。
            if (!cycle) continue;
            if (loop!=null) return false;
            loop=new ArrayList<>();
            Point prev=null, cur=start;
            do {
                loop.add(cur);
                var pair=graph.get(cur);
                Point next=pair.getFirst().equals(prev) ? pair.getLast() : pair.getFirst();
                prev=cur;
                cur=next;
            } while (!cur.equals(start));
        }
        if (loop==null || !simple(loop)) return false;
        // 输出时按走过的顺序写直线，最后一段回到起点。文件格式与真实 PROF 相同，清单角色仍是候选板框。
        var info = new StringBuilder("#OB ").append(loop.getFirst().xy()).append(" I\n");
        for (int i=1; i<=loop.size(); i++) info.append("#OS ").append(loop.get(i%loop.size()).xy()).append('\n');
        Files.writeString(dir.resolve("candidate.info"),info.append("#OE\n"),StandardOpenOption.CREATE_NEW);
        return true;
    }

    /** 排除自交或面积接近零的环。相邻边本来就共用端点，只比较不相邻的边，首尾两边也算相邻。 */
    private static boolean simple(List<Point> points) {
        int n=points.size();
        double area=0;
        for (int i=0;i<n;i++) {
            Point a=points.get(i), b=points.get((i+1)%n);
            area+=a.x*b.y-b.x*a.y;
            for (int j=i+2;j<n;j++) {
                if (i==0 && j==n-1) continue;
                Point c=points.get(j), d=points.get((j+1)%n);
                if (Line2D.linesIntersect(a.x,a.y,b.x,b.y,c.x,c.y,d.x,d.y)) return false;
            }
        }
        return Double.isFinite(area) && Math.abs(area)>1e-8;
    }
}
