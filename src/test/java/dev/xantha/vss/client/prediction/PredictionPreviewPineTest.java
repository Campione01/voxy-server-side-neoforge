package dev.xantha.vss.client.prediction;

import static org.junit.jupiter.api.Assertions.*;

import dev.xantha.vss.networking.payloads.WorldgenProfileS2CPayload.DimensionProfile;
import dev.xantha.vss.testutil.TerrainPredictionFixtures;
import java.util.Arrays;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.Registries;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.levelgen.RandomState;
import org.junit.jupiter.api.Test;

class PredictionPreviewPineTest {
    @Test void pineGroupsSeeTheSurfaceNoiseAtTheCandidateEvenOnAWideTile() {
        TerrainPredictionFixtures.bootstrap();
        var access = TerrainPredictionFixtures.access();
        var forest = access.registryOrThrow(Registries.BIOME).getHolderOrThrow(Biomes.OLD_GROWTH_PINE_TAIGA);
        var other = access.registryOrThrow(Registries.BIOME).getHolderOrThrow(Biomes.TAIGA);
        long seed = 20261216;
        var state = RandomState.create(TerrainPredictionFixtures.noise().generatorSettings().value(),
                access.lookupOrThrow(Registries.NOISE),seed);
        var profile = new DimensionProfile(Level.OVERWORLD.location(),seed,-80,1104,"noise","overworld",1);
        var grass = PredictionVoxelFixtures.sample(145);
        var pending = PredictionSurfaceRefinement.basic(grass);
        var sampler = new ClientTerrainSampler(seed,profile) {
            @Override RegistryAccess decorationAccess() { return access; }
            @Override RandomState randomStateContext() { return state; }
            @Override List<String> cacheBiomes() { return List.of("regions_unexplored:pine_taiga","minecraft:taiga"); }
            @Override Holder<Biome> cacheBiomeHolder(int i) { return i==0 ? forest : other; }
            @Override Holder<Biome> noiseBiome(int x,int y,int z) { return z<1710 ? other : forest; }
            @Override ClientColumnSample sampleDisplay(int x,int z) { return z==6913 ? grass : pending; }
        };
        var session = new PredictionFarDecoration(sampler,true,8);
        var plans = new PredictionFarPlanting.Catalog();
        var fine = new PredictionFarPlanting(session,plans,null);
        var columns = new PredictionVoxySource.Column[64];
        Arrays.fill(columns,new PredictionVoxySource.Column(List.of(new PredictionVoxySource.Run(-64,145,
                Blocks.GRASS_BLOCK.defaultBlockState())),"regions_unexplored:pine_taiga"));
        var key = new PredictionTileManager.PredictionTileKey(Level.OVERWORLD,-87,27,2);
        var tile = new PredictionVoxySource.Tile(key,-22272,6912,256,8,32,columns,List.of(),1024);
        var anchors = new ClientColumnSample[81];
        Arrays.fill(anchors,pending);
        var wide = new PredictionFarPlanting(session,plans,new PredictionPreviewGround(tile,sampler.cacheBiomes(),anchors));
        // Same seed and columns as the walked S31 peat grass, podzol and coarse dirt.
        for (var level : List.of(fine,wide)) {
            assertTrue(level.getBlockState(new BlockPos(-22144,144,6912)).is(Blocks.GRASS_BLOCK));
            assertTrue(level.getBlockState(new BlockPos(-22128,144,6912)).is(Blocks.PODZOL),"missing pine podzol");
            assertTrue(level.getBlockState(new BlockPos(-22064,144,6912)).is(Blocks.COARSE_DIRT));
        }
        assertTrue(fine.getBlockState(new BlockPos(-22128,144,6913)).is(Blocks.GRASS_BLOCK));
        assertTrue(fine.getBlockState(new BlockPos(-22128,144,6800)).is(Blocks.GRASS_BLOCK));
    }
}
