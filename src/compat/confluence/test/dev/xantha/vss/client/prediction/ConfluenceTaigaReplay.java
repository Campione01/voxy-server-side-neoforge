package dev.xantha.vss.client.prediction;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import com.mojang.serialization.JsonOps;
import com.mojang.serialization.Lifecycle;
import dev.xantha.vss.networking.payloads.WorldgenProfileS2CPayload.DimensionProfile;
import dev.xantha.vss.testutil.TerrainPredictionFixtures;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import net.minecraft.world.level.block.Blocks;
import java.util.BitSet;
import java.util.List;
import java.util.zip.GZIPInputStream;
import net.minecraft.core.*;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.*;
import net.minecraft.world.level.levelgen.GenerationStep;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.feature.ConfiguredFeature;
import net.minecraft.world.level.levelgen.feature.Feature;
import net.minecraft.world.level.levelgen.feature.WeightedPlacedFeature;
import net.minecraft.world.level.levelgen.feature.configurations.RandomFeatureConfiguration;
import net.minecraft.world.level.levelgen.placement.CountPlacement;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;
import net.minecraft.world.level.levelgen.placement.PlacementModifier;
import org.junit.jupiter.api.Test;

/** Isolate the taiga selector on the same captured ground before and after weaving the pine. */
@org.junit.jupiter.api.condition.EnabledIfSystemProperty(named="vss.s28Capture",matches=".+")
class ConfluenceTaigaReplay {
    private static final String TREES = "minecraft:trees_taiga";
    private static final long SEED = 20261216;
    static final int X0 = -22190, Z0 = 6600, X1 = -21970, Z1 = 6770;
    private static final int N = (X1 - X0) * (Z1 - Z0);
    static final int CX0 = (X0 >> 4) - 1, CZ0 = (Z0 >> 4) - 1;
    static final int CX1 = ((X1 - 1) >> 4) + 1, CZ1 = ((Z1 - 1) >> 4) + 1;

    @Test void replayHill() throws Exception {
        var capture = Path.of(System.getProperty("vss.s28Capture"));
        boolean before = Boolean.getBoolean("vss.hillBaseline");
        ConfluencePineTest.loadPine(!before);
        var manifest = JsonParser.parseString(Files.readString(capture.resolve("manifest.json"))).getAsJsonObject();
        assertEquals(SEED, manifest.get("seed").getAsLong());
        var order = JsonParser.parseString(Files.readString(capture.resolve("vegetation-feature-order.json"))).getAsJsonArray();
        int index = order.asList().indexOf(new JsonPrimitive(TREES));
        var ground = new Ground(capture);
        JsonObject registries;
        try (var reader = Files.newBufferedReader(capture.resolve("registries.json"))) {
            registries = JsonParser.parseReader(reader).getAsJsonObject();
        }
        if (index == 191 || System.getProperty("vss.natureJar") != null) {
            assertEquals(191, index);
            assertEquals(-22082, manifest.get("originX").getAsInt());
            assertEquals(6688, manifest.get("originZ").getAsInt());
            assertEquals(145, ground.at(-22085, 6703).surfaceY());
            System.out.printf("S29 H seed=%d columns=%d trees_taigaIndex=%d sourceChunks=%d/%d snowFlags=%d%n",
                    SEED, N, index, ground.chunks, (CX1-CX0+1)*(CZ1-CZ0+1), ground.snow);
            var jar = Path.of(System.getProperty("vss.natureJar")).toUri().toURL();
            try (var loader = new URLClassLoader(new URL[]{jar}, getClass().getClassLoader())) {
                var trees = selector(registries, !before, loader);
                ConfluenceTaigaS29.run(before, trees, sampler(trees, index, ground), ground);
            }
            return;
        }
        // Preserve the S28 truth-comparison fixture, which predates the external placers.
        assertEquals(187, index);
        var mask = Path.of(System.getProperty("vss.hillTruth"));
        if (before) reduceTruth(capture.getParent().getParent().getParent().resolve("inputs/region"), mask);
        byte[] truth = Files.readAllBytes(mask);
        System.out.printf("H seed=%d columns=%d truthLeafTops=%d trees_taigaIndex=%d sourceChunks=%d/%d "
                        + "snowFlags=%d proxies=larch/fir:spruce-foliage%n",
                SEED, N, BitSet.valueOf(truth).get(0,N).cardinality(), index, ground.chunks, (CX1-CX0+1)*(CZ1-CZ0+1), ground.snow);
        if (before) capturedTops(capture,ground).report("S28-raw",BitSet.valueOf(truth).get(0,N));
        // The baseline worker uses the pre-change plugin and tree models.
        replay(before, selector(registries, !before, null), index, ground, BitSet.valueOf(truth));
    }

    private static PlacedFeature selector(JsonObject registries, boolean woven, ClassLoader nature) throws Exception {
        var placed = registries.getAsJsonObject("placed_features");
        var configured = registries.getAsJsonObject("configured_features");
        var outer = placed.getAsJsonObject(TREES);
        var selector = configured.getAsJsonObject(outer.get("feature").getAsString());
        assertEquals("minecraft:random_selector", selector.get("type").getAsString());
        var config = selector.getAsJsonObject("config");
        var choices = config.getAsJsonArray("features");
        assertEquals(List.of("minecraft:pine_checked", "natures_spirit:small_larch_checked", "natures_spirit:fir_checked"),
                choices.asList().stream().map(v -> v.getAsJsonObject().get("feature").getAsString()).toList());
        assertEquals("minecraft:spruce_checked", config.get("default").getAsString());
        var weighted = new ArrayList<WeightedPlacedFeature>();
        for (var entry : choices) {
            var choice = entry.getAsJsonObject();
            var checked = placed.getAsJsonObject(choice.get("feature").getAsString()).deepCopy();
            var id = checked.get("feature").getAsString();
            ConfiguredFeature<?, ?> tree;
            if (weighted.isEmpty()) {
                assertEquals("confluence:pine_tree", id);
                var pine = configured.getAsJsonObject(id).getAsJsonObject("config");
                assertEquals(14, pine.get("height").getAsInt());
                assertEquals(10, pine.get("height_more").getAsInt());
                tree = ConfluencePineTest.pine(woven);
            } else if (nature != null) {
                tree = ConfluenceTaigaS29.natureTree(nature, id, configured.getAsJsonObject(id), checked);
            } else {
                // The two external foliage placers and their blocks are unavailable here. Keep their
                // captured trunk, size and foliage parameters, substituting spruce geometry and states.
                var proxy = configured.getAsJsonObject(id).deepCopy();
                var shape = proxy.getAsJsonObject("config");
                shape.getAsJsonObject("foliage_placer").addProperty("type", "minecraft:spruce_foliage_placer");
                shape.getAsJsonObject("foliage_provider").getAsJsonObject("state").addProperty("Name", "minecraft:spruce_leaves");
                shape.getAsJsonObject("trunk_provider").getAsJsonObject("state").addProperty("Name", "minecraft:spruce_log");
                checked.getAsJsonArray("placement").get(0).getAsJsonObject().getAsJsonObject("predicate")
                        .getAsJsonObject("state").addProperty("Name", "minecraft:spruce_sapling");
                tree = ConfiguredFeature.DIRECT_CODEC.parse(JsonOps.INSTANCE, proxy).getOrThrow();
            }
            weighted.add(new WeightedPlacedFeature(Holder.direct(place(checked, tree)), choice.get("chance").getAsFloat()));
        }
        var fallback = placed.getAsJsonObject(config.get("default").getAsString());
        var spruce = ConfiguredFeature.DIRECT_CODEC.parse(JsonOps.INSTANCE,
                configured.get(fallback.get("feature").getAsString())).getOrThrow();
        return place(outer, new ConfiguredFeature<>(Feature.RANDOM_SELECTOR,
                new RandomFeatureConfiguration(weighted, Holder.direct(place(fallback, spruce)))));
    }

    private static PlacedFeature place(JsonObject entry, ConfiguredFeature<?, ?> tree) {
        var placement = new ArrayList<PlacementModifier>();
        for (var modifier : entry.getAsJsonArray("placement"))
            placement.add(PlacementModifier.CODEC.parse(JsonOps.INSTANCE, modifier).getOrThrow());
        return new PlacedFeature(Holder.direct(tree), placement);
    }

    private static ClientTerrainSampler sampler(PlacedFeature trees, int index, Ground ground) {
        var step = GenerationStep.Decoration.VEGETAL_DECORATION;
        var generation = new BiomeGenerationSettings.PlainBuilder();
        // Zero-count entries preserve the global decoration seed index without generating other features.
        for (int i = 0; i < index; i++)
            generation.addFeature(step, Holder.direct(new PlacedFeature(trees.feature(), List.of(CountPlacement.of(0)))));
        generation.addFeature(step, Holder.direct(trees));
        generation.addFeature(GenerationStep.Decoration.TOP_LAYER_MODIFICATION,
                RealWorldReplay.freezeSettings().features().get(GenerationStep.Decoration.TOP_LAYER_MODIFICATION.ordinal()).get(0));
        var taiga = Holder.direct(new Biome.BiomeBuilder().hasPrecipitation(true).temperature(.23F).downfall(.8F)
                .specialEffects(new BiomeSpecialEffects.Builder().fogColor(0).waterColor(0).waterFogColor(0).skyColor(0).build())
                .mobSpawnSettings(MobSpawnSettings.EMPTY).generationSettings(generation.build()).build());
        var source = new FixedBiomeSource(taiga);
        var settings = TerrainPredictionFixtures.noise().generatorSettings();
        var generator = new NoiseBasedChunkGenerator(source, settings);
        var access = TerrainPredictionFixtures.access();
        var random = RandomState.create(settings.value(), access.lookupOrThrow(Registries.NOISE), SEED);
        var outside = access.registryOrThrow(Registries.BIOME).getHolderOrThrow(Biomes.PLAINS);
        var placed = new MappedRegistry<PlacedFeature>(Registries.PLACED_FEATURE, Lifecycle.stable());
        Registry.register(placed, ResourceLocation.parse(TREES), trees);
        var decoration = new RegistryAccess.ImmutableRegistryAccess(List.of(placed.freeze()));
        var profile = new DimensionProfile(Level.OVERWORLD.location(), SEED, -80, 1104, "noise", "minecraft:overworld", 1);
        return new ClientTerrainSampler(SEED, profile) {
            @Override List<String> cacheBiomes() { return List.of("minecraft:taiga","minecraft:plains"); }
            // Outside H, do not import unrelated vanilla plains decoration rules into the catalog.
            @Override Holder<Biome> cacheBiomeHolder(int i) { return i == 0 ? taiga : null; }
            @Override public ClientColumnSample sample(int x, int z) { return ground.at(x, z); }
            @Override public ClientColumnSample sampleSurface(int x, int z) { return ground.at(x, z); }
            @Override NoiseBasedChunkGenerator generatorContext() { return generator; }
            @Override RandomState randomStateContext() { return random; }
            @Override BiomeSource biomeSourceContext() { return source; }
            @Override RegistryAccess decorationAccess() { return decoration; }
            @Override Holder<Biome> noiseBiome(int x, int y, int z) {
                // Only surface biome IDs are captured. Non-taiga halo cells exclude the selector.
                return ground.at(x << 2, z << 2).biomeIndex() == 0 ? taiga : outside;
            }
        };
    }

    private static final int[] STEPS = {1,2,4,8};

    private static void replay(boolean before, PlacedFeature trees, int index, Ground ground, BitSet truth) {
        var sampler = sampler(trees,index,ground);
        var vegetation = new PredictionVegetation(sampler,null,true);
        int special = 0;
        for (int cz = CZ0; cz <= CZ1; cz++) for (int cx = CX0; cx <= CX1; cx++) {
            if (!ground.captured(cx, cz)) continue;
            var blocks = vegetation.chunk(cx,cz);
            for (var state : blocks.values()) if (state.is(Blocks.CHERRY_LEAVES)) special++;
        }
        var stats = vegetation.performanceSnapshot();
        String label = before ? "0bd0086" : "c20";
        System.out.printf("H %s generatedChunks=%s unsupportedFeatures=%s failedFeatures=%s specialLeaves=%d featureFailureDetails=%s%n",
                label, stats.get("generatedChunks"), stats.get("unsupportedFeatures"), stats.get("failedFeatures"),
                special, stats.get("featureFailureDetails"));
        System.out.println("H " + label + " " + vegetation.diagnostics());
        assertEquals((long)ground.chunks,stats.get("generatedChunks"));

        try (var source = new PredictionVoxySource()) {
            source.window(-22185.5,5823.5,32768);
            for (int z = Z0 & -64; z < Z1; z+=64) for (int x = X0 & -64; x < X1; x+=64) {
                var halo = new ClientColumnSample[66*66];
                for (int j=0; j<66; j++) for (int i=0; i<66; i++) halo[j*66+i]=ground.at(x+i-1,z+j-1);
                var plants = vegetation.cachedDisplayForRendering(x,z,64,1,k -> false);
                var tile = PredictionVoxySource.build(RealWorldReplay.key(x,z,64),halo,66,1,sampler,plants,null,true);
                var samples = PredictionSnowCover.withWeather(RealWorldReplay.display(halo,64),tile,plants,null);
                source.put(PredictionSnowCover.preview(tile,samples,sampler));
            }
            for (int k=0; k<STEPS.length; k++) {
                int step=STEPS[k];
                var sample = sampleLeaves(source,step);
                var expected = truth.get(k*N,(k+1)*N);
                var hits = (BitSet) sample.clone();
                hits.and(expected);
                int n = (Math.floorDiv(X1-1,step)-Math.floorDiv(X0-1,step))
                        * (Math.floorDiv(Z1-1,step)-Math.floorDiv(Z0-1,step));
                int tp=hits.cardinality(), fp=sample.cardinality()-tp, fn=expected.cardinality()-tp;
                System.out.printf("H %s step=%d truth=%d leafTops=%d agreement=%d/%d TP=%d FP=%d FN=%d TN=%d%n",
                        label,step,expected.cardinality(),sample.cardinality(),n-fp-fn,n,tp,fp,fn,n-tp-fp-fn);
            }
        }
        assertEquals(before ? 1 : 0,stats.get("unsupportedFeatures"));
        assertEquals(before,(long)stats.get("failedFeatures") > 0);
        assertEquals(!before,special > 0);
    }

    private static BitSet sampleLeaves(PredictionVoxySource source,int step) {
        var lod = RealWorldReplay.read(source,step);
        var result = new BitSet(N);
        for (int z=Z0; z<Z1; z++) for (int x=X0; x<X1; x++) {
            if (x%step != 0 || z%step != 0) continue;
            int i=lod.index(x,z);
            assertNotEquals(Integer.MIN_VALUE,lod.top()[i]);
            if (RealWorldReplay.isLeaf(lod.cls()[i])) result.set(cell(x,z));
        }
        return result;
    }

    private static void reduceTruth(Path regions,Path mask) throws IOException {
        // Both workers compare against one reduction of the very same region blocks.
        var world = new RealWorldReplay.World(X0 & -256,Z0 & -256,512,512);
        for (int z=Z0>>9; z<=(Z1-1)>>9; z++) for (int x=X0>>9; x<=(X1-1)>>9; x++)
            RealWorldReplay.World.readRegion(regions.resolve("r."+x+"."+z+".mca"),x,z,world);
        var truth = new BitSet();
        try (var source = new PredictionVoxySource()) {
            source.window(-22185.5,5823.5,32768);
            for (int z=Z0 & -256; z<Z1; z+=256) for (int x=X0 & -256; x<X1; x+=256)
                source.put(RealWorldReplay.truthTile(world,x,z));
            for (int k=0; k<STEPS.length; k++) {
                var sample = sampleLeaves(source,STEPS[k]);
                for (int i=sample.nextSetBit(0); i>=0; i=sample.nextSetBit(i+1)) truth.set(k*N+i);
            }
        }
        Files.write(mask,truth.toByteArray());
    }

    static final class Ground {
        private static final int WIDTH = (CX1 - CX0 + 1) * 16;
        private final ClientColumnSample[] cells = new ClientColumnSample[WIDTH * (CZ1 - CZ0 + 1) * 16];
        private final ClientColumnSample missing = new ClientColumnSample(-80, -80, 1, 0, 0, 0, 0, 0, 0,
                ClientColumnSample.FLAG_NO_SURFACE, 0, 0, 0, Short.MIN_VALUE, Short.MIN_VALUE, Short.MIN_VALUE, Short.MIN_VALUE);
        int chunks, snow;

        Ground(Path capture) throws IOException {
            try (var reader = gzip(capture.resolve("area-columns.tsv.gz"))) {
                assertTrue(reader.readLine().startsWith("x\tz\tsurfaceY\tfluidY\tfluid\tflags\tbiome\ttopBlock\tunderBlock\tdeepBlock\t"));
                for (String line; (line = reader.readLine()) != null;) {
                    var row = line.split("\t", 11);
                    int x = Integer.parseInt(row[0]), z = Integer.parseInt(row[1]);
                    if (!source(x >> 4, z >> 4)) continue;
                    var sample = new ClientColumnSample(Integer.parseInt(row[2]), Integer.parseInt(row[3]),
                            row[6].equals("minecraft:taiga") ? 0 : 1, block(row[7]), 0, 0, 0, 0, Integer.parseInt(row[4]),
                            Integer.parseUnsignedInt(row[5], 16), 0, block(row[8]), block(row[9]),
                            Short.MIN_VALUE, Short.MIN_VALUE, Short.MIN_VALUE, Short.MIN_VALUE);
                    cells[offset(x, z)] = sample;
                    if (hill(x, z) && sample.snow()) snow++;
                }
            }
            for (int z = Z0; z < Z1; z++) for (int x = X0; x < X1; x++)
                assertEquals(0, at(x, z).biomeIndex(), "H must be fully sampled taiga");
            for (int cz = CZ0; cz <= CZ1; cz++) for (int cx = CX0; cx <= CX1; cx++)
                if (captured(cx, cz)) chunks++;
        }

        private static int block(String id) {
            return BuiltInRegistries.BLOCK.getId(BuiltInRegistries.BLOCK.getOptional(ResourceLocation.parse(id)).orElseThrow());
        }

        // Both captures end at x=-21968 and start at z=6592. Never synthesize source trees outside them.
        boolean captured(int cx, int cz) { return source(cx, cz) && at(cx << 4, cz << 4) != missing; }
        private static boolean source(int cx, int cz) { return cx >= CX0 && cx <= CX1 && cz >= CZ0 && cz <= CZ1; }
        private static int offset(int x, int z) { return (z - CZ0 * 16) * WIDTH + x - CX0 * 16; }
        ClientColumnSample at(int x, int z) {
            var sample = source(x >> 4, z >> 4) ? cells[offset(x, z)] : null;
            return sample == null ? missing : sample;
        }
    }

    static boolean hill(int x, int z) { return x >= X0 && x < X1 && z >= Z0 && z < Z1; }
    private static int cell(int x, int z) { return (z - Z0) * (X1 - X0) + x - X0; }

    private static final class Tops {
        private final Ground ground;
        private final int[] heights = new int[N];
        private final BitSet leaves = new BitSet(N), canopy = new BitSet(N);
        Tops(Ground ground) { this.ground = ground; }
        void add(int x, int y, int z, boolean leaf) {
            if (!hill(x, z) || y < ground.at(x, z).surfaceY()) return;
            int i = cell(x, z);
            if (leaf) canopy.set(i);
            if (y >= heights[i]) {
                heights[i] = y;
                leaves.set(i, leaf);
            }
        }
        void report(String label, BitSet truth) {
            var matches = (BitSet) leaves.clone();
            matches.and(truth);
            int tp = matches.cardinality(), fp = leaves.cardinality() - tp, fn = truth.cardinality() - tp;
            System.out.printf("H %s leafTops=%d canopyColumns=%d leafAgreement=%d/%d TP=%d FP=%d FN=%d TN=%d%n",
                    label, leaves.cardinality(), canopy.cardinality(), N - fp - fn, N, tp, fp, fn, N - tp - fp - fn);
        }
    }

    private static Tops capturedTops(Path capture, Ground ground) throws IOException {
        var tops = new Tops(ground);
        int chunks = 0;
        try (var reader = gzip(capture.resolve("area-vegetation.jsonl.gz"))) {
            for (String line; (line = reader.readLine()) != null;) {
                var chunk = JsonParser.parseString(line).getAsJsonObject();
                if (!ground.captured(chunk.get("chunkX").getAsInt(), chunk.get("chunkZ").getAsInt())) continue;
                assertFalse(chunk.has("failure"));
                chunks++;
                for (var block : chunk.getAsJsonArray("blocks")) {
                    var row = block.getAsJsonArray();
                    int x = row.get(0).getAsInt(), z = row.get(2).getAsInt();
                    if (!hill(x, z)) continue;
                    String state = row.get(3).getAsString();
                    int start = state.indexOf("Name:\"") + 6;
                    String id = state.substring(start, state.indexOf('"', start));
                    if (!id.equals("minecraft:air") && !id.endsWith("_air"))
                        tops.add(x, row.get(1).getAsInt(), z, id.contains("leaves"));
                }
            }
        }
        assertEquals(ground.chunks, chunks);
        return tops;
    }

    private static BufferedReader gzip(Path path) throws IOException {
        return new BufferedReader(new InputStreamReader(new GZIPInputStream(Files.newInputStream(path)), StandardCharsets.UTF_8));
    }
}
