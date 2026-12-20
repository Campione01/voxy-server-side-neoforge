package dev.xantha.vss.client.prediction;

import static org.junit.jupiter.api.Assertions.*;

import dev.xantha.vss.networking.payloads.WorldgenProfileS2CPayload.DimensionProfile;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.levelgen.Heightmap;
import org.junit.jupiter.api.Test;

class PredictionPlacementSoilTest {
    private static ClientColumnSample soil(int y, Block block, int flags) {
        var sample = PredictionVoxelFixtures.sample(y);
        return new ClientColumnSample(y,y,0,BuiltInRegistries.BLOCK.getId(block),0,0,0,0,0,
                ClientColumnSample.FLAG_SNOW | flags,0,sample.underBlockIndex(),sample.deepBlockIndex(),
                sample.surfaceBottom(),sample.lowerTop(),sample.lowerBottom(),sample.spanFloor());
    }

    @Test void climateSnowDoesNotChangeThePlantingSurface() {
        PredictionCanopyTest.bootstrap();
        var profile = new DimensionProfile(Level.OVERWORLD.location(),20261216L,-80,1104,"noise","minecraft:overworld",1);
        for (var site : List.of(new BlockPos(-22096,145,6703), new BlockPos(-22080,146,6708))) {
            var sample = soil(site.getY(),Blocks.GRASS_BLOCK,ClientColumnSample.FLAG_SURFACE_ONLY);
            var terrain = new ClientTerrainSampler(20261216L,profile) {
                @Override public ClientColumnSample sampleSurface(int x,int z) {
                    return x == site.getX() ? sample : soil(site.getY(),Blocks.SNOW_BLOCK,ClientColumnSample.FLAG_SURFACE_ONLY);
                }
            };
            int cx = site.getX() >> 4, cz = site.getZ() >> 4;
            var staged = new ClientTerrainSampler(20261216L,profile) {
                @Override boolean interiorTerrain() { return true; }
                @Override public ClientColumnSample sampleInterior(int x, int z) {
                    int top = terrain.sampleSurface(x,z).topBlockIndex();
                    return PredictionColumnVolume.ofRuns(new int[]{0, site.getY(), top, 0}).asSample();
                }
            };
            var live = new PredictionDecorationLevel(staged,terrain,RegistryAccess.EMPTY,cx,cz);
            var reference = new PredictionDecorationLevel(terrain,terrain,RegistryAccess.EMPTY,cx,cz);
            var walked = new PredictionDecorationLevel(terrain,terrain,RegistryAccess.EMPTY,cx,cz,null,
                    (x,z) -> x == site.getX() ? soil(site.getY(),Blocks.GRASS_BLOCK,ClientColumnSample.FLAG_CAPTURED) : null);
            assertEquals(BuiltInRegistries.BLOCK.getId(Blocks.SNOW_BLOCK),PredictionMaterialPalette.surfaceBlock(sample));
            for (var level : List.of(live,walked,reference)) {
                assertEquals(site,level.getHeightmapPos(Heightmap.Types.OCEAN_FLOOR,site));
                var ground = level.getBlockState(site.below());
                System.out.println("SOIL " + site + " path=" + (level == live ? "live" : level == walked ? "captured" : "reference") + " block=" + ground);
                assertTrue(ground.is(Blocks.GRASS_BLOCK),site.toString());
                assertTrue(Blocks.SPRUCE_SAPLING.defaultBlockState().canSurvive(level,site));
                assertTrue(level.getBlockState(site.east().below()).is(Blocks.SNOW_BLOCK));
                assertFalse(Blocks.SPRUCE_SAPLING.defaultBlockState().canSurvive(level,site.east()));
                level.setBlock(site.below(),Blocks.STONE.defaultBlockState(),2);
                assertTrue(level.getBlockState(site.below()).is(Blocks.STONE));
            }
        }
        assertNotEquals(0, PredictionVegetation.runtimeSettings() & (1 << 26));
    }
}
