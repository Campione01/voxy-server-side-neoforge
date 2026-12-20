package dev.xantha.vss.client.prediction;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import dev.xantha.vss.networking.payloads.WorldgenProfileS2CPayload.DimensionProfile;
import dev.xantha.vss.testutil.TerrainPredictionFixtures;
import java.io.*;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.zip.CRC32;
import java.util.zip.GZIPInputStream;
import java.util.zip.InflaterInputStream;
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

    private final Map<String,Integer> materials = new HashMap<>();

    // A modded member of minecraft:dirt need not match either pine group. Use
    // rooted dirt in that case: saplings can grow there, but neither group accepts it.
    private void soilCarriers(JsonObject tags) {
        var pine = tags.getAsJsonArray(DensityBiomes.PINE_SOIL);
        for (var entry : tags.getAsJsonArray("minecraft:dirt")) {
            String name = entry.getAsString();
            if (name.startsWith("minecraft:")) continue;
            var carrier = Blocks.ROOTED_DIRT;
            if (pine.contains(entry)) {
                carrier = name.endsWith("_podzol") ? Blocks.PODZOL
                        : name.endsWith("_coarse_dirt") ? Blocks.COARSE_DIRT : Blocks.DIRT;
            } else if (DensityBiomes.PINE_GRASS.contains(name)) {
                carrier = Blocks.GRASS_BLOCK;
            }
            materials.put(name, BuiltInRegistries.BLOCK.getId(carrier));
        }
    }

    private int material(String name) {
        if (name.isEmpty()) return ClientColumnSample.NO_BLOCK;
        return materials.computeIfAbsent(name, id -> BuiltInRegistries.BLOCK.getId(
                BuiltInRegistries.BLOCK.getOptional(ResourceLocation.parse(id)).orElse(Blocks.STONE)));
    }

    void read(Path capture, java.util.function.ToIntBiFunction<String,Integer> biomeIndex) throws IOException {
        soilCarriers(JsonParser.parseString(Files.readString(capture.resolve("block-tags.json"))).getAsJsonObject());
        try (var in = new BufferedReader(new InputStreamReader(new GZIPInputStream(
                Files.newInputStream(capture.resolve("area-columns.tsv.gz"))), StandardCharsets.UTF_8))) {
            in.readLine();
            for (String line; (line = in.readLine()) != null;) {
                var row = line.split("\t",11);
                int x = Integer.parseInt(row[0]), z = Integer.parseInt(row[1]);
                int flags = Integer.parseUnsignedInt(row[5],16);
                int id = biomeIndex.applyAsInt(row[6], flags);
                grid[(z-Z)*WIDTH+x-X] = new ClientColumnSample(Integer.parseInt(row[2]),Integer.parseInt(row[3]),
                        id,material(row[7]),0,0,0,0,Integer.parseInt(row[4]),flags,0,
                        material(row[8]),material(row[9]),
                        Short.MIN_VALUE,Short.MIN_VALUE,Short.MIN_VALUE,Short.MIN_VALUE);
            }
        }
    }

    // area-columns describes predicted terrain. Use only the materials of exact
    // walked columns; keep the paired height, biome, fluid and climate references.
    // The production region owner opens writable channels, so read the fixture
    // index directly and delegate the column format to the production decoder.
    void overlay(Path directory) throws IOException {
        var world = JsonParser.parseString(Files.readString(directory.resolveSibling("world.json"))).getAsJsonObject();
        assertEquals(SEED, world.get("seed").getAsLong());
        assertEquals("minecraft:overworld", world.get("dimension").getAsString());
        long fingerprint = world.get("fingerprint").getAsLong();
        int used = 0;
        for (int rz = Z >> 9; rz <= (Z + DEPTH - 1) >> 9; rz++) {
            for (int rx = X >> 9; rx <= (X + WIDTH - 1) >> 9; rx++) {
                Path file = directory.resolve(rx + "_" + rz + ".vpr");
                if (Files.notExists(file)) continue;
                try (var region = new RandomAccessFile(file.toFile(), "r")) {
                    assertEquals(0x56535052, region.readInt());
                    assertEquals(1, region.readInt());
                    assertEquals(PredictionRegionStorage.SLOTS, region.readInt());
                    assertEquals(PredictionRegionStorage.ENTRY_BYTES, region.readInt());
                    byte[] entry = new byte[PredictionRegionStorage.ENTRY_BYTES];
                    var index = ByteBuffer.wrap(entry);
                    for (int slot = 0; slot < PredictionRegionStorage.SLOTS; slot++) {
                        int cx = rx * 32 + (slot & 31), cz = rz * 32 + (slot >> 5);
                        if (cx * 16 < X || cx * 16 >= X + WIDTH || cz * 16 < Z || cz * 16 >= Z + DEPTH) continue;
                        region.seek(PredictionRegionStorage.HEADER_BYTES + (long) slot * entry.length);
                        region.readFully(entry);
                        if (index.getInt(4) == 0) continue;
                        var crc = new CRC32();
                        crc.update(entry, 0, entry.length - 4);
                        assertEquals((int) crc.getValue(), index.getInt(entry.length - 4));
                        assertEquals(slot + 1, index.getInt(0));
                        if (index.getInt(4) == 2) continue;
                        assertEquals(1, index.getInt(4));
                        int size = index.getInt(16);
                        assertTrue(size > 0 && size <= PredictionRegionStorage.MAX_RECORD_BYTES);
                        var bytes = new byte[size];
                        region.seek(index.getLong(8));
                        region.readFully(bytes);
                        try (var in = new DataInputStream(new BufferedInputStream(
                                new InflaterInputStream(new ByteArrayInputStream(bytes))))) {
                            used += overlayChunk(in, fingerprint, cx, cz);
                            assertEquals(-1, in.read());
                        }
                    }
                }
            }
        }
        assertTrue(used > 0, "No exact captured ground in " + directory);
        System.out.printf("DENSITY captured materials=%d predicted=%d%n", used, grid.length - used);
    }

    private int overlayChunk(DataInputStream in, long fingerprint, int cx, int cz) throws IOException {
        assertEquals(0x56535044, in.readInt());
        assertEquals(6, in.readInt());
        assertEquals(fingerprint, in.readLong());
        assertEquals(3, in.readInt());
        assertEquals(cx, in.readInt());
        assertEquals(cz, in.readInt());
        assertEquals(0, in.readInt());
        assertTrue(in.readBoolean(), "Expected a capture leaf");
        assertEquals(256, in.readInt());
        assertTrue(in.readBoolean(), "Expected named palettes");
        int biomes = in.readInt();
        assertTrue(biomes > 0 && biomes <= 256);
        for (int i = 0; i < biomes; i++) in.readUTF();
        int count = in.readInt();
        assertTrue(count > 0 && count <= 65536);
        var blocks = new int[count];
        for (int i = 0; i < count; i++) blocks[i] = material(in.readUTF());
        int used = 0;
        for (int i = 0; i < 256; i++) {
            var exact = PredictionSampleStore.readSample(in, true, id -> id, id -> blocks[id]);
            if (!exact.captured() || !exact.hasSurface() || (exact.flags() & ClientColumnSample.FLAG_CAPTURE_MIP) != 0)
                continue;
            int index = (cz * 16 + (i >> 4) - Z) * WIDTH + cx * 16 + (i & 15) - X;
            var s = grid[index];
            grid[index] = new ClientColumnSample(s.surfaceY(), s.fluidY(), s.biomeIndex(), exact.topBlockIndex(),
                    s.structureIndex(), s.treeKind(), s.treeDensity(), s.treeHeight(), s.fluid(), s.flags(),
                    s.groundFeatureKind(), exact.underBlockIndex(), exact.deepBlockIndex(), s.surfaceBottom(),
                    s.lowerTop(), s.lowerBottom(), s.spanFloor(), s.volume());
            used++;
        }
        return used;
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
