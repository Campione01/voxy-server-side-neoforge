package dev.xantha.vss.client.prediction;

import static org.junit.jupiter.api.Assertions.*;
import dev.xantha.vss.testutil.TerrainPredictionFixtures;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.UpgradeData;
import net.minecraft.world.level.levelgen.*;
import net.minecraft.world.level.levelgen.blending.Blender;
import org.junit.jupiter.api.*;

class PredictionChunkTerrainTest {
    @BeforeAll static void bootstrap(){TerrainPredictionFixtures.bootstrap();}
    @Test void sharedChunkMatchesOriginalColumnsIncludingFluidsAndNegativeBorders() {
        var access=TerrainPredictionFixtures.access();
        for(var dimension:List.of(NoiseGeneratorSettings.OVERWORLD,NoiseGeneratorSettings.NETHER,NoiseGeneratorSettings.END)) {
            var settings=access.registryOrThrow(Registries.NOISE_SETTINGS).getHolderOrThrow(dimension).value();
            var context=PredictionJavaExteriorTest.context(settings);
            var fast=new PredictionChunkTerrain(context.generator(),context.random(),context.heights());
            for(var pos:List.of(new ChunkPos(-1,-2),new ChunkPos(100,-91))) {
                var chunk=new ProtoChunk(pos,UpgradeData.EMPTY,context.heights(),access.registryOrThrow(Registries.BIOME),null);
                fast.fill(pos,chunk);
                for(int[] p:List.of(new int[]{0,0},new int[]{3,7},new int[]{4,4},new int[]{15,15})) {
                    int x=pos.getMinBlockX()+p[0],z=pos.getMinBlockZ()+p[1];
                    var original=context.generator().getBaseColumn(x,z,context.heights(),context.random());
                    var cursor=new BlockPos.MutableBlockPos();
                    for(int y=context.heights().getMinBuildHeight();y<context.heights().getMaxBuildHeight();y++)
                        assertSame(original.getBlock(y),chunk.getBlockState(cursor.set(x,y,z)),dimension+" "+x+","+y+","+z);
                }
                // The surface rules read these heights, up to the next chunk's corner.
                var filled=chunk.getOrCreateNoiseChunk(unfilled->fail("the terrain's noise chunk was not kept"));
                var fluid=new Aquifer.FluidStatus(settings.seaLevel(),settings.defaultFluid());
                var separate=NoiseChunk.forChunk(chunk,context.random(),NO_STRUCTURES,settings,(x,y,z)->fluid,Blender.empty());
                for(int z=-20;z<=36;z+=2)for(int x=-20;x<=36;x+=2)
                    assertEquals(separate.preliminarySurfaceLevel(pos.getMinBlockX()+x,pos.getMinBlockZ()+z),
                            filled.preliminarySurfaceLevel(pos.getMinBlockX()+x,pos.getMinBlockZ()+z),dimension+" "+x+","+z);
            }
            assertTrue(fast.diagnostics().contains("mode=chunkBatch"));
            assertTrue(fast.diagnostics().contains("orderedColumns=0"));
        }
    }
    @Test void orderedReplayPreservesAllStatesAcrossCellBoundaries() {
        var access=TerrainPredictionFixtures.access();
        var c=PredictionJavaExteriorTest.context(PredictionJavaExteriorTest.synthetic(
                PredictionJavaExteriorTest.orderedLayers(),false));
        var terrain=new PredictionChunkTerrain(c.generator(),c.random(),c.heights());
        var pos=new ChunkPos(-3,4);
        var chunk=new ProtoChunk(pos,UpgradeData.EMPTY,c.heights(),access.registryOrThrow(Registries.BIOME),null);
        terrain.fill(pos,chunk);
        assertTrue(terrain.diagnostics().contains("replayedColumns=256"),terrain.diagnostics());
        var cursor=new BlockPos.MutableBlockPos();
        for(int z=pos.getMinBlockZ();z<=pos.getMaxBlockZ();z++)for(int x=pos.getMinBlockX();x<=pos.getMaxBlockX();x++){
            var expected=c.generator().getBaseColumn(x,z,c.heights(),c.random());
            for(int y=c.heights().getMinBuildHeight();y<c.heights().getMinBuildHeight()+c.heights().getHeight();y++)
                assertSame(expected.getBlock(y),chunk.getBlockState(cursor.set(x,y,z)));
        }
    }

    @Test void unknownOrVerticalCacheOrderKeepsOriginalColumnEvaluation() {
        var y=DensityFunctions.yClampedGradient(-64,192,1,-1);
        var context=PredictionJavaExteriorTest.context(PredictionJavaExteriorTest.synthetic(DensityFunctions.cache2d(y),false));
        var fast=new PredictionChunkTerrain(context.generator(),context.random(),context.heights());
        assertTrue(fast.diagnostics().contains("mode=orderedColumns"));
        var pos=new ChunkPos(2,3);
        var chunk=new ProtoChunk(pos,UpgradeData.EMPTY,context.heights(),
                TerrainPredictionFixtures.access().registryOrThrow(Registries.BIOME),null);
        fast.fill(pos,chunk);
        var asked=new java.util.concurrent.atomic.AtomicBoolean();
        chunk.getOrCreateNoiseChunk(unfilled->{ asked.set(true); return null; });
        assertTrue(asked.get(),"columns leave no noise chunk behind");
    }
    private static final DensityFunctions.BeardifierOrMarker NO_STRUCTURES=new DensityFunctions.BeardifierOrMarker() {
        @Override public double compute(DensityFunction.FunctionContext point){return 0;}
        @Override public double minValue(){return 0;}
        @Override public double maxValue(){return 0;}
    };
}
