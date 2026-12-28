package dev.xantha.vss.client.prediction;

import static org.junit.jupiter.api.Assertions.*;

import dev.xantha.vss.client.prediction.PredictionTileManager.PredictionTileKey;
import dev.xantha.vss.client.prediction.PredictionVoxySource.*;
import dev.xantha.vss.networking.payloads.WorldgenProfileS2CPayload.DimensionProfile;
import dev.xantha.vss.testutil.TerrainPredictionFixtures;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.world.level.*;
import net.minecraft.world.level.biome.*;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.RandomState;
import org.junit.jupiter.api.*;

class PredictionCrownBiomesTest {
    @BeforeAll static void bootstrap() { PredictionCanopyTest.bootstrap(); }

    private final AtomicInteger asked = new AtomicInteger();
    private boolean summer;

    private static Holder<Biome> vanilla(net.minecraft.resources.ResourceKey<Biome> key) {
        return TerrainPredictionFixtures.access().registryOrThrow(Registries.BIOME).getHolderOrThrow(key);
    }

    /** Snowy plains and plains change every quart in all three directions. */
    private ClientTerrainSampler sampler() {
        var cold = vanilla(Biomes.SNOWY_PLAINS);
        var warm = vanilla(Biomes.PLAINS);
        var source = new BiomeSource() {
            @Override protected com.mojang.serialization.MapCodec<? extends BiomeSource> codec() { throw new UnsupportedOperationException(); }
            @Override protected java.util.stream.Stream<Holder<Biome>> collectPossibleBiomes() { return java.util.stream.Stream.of(cold, warm); }
            @Override public Holder<Biome> getNoiseBiome(int x, int y, int z, Climate.Sampler climate) {
                asked.incrementAndGet();
                return (x * 31 + y * 17 + z * 7 & 3) < 2 ? cold : warm;
            }
        };
        var lookup = VanillaRegistries.createLookup();
        var settings = lookup.lookupOrThrow(Registries.NOISE_SETTINGS).getOrThrow(NoiseGeneratorSettings.OVERWORLD);
        var profile = new DimensionProfile(Level.OVERWORLD.location(), 42, -64, 384, "noise", "minecraft:overworld", 1);
        return new ClientTerrainSampler(42, profile, new NoiseBasedChunkGenerator(source, settings),
                RandomState.create(settings.value(), lookup.lookupOrThrow(Registries.NOISE), 42), LevelHeightAccessor.create(-64, 384), 63) {
            @Override boolean snowAt(int index, BlockPos pos) { return !summer && super.snowAt(index, pos); }
        };
    }

    /** Crowns up to y 74 in the first 64 rows and up to y 97 behind them. */
    private static Tile leaves(int lod) {
        int span = 64 << lod;
        var columns = new Column[64 * 64];
        Arrays.fill(columns, new Column(List.of(new Run(-64, 64, Blocks.DIRT.defaultBlockState())), "minecraft:plains"));
        return new Tile(new PredictionTileKey(Level.OVERWORLD, -1, 0, lod), -span, 0, span, 64, span / 64, columns,
                List.of(new Box(0, 70, 0, span, 74, 64, Blocks.OAK_LEAVES.defaultBlockState()),
                        new Box(0, 90, 64, span, 97, Math.max(65, span), Blocks.OAK_LEAVES.defaultBlockState())).subList(0, lod + 1), 1024, false, 0);
    }

    private static void assertSnow(ClientTerrainSampler sampler, Tile shown) {
        var biomes = new BiomeManager(sampler::noiseBiome, BiomeManager.obfuscateSeed(42));
        var snow = new HashSet<BlockPos>();
        for (var box : shown.features()) if (box.state().is(Blocks.SNOW))
            for (int z = box.minZ(); z < box.maxZ(); z++) for (int x = box.minX(); x < box.maxX(); x++)
                assertTrue(snow.add(new BlockPos(x, box.minY(), z)));
        int expected = 0;
        for (int z = 0; z < shown.span(); z++) for (int x = 0; x < shown.span(); x++) {
            int y = z < 64 ? 74 : 97;
            boolean cold = biomes.getBiome(new BlockPos(shown.baseX() + x, y, shown.baseZ() + z)).is(Biomes.SNOWY_PLAINS);
            assertEquals(cold, snow.contains(new BlockPos(x, y, z)), x + "," + z);
            if (cold) expected++;
        }
        assertEquals(expected, snow.size());
        assertTrue(expected > 0 && expected < shown.span() * shown.span());
    }

    @Test void theNextPublicationAsksNothingButReadsTheTemperatureAgain() {
        try (var sampler = sampler()) {
            var wide = PredictionSnowCover.crownSnow(leaves(1), sampler, null);
            int first = asked.get();
            assertTrue(first > 0);
            var again = PredictionSnowCover.crownSnow(leaves(1), sampler, null);
            PredictionSnowCover.crownSnow(leaves(0), sampler, null);
            assertEquals(first, asked.get());
            assertEquals(wide.features(), again.features());
            assertSnow(sampler, again);
            summer = true;
            assertTrue(PredictionSnowCover.crownSnow(leaves(1), sampler, null).features().stream().noneMatch(b -> b.state().is(Blocks.SNOW)));
        }
    }

    @Test void aFinishedTileReplacesCrownAnswersAcrossAndWithinPasses() {
        var changes = new AtomicInteger();
        var store = new PredictionCrownBiomes(changes::get);
        var cold = vanilla(Biomes.SNOWY_PLAINS);
        var warm = vanilla(Biomes.PLAINS);
        var profile = new DimensionProfile(Level.OVERWORLD.location(), 42, -64, 384, "noise", "minecraft:overworld", 1);
        try (var sampler = new ClientTerrainSampler(42L, profile) {
            @Override BiomeSource biomeSourceContext() { return new FixedBiomeSource(warm); }
            @Override PredictionCrownBiomes crownBiomes() { return store; }
            @Override Holder<Biome> noiseBiome(int x, int y, int z) {
                asked.incrementAndGet();
                return changes.get() == 0 ? warm : cold;
            }
        }) {
            try (var first = PredictionCrownBiomes.open(sampler)) {
                assertSame(warm, first.getNoiseBiome(4, 17, 6));
            }
            try (var active = PredictionCrownBiomes.open(sampler)) {
                assertSame(warm, active.getNoiseBiome(4, 17, 6));
                changes.incrementAndGet();
                assertSame(cold, active.getNoiseBiome(4, 17, 6));
            }
            try (var next = PredictionCrownBiomes.open(sampler)) {
                assertSame(cold, next.getNoiseBiome(4, 17, 6));
            }
            assertEquals(2, asked.get());
        }
    }

    @Test void anExpiredTileKeepsWhatItAlreadyAsked() {
        int whole;
        try (var sampler = sampler()) {
            PredictionSnowCover.crownSnow(leaves(0), sampler, null);
            whole = asked.getAndSet(0);
        }
        try (var sampler = sampler()) {
            var checks = new AtomicInteger(200);
            try (var scope = new PredictionSnowCover.Scope(() -> checks.decrementAndGet() > 0)) {
                assertThrows(CancellationException.class, () -> PredictionSnowCover.crownSnow(leaves(0), sampler, null));
            }
            int before = asked.get();
            assertTrue(before > 0 && before < whole);
            var shown = PredictionSnowCover.crownSnow(leaves(0), sampler, null);
            assertEquals(whole, asked.get());
            assertSnow(sampler, shown);
        }
    }

    @Test void theOldestGroundLeavesWhenTheBudgetIsFull() {
        try (var sampler = sampler()) {
            int regions = 40_000;
            for (int at = 0; at < regions; at += 1000) try (var pass = PredictionCrownBiomes.open(sampler)) {
                for (int i = at; i < at + 1000; i++) pass.getNoiseBiome(i << 5, 20, -i << 5);
            }
            var counts = java.util.regex.Pattern.compile("crownRegions=(\\d+),crownBytes=(\\d+)").matcher(sampler.biomeCacheDiagnostics());
            assertTrue(counts.find());
            assertTrue(Integer.parseInt(counts.group(1)) < regions && Long.parseLong(counts.group(2)) <= PredictionCrownBiomes.CAPACITY_BYTES, counts.group());
            // More answers than the shared biome cache keeps, so that every question that is not kept reaches the source.
            for (int i = 0; i < 1 << 18; i++) sampler.noiseBiome(i, 60, 1 << 20);
            int before = asked.get();
            try (var pass = PredictionCrownBiomes.open(sampler)) {
                pass.getNoiseBiome(regions - 1 << 5, 20, -(regions - 1) << 5);
                assertEquals(before, asked.get());
                pass.getNoiseBiome(0, 20, 0);
                assertEquals(before + 1, asked.get());
            }
        }
    }

    @Test void aSourceWithItsOwnBiomesIsAskedEachTime() {
        PredictionLodBackends.register("example:crowns", 1, 1, context -> context.noiseContext() == null ? null : new PredictionLodSource() {
            @Override public ClientColumnSample sample(int x, int z, int step) { return PredictionVoxelFixtures.sample(64); }
            @Override public List<Holder<Biome>> biomes() { return List.of(vanilla(Biomes.SNOWY_PLAINS), vanilla(Biomes.PLAINS)); }
            @Override public Holder<Biome> biome(int x, int y, int z) { asked.incrementAndGet(); return biomes().get(x & 1); }
        });
        try {
            var plan = new dev.xantha.vss.common.worldgen.TerrainPredictionPlan(
                    dev.xantha.vss.common.worldgen.TerrainPredictionPlan.Kind.LOD_SOURCE, "example:crowns", 1, false, "");
            var root = new com.google.gson.JsonObject();
            root.add(dev.xantha.vss.common.worldgen.TerrainPredictionPlan.FIELD, plan.encode());
            try (var sampler = PredictionLodBackends.open(PredictionLodBackendsTest.noiseContext(root))) {
                try (var pass = PredictionCrownBiomes.open(sampler)) {
                    for (int i = 0; i < 3; i++) assertTrue(pass.getNoiseBiome(0, 20, 0).is(Biomes.SNOWY_PLAINS));
                }
                assertEquals(3, asked.get());
            }
        } finally {
            PredictionLodBackends.unregister("example:crowns");
        }
    }
}
