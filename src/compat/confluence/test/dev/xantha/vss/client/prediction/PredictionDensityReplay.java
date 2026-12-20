package dev.xantha.vss.client.prediction;

import static dev.xantha.vss.client.prediction.PredictionSoilReplay.*;
import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import com.mojang.serialization.Lifecycle;
import dev.xantha.vss.networking.payloads.WorldgenProfileS2CPayload.DimensionProfile;
import dev.xantha.vss.testutil.TerrainPredictionFixtures;
import dev.xantha.vss.testutil.VoxyMixinHarness;
import java.io.BufferedWriter;
import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.zip.ZipFile;
import net.minecraft.core.*;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.*;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.levelgen.*;
import net.minecraft.world.level.levelgen.feature.ConfiguredFeature;
import net.minecraft.world.level.levelgen.feature.Feature;
import net.minecraft.world.level.levelgen.feature.configurations.NoneFeatureConfiguration;
import net.minecraft.world.level.levelgen.placement.CountPlacement;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

/** Paired S30 tree replay. Both workers publish the preview's fine occupancy, before mesh reduction.
 * The unchanged formal reference is generated once, on the candidate classpath. */
@EnabledIfSystemProperty(named = "vss.densityOutput", matches = ".+")
class PredictionDensityReplay {
    private static final String OUTSIDE = "minecraft:plains";
    private static final int NONE = -9999;
    private static final GenerationStep.Decoration TREES_STEP = GenerationStep.Decoration.VEGETAL_DECORATION;
    private static final GenerationStep.Decoration WEATHER = GenerationStep.Decoration.TOP_LAYER_MODIFICATION;
    private final PredictionSoilReplay ground = new PredictionSoilReplay();
    // The soil replay's out-of-bounds sample has no surface and biome index 2.
    private final List<String> names = new ArrayList<>(List.of(TAIGA, SKY, OUTSIDE));
    private final Map<String,PlacedFeature> selectors = new LinkedHashMap<>();

    @Test void density() throws Exception {
        var capture = Path.of(System.getProperty("vss.soilCapture"));
        var manifest = JsonParser.parseString(Files.readString(capture.resolve("manifest.json"))).getAsJsonObject();
        assertEquals(SEED, manifest.get("seed").getAsLong());
        var jar = Path.of(System.getProperty("vss.natureJar")).toUri().toURL();
        try (var nature = new URLClassLoader(new URL[]{jar}, getClass().getClassLoader());
             var out = Files.newBufferedWriter(Path.of(System.getProperty("vss.densityOutput")))) {
            var sampler = sampler(capture, nature);
            var preview = new PredictionFarDecorations(sampler);
            out.write("x\tz\tstep\ttrunk\tleaf\tsnow\n");
            for (int step : new int[]{4, 8, 16, 32}) replay(sampler, preview, null, step, out);
            System.out.println("DENSITY catalog " + preview.catalog());
            if (!Boolean.getBoolean("vss.densityBaseline")) {
                var vegetation = new PredictionVegetation(sampler, null, true);
                replay(sampler, null, vegetation, 1, out);
                System.out.println("DENSITY formal " + vegetation.diagnostics());
                var counts = vegetation.performanceSnapshot();
                assertEquals((long) WIDTH * DEPTH / 256, counts.get("generatedChunks"));
                assertEquals(0L, counts.get("failedFeatures"), counts::toString);
            }
            var field = PredictionFarDecorations.class.getDeclaredField("models");
            field.setAccessible(true);
            var catalog = (PredictionFarDecoration) field.get(preview);
            assertEquals(4, catalog.parsed.get(selectors.get(TREES)).size());
            for (var name : List.of(TREES, PINK, BLUE)) {
                var tree = selectors.get(name);
                assertTrue(catalog.replaced.contains(tree), name);
                assertTrue(catalog.parsed.get(tree).stream().allMatch(c -> c.models().stream()
                        .anyMatch(PredictionFarDecoration.Template::woody)), name);
            }
        }
    }

    // Sponge prepares both targets in one isolated service. The noise slope keeps the
    // released count/getPositions methods and uses the same predicted noise as formal.
    private static VoxyMixinHarness harness() throws Exception {
        PredictionCanopyTest.bootstrap();
        var harness = new VoxyMixinHarness(System.getProperty("vss.confluenceJar"), """
                {"required":true,"minVersion":"0.8","package":"dev.xantha.vss.mixin","compatibilityLevel":"JAVA_21",
                 "plugin":"dev.xantha.vss.mixin.voxy.VoxyPredictionPlugin",
                 "client":["client.ConfluencePinePredictionMixin","client.LithostitchedNoiseSlopePredictionMixin"]}
                """);
        String slope = "dev.worldgen.lithostitched.worldgen.placementmodifier.NoiseSlopePlacement";
        try (var zip = new ZipFile(System.getProperty("vss.lithostitchedJar"));
             var in = zip.getInputStream(zip.getEntry(slope.replace('.', '/') + ".class"))) {
            harness.replaceClass(slope, in.readAllBytes());
        }
        harness.initialize();
        Class.forName("com.llamalad7.mixinextras.MixinExtrasBootstrap").getMethod("init").invoke(null);
        ConfluencePineTest.loadPine(true, harness);
        return harness;
    }

    private ClientTerrainSampler sampler(Path capture, ClassLoader nature) throws Exception {
        var harness = harness();
        ground.read(capture, (name, flags) -> {
            int index = names.indexOf(name);
            if (index >= 0) return index;
            names.add(name);
            return names.size() - 1;
        });
        var captured = System.getProperty("vss.densityGround");
        if (captured != null) ground.overlay(Path.of(captured));
        assertEquals(8, names.size(), names::toString);
        var registry = JsonParser.parseString(Files.readString(capture.resolve("registries.json"))).getAsJsonObject();
        var noises = DensityBiomes.setup(harness, registry);
        var order = JsonParser.parseString(Files.readString(capture.resolve("vegetation-feature-order.json")))
                .getAsJsonArray().asList();
        var placed = new MappedRegistry<PlacedFeature>(Registries.PLACED_FEATURE, Lifecycle.stable());
        var biomes = new MappedRegistry<Biome>(Registries.BIOME, Lifecycle.stable());
        var holders = new ArrayList<Holder<Biome>>();
        var freeze = RealWorldReplay.freezeSettings().features().get(WEATHER.ordinal()).get(0);
        int last = -1;
        for (var name : names) {
            var keys = switch (name) {
                case TAIGA -> List.of(TREES);
                case SKY -> List.of(PINK, BLUE);
                case OUTSIDE -> List.<String>of();
                default -> DensityBiomes.keys(name);
            };
            var climate = registry.getAsJsonObject("biomes").getAsJsonObject(name);
            var generation = new BiomeGenerationSettings.PlainBuilder();
            for (var key : keys) {
                int index = order.indexOf(new JsonPrimitive(key));
                assertTrue(index >= 0, key);
                last = Math.max(last, index);
                if (!selectors.containsKey(key)) {
                    var feature = switch (key) {
                        case TREES -> ConfluenceTaigaReplay.selector(registry, true, nature);
                        case PINK, BLUE -> SkyrisReplayFeatures.placed(registry, key);
                        default -> DensityBiomes.placed(registry, key);
                    };
                    selectors.put(key, feature);
                    Registry.register(placed, ResourceLocation.parse(key), feature);
                }
                generation.addFeature(TREES_STEP, Holder.direct(selectors.get(key)));
                System.out.printf("DENSITY biome=%s selector=%s index=%d%n", name, key, index);
            }
            if (!name.equals(OUTSIDE) && RealWorldReplay.freezes(climate)) generation.addFeature(WEATHER, freeze);
            holders.add(biomes.register(ResourceKey.create(Registries.BIOME, ResourceLocation.parse(name)),
                    RealWorldReplay.climate(climate, generation.build()), RegistrationInfo.BUILT_IN));
        }

        // FeatureSorter reads this single ordered list. The inert slots preserve the original
        // random indices but never enter cacheBiomeHolder, the preview catalog or any biome filter.
        var sequence = new BiomeGenerationSettings.PlainBuilder();
        Holder<ConfiguredFeature<?, ?>> inert = Holder.direct(new ConfiguredFeature<>(Feature.NO_OP, NoneFeatureConfiguration.INSTANCE));
        for (int i = 0; i <= last; i++) {
            var key = order.get(i);
            var tree = key.isJsonPrimitive() ? selectors.get(key.getAsString()) : null;
            sequence.addFeature(TREES_STEP, Holder.direct(tree != null ? tree
                    : new PlacedFeature(inert, List.of(CountPlacement.of(0)))));
        }
        sequence.addFeature(WEATHER, freeze);
        var source = new FixedBiomeSource(Holder.direct(RealWorldReplay.climate(new JsonObject(), sequence.build())));
        var settings = TerrainPredictionFixtures.noise().generatorSettings();
        var generator = new NoiseBasedChunkGenerator(source, settings);
        var sorted = FeatureSorter.buildFeaturesPerStep(List.copyOf(source.possibleBiomes()),
                b -> generator.getBiomeGenerationSettings(b).features(), true).get(TREES_STEP.ordinal()).features();
        selectors.forEach((name, tree) -> assertSame(tree, sorted.get(order.indexOf(new JsonPrimitive(name))), name));
        var access = new RegistryAccess.ImmutableRegistryAccess(List.of(placed.freeze(), biomes.freeze(), noises));
        var random = RandomState.create(settings.value(), access.lookupOrThrow(Registries.NOISE), SEED);
        var profile = new DimensionProfile(Level.OVERWORLD.location(), SEED, -80, 1104, "noise", "minecraft:overworld", 1);
        return new ClientTerrainSampler(SEED, profile) {
            @Override List<String> cacheBiomes() { return names; }
            @Override Holder<Biome> cacheBiomeHolder(int index) { return holders.get(index); }
            @Override public ClientColumnSample sample(int x, int z) { return ground.at(x, z); }
            @Override public ClientColumnSample sampleSurface(int x, int z) { return ground.at(x, z); }
            @Override NoiseBasedChunkGenerator generatorContext() { return generator; }
            @Override RandomState randomStateContext() { return random; }
            @Override RegistryAccess decorationAccess() { return access; }
            @Override BiomeSource biomeSourceContext() { return source; }
            @Override Holder<Biome> noiseBiome(int x, int y, int z) {
                return holders.get(ground.at(x << 2, z << 2).biomeIndex());
            }
        };
    }

    private void replay(ClientTerrainSampler sampler, PredictionFarDecorations preview,
                        PredictionVegetation formal, int step, BufferedWriter out) throws Exception {
        int span = Math.min(1024, 64 * step), axis = span / step, stride = axis + 2;
        var columns = new Columns();
        var sources = new HashMap<Long,PredictionVegetationDisplayCache.Source>();
        for (int z = Math.floorDiv(Z, span) * span; z < Z + DEPTH; z += span) {
            for (int x = Math.floorDiv(X, span) * span; x < X + WIDTH; x += span) {
                var halo = new ClientColumnSample[stride * stride];
                for (int j = 0; j < stride; j++) for (int i = 0; i < stride; i++)
                    halo[j * stride + i] = ground.at(x + (i - 1) * step, z + (j - 1) * step);
                var display = RealWorldReplay.display(halo, axis);
                var base = PredictionVoxySource.build(RealWorldReplay.key(x, z, span), halo, stride, step,
                        sampler, PredictionVegetation.Tile.EMPTY, null, false);
                var anchors = step > 16 ? new PredictionPreviewGround(base, names, display) : null;
                PredictionVoxySource.Tile raw;
                if (formal == null) {
                    raw = preview.preview(base, display, null, true, k -> false, () -> true);
                } else {
                    var plants = formalTile(formal, sources, x, z, span);
                    raw = base.withVegetation(plants, null, true);
                    display = PredictionSnowCover.withWeather(display, raw, plants, null);
                }
                columns.add(PredictionSnowCover.preview(raw, display, sampler), anchors);
            }
        }
        columns.write(step, out);
    }

    // The whole capture exceeds the production LRU. Pin each source once, then merge the
    // same one-chunk border and the same verification bits as tileForRendering.
    private static PredictionVegetation.Tile formalTile(PredictionVegetation vegetation,
            Map<Long,PredictionVegetationDisplayCache.Source> pinned, int x, int z, int span) throws Exception {
        var sources = new ArrayList<PredictionVegetationDisplayCache.Source>();
        for (int cz = Math.max(z - 16, Z); cz < Math.min(z + span + 16, Z + DEPTH); cz += 16)
            for (int cx = Math.max(x - 16, X); cx < Math.min(x + span + 16, X + WIDTH); cx += 16) {
                int sx = cx >> 4, sz = cz >> 4;
                var k = PredictionVegetationDisplayCache.chunkKey(sx, sz);
                sources.add(pinned.computeIfAbsent(k, key ->
                        new PredictionVegetationDisplayCache.Source(key, vegetation.chunk(sx, sz))));
            }
        var plants = PredictionVegetationDisplayCache.merge(x, z, span, 1, true, sources, pos -> false);
        var weather = PredictionVegetation.Tile.class.getDeclaredMethod("withWeather",
                List.class, java.util.function.LongPredicate.class);
        weather.setAccessible(true);
        return (PredictionVegetation.Tile) weather.invoke(plants, sources, (java.util.function.LongPredicate) k -> false);
    }

    // Projection can split a stem across adjacent 4-block boxes. Test the actual pair
    // across box boundaries. Preview can also extend the same stem down to a lower cap.
    private static final class Stem {
        final int base;
        final Block[] logs = new Block[5];
        Stem(int base) { this.base = base; }
        void add(int bottom, int top, Block log) {
            for (int y = Math.max(bottom, base - 2); y < Math.min(top, base + 3); y++) logs[y - base + 2] = log;
        }
        Block trunk(boolean formal) {
            for (int i = 1; i <= 3; i++)
                if (logs[i] != null && logs[i] == logs[i + 1] && (!formal || logs[i - 1] != logs[i]))
                    return logs[i];
            return null;
        }
    }

    private final class Columns {
        final int[] leaves = new int[WIDTH * DEPTH], snow = new int[WIDTH * DEPTH];
        final Stem[] stems = new Stem[WIDTH * DEPTH], capped = new Stem[WIDTH * DEPTH];

        Columns() {
            Arrays.fill(leaves, NONE);
            Arrays.fill(snow, NONE);
        }

        void add(PredictionVoxySource.Tile tile, PredictionPreviewGround anchors) {
            for (var box : tile.features()) {
                var state = box.state();
                boolean log = state.is(BlockTags.LOGS), leaf = state.is(BlockTags.LEAVES);
                if (!log && !leaf && !state.is(Blocks.SNOW)) continue;
                int x0 = Math.max(X, tile.baseX() + box.minX()), x1 = Math.min(X + WIDTH, tile.baseX() + box.maxX());
                int z0 = Math.max(Z, tile.baseZ() + box.minZ()), z1 = Math.min(Z + DEPTH, tile.baseZ() + box.maxZ());
                for (int z = z0; z < z1; z++) for (int x = x0; x < x1; x++) {
                    int i = (z - Z) * WIDTH + x - X;
                    if (leaf) leaves[i] = Math.max(leaves[i], box.maxY() - 1);
                    else if (!log) snow[i] = Math.max(snow[i], box.maxY() - 1);
                    else {
                        if (stems[i] == null) {
                            int y = ground.at(x, z).surfaceY();
                            if (anchors != null) {
                                var cell = anchors.sample(x, z);
                                if (!cell.hasSurface()) continue;
                                y = cell.surfaceY();
                                // Only soil-tested templates remove a thin snow layer before interpolation.
                                if (BuiltInRegistries.BLOCK.byId(cell.topBlockIndex()) == Blocks.SNOW) {
                                    capped[i] = new Stem(anchors.anchorY(x, z, y));
                                    y--;
                                }
                                y = anchors.anchorY(x, z, y);
                            }
                            stems[i] = new Stem(y);
                        }
                        stems[i].add(box.minY(), box.maxY(), state.getBlock());
                        if (capped[i] != null) capped[i].add(box.minY(), box.maxY(), state.getBlock());
                    }
                }
            }
        }

        void write(int step, BufferedWriter out) throws IOException {
            int trunks = 0, crowns = 0, snowy = 0;
            int[] roots = new int[names.size()];
            for (int i = 0; i < leaves.length; i++) {
                var log = stems[i] == null ? null : stems[i].trunk(step == 1);
                if (log == null && capped[i] != null) log = capped[i].trunk(false);
                if (log == null && leaves[i] == NONE) continue;
                int x = X + i % WIDTH, z = Z + i / WIDTH;
                int layer = leaves[i] != NONE && snow[i] == leaves[i] + 1 ? snow[i] : NONE;
                out.write(x + "\t" + z + "\t" + step + "\t" + (log == null ? "-" : BuiltInRegistries.BLOCK.getKey(log))
                        + "\t" + leaves[i] + "\t" + layer + "\n");
                if (log != null) {
                    trunks++;
                    roots[ground.at(x, z).biomeIndex()]++;
                }
                if (leaves[i] != NONE) crowns++;
                if (layer != NONE) snowy++;
            }
            System.out.printf("DENSITY step=%d trunks=%d leafColumns=%d snowyLeafColumns=%d taiga=%d skyris=%d%n",
                    step, trunks, crowns, snowy, roots[0], roots[1]);
            assertTrue(roots[0] > 0 && roots[1] > 0 && snowy > 0, "Missing snowy biome coverage at step " + step);
        }
    }
}
