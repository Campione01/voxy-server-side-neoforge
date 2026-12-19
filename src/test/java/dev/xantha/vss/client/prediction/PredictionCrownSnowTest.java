package dev.xantha.vss.client.prediction;

import dev.xantha.vss.client.prediction.PredictionTileManager.PredictionTileKey;
import dev.xantha.vss.client.prediction.PredictionVoxySource.*;
import java.util.*;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class PredictionCrownSnowTest {
    @Test void crownUsesSeededBlockBiomeAtSnowHeight() {
        PredictionCanopyTest.bootstrap();
        var access = dev.xantha.vss.testutil.TerrainPredictionFixtures.access();
        var registry = access.registryOrThrow(net.minecraft.core.registries.Registries.BIOME);
        var cold = registry.getHolderOrThrow(net.minecraft.world.level.biome.Biomes.SNOWY_PLAINS);
        var warm = registry.getHolderOrThrow(net.minecraft.world.level.biome.Biomes.PLAINS);
        var sampler = new ClientTerrainSampler(42, PredictionDecorationQueryTest.PROFILE) {
            @Override List<String> cacheBiomes() { return List.of("minecraft:snowy_plains", "minecraft:plains"); }
            @Override net.minecraft.world.level.biome.BiomeSource biomeSourceContext() {
                return new net.minecraft.world.level.biome.FixedBiomeSource(cold);
            }
            @Override net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome> noiseBiome(int x, int y, int z) {
                return y >= 18 && (x & 1) == 0 ? warm : cold;
            }
            @Override boolean snowAt(int i, BlockPos pos) { return i == 0; }
        };
        var lookup = new net.minecraft.world.level.biome.BiomeManager(sampler::noiseBiome,
                net.minecraft.world.level.biome.BiomeManager.obfuscateSeed(sampler.profile().seed()));
        var columns = new Column[256];
        Arrays.fill(columns, new Column(List.of(new Run(0,64,Blocks.DIRT.defaultBlockState())), "minecraft:snowy_plains"));
        var box = new Box(0,70,0,16,74,16,Blocks.CHERRY_LEAVES.defaultBlockState());
        var raw = new Tile(new PredictionTileKey(Level.OVERWORLD,0,0,0),0,0,16,16,1,columns,List.of(box),1024,false,0);
        var result = PredictionSnowCover.crownSnow(raw, sampler, null);
        var snowy = new BitSet();
        for (var b : result.features()) if (b.state().is(Blocks.SNOW))
            for (int z=b.minZ(); z<b.maxZ(); z++) snowy.set(z*16+b.minX(), z*16+b.maxX());
        for (int z=0; z<16; z++) for (int x=0; x<16; x++)
            assertEquals(lookup.getBiome(new BlockPos(x,74,z)) == cold, snowy.get(z*16+x), x+","+z);
        assertTrue(snowy.cardinality() > 0 && snowy.cardinality() < 256);
    }

    @Test void composedTopUsesClimateAndDoesNotStackSnow() {
        PredictionCanopyTest.bootstrap();
        var sampler = mock(ClientTerrainSampler.class);
        when(sampler.cacheBiomeIndices()).thenReturn(Map.of("test:cold", 0, "test:warm", 1));
        when(sampler.snowAt(anyInt(), any())).thenAnswer(call ->
                (int)call.getArgument(0) == 0 && ((BlockPos)call.getArgument(1)).getY() >= 74);
        var grass = new Run(0, 64, Blocks.GRASS_BLOCK.defaultBlockState());
        var columns = new Column[16];
        Arrays.fill(columns, new Column(List.of(grass), "test:cold"));
        columns[1] = new Column(List.of(grass), "test:warm");
        var leaf = Blocks.CHERRY_LEAVES.defaultBlockState();
        var original = List.of(new Box(0, 67, 0, 4, 70, 1, leaf),
                new Box(0, 72, 0, 3, 74, 1, leaf), new Box(2, 74, 0, 3, 75, 1, Blocks.SNOW.defaultBlockState()),
                new Box(0, 70, 1, 1, 74, 2, leaf), new Box(0, 74, 1, 1, 77, 2, Blocks.OAK_LOG.defaultBlockState()),
                new Box(1, 70, 1, 2, 74, 2, leaf), new Box(1, 74, 1, 2, 75, 2, Blocks.FERN.defaultBlockState()));
        var tile = new Tile(new PredictionTileKey(Level.OVERWORLD,0,0,0),0,0,4,4,1,columns,original,1024,false,0);
        var samples = new ClientColumnSample[25];
        Arrays.fill(samples,PredictionVoxelFixtures.sample(64));
        var result = PredictionSnowCover.preview(tile,samples,sampler);
        var layers = new HashMap<BlockPos,Integer>();
        for (Box b : result.features()) if (b.state().is(Blocks.SNOW))
            for (int x=b.minX(); x<b.maxX(); x++) for (int z=b.minZ(); z<b.maxZ(); z++)
                layers.merge(new BlockPos(x,b.minY(),z), 1, Integer::sum);
        assertEquals(Map.of(new BlockPos(0,74,0),1,new BlockPos(2,74,0),1,new BlockPos(0,77,1),1),layers);
        assertEquals(result.features(),PredictionSnowCover.preview(result,samples,sampler).features());
        assertEquals(original,tile.features());
    }
}
