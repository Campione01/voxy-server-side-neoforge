package dev.xantha.vss.client.prediction;

import static org.junit.jupiter.api.Assertions.*;

import dev.xantha.vss.client.prediction.PredictionFarDecoration.*;
import dev.xantha.vss.client.prediction.PredictionFarDecorations.PreviewVersion;
import dev.xantha.vss.client.prediction.PredictionVoxySource.*;
import dev.xantha.vss.networking.payloads.WorldgenProfileS2CPayload.DimensionProfile;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class PredictionPreviewGroundModeTest {
    @BeforeAll static void bootstrap() { PredictionCanopyTest.bootstrap(); }

    private static class Hill extends ClientTerrainSampler {
        int calls;
        Hill() {
            super(20261216, new DimensionProfile(Level.OVERWORLD.location(), 20261216,
                    -80, 1104, "noise", "minecraft:overworld", 1));
        }
        @Override List<String> cacheBiomes() { return List.of("minecraft:taiga"); }
        @Override ClientColumnSample sampleDisplay(int x, int z) {
            calls++;
            return PredictionVoxelFixtures.sample(x >= 0 ? 160 : 145 + Math.floorMod(x+z, 3));
        }
        @Override boolean snowAt(int index, BlockPos pos) { return pos.getY() >= 150; }
    }

    private static PredictionFarDecorations service(Hill sampler) throws Exception {
        var catalog = new PredictionFarDecoration(sampler, true, 8);
        var spans = new ArrayList<Span>();
        spans.add(new Span(0,0,0,6,Blocks.SPRUCE_LOG.defaultBlockState()));
        for (int z=-4; z<=4; z++) for (int x=-4; x<=4; x++)
            spans.add(new Span(x,z,6,8,Blocks.SPRUCE_LEAVES.defaultBlockState()));
        var tree = new Template(spans,8,true,Set.of());
        catalog.biomeRules.put(0,List.of(new Rule(123,12,List.of(new Choice(null,12,List.of(tree))),true)));
        var service = new PredictionFarDecorations(sampler);
        var field = PredictionFarDecorations.class.getDeclaredField("models");
        field.setAccessible(true);
        field.set(service,catalog);
        return service;
    }

    private static Tile hill(int step) {
        int axis=64/step;
        var columns=new Column[axis*axis];
        Arrays.fill(columns,new Column(List.of(new Run(138,144,Blocks.DIRT.defaultBlockState()),
                new Run(144,145,Blocks.GRASS_BLOCK.defaultBlockState()),
                new Run(0,95,Blocks.STONE.defaultBlockState())),"minecraft:taiga"));
        return new Tile(new PredictionTileManager.PredictionTileKey(Level.OVERWORLD,-1,0,0),
                -64,0,64,axis,step,columns,List.of(),512);
    }

    private static ClientColumnSample[] samples(int step) {
        int width=64/step+1;
        var samples=new ClientColumnSample[width*width];
        Arrays.fill(samples,PredictionVoxelFixtures.sample(145));
        for (int i=0;i<width;i++) samples[i*width+width-1]=PredictionVoxelFixtures.sample(160);
        return samples;
    }

    @Test void fineBoundaryKeepsTheAdjacentCrownAndHillSnow() throws Exception {
        var sampler=new Hill();
        var service=service(sampler);
        for (int step : new int[]{1,2}) {
            var base=hill(step);
            var grid=samples(step);
            var mixed=service.preview(base,grid,null,true,k->false,()->true);
            var pure=service.templatesOnly(base,grid,null,true,k->false,()->true);
            assertTrue(mixed.features().stream().anyMatch(b -> b.maxY() >= 168 && b.maxX()==64));
            assertEquals(mixed.features(),pure.features());
            assertTrue(pure.surfaceComplete() && pure.approximateDecorations());
            assertFalse(mixed.surfaceComplete());
            var snow=PredictionSnowCover.preview(pure,grid,sampler);
            assertTrue(snow.features().stream().anyMatch(b -> b.state().is(Blocks.SNOW) && b.minY()>=168));
            assertEquals(PredictionSnowCover.preview(mixed,grid,sampler).features(),snow.features());
            assertSame(base.columns(),pure.columns());
            assertTrue(pure.columns()[0].exposed().state().is(Blocks.GRASS_BLOCK));
        }
    }

    @Test void regionSelectionsAreSharedAcrossEightAndSixteenButEditsStillWin() throws Exception {
        var sampler=new Hill();
        var service=service(sampler);
        var reference=service.preview(hill(8),samples(8),null,true,k->false,()->true);
        assertTrue(sampler.calls>0);
        int reads=sampler.calls;
        for(int step:new int[]{8,16}) {
            var result=service.previewRegion(hill(step),samples(step),null,true,k->false,()->true,
                    new PreviewVersion(1,step,0,0,true),null,65536,Long.MAX_VALUE);
            assertTrue(result.tile().surfaceComplete());
            assertEquals(reference.features(),result.tile().features());
            assertEquals(reads,sampler.calls);
        }
        var stats=(java.util.Map<?,?>)service.performanceSnapshot().get("selectionCache");
        assertTrue((long)stats.get("hits")>0);
        assertTrue(service.templatesOnly(hill(16),samples(16),null,true,k->true,()->true).features().isEmpty());
    }

    @Test void completedRootsSharePagesWithoutLoadingAndColdEdgesStayLocal() throws Exception {
        class Filtered extends Hill {
            boolean ready;
            int lookups;

            @Override boolean supportsLodGrid() { return true; }
            @Override ClientColumnSample sampleDisplay(int x, int z) {
                throw new AssertionError("unexpected synchronous terrain request");
            }
            @Override void reuseSurfaceGrid(int x, int z, int step, int size, ClientColumnSample[] out,
                                            java.util.function.BooleanSupplier current) {
                lookups++;
                if (ready) for (int i=0; i<out.length; i++)
                    out[i]=super.sampleDisplay(x+(i%size-1)*step,z+(i/size-1)*step);
            }
        }
        var sampler=new Filtered();
        var service=service(sampler);
        var low=samples(1);
        Arrays.fill(low,PredictionVoxelFixtures.sample(145));
        var first=service.templatesOnly(hill(1),low,null,true,k->false,()->true);
        assertTrue(sampler.lookups>0);
        assertFalse(first.features().isEmpty());
        assertFalse(first.features().stream().anyMatch(b -> b.maxY()>=168));
        var adjacent=service.preview(hill(1),samples(1),null,true,k->false,()->true);
        assertTrue(adjacent.features().stream().anyMatch(b -> b.maxY()>=168 && b.maxX()==64));
        var stats=(java.util.Map<?,?>)service.performanceSnapshot().get("selectionCache");
        assertEquals(0L,stats.get("entries"));
        sampler.ready=true;
        var fine=service.preview(hill(8),samples(8),null,true,k->false,()->true);
        var wide=service.templatesOnly(hill(16),samples(16),null,true,k->false,()->true);
        assertEquals(fine.features(),wide.features());
        stats=(java.util.Map<?,?>)service.performanceSnapshot().get("selectionCache");
        assertTrue((long)stats.get("hits")>0);
    }
}
