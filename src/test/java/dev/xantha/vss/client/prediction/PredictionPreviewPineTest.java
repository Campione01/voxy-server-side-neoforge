package dev.xantha.vss.client.prediction;

import static org.junit.jupiter.api.Assertions.*;

import dev.xantha.vss.networking.payloads.WorldgenProfileS2CPayload.DimensionProfile;
import dev.xantha.vss.testutil.TerrainPredictionFixtures;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.levelgen.RandomState;
import org.junit.jupiter.api.Test;

class PredictionPreviewPineTest {
    @Test void plantingUsesTheSuppliedSurfaceEvenWhileRefinementIsPending() {
        TerrainPredictionFixtures.bootstrap();
        var access = TerrainPredictionFixtures.access();
        var forest = access.registryOrThrow(Registries.BIOME).getHolderOrThrow(Biomes.OLD_GROWTH_PINE_TAIGA);
        int baseX = -22272, baseZ = 6912;
        long seed = 20261216;
        var state = RandomState.create(TerrainPredictionFixtures.noise().generatorSettings().value(),
                access.lookupOrThrow(Registries.NOISE),seed);
        var profile = new DimensionProfile(Level.OVERWORLD.location(),seed,-80,1104,"noise","overworld",1);
        var surfaces = List.of(Blocks.GRASS_BLOCK, Blocks.PODZOL, Blocks.COARSE_DIRT, Blocks.MYCELIUM);
        var samples = new ClientColumnSample[surfaces.size()];
        for (int i = 0; i < samples.length; i++) {
            samples[i] = PredictionSurfaceRefinement.basic(new ClientColumnSample(
                    145,145,0,BuiltInRegistries.BLOCK.getId(surfaces.get(i)),0,0,0,0,0,0,0,
                    PredictionMaterialPalette.dirtIndex(), PredictionMaterialPalette.stoneIndex(),
                    ClientColumnSample.NO_SPAN,ClientColumnSample.NO_SPAN,
                    ClientColumnSample.NO_SPAN,ClientColumnSample.NO_SPAN));
        }
        var sampler = new ClientTerrainSampler(seed,profile) {
            @Override RegistryAccess decorationAccess() { return access; }
            @Override RandomState randomStateContext() { return state; }
            @Override List<String> cacheBiomes() { return List.of("regions_unexplored:pine_taiga"); }
            @Override Holder<Biome> cacheBiomeHolder(int i) { return forest; }
            @Override Holder<Biome> noiseBiome(int x,int y,int z) { return forest; }
            @Override ClientColumnSample sampleDisplay(int x,int z) { return samples[(x - baseX) / 32 % samples.length]; }
        };
        var session = new PredictionFarDecoration(sampler,true,8);
        var plans = new PredictionFarPlanting.Catalog();
        var fine = new PredictionFarPlanting(session,plans,null);
        var columns = new PredictionVoxySource.Column[64];
        var anchors = new ClientColumnSample[81];
        for (int i = 0; i < anchors.length; i++) anchors[i] = samples[i % 9 % samples.length];
        for (int i = 0; i < columns.length; i++) {
            var material = surfaces.get(i % surfaces.size());
            columns[i] = new PredictionVoxySource.Column(List.of(
                    new PredictionVoxySource.Run(-64,145,material.defaultBlockState())),sampler.cacheBiomes().get(0));
        }
        var key = new PredictionTileManager.PredictionTileKey(Level.OVERWORLD,-87,27,2);
        var tile = new PredictionVoxySource.Tile(key,baseX,baseZ,256,8,32,columns,List.of(),1024);
        var wide = new PredictionFarPlanting(session,plans,new PredictionPreviewGround(tile,sampler.cacheBiomes(),anchors));
        for (var level : List.of(fine,wide)) {
            for (int cell=0; cell<8; cell++) {
                var expected = surfaces.get(cell % surfaces.size());
                for (int dx=0; dx<32; dx++) {
                    var pos = new BlockPos(tile.baseX()+cell*32+dx,144,tile.baseZ());
                    assertSame(expected,level.getBlockState(pos).getBlock(),pos::toString);
                }
            }
        }
    }
}
