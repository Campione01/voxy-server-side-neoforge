package dev.xantha.vss.client.prediction;

import static org.junit.jupiter.api.Assertions.*;

import com.mojang.serialization.Lifecycle;
import dev.xantha.vss.config.VSSClientConfig;
import dev.xantha.vss.networking.payloads.WorldgenProfileS2CPayload.DimensionProfile;
import dev.xantha.vss.testutil.TerrainPredictionFixtures;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import net.minecraft.core.*;
import net.minecraft.core.registries.Registries;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.biome.*;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.levelgen.*;
import net.minecraft.world.level.levelgen.feature.*;
import net.minecraft.world.level.levelgen.feature.configurations.NoneFeatureConfiguration;
import net.minecraft.world.level.levelgen.placement.BiomeFilter;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PredictionFormalFreezeTest {
    private static final long SEED = 20261216L;
    private static final List<BlockPos> TARGETS = List.of(new BlockPos(-22085,150,6703),
            new BlockPos(-22080,154,6706), new BlockPos(-22173,137,6638));

    private static PlacedFeature placed(Feature<NoneFeatureConfiguration> feature) {
        return new PlacedFeature(Holder.direct(new ConfiguredFeature<>(feature, NoneFeatureConfiguration.INSTANCE)),
                List.of(BiomeFilter.biome()));
    }

    private static ClientTerrainSampler hill(boolean detached) {
        return hill(detached, false);
    }

    static ClientTerrainSampler hill(boolean detached, boolean overhang) {
        var canopy = new Feature<NoneFeatureConfiguration>(NoneFeatureConfiguration.CODEC) {
            @Override public boolean place(FeaturePlaceContext<NoneFeatureConfiguration> ctx) {
                var level = (PredictionDecorationLevel)ctx.level();
                if (overhang) {
                    if (ctx.origin().getX() >> 4 == -1381 && ctx.origin().getZ() >> 4 == 419) {
                        level.setBlock(new BlockPos(-22085,149,6703), Blocks.SPRUCE_LEAVES.defaultBlockState(), 2);
                        level.setBlock(new BlockPos(-22080,152,6706), Blocks.SPRUCE_LEAVES.defaultBlockState(), 2);
                    }
                    return true;
                }
                for (var p : TARGETS) {
                    if (p.getX() >> 4 != ctx.origin().getX() >> 4 || p.getZ() >> 4 != ctx.origin().getZ() >> 4) continue;
                    var initial = level.getHeightmapPos(Heightmap.Types.MOTION_BLOCKING, p);
                    if (p.getY() != 137) level.setBlock(p.below(), Blocks.SPRUCE_LEAVES.defaultBlockState(), 2);
                    var at = level.getHeightmapPos(Heightmap.Types.MOTION_BLOCKING, p);
                    var holder = level.getBiome(at);
                    var state = level.getBlockState(at);
                    System.out.printf("HILL x=%d z=%d ground=%d heightmapY=%d biome=%s warm=%s inBounds=%s blockLight=%d "
                                    + "target=%s airOrSnow=%s below=%s survive=%s shouldSnow=%s%n",
                            p.getX(), p.getZ(), initial.getY(), at.getY(), holder.unwrapKey().orElseThrow().location(),
                            holder.value().warmEnoughToRain(at), !level.isOutsideBuildHeight(at),
                            level.getBrightness(LightLayer.BLOCK,at), state, state.isAir() || state.is(Blocks.SNOW),
                            level.getBlockState(at.below()), Blocks.SNOW.defaultBlockState().canSurvive(level,at),
                            holder.value().shouldSnow(level,at));
                    assertEquals(p, at);
                    assertTrue(holder.is(Biomes.TAIGA));
                }
                return true;
            }
        };
        var gen = new BiomeGenerationSettings.PlainBuilder();
        gen.addFeature(GenerationStep.Decoration.VEGETAL_DECORATION, Holder.direct(placed(canopy)));
        gen.addFeature(GenerationStep.Decoration.TOP_LAYER_MODIFICATION, Holder.direct(placed(Feature.FREEZE_TOP_LAYER)));
        var registry = new MappedRegistry<Biome>(Registries.BIOME,Lifecycle.stable());
        var climate = new Biome.BiomeBuilder().hasPrecipitation(true)
                .temperature(.23F).downfall(.8F).mobSpawnSettings(MobSpawnSettings.EMPTY)
                .specialEffects(new BiomeSpecialEffects.Builder().fogColor(0).waterColor(0).waterFogColor(0).skyColor(0).build())
                .generationSettings(gen.build()).build();
        if (detached) {
            // Reproduce the two installed return hooks without loading the client:
            // an unbound season tag and the additional rain gate on shouldSnow.
            climate = org.mockito.Mockito.spy(climate);
            org.mockito.Mockito.doReturn(false).when(climate).hasPrecipitation();
            org.mockito.Mockito.doAnswer(call -> (boolean)call.callRealMethod()
                    && ((Biome)call.getMock()).hasPrecipitation()).when(climate).shouldSnow(
                    org.mockito.Mockito.any(), org.mockito.Mockito.any());
        }
        var taiga = registry.register(Biomes.TAIGA, climate, RegistrationInfo.BUILT_IN);
        registry.freeze();
        var tag = net.minecraft.tags.TagKey.create(Registries.BIOME,
                net.minecraft.resources.ResourceLocation.parse("eclipticseasons:rain/seasonal"));
        registry.bindTags(Map.of(tag,List.of(taiga)));
        var access = TerrainPredictionFixtures.access();
        var source = new FixedBiomeSource(taiga);
        var settings = TerrainPredictionFixtures.noise().generatorSettings();
        var generator = new NoiseBasedChunkGenerator(source,settings);
        var random = RandomState.create(settings.value(),access.lookupOrThrow(Registries.NOISE),SEED);
        var profile = new DimensionProfile(Level.OVERWORLD.location(),SEED,-80,1104,"noise","minecraft:overworld",1);
        return new ClientTerrainSampler(SEED,profile) {
            @Override public ClientColumnSample sampleSurface(int x,int z) {
                return PredictionVoxelFixtures.sample(x == -22173 && z == 6638 ? 137 : 145);
            }
            @Override List<String> cacheBiomes() { return List.of("minecraft:taiga"); }
            @Override Holder<Biome> cacheBiomeHolder(int index) { return taiga; }
            @Override NoiseBasedChunkGenerator generatorContext() { return generator; }
            @Override RandomState randomStateContext() { return random; }
            @Override BiomeSource biomeSourceContext() { return source; }
            @Override RegistryAccess decorationAccess() { return RegistryAccess.EMPTY; }
        };
    }

    @Test void seasonalTaigaStillFreezesWithDetachedWeather() {
        PredictionCanopyTest.bootstrap();
        var config = VSSClientConfig.CONFIG;
        String old = config.snowDiagnosticPoints;
        try {
            config.snowDiagnosticPoints = "-22085,6703;-22080,6706;-22173,6638";
            var vegetation = new PredictionVegetation(hill(true), null, false);
            var results = new java.util.ArrayList<Boolean>();
            for (var p : TARGETS) {
                var block = vegetation.chunk(p.getX() >> 4, p.getZ() >> 4).get(p);
                results.add(block != null && block.is(Blocks.SNOW));
            }
            assertEquals(0L, vegetation.performanceSnapshot().get("failedFeatures"));
            assertEquals(List.of(true, true, false), results);
        } finally {
            config.snowDiagnosticPoints = old;
        }
    }

    @Test void formalHillFreezeAndOldDryRecords(@TempDir Path directory) throws Exception {
        PredictionCanopyTest.bootstrap();
        var sampler = hill(false);
        var config = VSSClientConfig.CONFIG;
        String old = config.snowDiagnosticPoints;
        try {
            config.snowDiagnosticPoints = "-22085,6703;-22080,6706;-22173,6638";
            var fresh = new PredictionVegetation(sampler,null,false);
            for (var p : TARGETS) {
                var blocks = fresh.chunk(p.getX() >> 4,p.getZ() >> 4);
                var value = blocks.get(p);
                System.out.println("HILL result " + p + " = " + value);
                assertEquals(p.getY() != 137, value != null && value.is(Blocks.SNOW), fresh::diagnostics);
            }
            assertEquals(0L, fresh.performanceSnapshot().get("failedFeatures"));
        } finally {
            config.snowDiagnosticPoints = old;
        }

        var p = TARGETS.getFirst();
        int x = p.getX() >> 4, z = p.getZ() >> 4;
        int current = 3 | PredictionVegetation.runtimeSettings(Level.OVERWORLD.location());
        int previous = current & ~(1 << 24);
        try (var disk = new PredictionDiskCache(directory, SEED, null, "a".repeat(64))) {
            var dry = Map.of(p.below(), Blocks.SPRUCE_LEAVES.defaultBlockState());
            for (int key : new int[]{previous,previous | (1 << 22)}) {
                try (var lease = disk.lease(PredictionDiskCache.Key.surface(x,z,key))) {
                    assertTrue(disk.writeSurface(lease,dry,true));
                    assertTrue(disk.readSurfaceData(lease).weatherVerified());
                }
            }
            var result = new PredictionVegetation(sampler,disk,false).chunk(x,z);
            assertEquals(Blocks.SNOW.defaultBlockState(), result.get(p), "old dry v7 reused");
            var key = new PredictionTileManager.PredictionTileKey(Level.OVERWORLD,x >> 2,z >> 2,0);
            var data = PredictionVoxelCacheTest.tile(key,16,true);
            byte[] identity = PredictionVoxelCache.identity(sampler);
            try (var lease = disk.lease(PredictionDiskCache.Key.voxels(key.tileX(),key.tileZ(),0))) {
                assertTrue(disk.writeVoxelsLater(lease,data,previous,identity).get(10,TimeUnit.SECONDS));
                assertNull(disk.readVoxels(lease,key,current,identity), "old V13 accepted");
            }
        } finally {
            PredictionCacheTestFiles.awaitBackgroundClose();
        }
    }
}
