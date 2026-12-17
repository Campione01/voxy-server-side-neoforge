package dev.xantha.vss.client.prediction;

import dev.xantha.vss.client.prediction.PredictionFarDecoration.Span;
import dev.xantha.vss.client.prediction.PredictionFarDecoration.Template;
import dev.xantha.vss.client.prediction.PredictionTileManager.PredictionTileKey;
import dev.xantha.vss.client.prediction.PredictionVoxySource.*;
import dev.xantha.vss.compat.VoxyPredictionBridge;
import java.util.*;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static dev.xantha.vss.client.prediction.PredictionCanopyTest.MAPPER;
import static org.junit.jupiter.api.Assertions.*;

class PredictionPreviewMatchTest {
    @BeforeAll static void prepare() { PredictionCanopyTest.bootstrap(); }

    private static long[] section(Tile tile, int lod) {
        try (var source = new PredictionVoxySource()) {
            source.put(tile);
            return source.section(VoxyPredictionBridge.position(lod, 0, 0, 0), MAPPER);
        }
    }

    @Test void firstPreviewFollowsTheSlopeWithoutSpreadingPlatesAcrossFineCells() throws Exception {
        var sampler = PredictionFirstPreviewTest.sampler();
        var leaf = Blocks.CHERRY_LEAVES.defaultBlockState();
        var spans = new ArrayList<Span>();
        for (int z = -2; z <= 2; z++) for (int x = -2; x <= 2; x++)
            spans.add(new Span(x, z, 10, 13, leaf));
        var service = PredictionFirstPreviewTest.service(sampler, new Template(spans, 13, true, Set.of()), 1.5);
        var columns = new Column[4];
        var samples = new ClientColumnSample[9];
        for (int i = 0; i < samples.length; i++) samples[i] = PredictionVoxelFixtures.sample(64 + i / 3 * 16);
        for (int i = 0; i < columns.length; i++)
            columns[i] = new Column(List.of(new Run(0, 64 + i / 2 * 16, Blocks.GRASS_BLOCK.defaultBlockState())),
                    "biomeswevegone:skyris_vale");
        var key = new PredictionTileKey(Level.OVERWORLD, 0, 0, 1);
        var base = new Tile(key, 0, 0, 128, 2, 64, columns, List.of(), 512);
        var first = service.preview(base, samples, null, true, k -> false, () -> true);
        var repeat = service.preview(base, samples, null, true, k -> false, () -> true);
        assertEquals(first.features(), repeat.features());
        assertTrue(first.features().stream().anyMatch(b -> b.minY() >= 80 && b.minY() < 90),
                "The slope must have intermediate crown heights");
        for (var b : first.features()) {
            assertTrue(b.maxY() - b.minY() <= 4);
            assertTrue(b.minY() >= 72 + b.minZ() / 4 && b.maxY() <= 79 + b.maxZ() / 4);
        }
        for (int lod : new int[]{2, 3, 4})
            assertArrayEquals(section(first, lod), section(repeat, lod));
    }

    @Test void coarseCoverageUsesTheWholeFootprintWithoutExtrudingASecondVoxel() {
        var leaf = Blocks.OAK_LEAVES.defaultBlockState();
        var snow = Blocks.SNOW_BLOCK.defaultBlockState();
        var columns = new Column[16];
        Arrays.fill(columns, new Column(List.of(new Run(0, 70, snow)), "minecraft:plains"));
        var key = new PredictionTileKey(Level.OVERWORLD, 0, 0, 1);
        var boxes = new ArrayList<Box>();
        // The old sample at the origin is empty. The other 15 subcells are covered.
        for (int x = 0; x < 32; x += 4) for (int z = 0; z < 32; z += 4)
            if (x >= 8 || z >= 8) boxes.add(new Box(x, 94, z, x + 4, 101, z + 4, leaf));
        var tile = new Tile(key, 0, 0, 128, 4, 32, columns, boxes, 1024, false, 0, null, true, 32, boxes.size());
        long[] data = section(tile, 5);
        long mask = 0xfffffL << 27;
        assertEquals(MAPPER.map(leaf, ""), data[2 << 10] & mask);
        assertEquals(0, data[3 << 10] & mask);
        assertEquals(MAPPER.map(snow, ""), data[2 << 10 | 1] & mask);
    }
}
