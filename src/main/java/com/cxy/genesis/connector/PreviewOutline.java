package com.cxy.genesis.connector;

import java.awt.geom.Line2D;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;

import static java.nio.charset.StandardCharsets.ISO_8859_1;

/** A conservative hint only: one isolated simple loop shared by both artworks and the drawing. */
final class PreviewOutline {
    private record Point(double x, double y) {
        String xy() { return x+" "+y; }
    }
    private record Edge(Point a, Point b) {
        static Edge of(Point a, Point b) {
            return a.x < b.x || a.x == b.x && a.y < b.y ? new Edge(a,b) : new Edge(b,a);
        }
    }

    static boolean derive(Map<String,Path> layers, Path dir) throws IOException {
        Set<Edge> common = null;
        for (String role : List.of("DRILL_REFERENCE","TOP_COPPER","BOTTOM_COPPER")) {
            Path path = layers.get(role);
            if (path == null) return false;
            Set<Edge> matches = new LinkedHashSet<>();
            try (var in = Files.newBufferedReader(path, ISO_8859_1)) {
                for (String line; (line=in.readLine())!=null;) {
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
            common = matches;
        }
        if (common.size()>4096) return false;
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
        var info = new StringBuilder("#OB ").append(loop.getFirst().xy()).append(" I\n");
        for (int i=1; i<=loop.size(); i++) info.append("#OS ").append(loop.get(i%loop.size()).xy()).append('\n');
        Files.writeString(dir.resolve("candidate.info"),info.append("#OE\n"),StandardOpenOption.CREATE_NEW);
        return true;
    }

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
