package dev.xantha.vss.client.prediction;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import dev.xantha.vss.networking.payloads.WorldgenProfileS2CPayload.DimensionProfile;
import dev.xantha.vss.testutil.TerrainPredictionFixtures;
import java.io.*;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.zip.GZIPInputStream;
import net.minecraft.core.*;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.*;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.levelgen.*;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

/** Paired replay of the tree selectors in the two S30 biomes with climate snow.
 *  Keep the same seeds, captured heights and feature indices on both classpaths. */
@EnabledIfSystemProperty(named="vss.soilCapture", matches=".+")
class PredictionSoilReplay {
    static final String TAIGA = "minecraft:taiga", SKY = "biomeswevegone:skyris_vale";
    static final String TREES = "minecraft:trees_taiga", PINK = "biomeswevegone:skyris_trees";
    static final String BLUE = "biomeswevegone:sparse_blue_spruce_trees";
    static final long SEED = 20261216;
    static final int X = -22512, Z = 6592, WIDTH = 544, DEPTH = 512;
    private final ClientColumnSample[] grid = new ClientColumnSample[WIDTH * DEPTH];
    private final ClientColumnSample outside = new ClientColumnSample(-80,-80,2,0,0,0,0,0,0,
            ClientColumnSample.FLAG_NO_SURFACE,0,0,0,Short.MIN_VALUE,Short.MIN_VALUE,Short.MIN_VALUE,Short.MIN_VALUE);

    ClientColumnSample at(int x, int z) {
        return x < X || z < Z || x >= X+WIDTH || z >= Z+DEPTH ? outside : grid[(z-Z)*WIDTH+x-X];
    }

    private static Holder<Biome> biome(PlacedFeature... trees) {
        var gen = new BiomeGenerationSettings.PlainBuilder();
        for (var tree : trees) gen.addFeature(GenerationStep.Decoration.VEGETAL_DECORATION, Holder.direct(tree));
        return Holder.direct(new Biome.BiomeBuilder().hasPrecipitation(true).temperature(.23F).downfall(.8F)
                .specialEffects(new BiomeSpecialEffects.Builder().fogColor(0).waterColor(0).waterFogColor(0).skyColor(0).build())
                .mobSpawnSettings(MobSpawnSettings.EMPTY).generationSettings(gen.build()).build());
    }

    private void read(Path capture) throws IOException {
        read(capture, (biome, flags) -> {
            int id = biome.equals(TAIGA) ? 0 : biome.equals(SKY) ? 1 : 2;
            if (id == 2 && (flags & ClientColumnSample.FLAG_SNOW) != 0)
                fail("Unrepresented snowy biome " + biome);
            return id;
        });
    }

    void read(Path capture, java.util.function.ToIntBiFunction<String,Integer> biomeIndex) throws IOException {
        var dirt = JsonParser.parseString(Files.readString(capture.resolve("block-tags.json")))
                .getAsJsonObject().getAsJsonArray("minecraft:dirt");
        try (var in = new BufferedReader(new InputStreamReader(new GZIPInputStream(
                Files.newInputStream(capture.resolve("area-columns.tsv.gz"))), StandardCharsets.UTF_8))) {
            in.readLine();
            for (String line; (line = in.readLine()) != null;) {
                var row = line.split("\t",9);
                int x = Integer.parseInt(row[0]), z = Integer.parseInt(row[1]);
                int flags = Integer.parseUnsignedInt(row[5],16);
                int id = biomeIndex.applyAsInt(row[6], flags);
                var top = BuiltInRegistries.BLOCK.getOptional(ResourceLocation.parse(row[7])).orElseGet(
                        () -> dirt.contains(new JsonPrimitive(row[7])) ? Blocks.DIRT : Blocks.STONE);
                grid[(z-Z)*WIDTH+x-X] = new ClientColumnSample(Integer.parseInt(row[2]),Integer.parseInt(row[3]),
                        id,BuiltInRegistries.BLOCK.getId(top),0,0,0,0,Integer.parseInt(row[4]),flags,0,
                        PredictionMaterialPalette.dirtIndex(),PredictionMaterialPalette.stoneIndex(),
                        Short.MIN_VALUE,Short.MIN_VALUE,Short.MIN_VALUE,Short.MIN_VALUE);
            }
        }
    }

    @Test void capturedSoil() throws Exception {
        ConfluencePineTest.loadPine(true);
        var capture = Path.of(System.getProperty("vss.soilCapture"));
        read(capture);
        var registry = JsonParser.parseString(Files.readString(capture.resolve("registries.json"))).getAsJsonObject();
        var order = JsonParser.parseString(Files.readString(capture.resolve("vegetation-feature-order.json"))).getAsJsonArray();
        var jar = Path.of(System.getProperty("vss.natureJar")).toUri().toURL();
        try (var loader = new URLClassLoader(new URL[]{jar},getClass().getClassLoader());
             var out = Files.newBufferedWriter(Path.of(System.getProperty("vss.soilOutput")))) {
            var trees = ConfluenceTaigaReplay.selector(registry,true,loader);
            var pink = SkyrisReplayFeatures.placed(registry,PINK);
            var blue = SkyrisReplayFeatures.placed(registry,BLUE);
            var features = List.of(trees,pink,blue);
            var indices = List.of(TREES,PINK,BLUE).stream().map(key -> order.asList().indexOf(new JsonPrimitive(key))).toList();
            assertEquals(List.of(185,394,395),indices);
            var biomes = List.of(biome(trees),biome(pink,blue),biome());
            var generator = new NoiseBasedChunkGenerator(new FixedBiomeSource(biomes.getFirst()),
                    TerrainPredictionFixtures.noise().generatorSettings());
            var profile = new DimensionProfile(Level.OVERWORLD.location(),SEED,-80,1104,"noise","minecraft:overworld",1);
            var sampler = new ClientTerrainSampler(SEED,profile) {
                @Override public ClientColumnSample sampleSurface(int x,int z) { return at(x,z); }
                @Override public ClientColumnSample sample(int x,int z) { return at(x,z); }
                @Override NoiseBasedChunkGenerator generatorContext() { return generator; }
                @Override Holder<Biome> noiseBiome(int x,int y,int z) { return biomes.get(at(x<<2,z<<2).biomeIndex()); }
            };
            var models = new PredictionTreeModels(RegistryAccess.EMPTY,generator);
            int trunks = 0;
            for (int z = Z; z < Z+DEPTH; z+=16) for (int x = X; x < X+WIDTH; x+=16) {
                var level = new PredictionDecorationLevel(sampler,sampler,RegistryAccess.EMPTY,x>>4,z>>4);
                var random = new WorldgenRandom(new XoroshiroRandomSource(0));
                long seed = random.setDecorationSeed(SEED,x,z);
                var origin = new BlockPos(x,-80,z);
                for (int j = 0; j < features.size(); j++) {
                    var feature = features.get(j);
                    random.setFeatureSeed(seed,indices.get(j),9);
                    boolean reuse = models.supports(feature);
                    level.useDisplayTerrain(reuse);
                    level.beginFeature();
                    if (j == 0 && ((x == -22096 && z == 6688) || (x == -22080 && z == 6704))) {
                        level.featureEvidence = new PredictionSnowDiagnostics.FeatureEvidence(
                                "S30 source=" + x + "," + z, 9, indices.get(j), feature, ResourceLocation.parse(TREES));
                        level.featureEvidence.model = reuse;
                    }
                    if (reuse) models.place(feature,level,random,origin);
                    else PredictionSurfaceFeatureAdapters.place(feature,level,generator,random,origin);
                    level.endFeature(true);
                }
                for (var entry : level.placed().entrySet()) {
                    var pos = entry.getKey();
                    var state = entry.getValue();
                    if (!state.is(net.minecraft.tags.BlockTags.LOGS)) continue;
                    if (Math.abs(pos.getY()-at(pos.getX(),pos.getZ()).surfaceY())>1) continue;
                    if (!state.is(level.getBlockState(pos.above()).getBlock()) || state.is(level.getBlockState(pos.below()).getBlock())) continue;
                    out.write(pos.getX()+"\t"+pos.getZ()+"\t"+BuiltInRegistries.BLOCK.getKey(state.getBlock())+"\n");
                    trunks++;
                }
            }
            System.out.println("SOIL replay trunks=" + trunks + " " + models.diagnostics());
            assertTrue(trunks > 0);
        }
    }
}
