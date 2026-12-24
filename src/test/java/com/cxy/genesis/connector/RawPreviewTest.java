package com.cxy.genesis.connector;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.*;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/** 仅用手写矩阵和小段 INFO 检查原稿推断边界，无需启动模拟平台或 Genesis 进程。 */
class RawPreviewTest {
    @TempDir Path dir;

    @Test void noGuessForAmbiguousOrUnrelatedNames() {
        // cmp 和 gtl 都可能是顶铜，不能二选一。testcmp 只在名称中包含 cmp，同样不能据此认层。
        var matrix=Map.of("gROWname",List.of("cmp","gtl","sld","drl","testcmp"),
                "gROWcontext",Collections.nCopies(5,"misc"),"gROWlayer_type",Collections.nCopies(5,"signal"));
        var layers=RawPreview.layers(matrix, Map.of("gLAYERS_LIST",matrix.get("gROWname")));
        assertEquals(List.of("RAW_LAYER","RAW_LAYER","BOTTOM_COPPER","DRILL_REFERENCE","RAW_LAYER"),
                layers.stream().map(l -> l.path("role").asText()).toList());
        assertThrows(Json.Fault.class, () -> Gateway.layers(matrix));
        assertThrows(Json.Fault.class, () -> RawPreview.layers(matrix,Map.of("gLAYERS_LIST",List.of("other"))));
    }

    @Test void noSyntheticBoundsForOpenAmbiguousOrCrossingEdges() throws Exception {
        var input = dir.resolve("edges.info");
        // 三种角色指向同一文件，保证线段完全重合，单独观察断边、多环、自交等几何条件。
        var layers = Map.of("TOP_COPPER",input,"BOTTOM_COPPER",input,"DRILL_REFERENCE",input);
        String open="#L 0 0 2 0 r100 P 0\n#L 2 0 2 1 r100 P 0\n#L 2 1 0 1 r100 P 0\n";
        String loop=open+"#L 0 1 0 0 r100 P 0\n";
        String triangle="#L 4 0 5 0 r100 P 0\n#L 4 0 5 1 r100 P 0\n#L 5 1 5 0 r100 P 0\n";
        String crossed="#L 0 0 2 2 r100 P 0\n#L 2 2 0 2 r100 P 0\n#L 0 2 1 0 r100 P 0\n#L 1 0 0 0 r100 P 0\n";
        for (String original:List.of(open,loop+triangle,crossed)) {
            Files.writeString(input,original);
            assertFalse(PreviewOutline.derive(layers,dir));
            assertTrue(Files.notExists(dir.resolve("candidate.info")));
        }
        Files.writeString(input,loop);
        assertFalse(PreviewOutline.derive(Map.of("TOP_COPPER",input,"BOTTOM_COPPER",input),dir));
        assertTrue(PreviewOutline.derive(layers,dir));
        CamExport.profile(dir.resolve("candidate.info"));
    }
}
