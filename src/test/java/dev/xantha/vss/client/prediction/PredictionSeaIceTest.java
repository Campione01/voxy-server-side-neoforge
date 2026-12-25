package dev.xantha.vss.client.prediction;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.spy;

import com.mojang.serialization.MapCodec;
import dev.xantha.vss.client.prediction.PredictionTileManager.PredictionTileKey;
import dev.xantha.vss.client.prediction.PredictionVoxySource.Column;
import dev.xantha.vss.client.prediction.PredictionVoxySource.Run;
import dev.xantha.vss.client.prediction.PredictionVoxySource.Tile;
import dev.xantha.vss.compat.VoxyPredictionBridge;
import dev.xantha.vss.networking.payloads.WorldgenProfileS2CPayload.DimensionProfile;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Stream;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.Registries;
import net.minecraft.util.RandomSource;
import net.minecraft.util.valueproviders.UniformInt;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.biome.*;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.*;
import net.minecraft.world.level.levelgen.blockpredicates.BlockPredicate;
import net.minecraft.world.level.levelgen.feature.ConfiguredFeature;
import net.minecraft.world.level.levelgen.feature.Feature;
import net.minecraft.world.level.levelgen.feature.configurations.*;
import net.minecraft.world.level.levelgen.feature.stateproviders.BlockStateProvider;
import net.minecraft.world.level.levelgen.feature.stateproviders.BlockStateProviderType;
import net.minecraft.world.level.levelgen.placement.*;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** Predicted water has the ice that the game's last decoration step leaves on it, whatever the size of the tile's cells. */
class PredictionSeaIceTest {
    private static final int BED = 50, SEA = 63;

    @BeforeAll static void bootstrap() { PredictionNetherDecorationTest.bootstrap(); }
    @AfterAll static void restore() { PredictionNetherDecorationTest.restore(); }

    private static ClientColumnSample sea(int level, int biome, int flags) {
        return new ClientColumnSample(BED, level, biome, 1, 0, 0, 0, 0, 1, flags | ClientColumnSample.FLAG_SURFACE_ONLY, 0, 1, 1,
                ClientColumnSample.NO_SPAN, ClientColumnSample.NO_SPAN, ClientColumnSample.NO_SPAN, ClientColumnSample.NO_SPAN);
    }

    /** The chunks from x = 16 on have a biome without the freeze step at their lowest corner. */
    @Test void aPreviewLeavesTheSeaOpenInChunksWithoutTheFreezeStep() {
        var context = spy(PredictionNetherDecorationTest.sampler(Biomes.SNOWY_PLAINS, false));
        doAnswer(call -> PredictionNetherDecorationTest.biomes.getHolderOrThrow(call.<Integer>getArgument(1) < 4
                && call.<Integer>getArgument(0) >= 3 ? Biomes.CRIMSON_FOREST : Biomes.SNOWY_PLAINS))
                .when(context).noiseBiomeForLod(anyInt(), anyInt(), anyInt(), anyBoolean());
        doAnswer(call -> call.<Integer>getArgument(1) == 32 ? new ClientTerrainSampler.WaterColumn(BED, SEA) : null)
                .when(context).previewWater(anyInt(), anyInt(), anyInt(), anyInt());
        try {
            int grid = 6, step = 16, preview = ClientColumnSample.FLAG_ICE | ClientColumnSample.FLAG_APPROXIMATE;
            var samples = new ClientColumnSample[grid * grid];
            Arrays.fill(samples, sea(SEA, 0, preview));
            int captured = grid - 1;
            samples[captured] = sea(SEA, 0, ClientColumnSample.FLAG_ICE | ClientColumnSample.FLAG_CAPTURED);
            context.finishWater(samples, grid, 0, 0, step);
            for (int i = 0; i < samples.length; i++) {
                int x = (i % grid - 1) * step, z = (i / grid - 1) * step;
                assertEquals(x < 16 || z == 32 || i == captured, samples[i].ice(), x + ", " + z);
                assertTrue(samples[i].hasFluid());
            }
        } finally { context.close(); }
    }

    private static final int ICING = 0, OPEN = 1;

    private static Holder<PlacedFeature> ice(int attempts) {
        var block = new ConfiguredFeature<>(Feature.SIMPLE_BLOCK, new SimpleBlockConfiguration(BlockStateProvider.simple(Blocks.ICE)));
        var scattered = new PlacedFeature(Holder.direct(block), List.of(CountPlacement.of(attempts),
                RandomOffsetPlacement.of(UniformInt.of(0, 16), UniformInt.of(-1, -1)),
                BlockPredicateFilter.forPredicate(BlockPredicate.matchesBlocks(Blocks.WATER))));
        return Holder.direct(new PlacedFeature(Holder.direct(new ConfiguredFeature<>(Feature.RANDOM_SELECTOR,
                new RandomFeatureConfiguration(List.of(), Holder.direct(scattered)))), List.of(CountPlacement.of(attempts),
                InSquarePlacement.spread(), HeightmapPlacement.onHeightmap(Heightmap.Types.WORLD_SURFACE_WG), BiomeFilter.biome())));
    }

    @SafeVarargs private static Holder<Biome> biome(Holder<PlacedFeature>... last) {
        var features = new BiomeGenerationSettings.PlainBuilder();
        for (var feature : last) features.addFeature(GenerationStep.Decoration.TOP_LAYER_MODIFICATION, feature);
        return Holder.direct(new Biome.BiomeBuilder().hasPrecipitation(true).temperature(0.8f).downfall(0.4f)
                .specialEffects(new BiomeSpecialEffects.Builder().fogColor(0).waterColor(0).waterFogColor(0).skyColor(0).build())
                .mobSpawnSettings(MobSpawnSettings.EMPTY).generationSettings(features.build()).build());
    }

    /** A sea of two biomes: the first one ices its water, the second one leaves it open. */
    private static ClientTerrainSampler world(Holder<Biome> icing, Holder<Biome> open) {
        var source = new BiomeSource() {
            @Override protected MapCodec<? extends BiomeSource> codec() { throw new UnsupportedOperationException(); }
            @Override protected Stream<Holder<Biome>> collectPossibleBiomes() { return Stream.of(icing, open); }
            @Override public Holder<Biome> getNoiseBiome(int x, int y, int z, Climate.Sampler climate) { return icing(x << 2, z << 2) ? icing : open; }
        };
        var settings = PredictionNetherDecorationTest.lookup.lookupOrThrow(Registries.NOISE_SETTINGS).getOrThrow(NoiseGeneratorSettings.NETHER);
        var context = spy(new ClientTerrainSampler(42, new DimensionProfile(Level.OVERWORLD.location(), 42, 0, 256, "noise", "minecraft:overworld", 1),
                new NoiseBasedChunkGenerator(source, settings), RandomState.create(settings.value(),
                PredictionNetherDecorationTest.lookup.lookupOrThrow(Registries.NOISE), 42), LevelHeightAccessor.create(0, 256), SEA, null,
                PredictionNetherDecorationTest.access));
        doAnswer(call -> sea(SEA, 0, ClientColumnSample.FLAG_APPROXIMATE)).when(context).samplePreview(anyInt(), anyInt());
        return context;
    }

    private static boolean icing(int x, int z) { return x < -8 && z < 8 && x >= -40; }

    private static ClientColumnSample[] finished(ClientTerrainSampler context, int step, int icing, int open) {
        return finished(context, -64, 128, step, icing, open);
    }

    /** What a tile of this many blocks says of its water. The tile begins at the same x and z. */
    private static ClientColumnSample[] finished(ClientTerrainSampler context, int base, int span, int step, int icing, int open) {
        int grid = span / step + 2;
        var samples = new ClientColumnSample[grid * grid];
        for (int i = 0; i < samples.length; i++)
            samples[i] = sea(SEA, icing(base + (i % grid - 1) * step, base + (i / grid - 1) * step) ? icing : open, 0);
        context.finishWater(samples, grid, base, base, step);
        return samples;
    }

    /** The biome ends at the edge of the second tile, which has none of it in its own samples. */
    @Test void theIceDoesNotStopAtTheEdgeOfATile() {
        Holder<Biome> icing = biome(ice(256)), open = biome();
        var context = world(icing, open);
        try {
            int frozen = context.captureBiomeIndex(icing, -1), clear = context.captureBiomeIndex(open, -1);
            for (int step : new int[]{1, 2, 4, 8}) {
                var wide = finished(context, -64, 128, step, frozen, clear);
                var tile = finished(context, 0, 64, step, frozen, clear);
                int across = 128 / step + 2, grid = 64 / step + 2, iced = 0;
                for (int z = 1; z < grid; z++) for (int x = 1; x < grid; x++) {
                    boolean ice = tile[z * grid + x].ice();
                    if (ice) iced++;
                    assertEquals(wide[(z + 64 / step) * across + x + 64 / step].ice(), ice, "step " + step + " at " + x + ", " + z);
                }
                assertTrue(iced > 0, "step " + step);
            }
        } finally { context.close(); }
    }

    @Test void waterFreezesAsFarFromTheBiomeAsItsFeatureReaches() {
        Holder<Biome> icing = biome(ice(256)), open = biome();
        var context = world(icing, open);
        try {
            int[] index = {context.captureBiomeIndex(icing, -1), context.captureBiomeIndex(open, -1)};
            var level = new PredictionTemplateStampLevel(42, context, Blocks.WATER.defaultBlockState(), false) {
                @Override public Holder<Biome> getBiome(BlockPos pos) { return icing(pos.getX(), pos.getZ()) ? icing : open; }
                @Override public int getHeight(Heightmap.Types type, int x, int z) { return GROUND_Y; }
            };
            var random = new WorldgenRandom(new XoroshiroRandomSource(7));
            var feature = icing.value().getGenerationSettings().features().get(GenerationStep.Decoration.TOP_LAYER_MODIFICATION.ordinal()).get(0).value();
            for (int z = -5; z < 4; z++) for (int x = -5; x < 4; x++)
                feature.placeWithBiomeCheck(level, context.generatorContext(), random, new BlockPos(x << 4, 0, z << 4));
            for (int step : new int[]{1, 4, 16}) {
                var samples = finished(context, step, index[ICING], index[OPEN]);
                int grid = 128 / step + 2, iced = 0, wrong = 0, spread = 0, columns = 0;
                for (int z = 1; z < grid - 1; z++) for (int x = 1; x < grid - 1; x++) {
                    int blockX = -64 + (x - 1) * step, blockZ = -64 + (z - 1) * step;
                    boolean game = level.getBlockState(new BlockPos(blockX, PredictionTemplateStampLevel.GROUND_Y - 1, blockZ)).is(Blocks.ICE);
                    boolean ice = samples[z * grid + x].ice();
                    columns++;
                    if (ice) iced++;
                    if (ice != game) wrong++;
                    if (ice && !icing(blockX, blockZ)) spread++;
                }
                assertTrue(iced > columns / 5 && iced < columns * 4 / 5, "step " + step + " iced " + iced + " of " + columns);
                assertTrue(spread > 0, "step " + step);
                assertTrue(wrong * 100 <= columns * 3, "step " + step + " differs from the game in " + wrong + " of " + columns);
                var before = samples.clone();
                context.finishWater(samples, grid, -64, -64, step);
                assertArrayEquals(before, samples, "repeated");
            }
        } finally { context.close(); }
    }

    /** A feature that cannot name its block lays no ice, and the other features of the biome still do. */
    @Test void aBrokenFeatureDoesNotStopTheWater() {
        int[] asked = {0};
        var broken = new BlockStateProvider() {
            @Override protected BlockStateProviderType<?> type() { throw new UnsupportedOperationException(); }
            @Override public BlockState getState(RandomSource random, BlockPos pos) { asked[0]++; throw new NoSuchMethodError("other mod"); }
        };
        Holder<PlacedFeature> feature = Holder.direct(new PlacedFeature(Holder.direct(new ConfiguredFeature<>(Feature.SIMPLE_BLOCK,
                new SimpleBlockConfiguration(broken))), List.of()));
        Holder<Biome> icing = biome(feature, ice(256)), open = biome(feature);
        var context = world(icing, open);
        try {
            int frozen = context.captureBiomeIndex(icing, -1), clear = context.captureBiomeIndex(open, -1);
            var samples = finished(context, 1, frozen, clear);
            assertTrue(Arrays.stream(samples).anyMatch(ClientColumnSample::ice));
            assertFalse(samples[samples.length - 1].ice());
            assertEquals(1, asked[0], "one warning");
        } finally { context.close(); }
    }

    @Test void waterOfAnotherLevelAndScatteredFloesStayOpen() {
        Holder<Biome> icing = biome(ice(256)), open = biome();
        var context = world(icing, open);
        try {
            int frozen = context.captureBiomeIndex(icing, -1), clear = context.captureBiomeIndex(open, -1);
            var samples = new ClientColumnSample[36];
            for (int i = 0; i < samples.length; i++) samples[i] = i % 6 < 3 ? sea(SEA, frozen, 0) : sea(SEA + 5, clear, 0);
            context.finishWater(samples, 6, 256, 256, 1);
            // The first row and column are the tile's margin.
            for (int i = 6; i < samples.length; i++) if (i % 6 != 0) assertEquals(i % 6 < 3, samples[i].ice(), "sample " + i);
        } finally { context.close(); }
        Holder<Biome> floes = biome(ice(6));
        context = world(floes, open);
        try {
            for (var sample : finished(context, 1, context.captureBiomeIndex(floes, -1), context.captureBiomeIndex(open, -1)))
                assertFalse(sample.ice());
        } finally { context.close(); }
    }

    private static final VoxyPredictionBridge.Mapper MAPPER = (state, biome) ->
            state.is(Blocks.WATER) ? 2L << 27 : state.is(Blocks.ICE) ? 3L << 27 : 1L << 27;

    /** A Voxy with a block for ice and the water under it in one cell. */
    private static final int ICED_WATER = 4;
    private static final VoxyPredictionBridge.Mapper ICED_WATER_MAPPER = new VoxyPredictionBridge.Mapper() {
        @Override public long map(BlockState state, String biome) { return MAPPER.map(state, biome); }
        @Override public int icedWaterBlock() { return ICED_WATER; }
    };

    private static Tile sea(int axis, int step, boolean ice) { return sea(axis, step, ice, SEA); }

    private static Tile sea(int axis, int step, boolean ice, int level) {
        var bed = new Run(-64, BED, Blocks.STONE.defaultBlockState());
        var water = new Run(BED, level, Blocks.WATER.defaultBlockState());
        var columns = new Column[axis * axis];
        Arrays.fill(columns, new Column(ice ? List.of(bed, water, new Run(level - 1, level, Blocks.ICE.defaultBlockState())) : List.of(bed, water),
                "minecraft:ocean"));
        return new Tile(new PredictionTileKey(Level.OVERWORLD, 0, 0, 3), 0, 0, axis * step, axis, step, columns, List.of(), 1024);
    }

    /** Below and beside the ice nothing differs from the open sea. */
    @Test void theIceKeepsItsWaterAtEverySize() {
        for (int spacing : new int[]{1, 4, 16}) try (var frozen = new PredictionVoxySource(); var open = new PredictionVoxySource()) {
            frozen.put(sea(64 / spacing, spacing, true));
            open.put(sea(64 / spacing, spacing, false));
            for (int lod = 0; lod <= 4; lod++) {
                int top = SEA - 1 >> lod, layer = (top & 31) << 10;
                String where = "spacing " + spacing + " lod " + lod;
                long pos = VoxyPredictionBridge.position(lod, 0, top >> 5, 0);
                long[] cells = frozen.section(pos, ICED_WATER_MAPPER), water = open.section(pos, ICED_WATER_MAPPER);
                long lightAndBiome = water[layer] & ~((1L << 47) - 1);
                assertEquals(lightAndBiome | (lod < 2 ? 3L << 27 : (long) ICED_WATER << 27 | 16), cells[layer], where);
                if (lod < 2) continue;
                water[layer] = cells[layer];
                assertEquals(water[layer - (32 << 5)], cells[layer - (32 << 5)], where);
                for (int face = 0; face < 6; face++) {
                    boolean seen = Arrays.stream(frozen.face(pos, ICED_WATER_MAPPER, face)).anyMatch(cell -> cell == cells[layer]);
                    // The tile covers the planes at x = 0 and z = 0; the ones across lie beyond it, the level ones above or below.
                    assertEquals(face == 0 || face == 4, seen, where + " face " + face);
                }
            }
        }
    }

    /** A cell on the shore holds columns of both, and shows whichever is chosen for it, but never ice without water. */
    @Test void aFrozenShoreHasNoBareIce() {
        try (var source = new PredictionVoxySource()) {
            var frozen = sea(64, 1, true);
            var columns = frozen.columns().clone();
            var rock = new Column(List.of(new Run(-64, SEA, Blocks.STONE.defaultBlockState())), "minecraft:ocean");
            for (int i = 0; i < columns.length; i++) if ((i % 64 * 5 + i / 64 * 3) % 7 < 3) columns[i] = rock;
            source.put(new Tile(frozen.key(), 0, 0, 64, 64, 1, columns, List.of(), 1024));
            for (int lod = 2; lod <= 4; lod++) {
                int layer = (SEA - 1 >> lod) << 10, across = 64 >> lod;
                var shown = new int[5];
                long[] iced = source.section(VoxyPredictionBridge.position(lod, 0, 0, 0), ICED_WATER_MAPPER);
                for (int z = 0; z < across; z++) for (int x = 0; x < across; x++) shown[(int) (iced[layer + z * 32 + x] >>> 27)]++;
                assertEquals(across * across, shown[1] + shown[ICED_WATER], "lod " + lod + " " + Arrays.toString(shown));
                assertTrue(shown[ICED_WATER] > 0, "lod " + lod);
            }
        }
    }

    /** As in Voxy: such a sheet shares no cell with its water before it is lost, and the water keeps its height. */
    @Test void iceAtTheBottomOfItsCellShowsTheWaterBelow() {
        for (int level : new int[]{65, 69}) for (int spacing : new int[]{1, 4, 16}) try (var frozen = new PredictionVoxySource(); var open = new PredictionVoxySource()) {
            frozen.put(sea(64 / spacing, spacing, true, level));
            open.put(sea(64 / spacing, spacing, false, level - 1));
            for (int lod = 2; lod <= 4; lod++) for (int y = level - 2 >> lod + 5; y <= level - 1 >> lod + 5; y++) {
                long pos = VoxyPredictionBridge.position(lod, 0, y, 0);
                String where = "level " + level + " spacing " + spacing + " lod " + lod + " section " + y;
                assertArrayEquals(open.section(pos, ICED_WATER_MAPPER), frozen.section(pos, ICED_WATER_MAPPER), where);
                for (int face = 0; face < 6; face++)
                    assertArrayEquals(open.face(pos, ICED_WATER_MAPPER, face), frozen.face(pos, ICED_WATER_MAPPER, face), where + " face " + face);
            }
        }
    }

    /** A Voxy without a block for both reduces a frozen sea of real chunks to ice at two blocks and to water from four blocks on. */
    @Test void coarseCellsShowTheWaterUnderTheIce() {
        for (int spacing : new int[]{1, 4, 16}) try (var frozen = new PredictionVoxySource(); var open = new PredictionVoxySource()) {
            frozen.put(sea(64 / spacing, spacing, true));
            open.put(sea(64 / spacing, spacing, false));
            for (int lod = 0; lod <= 4; lod++) {
                int top = SEA - 1 >> lod;
                long pos = VoxyPredictionBridge.position(lod, 0, top >> 5, 0);
                long[] cells = frozen.section(pos, MAPPER);
                assertEquals(lod < 2 ? 3 : 2, cells[(top & 31) << 10] >>> 27 & 0xfffff, "spacing " + spacing + " lod " + lod);
                if (lod < 2) continue;
                assertArrayEquals(open.section(pos, MAPPER), cells);
                for (int face = 0; face < 6; face++) assertArrayEquals(open.face(pos, MAPPER, face), frozen.face(pos, MAPPER, face));
            }
        }
    }

    @Test void nothingIsPlantedOnTheIce() {
        for (boolean ice : new boolean[]{false, true}) {
            var ground = new PredictionPreviewGround(sea(8, 8, ice), List.of("minecraft:ocean")).sample(20, 20);
            assertEquals(BED, ground.surfaceY());
            assertEquals(SEA, ground.fluidY());
            assertTrue(ground.hasFluid());
        }
    }
}
