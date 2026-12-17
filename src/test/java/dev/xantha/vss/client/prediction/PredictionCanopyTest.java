package dev.xantha.vss.client.prediction;

import dev.xantha.vss.client.prediction.PredictionFarDecoration.*;
import dev.xantha.vss.client.prediction.PredictionVoxySource.*;
import dev.xantha.vss.compat.VoxyPredictionBridge;
import dev.xantha.vss.testutil.TerrainPredictionFixtures;
import java.util.*;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class PredictionCanopyTest {
    @BeforeAll static void bootstrap() {
        TerrainPredictionFixtures.bootstrap();
        FarVanillaTags.bootstrap();
    }

    static final VoxyPredictionBridge.Mapper MAPPER = (state, biome) -> ((long)Block.getId(state) + 1) << 27;

    static long[] volume(int span, int step, List<Box> boxes, boolean template, BlockState ground) {
        var columns = new Column[span * span];
        var surface = ground.is(Blocks.SNOW)
                ? List.of(new Run(0, 15, Blocks.DIRT.defaultBlockState()), new Run(15, 16, ground))
                : List.of(new Run(0, 16, ground));
        Arrays.fill(columns, new Column(surface, "minecraft:plains"));
        var key = new PredictionTileManager.PredictionTileKey(Level.OVERWORLD, 0, 0, 0);
        try (var source = new PredictionVoxySource()) {
            source.put(new Tile(key, 0, 0, span, span, 1, columns, boxes, 256, true, 0,
                    null, template, template ? step : 1, template ? boxes.size() : 0));
            return source.section(VoxyPredictionBridge.position(Integer.numberOfTrailingZeros(step), 0, 0, 0), MAPPER);
        }
    }

    static List<Box> project(PredictionFarProjection projection, int bx, int step, Template tree) {
        var build = projection.new Build(bx, 0, 32, step, null, p -> false, () -> {});
        build.add(new Anchor(bx, 0, 0, 1, tree), 0, tree::spans);
        return build.finish();
    }

    static List<Box> raw(List<Span> spans) {
        return spans.stream().map(s -> new Box(s.x(), s.bottom(), s.z(),
                s.x() + 1, s.top(), s.z() + 1, s.state())).toList();
    }

    private static void fill(List<Span> spans, int x, int y, int step, int count) {
        for (int i = 0; count > 0; i++, count -= step)
            spans.add(new Span(x + i % step, i / step, y, y + Math.min(step, count),
                    Blocks.CHERRY_LEAVES.defaultBlockState()));
    }

    private static long material(long[] data, int x, int y) {
        return data[(y << 10) | x] & (0xfffffL << 27);
    }

    @Test void occupancyAndWorldTiesAreIdenticalOnBothPaths() {
        for (int step : new int[]{2, 4, 8, 16}) {
            int quarter = step * step * step / 4;
            var spans = new ArrayList<Span>();
            fill(spans, 0, 16, step, quarter - 1);
            fill(spans, 0, 16, step, quarter - 1); // Duplicates have no weight.
            fill(spans, step, 16, step, quarter + 1);
            fill(spans, 0, 32, step, quarter);
            var tree = new Template(spans, 48, true, Set.of());
            var projection = new PredictionFarProjection();
            var projected = project(projection, 0, step, tree);
            assertEquals(projected, project(projection, 0, step, tree));
            var ground = Blocks.SNOW_BLOCK.defaultBlockState();
            long leaf = MAPPER.map(Blocks.CHERRY_LEAVES.defaultBlockState(), "");
            for (boolean template : new boolean[]{false, true}) {
                var boxes = template ? projected : raw(spans);
                long[] data = volume(32, step, boxes, template, ground);
                assertArrayEquals(data, volume(32, step, boxes, template, ground));
                assertEquals(0, material(data, 0, 16 / step), "sparse step " + step);
                assertEquals(leaf, material(data, 1, 16 / step));
                assertEquals((PredictionFarDecoration.mix(BlockPos.asLong(0, 32, 0)) & 1) == 0 ? leaf : 0,
                        material(data, 0, 32 / step));
            }
            // Identical chunk-local input, different world origin and shared reduction cache.
            for (int bx : new int[]{-32, 32}) {
                boolean shown = project(projection, bx, step, tree).stream().anyMatch(b -> b.minY() == 32);
                assertEquals((PredictionFarDecoration.mix(BlockPos.asLong(bx, 32, 0)) & 1) == 0, shown);
            }
        }
    }

    @Test void packingKeepsCrownEdgesAndInteriorAir() {
        var leaf = Blocks.CHERRY_LEAVES.defaultBlockState();
        var spans = new ArrayList<Span>();
        for (int z = 0; z < 4; z++) for (int x = 0; x < 4; x++) {
            spans.add(new Span(x, z, 18, 21, leaf));
            spans.add(new Span(x, z, 23, 26, leaf));
            spans.add(new Span(x, z, 32, 35, leaf));
        }
        var boxes = project(new PredictionFarProjection(), 0, 4, new Template(spans, 35, true, Set.of()));
        assertEquals(List.of(new Box(0, 18, 0, 4, 21, 4, leaf), new Box(0, 23, 0, 4, 26, 4, leaf),
                new Box(0, 32, 0, 4, 35, 4, leaf)), boxes);
        var data = volume(32, 4, raw(spans), false, Blocks.SNOW_BLOCK.defaultBlockState());
        assertEquals(0, material(data, 0, 7));
    }

    @Test void sparseEdgesRespectGroundSnowAndTrunks() {
        var log = Blocks.OAK_LOG.defaultBlockState();
        var leaf = Blocks.OAK_LEAVES.defaultBlockState();
        for (int step : new int[]{2, 4, 8, 16}) {
            var spans = List.of(new Span(0, 0, 15, 16, leaf), new Span(step, 0, 16, 32, log),
                    new Span(step + 1, 0, 16, 17, leaf));
            var boxes = project(new PredictionFarProjection(), 0, step, new Template(spans, 32, true, Set.of()));
            assertEquals(List.of(new Box(step, 16, 0, 2 * step, 32, step, log)), boxes);
            for (var ground : List.of(Blocks.DIRT.defaultBlockState(), Blocks.SNOW.defaultBlockState())) {
                for (boolean template : new boolean[]{false, true}) {
                    var data = volume(32, step, template ? boxes : raw(spans), template, ground);
                    assertEquals(MAPPER.map(ground, ""), material(data, 0, 16 / step - 1));
                    assertEquals(MAPPER.map(log, ""), material(data, 1, 16 / step));
                }
            }
        }
    }
}
