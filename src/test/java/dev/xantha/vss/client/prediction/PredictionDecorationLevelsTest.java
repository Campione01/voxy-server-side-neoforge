package dev.xantha.vss.client.prediction;

import dev.xantha.vss.client.prediction.PredictionTileManager.*;
import dev.xantha.vss.client.prediction.PredictionVoxySource.*;
import dev.xantha.vss.compat.VoxyPredictionBridge;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static dev.xantha.vss.client.prediction.PredictionCanopyTest.MAPPER;
import static org.junit.jupiter.api.Assertions.*;

class PredictionDecorationLevelsTest {
    @BeforeAll static void bootstrap() { PredictionCanopyTest.bootstrap(); }

    private static Box crown(int x, int y, int size) {
        return new Box(x, y, 0, x + size, y + size, size, Blocks.OAK_LEAVES.defaultBlockState());
    }

    private static Tile preview() {
        var key = new PredictionTileKey(Level.OVERWORLD, 0, 0, 1);
        var columns = new Column[4];
        Arrays.fill(columns, new Column(List.of(new Run(0, 64, Blocks.GRASS_BLOCK.defaultBlockState())), "minecraft:plains"));
        var base = new Tile(key, 0, 0, 128, 2, 64, columns, List.of(), 512);
        var samples = new ClientColumnSample[9];
        for (int i = 0; i < 9; i++) samples[i] = PredictionVoxelFixtures.sample(64 + i % 3 * 16);
        var levels = new PredictionFarProjection.Levels(
                PredictionVoxyBoxes.of(List.of(crown(8, 88, 8), crown(48, 144, 8))),
                PredictionVoxyBoxes.of(List.of(crown(16, 96, 16), crown(64, 32, 16))),
                32, 152, new PredictionPreviewGround.Surface(base, samples));
        return new Tile(key, 0, 0, 128, 2, 64, columns, List.of(crown(0, 80, 4), crown(60, 92, 4)),
                512, false, 0, null, true, 64, 2, levels);
    }

    @Test void boundaryKeepsIndependentReductionsSlopeAndWarmSource() {
        var raw = preview();
        var edge = new PredictionDecorationRange(true, 20, 0, 0).display(raw);
        assertEquals(List.of(crown(0, 80, 4)), edge.features());
        assertEquals(1, edge.templateFeatures());
        var levels = edge.levels();
        assertNotNull(levels);
        assertEquals(List.of(crown(8, 88, 8)), levels.eight());
        assertEquals(List.of(crown(16, 96, 16)), levels.sixteen());
        assertEquals(88, levels.bottom());
        assertEquals(112, levels.top());
        assertSame(raw.levels().surface(), levels.surface());
        assertEquals(8, edge.previewOffset(edge.columns()[0], 32, 0, 4));
        assertEquals(6, raw.boxCount());
        assertSame(raw, new PredictionDecorationRange(true, 256, 0, 0).display(raw));
        var outside = new PredictionDecorationRange(true, 20, -64, 0).display(raw);
        assertNull(outside.levels());
        assertFalse(outside.hasVegetation());
        assertTrue(outside.surfaceComplete());

        var resident = new PredictionTile(raw.key(), new int[0], new int[0], new ClientColumnSample[0],
                PredictionVoxelData.forVoxy(raw), new PredictionDepthBound(0, 152), 0, 1, 2, 64);
        var scan = new FarRings(VssLodLayout.of(8192, 6, true, false), 0, 0, List.of(resident));
        assertTrue(scan.advance(1));
        assertTrue(scan.finish(Level.OVERWORLD, Set.of(), Set.of(), 0).contains(
                "boxes=6, approxBytes=" + (raw.boxBytes() + raw.indexBytes()) + ","));
    }

    @Test void emptyCoarseViewDoesNotResurrectFineTemplates() {
        var edge = new PredictionDecorationRange(true, 5, 0, 0).display(preview());
        assertEquals(1, edge.templateFeatures());
        assertNotNull(edge.levels());
        assertEquals(0, edge.levels().count());
        try (var source = new PredictionVoxySource()) {
            source.put(edge);
            for (int lod : new int[]{2, 3, 4}) {
                long[] data = source.section(VoxyPredictionBridge.position(lod, 0, 0, 0), MAPPER);
                long value = data[(80 >> lod) << 10] & (0xfffffL << 27);
                assertEquals(lod == 2 ? MAPPER.map(Blocks.OAK_LEAVES.defaultBlockState(), "") : 0L, value);
            }
        }
    }
}
