package dev.xantha.vss.client.prediction;

import dev.xantha.vss.client.prediction.PredictionFarDecoration.Span;
import dev.xantha.vss.client.prediction.PredictionFarDecoration.Template;
import dev.xantha.vss.client.prediction.PredictionVoxySource.Box;
import dev.xantha.vss.client.prediction.PredictionVoxySource.Column;
import dev.xantha.vss.client.prediction.PredictionVoxySource.Run;
import dev.xantha.vss.client.prediction.PredictionVoxySource.Tile;
import dev.xantha.vss.compat.VoxyPredictionBridge;
import java.util.*;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static dev.xantha.vss.client.prediction.PredictionCanopyTest.*;
import static org.junit.jupiter.api.Assertions.*;

class PredictionCoarseCanopyTest {
    @BeforeAll static void prepare() { bootstrap(); }

    private static long at(long[] data, int x, int y, int z) {
        return data[y << 10 | z << 5 | x] & (0xfffffL << 27);
    }

    @Test void thinCrownsSurviveBothReducersWithoutFillingNearbyGaps() {
        var leaf = Blocks.CHERRY_LEAVES.defaultBlockState();
        var snow = Blocks.SNOW_BLOCK.defaultBlockState();
        var spans = new ArrayList<Span>();
        for (int offset : new int[]{0, 24}) {
            for (int z = 0; z < 4; z++) for (int x = 0; x < 4; x++)
                spans.add(new Span(offset + x, z, 32, 34, leaf));
            spans.add(new Span(offset, 0, 16, 32, Blocks.OAK_LOG.defaultBlockState()));
        }
        // A separate, thin fringe must not bridge the open snow between the crowns.
        spans.add(new Span(12, 0, 33, 34, leaf));
        var tree = new Template(spans, 34, true, Set.of());
        for (int step : new int[]{16, 8, 4, 2}) {
            var projection = new PredictionFarProjection();
            var boxes = project(projection, 0, step, tree);
            assertEquals(boxes, project(projection, 0, step, tree));
            for (boolean template : new boolean[]{false, true}) {
                var input = template ? boxes : raw(spans);
                var data = volume(32, step, input, template, snow);
                assertArrayEquals(data, volume(32, step, input, template, snow));
                for (int start : new int[]{0, 24}) {
                    int q = PredictionFarDecoration.probe(start / step, 0, step);
                    int probeX = start / step * step + (q & 65535);
                    boolean inside = probeX >= start && probeX < start + 4 && (q >>> 16) < 4;
                    assertEquals(inside ? MAPPER.map(leaf, "") : 0L, at(data, start / step, 32 / step, 0));
                }
                if (step <= 8) {
                    // The single fringe column can land on a probe. The adjacent open gap cannot.
                    int q = PredictionFarDecoration.probe(12 / step, 0, step);
                    boolean fringe = q == 12 % step;
                    assertEquals(fringe ? MAPPER.map(leaf, "") : 0L, at(data, 12 / step, 32 / step, 0));
                    assertEquals(0, at(data, 16 / step, 32 / step, 0));
                }
                if (step <= 4) assertEquals(0, at(data, 0, 32 / step + 1, 0));
            }
        }
    }

    @Test void finerMeshUsesCompactPreviewPatchesBeforeTheFirstVisit() {
        var leaf = Blocks.CHERRY_LEAVES.defaultBlockState();
        var snow = Blocks.SNOW_BLOCK.defaultBlockState();
        var key = new PredictionTileManager.PredictionTileKey(Level.OVERWORLD, 0, 0, 2);
        var columns = new Column[16 * 16];
        Arrays.fill(columns, new Column(List.of(new Run(0, 16, snow)), "minecraft:plains"));
        var boxes = List.of(new Box(4, 27, 4, 8, 30, 8, leaf),
                new Box(16, 19, 0, 32, 30, 16, Blocks.OAK_LOG.defaultBlockState()));
        var preview = new Tile(key, 0, 0, 256, 16, 16, columns, boxes, 256, false, 0,
                null, true, 16, boxes.size());
        try (var source = new PredictionVoxySource()) {
            source.put(preview);
            var data = source.section(VoxyPredictionBridge.position(2, 0, 0, 0), MAPPER);
            assertEquals(MAPPER.map(leaf, ""), at(data, 1, 7, 1));
            assertEquals(MAPPER.map(snow, ""), at(data, 1, 3, 1));
            assertEquals(0, at(data, 2, 7, 1));
            assertEquals(0, at(data, 5, 7, 1));
        }
    }
}
