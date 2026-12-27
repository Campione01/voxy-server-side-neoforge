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
        return volume(0, span, step, boxes, template, ground);
    }

    private static long[] volume(int bx, int span, int step, List<Box> boxes, boolean template, BlockState ground) {
        var columns = new Column[span * span];
        var surface = ground.is(Blocks.SNOW)
                ? List.of(new Run(0, 15, Blocks.DIRT.defaultBlockState()), new Run(15, 16, ground))
                : List.of(new Run(0, 16, ground));
        Arrays.fill(columns, new Column(surface, "minecraft:plains"));
        var key = new PredictionTileManager.PredictionTileKey(Level.OVERWORLD, Math.floorDiv(bx, span), 0, 0);
        try (var source = new PredictionVoxySource()) {
            source.put(new Tile(key, bx, 0, span, span, 1, columns, boxes, 256, true, 0,
                    null, template, template ? step : 1, template ? boxes.size() : 0));
            return source.section(VoxyPredictionBridge.position(Integer.numberOfTrailingZeros(step), bx / (32 * step), 0, 0), MAPPER);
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

    private static long material(long[] data, int x, int y) {
        return data[(y << 10) | x] & (0xfffffL << 27);
    }

    @Test void untaggedFruitLeavesKeepTheirCrownLayers() {
        var leaf = Blocks.CHERRY_LEAVES.defaultBlockState();
        var fruit = org.mockito.Mockito.spy(leaf);
        org.mockito.Mockito.doReturn(false).when(fruit).is(net.minecraft.tags.BlockTags.LEAVES);
        int id = Block.getId(leaf);
        try (var blocks = org.mockito.Mockito.mockStatic(Block.class, org.mockito.Mockito.CALLS_REAL_METHODS)) {
            blocks.when(() -> Block.stateById(id)).thenReturn(fruit);
            var cell = new MaterialVotes(4);
            cell.addStateWeight(id,16,2,0,0xffff);
            assertEquals(16,cell.leaves);
            assertTrue(PredictionVoxySource.probed(fruit,8));
            var votes = new it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<MaterialVotes>();
            votes.put(BlockPos.asLong(0,32,0),cell);
            assertEquals(List.of(new Box(0,33,0,4,34,4,fruit)), PredictionFarDecoration.packVotes(votes,16,4,0,0));
        }
    }

    @Test void occupiedColumnAreaIsIdenticalOnBothPaths() {
        var leaf = Blocks.CHERRY_LEAVES.defaultBlockState();
        for (int step : new int[]{2,4,8,16}) {
            int size = step * 8;
            var spans = new ArrayList<Span>();
            for (int x=0; x<size; x++) for (int z=0; z<size; z++)
                if (x%step < step/2 && z%step < step/2) spans.add(new Span(x,z,32,32+step,leaf));
            var tree = new Template(spans, 32+step, true, Set.of());
            var projection = new PredictionFarProjection();
            for (int bx : new int[]{0, -32 * step}) {
                var build = projection.new Build(bx, 0, size, step, null, p -> false, () -> {});
                build.add(new Anchor(bx,0,0,1,tree),0,tree::spans);
                build.add(new Anchor(bx,0,0,2,tree),0,tree::spans);
                var boxes = build.finish();
                var rendered = volume(bx,size,step,boxes,true,Blocks.SNOW_BLOCK.defaultBlockState());
                int occupied = 0;
                for (int x=0; x<8; x++) for (int z=0; z<8; z++)
                    if ((rendered[32/step*1024+32*z+x] & (0xfffffL<<27)) != 0) occupied++;
                assertEquals(16, occupied, "duplicate crowns still occupy one quarter of the columns");
                assertArrayEquals(volume(bx,size,step,raw(spans),false,Blocks.SNOW_BLOCK.defaultBlockState()),rendered);
            }
        }
    }

    @Test void minorityTopIsNotBuriedByTheThickerLayerBelow() {
        var pink = Blocks.CHERRY_LEAVES.defaultBlockState();
        var green = Blocks.SPRUCE_LEAVES.defaultBlockState();
        var features = new ArrayList<Box>();
        for (int z = 0; z < 64; z += 8) for (int x = 0; x < 64; x += 8) {
            features.add(new Box(x, 32, z, x+8, 39, z+8, green));
            features.add(new Box(x, 39, z, x+4, 40, z+4, pink));
        }
        var data = volume(64, 8, features, false, Blocks.DIRT.defaultBlockState());
        int count = 0;
        for (int z = 0; z < 8; z++) for (int x = 0; x < 8; x++)
            if ((data[4*1024+z*32+x] & (0xfffffL<<27)) == MAPPER.map(pink, "")) count++;
        assertEquals(16, count, "one quarter of the exposed area, not one twenty-ninth of the volume");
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

    /** Snow on top of a cell full of ground: from 8 blocks on it whitens all of the cell. */
    private static BlockState snowedGround(BlockState ground, int step) {
        return step >= 8 && ground.is(Blocks.SNOW) ? ground.setValue(net.minecraft.world.level.block.SnowLayerBlock.LAYERS, 8) : ground;
    }

    @Test void grassAtSnowHeightKeepsItsFineShare() {
        var grass = Blocks.SHORT_GRASS.defaultBlockState();
        var snow = Blocks.SNOW.defaultBlockState();
        for (int step : new int[]{1, 2, 4, 8, 16}) {
            var boxes = new ArrayList<Box>();
            for (int z = 0; z < 32; z++) for (int x = 0; x < 32; x += 2)
                boxes.add(new Box(x, 15, z, x+1, 16, z+1, grass));
            var data = volume(32, step, boxes, false, snow);
            for (int z = 0; z < 32/step; z++) for (int x = 0; x < 32/step; x++) {
                int dx = PredictionFarDecoration.probe(x, z, step) & 65535;
                var expected = ((x*step + dx) & 1) == 0 ? grass : snowedGround(snow, step);
                assertEquals(MAPPER.map(expected, ""), material(data, z*32+x, 15/step), "step " + step);
            }
        }
    }

    @Test void sparseEdgesRespectGroundSnowAndTrunks() {
        var log = Blocks.OAK_LOG.defaultBlockState();
        var leaf = Blocks.OAK_LEAVES.defaultBlockState();
        for (int step : new int[]{2, 4, 8, 16}) {
            int probe = PredictionFarDecoration.probe(1, 0, step);
            int x = step + (probe & 65535), z = probe >>> 16;
            var spans = List.of(new Span(0, 0, 15, 16, leaf), new Span(x, z, 16, 32, log),
                    new Span(x ^ 1, z, 16, 17, leaf));
            var boxes = project(new PredictionFarProjection(), 0, step, new Template(spans, 32, true, Set.of()));
            assertEquals(List.of(new Box(step, 16, 0, 2 * step, 32, step, log)),
                    boxes.stream().filter(b -> b.state() == log).toList());
            for (var ground : List.of(Blocks.DIRT.defaultBlockState(), Blocks.SNOW.defaultBlockState())) {
                for (boolean template : new boolean[]{false, true}) {
                    var data = volume(32, step, template ? boxes : raw(spans), template, ground);
                    assertEquals(MAPPER.map(snowedGround(ground, step), ""), material(data, 0, 16 / step - 1));
                    assertEquals(MAPPER.map(log, ""), material(data, 1, 16 / step));
                }
            }
        }
    }
}
