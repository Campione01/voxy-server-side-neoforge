package dev.xantha.vss.client.prediction;

import dev.xantha.vss.client.prediction.PredictionTileManager.*;
import dev.xantha.vss.client.prediction.PredictionVoxySource.*;
import dev.xantha.vss.compat.VoxyPredictionBridge;
import java.util.*;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static dev.xantha.vss.client.prediction.PredictionCanopyTest.MAPPER;
import static org.junit.jupiter.api.Assertions.*;

class PredictionCanopyReviewTest {
    private static PredictionTileKey key;
    @BeforeAll static void prepare() {
        PredictionCanopyTest.bootstrap();
        key = new PredictionTileKey(Level.OVERWORLD, 0, 0, 0);
    }

    private static PredictionTile snowy() {
        var sample = PredictionVoxelFixtures.sample(64);
        var samples = new ClientColumnSample[9];
        Arrays.fill(samples, new ClientColumnSample(64, 64, 0, sample.topBlockIndex(), 0, 0, 0, 0, 0,
                sample.flags() | ClientColumnSample.FLAG_SNOW | (1 << 17), 0,
                sample.underBlockIndex(), sample.deepBlockIndex(), sample.surfaceBottom(),
                sample.lowerTop(), sample.lowerBottom(), sample.spanFloor()));
        var snow = Blocks.SNOW.defaultBlockState();
        var grass = Blocks.GRASS_BLOCK.defaultBlockState().setValue(BlockStateProperties.SNOWY, true);
        var columns = new Column[4];
        Arrays.fill(columns, new Column(List.of(new Run(0, 64, grass), new Run(64, 65, snow)), "minecraft:snowy_plains"));
        var boxes = List.of(new Box(0, 64, 0, 1, 65, 1, snow), new Box(16, 64, 0, 17, 65, 1, snow),
                new Box(0, 80, 16, 1, 81, 17, snow));
        var raw = new Tile(key, 0, 0, 32, 2, 16, columns, boxes, 1024, true, 0);
        var heights = new int[9];
        Arrays.fill(heights, 64);
        return new PredictionTile(key, heights, heights, samples, PredictionVoxelData.forVoxy(raw),
                new PredictionDepthBound(0, 81), 0, 1, 2, 16);
    }

    private static Tile display(PredictionTile tile) {
        return PredictionSnowCover.preview(tile.data().voxyTile, tile.samples(), PredictionFirstPreviewTest.sampler());
    }

    private static void checkSnow(Tile tile, int cell, boolean sampled) {
        var runs = tile.columns()[cell].runs();
        assertEquals(sampled, runs.getFirst().state().getValue(BlockStateProperties.SNOWY));
        assertEquals(sampled ? 1 : 0, runs.stream().filter(r -> r.state().is(Blocks.SNOW)).count());
        int x = (cell % 2) * 16, z = (cell / 2) * 16;
        assertEquals(sampled ? 0 : 1, tile.features().stream().filter(b -> b.minX() == x && b.minZ() == z
                && b.minY() == 64 && b.state().is(Blocks.SNOW)).count());
    }

    @Test void clippingRestoresOnlyMissingSnowAndKeepsTheResidentIntact() {
        var resident = display(snowy());
        var edge = new PredictionDecorationRange(true, 8, 0, 0).display(resident);
        checkSnow(edge, 0, false);
        checkSnow(edge, 1, true);
        checkSnow(resident, 1, false);
        checkSnow(resident, 2, true);
        checkSnow(new PredictionDecorationRange(true, 8, 128, 128).display(resident), 0, true);
    }

    @Test void disablingDecorationsRestoresResidentSnowWithoutPlacement() {
        var resident = display(snowy());
        var off = new PredictionDecorationRange(false, 0, 0, 0).display(resident);
        assertTrue(off.features().isEmpty());
        checkSnow(off, 0, true);
        checkSnow(off, 1, true);
        checkSnow(resident, 0, false);
    }

    @Test void strippedRecordRetainsSnowEvenWithVerifiedWeather() {
        var stripped = PredictionVoxelCache.persistable(snowy(), new PredictionDecorationRange(true, 8, 0, 0));
        var restored = PredictionVoxelCache.Data.snapshot(stripped).restore(2, false);
        assertTrue(restored.data().voxyTile.features().isEmpty());
        assertNotEquals(0, restored.samples()[0].flags() & (1 << 17));
        checkSnow(display(restored), 0, true);
    }

    private static Tile slope(Tile base, int rise) {
        var samples = new ClientColumnSample[4];
        for (int i=0; i<4; i++) samples[i]=PredictionVoxelFixtures.sample(40+(i%2)*rise);
        var empty = PredictionVoxyBoxes.of(List.of());
        var levels = new PredictionFarProjection.Levels(empty, empty, Integer.MAX_VALUE, Integer.MIN_VALUE,
                new PredictionPreviewGround.Surface(base, samples));
        return new Tile(key, 0, 0, 64, 1, 64, base.columns(), List.of(), 512, false, 0,
                null, true, 64, 0, levels);
    }

    @Test void treelessSlopeInvalidatesCachedTerrainOnArrivalChangeAndRemoval() {
        var stone = Blocks.STONE.defaultBlockState();
        var columns = new Column[]{new Column(List.of(new Run(0, 40, stone)), "minecraft:plains")};
        var base = new Tile(key, 0, 0, 64, 1, 64, columns, List.of(), 512);
        long pos = VoxyPredictionBridge.position(0, 0, 1, 0);
        long high = VoxyPredictionBridge.position(0, 1, 2, 0);
        long mask = 0xfffffL << 27;
        int i = (58-32)*1024+24;
        try (var source = new PredictionVoxySource()) {
            source.put(base);
            assertEquals(0, source.section(pos, MAPPER)[i] & mask);
            source.put(slope(base, 64));
            assertTrue(((Number)source.diagnostics().get("cacheInvalidations")).longValue() > 0);
            assertEquals(MAPPER.map(stone, ""), source.section(pos, MAPPER)[i] & mask);
            assertEquals(MAPPER.map(stone, ""), source.section(high, MAPPER)[16] & mask);
            source.put(slope(base, 16));
            assertEquals(0, source.section(pos, MAPPER)[i] & mask);
            var raised = slope(base, 64);
            source.put(raised);
            assertEquals(MAPPER.map(stone, ""), source.section(pos, MAPPER)[i] & mask);
            source.put(new PredictionDecorationRange(false, 0, 0, 0).display(raised));
            assertEquals(0, source.section(pos, MAPPER)[i] & mask);
        }
    }
}
