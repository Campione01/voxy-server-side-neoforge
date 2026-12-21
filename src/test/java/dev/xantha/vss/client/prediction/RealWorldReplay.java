package dev.xantha.vss.client.prediction;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.xantha.vss.client.prediction.PredictionTileManager.PredictionTileKey;
import dev.xantha.vss.client.prediction.PredictionVoxySource.*;
import dev.xantha.vss.compat.VoxyPredictionBridge;
import dev.xantha.vss.networking.payloads.WorldgenProfileS2CPayload.DimensionProfile;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.io.*;
import java.lang.reflect.Constructor;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.function.BooleanSupplier;
import java.util.zip.*;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.nbt.*;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.*;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.GenerationStep;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.feature.ConfiguredFeature;
import net.minecraft.world.level.levelgen.feature.Feature;
import net.minecraft.world.level.levelgen.feature.configurations.NoneFeatureConfiguration;
import net.minecraft.world.level.levelgen.placement.BiomeFilter;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Offline replay of the VSS LOD composition on a captured world.
 *
 * <p>The RTF sampler and the modded feature graph run only inside the game. Two proxies stand in
 * for them: column samples carry the real ground height, top materials and biome from the region
 * files, with FLAG_SNOW decided as in ClientTerrainSampler.sampleDecodedSurface; the exact
 * placement is the real block set above the ground, with the freeze result marked as run for each
 * loaded chunk. Everything after that is the VSS code of the version on the test classpath:
 * terrain tiles, template previews, far completion, exact vegetation, weather verification, snow
 * display, multi-tile section composition and the Voxy reductions. The truth LOD is the real
 * block set passed through the same reductions.
 *
 * <p>Properties: replay.out, replay.region (directory of r.X.Z.mca), replay.version (label),
 * replay.bwg (BWG jar: templates, biome climate, leaf colours), optional replay.registries,
 * replay.capture (directory with capture-* folders), replay.renders, replay.render=false and
 * replay.stages (comma list). replay.liveWeather=true leaves suppressed freeze
 * and snow-free stamp inputs unverified. Default: legacy all-loaded-chunks control.
 * replay.formalFreeze=true runs the actual weather pass on snow-free region placements
 * for F and F0, measuring P1p/F/F0/settled in H and T at display steps 1, 2, 4 and 8.
 * Add replay.canopyMetrics=true for same-step crown hits and per-tile voxel residency.
 * With those metrics, replay.columnDeltas=true also exports mapped H/T voxel columns
 * for paired comparisons in columns-&lt;version&gt;.bin.gz.
 */
@EnabledIfSystemProperty(named = "replay.out", matches = ".+")
class RealWorldReplay {
    static final long SEED = 20261216L;
    // One lod-4 tile holds all three areas. Truth, exact and metric reads cover 3x3 x 256.
    static final int AX0 = -22528, AZ0 = 6144, ASPAN = 1024;
    static final int FX0 = -22528, FZ0 = 6400, FSPAN = 768;
    static final int MIN_Y = -64, TOP_Y = 320;
    record Area(String name, int x0, int z0, int x1, int z1) {
        boolean contains(int x, int z) { return x >= x0 && x < x1 && z >= z0 && z < z1; }
    }
    static final List<Area> AREAS = List.of(new Area("H", -22190, 6600, -21970, 6770),
            new Area("T", -22500, 6600, -22100, 7100), new Area("S", -22249, 6555, -22121, 6683));
    static final int[] STEPS = {1, 2, 4, 8, 16, 32, 64};

    // Mapper classes. Colours follow CanopyViewRenderer for the first six.
    static final int AIR = 0, PINK = 1, BLUE = 2, RED = 3, SNOW = 4, GRASS = 5, DARK = 6, LEAF = 7, WATER = 8, GROUND = 9;
    static final String[] CLASS_NAMES = {"air", "pink", "blue", "red", "snow", "grass", "dark", "leaf", "water", "ground"};
    // JUnit loads the class before the test method runs; the block constants below need the registries.
    static {
        dev.xantha.vss.testutil.TerrainPredictionFixtures.bootstrap();
        FarVanillaTags.bootstrap();
    }
    // Carriers for modded leaves: the carrier keeps vanilla leaf behaviour, its identity is the colour class.
    static final BlockState PINK_LEAVES = Blocks.CHERRY_LEAVES.defaultBlockState();
    static final BlockState BLUE_LEAVES = Blocks.AZALEA_LEAVES.defaultBlockState();
    static final BlockState RED_LEAVES = Blocks.ACACIA_LEAVES.defaultBlockState();
    static final BlockState OTHER_LEAVES = Blocks.SPRUCE_LEAVES.defaultBlockState();

    static int classify(BlockState s) {
        if (s == null || s.isAir()) return AIR;
        if (s.is(Blocks.CHERRY_LEAVES)) return PINK;
        if (s.is(Blocks.AZALEA_LEAVES) || s.is(Blocks.FLOWERING_AZALEA_LEAVES)) return BLUE;
        if (s.is(Blocks.ACACIA_LEAVES)) return RED;
        if (s.is(BlockTags.LEAVES)) return LEAF;
        if (s.is(Blocks.SNOW) || s.is(Blocks.SNOW_BLOCK) || s.is(Blocks.POWDER_SNOW)) return SNOW;
        if (s.is(Blocks.WATER) || s.is(Blocks.ICE) || s.is(Blocks.LAVA)) return WATER;
        if (s.is(Blocks.GRASS_BLOCK) || s.is(Blocks.SHORT_GRASS) || s.is(Blocks.FERN) || s.is(Blocks.MOSS_BLOCK)) return GRASS;
        if (s.is(BlockTags.LOGS)) return DARK;
        if (!s.blocksMotion()) return GRASS;
        return GROUND;
    }
    static final VoxyPredictionBridge.Mapper MAPPER = (state, biome) -> (long) classify(state) << 27;

    // ------------------------------------------------------------------ world input

    /** Real ground, top materials, biome and the non-terrain blocks above the ground. */
    static final class World {
        final int x0, z0, w, l;
        final int[] ground, top, under, fluidY, biome;
        final byte[] fluid;
        final boolean[] groundSnow;
        // Anvil stores a 4x4x4 biome palette per section, including empty sky.
        final it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<int[]> biomeSections =
                new it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<>();
        int quartBiome(int qx, int qy, int qz) {
            var section = biomeSections.get(BlockPos.asLong(qx >> 2, qy >> 2, qz >> 2));
            return section == null ? -1 : section[(qy & 3) << 4 | (qz & 3) << 2 | (qx & 3)];
        }
        final Map<Long, int[]> vegetation = new HashMap<>();
        final Map<Long, int[]> apron = new HashMap<>();
        final LongOpenHashSet loaded = new LongOpenHashSet();
        final List<String> biomes = new ArrayList<>();
        final Map<String, Integer> biomeIndex = new HashMap<>();
        final Map<String, Integer> unknown = new TreeMap<>();
        final List<BlockState> states = new ArrayList<>();
        final List<String> stateNames = new ArrayList<>();
        final Map<String, Integer> stateIndex = new HashMap<>();
        int chunks, missing;
        long vegetationBlocks;

        World(int x0, int z0, int w, int l) {
            this.x0 = x0; this.z0 = z0; this.w = w; this.l = l;
            int n = w * l;
            ground = new int[n]; Arrays.fill(ground, Integer.MIN_VALUE);
            top = new int[n]; under = new int[n]; fluidY = new int[n]; biome = new int[n];
            fluid = new byte[n]; groundSnow = new boolean[n];
            states.add(Blocks.AIR.defaultBlockState()); stateNames.add("minecraft:air"); stateIndex.put("air", 0);
        }
        boolean inside(int x, int z) { return x >= x0 && z >= z0 && x < x0 + w && z < z0 + l; }
        int at(int x, int z) { return (z - z0) * w + (x - x0); }
        boolean known(int x, int z) { return inside(x, z) && ground[at(x, z)] != Integer.MIN_VALUE; }
        BlockState state(int id) { return states.get(id); }
        static long chunk(int cx, int cz) { return ((long) cx << 32) | (cz & 0xffffffffL); }

        int biomeId(String name) {
            Integer known = biomeIndex.get(name);
            if (known != null) return known;
            biomes.add(name);
            biomeIndex.put(name, biomes.size() - 1);
            return biomes.size() - 1;
        }

        int stateId(CompoundTag tag) {
            String key = tag.toString();
            Integer known = stateIndex.get(key);
            if (known != null) return known;
            var state = carrier(tag);
            // All air variants share id 0, which every scan skips.
            if (state.isAir()) {
                stateIndex.put(key, 0);
                return 0;
            }
            states.add(state);
            stateNames.add(tag.getString("Name"));
            stateIndex.put(key, states.size() - 1);
            return states.size() - 1;
        }

        BlockState carrier(CompoundTag tag) {
            String name = tag.getString("Name");
            var id = ResourceLocation.tryParse(name);
            if (id == null) return Blocks.STONE.defaultBlockState();
            if (BuiltInRegistries.BLOCK.containsKey(id)) {
                var real = NbtUtils.readBlockState(BuiltInRegistries.BLOCK.asLookup(), tag);
                if (real.is(Blocks.AZALEA_LEAVES) || real.is(Blocks.FLOWERING_AZALEA_LEAVES) || real.is(Blocks.ACACIA_LEAVES))
                    return OTHER_LEAVES;
                return real;
            }
            String p = id.getPath();
            if (p.contains("leaves")) {
                if (p.equals("skyris_leaves") || p.equals("flowering_skyris_leaves") || p.contains("pink")) return PINK_LEAVES;
                if (p.startsWith("blue_")) return BLUE_LEAVES;
                if (p.startsWith("red_")) return RED_LEAVES;
                return OTHER_LEAVES;
            }
            if (p.endsWith("_log") || p.endsWith("_wood") || p.endsWith("_stem") || p.endsWith("_hyphae"))
                return Blocks.SPRUCE_LOG.defaultBlockState();
            if (p.contains("grass_block")) return Blocks.GRASS_BLOCK.defaultBlockState();
            if (p.contains("podzol")) return Blocks.PODZOL.defaultBlockState();
            if (p.contains("dirt") || p.contains("soil") || p.contains("peat") || p.endsWith("mud")) return Blocks.DIRT.defaultBlockState();
            if (p.contains("sand") && !p.contains("sandstone")) return Blocks.SAND.defaultBlockState();
            if (p.contains("gravel")) return Blocks.GRAVEL.defaultBlockState();
            if (p.matches(".*(flower|bush|grass|sapling|sprout|fern|shrub|sage|lily|tulip|rose|daisy|orchid|lilac|petal|vine|carpet"
                    + "|mushroom|clover|reed|cattail|weed|bloom|poppy|iris|peony|drop|bell|anemone|hydrangea|lavender|crocus|sedge"
                    + "|tall_|pile|bud|berry|torch|button|plate|sign|fence|wall|door|lantern|rail|root|moss|lichen|leaf).*"))
                return Blocks.SHORT_GRASS.defaultBlockState();
            unknown.merge(name, 1, Integer::sum);
            return Blocks.STONE.defaultBlockState();
        }

        static boolean terrain(BlockState s) {
            return !s.isAir() && s.getFluidState().isEmpty() && s.blocksMotion() && !s.is(BlockTags.LEAVES)
                    && !s.is(BlockTags.LOGS) && !s.is(Blocks.SNOW) && !s.is(Blocks.BEE_NEST)
                    && !s.is(Blocks.BROWN_MUSHROOM_BLOCK) && !s.is(Blocks.RED_MUSHROOM_BLOCK) && !s.is(Blocks.MUSHROOM_STEM);
        }

        static World load(Path regions, int x0, int z0, int w, int l) throws IOException {
            var world = new World(x0, z0, w, l);
            List<Path> files;
            try (var list = Files.list(regions)) {
                files = list.filter(RealWorldReplay::regionFile).sorted().toList();
            }
            for (Path file : files) {
                String[] parts = file.getFileName().toString().split("\\.");
                readRegion(file, Integer.parseInt(parts[1]), Integer.parseInt(parts[2]), world);
            }
            return world;
        }

        static void readRegion(Path file, int rx, int rz, World world) throws IOException {
            byte[] bytes = Files.readAllBytes(file);
            if (bytes.length < 8192) return;
            var buffer = java.nio.ByteBuffer.wrap(bytes);
            for (int i = 0; i < 1024; i++) {
                int location = buffer.getInt(i * 4);
                int offset = (location >>> 8) * 4096, sectors = location & 255;
                if (offset == 0 || sectors == 0 || offset + 5 > bytes.length) continue;
                int length = buffer.getInt(offset), type = bytes[offset + 4];
                if (length <= 1 || offset + 4 + length > bytes.length) { world.missing++; continue; }
                InputStream raw = new ByteArrayInputStream(bytes, offset + 5, length - 1);
                InputStream in = switch (type) {
                    case 1 -> new GZIPInputStream(raw);
                    case 2 -> new InflaterInputStream(raw);
                    case 3 -> raw;
                    default -> null;
                };
                if (in == null) { world.missing++; continue; }
                CompoundTag root;
                try (var data = new DataInputStream(new BufferedInputStream(in))) {
                    root = NbtIo.read(data, NbtAccounter.unlimitedHeap());
                }
                world.chunk(rx * 32 + (i & 31), rz * 32 + (i >> 5), root);
            }
        }

        static int[] unpack(long[] data, int bits, int count) {
            int[] out = new int[count];
            if (bits == 0 || data == null || data.length == 0) return out;
            int perLong = 64 / bits;
            long mask = (1L << bits) - 1;
            for (int i = 0; i < count; i++) {
                int word = i / perLong;
                if (word >= data.length) break;
                out[i] = (int) (data[word] >>> ((i % perLong) * bits) & mask);
            }
            return out;
        }

        void chunk(int cx, int cz, CompoundTag root) {
            String status = root.getString("Status");
            if (!status.isEmpty() && !status.equals("minecraft:full") && !status.equals("full")) return;
            int minSection = Integer.MAX_VALUE, maxSection = Integer.MIN_VALUE;
            Map<Integer, int[]> blocks = new HashMap<>();
            Map<Integer, int[]> biomesBySection = new HashMap<>();
            for (Tag item : root.getList("sections", Tag.TAG_COMPOUND)) {
                var section = (CompoundTag) item;
                int sy = section.getByte("Y");
                if (section.contains("block_states")) {
                    var states = section.getCompound("block_states");
                    var palette = states.getList("palette", Tag.TAG_COMPOUND);
                    int[] ids = new int[palette.size()];
                    boolean empty = true;
                    for (int p = 0; p < ids.length; p++) {
                        ids[p] = stateId(palette.getCompound(p));
                        if (ids[p] != 0) empty = false;
                    }
                    if (!empty) {
                        int bits = Math.max(4, 32 - Integer.numberOfLeadingZeros(ids.length - 1));
                        int[] index = ids.length == 1 ? new int[4096] : unpack(states.getLongArray("data"), bits, 4096);
                        int[] global = new int[4096];
                        for (int k = 0; k < 4096; k++) global[k] = ids[Math.min(index[k], ids.length - 1)];
                        blocks.put(sy, global);
                        minSection = Math.min(minSection, sy);
                        maxSection = Math.max(maxSection, sy);
                    }
                }
                if (section.contains("biomes")) {
                    var b = section.getCompound("biomes");
                    var palette = b.getList("palette", Tag.TAG_STRING);
                    int[] ids = new int[palette.size()];
                    for (int p = 0; p < ids.length; p++) ids[p] = biomeId(palette.getString(p));
                    int bits = ids.length <= 1 ? 0 : 32 - Integer.numberOfLeadingZeros(ids.length - 1);
                    int[] index = unpack(b.getLongArray("data"), bits, 64);
                    int[] global = new int[64];
                    for (int k = 0; k < 64; k++) global[k] = ids.length == 0 ? 0 : ids[Math.min(index[k], ids.length - 1)];
                    biomesBySection.put(sy, global);
                }
            }
            if (blocks.isEmpty()) return;
            chunks++;
            long key = chunk(cx, cz);
            boolean main = cx * 16 + 15 >= x0 && cx * 16 < x0 + w && cz * 16 + 15 >= z0 && cz * 16 < z0 + l;
            if (main) {
                loaded.add(key);
                biomesBySection.forEach((sy, grid) -> biomeSections.put(BlockPos.asLong(cx, sy, cz), grid));
            }
            var plants = main ? new IntArrayList() : null;
            for (int lz = 0; lz < 16; lz++) for (int lx = 0; lx < 16; lx++) {
                int x = cx * 16 + lx, z = cz * 16 + lz;
                boolean inMain = inside(x, z), corner = lx == 0 && lz == 0;
                if (!inMain && !corner) continue;
                int groundY = Integer.MIN_VALUE, topId = 0, underId = 0, fluidTop = Integer.MIN_VALUE, fluidKind = 0, highest = 0;
                scan:
                for (int sy = maxSection; sy >= minSection; sy--) {
                    int[] section = blocks.get(sy);
                    if (section == null) continue;
                    for (int ly = 15; ly >= 0; ly--) {
                        int id = section[(ly << 8) | (lz << 4) | lx];
                        if (id == 0) continue;
                        int y = sy * 16 + ly;
                        var s = states.get(id);
                        if (s.is(Blocks.WATER) || s.is(Blocks.LAVA)) {
                            if (fluidTop == Integer.MIN_VALUE) { fluidTop = y + 1; fluidKind = s.is(Blocks.LAVA) ? 2 : 1; }
                            continue;
                        }
                        if (terrain(s)) {
                            groundY = y + 1; topId = id;
                            underId = blockAt(blocks, y - 1, lx, lz);
                            break scan;
                        }
                        if (highest == 0) highest = id;
                        if (fluidTop == Integer.MIN_VALUE && plants != null && inMain) {
                            plants.add(x); plants.add(y); plants.add(z); plants.add(id);
                        }
                    }
                }
                if (groundY == Integer.MIN_VALUE) continue;
                int snowId = fluidTop == Integer.MIN_VALUE ? blockAt(blocks, groundY, lx, lz) : 0;
                boolean snowOnGround = snowId != 0 && states.get(snowId).is(Blocks.SNOW);
                int[] b = biomesBySection.get(Math.floorDiv(groundY - 1, 16));
                int biomeAt = b == null ? biomeId("minecraft:plains")
                        : b[((((groundY - 1) & 15) >> 2) << 4) | ((lz >> 2) << 2) | (lx >> 2)];
                if (inMain) {
                    int i = at(x, z);
                    ground[i] = groundY; top[i] = topId; under[i] = underId == 0 ? topId : underId;
                    fluid[i] = (byte) fluidKind; fluidY[i] = fluidKind == 0 ? groundY : fluidTop;
                    biome[i] = biomeAt; groundSnow[i] = snowOnGround;
                }
                if (corner) {
                    int cls = fluidKind != 0 ? WATER : snowOnGround ? SNOW : classify(states.get(topId));
                    int crown = highest == 0 ? AIR : classify(states.get(highest));
                    apron.put(key, new int[]{fluidKind != 0 ? fluidTop : groundY, cls, crown});
                }
            }
            if (plants != null && !plants.isEmpty()) {
                vegetation.put(key, plants.toIntArray());
                vegetationBlocks += plants.size() / 4;
            }
        }

        private static int blockAt(Map<Integer, int[]> blocks, int y, int lx, int lz) {
            int[] section = blocks.get(Math.floorDiv(y, 16));
            return section == null ? 0 : section[((y & 15) << 8) | (lz << 4) | lx];
        }

        /** Real non-terrain block at a position above the ground, or null. */
        BlockState blockAbove(int x, int y, int z) {
            int[] v = vegetation.get(chunk(x >> 4, z >> 4));
            if (v != null) for (int i = 0; i < v.length; i += 4)
                if (v[i] == x && v[i + 1] == y && v[i + 2] == z) return states.get(v[i + 3]);
            return null;
        }
        String nameAbove(int x, int y, int z) {
            int[] v = vegetation.get(chunk(x >> 4, z >> 4));
            if (v != null) for (int i = 0; i < v.length; i += 4)
                if (v[i] == x && v[i + 1] == y && v[i + 2] == z) return stateNames.get(v[i + 3]);
            return null;
        }
    }

    static boolean regionFile(Path p) { return p.getFileName().toString().matches("r\\.-?\\d+\\.-?\\d+\\.mca"); }

    // ------------------------------------------------------------------ biome climate

    /** Climate only; the snow decision then runs Minecraft's own Biome methods. */
    static Biome climate(JsonObject json) {
        return climate(json, BiomeGenerationSettings.EMPTY);
    }

    static Biome climate(JsonObject json, BiomeGenerationSettings generation) {
        float temperature = json.has("temperature") ? json.get("temperature").getAsFloat() : .8F;
        float downfall = json.has("downfall") ? json.get("downfall").getAsFloat() : .4F;
        boolean precipitation = !json.has("has_precipitation") || json.get("has_precipitation").getAsBoolean();
        var modifier = json.has("temperature_modifier") && json.get("temperature_modifier").getAsString().endsWith("frozen")
                ? Biome.TemperatureModifier.FROZEN : Biome.TemperatureModifier.NONE;
        return new Biome.BiomeBuilder().hasPrecipitation(precipitation).temperature(temperature).downfall(downfall)
                .temperatureAdjustment(modifier)
                .specialEffects(new BiomeSpecialEffects.Builder().fogColor(0).waterColor(0).waterFogColor(0).skyColor(0).build())
                .mobSpawnSettings(MobSpawnSettings.EMPTY).generationSettings(generation).build();
    }

    // Keep the captured biome filter and share the same placed feature across all participating biomes.
    static BiomeGenerationSettings freezeSettings() {
        var freeze = new PlacedFeature(Holder.direct(new ConfiguredFeature<>(
                Feature.FREEZE_TOP_LAYER, NoneFeatureConfiguration.INSTANCE)), List.of(BiomeFilter.biome()));
        var generation = new BiomeGenerationSettings.PlainBuilder();
        generation.addFeature(GenerationStep.Decoration.TOP_LAYER_MODIFICATION, Holder.direct(freeze));
        return generation.build();
    }

    static boolean freezes(JsonObject biome) {
        int step = GenerationStep.Decoration.TOP_LAYER_MODIFICATION.ordinal();
        var features = biome.getAsJsonArray("features");
        if (features == null || features.size() <= step) return false;
        for (var feature : features.get(step).getAsJsonArray())
            if (feature.isJsonPrimitive() && feature.getAsString().equals("minecraft:freeze_top_layer")) return true;
        return false;
    }

    static Biome[] climates(List<String> names, Path registries, Path bwg, boolean formalFreeze) throws IOException {
        JsonObject captured = null;
        if (registries != null && Files.isRegularFile(registries)) {
            var root = JsonParser.parseString(Files.readString(registries)).getAsJsonObject();
            for (String key : List.of("worldgen/biome", "minecraft:worldgen/biome", "biomes"))
                if (root.has(key) && root.get(key).isJsonObject()) captured = root.getAsJsonObject(key);
        }
        var result = new Biome[names.size()];
        var freeze = formalFreeze ? freezeSettings() : null;
        try (var zip = bwg == null ? null : new ZipFile(bwg.toFile())) {
            for (int i = 0; i < names.size(); i++) {
                var id = ResourceLocation.parse(names.get(i));
                JsonObject json = captured != null && captured.has(names.get(i)) && captured.get(names.get(i)).isJsonObject()
                        ? captured.getAsJsonObject(names.get(i)) : null;
                String path = "data/" + id.getNamespace() + "/worldgen/biome/" + id.getPath() + ".json";
                String source = json == null ? null : "registries";
                if (json == null && zip != null && zip.getEntry(path) != null) try (var in = zip.getInputStream(zip.getEntry(path))) {
                    json = JsonParser.parseString(new String(in.readAllBytes(), StandardCharsets.UTF_8)).getAsJsonObject();
                    source = "bwg";
                }
                if (json == null) try (var in = RealWorldReplay.class.getResourceAsStream("/" + path)) {
                    if (in != null) {
                        json = JsonParser.parseString(new String(in.readAllBytes(), StandardCharsets.UTF_8)).getAsJsonObject();
                        source = "classpath";
                    }
                }
                if (json == null) { json = new JsonObject(); source = "missing"; }
                result[i] = freeze != null && freezes(json) ? climate(json, freeze) : climate(json);
                System.out.printf(Locale.ROOT, "REPLAY climate %s source=%s temperature=%.3f precipitation=%s%n", names.get(i),
                        source, result[i].getBaseTemperature(), result[i].hasPrecipitation());
            }
        }
        return result;
    }

    // ------------------------------------------------------------------ sampler proxy

    static ClientColumnSample flat() {
        return new ClientColumnSample(64, 64, 0, BuiltInRegistries.BLOCK.getId(Blocks.GRASS_BLOCK), 0, 0, 0, 0, 0,
                ClientColumnSample.FLAG_SURFACE_ONLY, 0, BuiltInRegistries.BLOCK.getId(Blocks.DIRT),
                BuiltInRegistries.BLOCK.getId(Blocks.STONE), ClientColumnSample.NO_SPAN, ClientColumnSample.NO_SPAN,
                ClientColumnSample.NO_SPAN, ClientColumnSample.NO_SPAN);
    }

    /** Never null: positions outside the read regions reuse the nearest known column. */
    static ClientColumnSample sample(World world, Biome[] climates, int x, int z) {
        if (!world.known(x, z)) {
            int cx = Math.clamp(x, world.x0, world.x0 + world.w - 1), cz = Math.clamp(z, world.z0, world.z0 + world.l - 1);
            for (int r = 0; r < 48 && !world.known(cx, cz); r++) {
                cx += Integer.signum(world.x0 + world.w / 2 - cx);
                cz += Integer.signum(world.z0 + world.l / 2 - cz);
            }
            if (!world.known(cx, cz)) return flat();
            x = cx; z = cz;
        }
        int i = world.at(x, z);
        int surface = world.ground[i], kind = world.fluid[i], fluidY = world.fluidY[i];
        var biome = climates[world.biome[i]];
        // ClientTerrainSampler.sampleDecodedSurface: coldEnoughToSnow at the dry surface or the fluid top.
        boolean cold = kind == 1 ? biome.coldEnoughToSnow(new BlockPos(x, fluidY - 1, z))
                : kind == 0 && biome.coldEnoughToSnow(new BlockPos(x, surface, z));
        int flags = ClientColumnSample.FLAG_SURFACE_ONLY | (cold ? (kind == 1
                ? ClientColumnSample.FLAG_SNOW | ClientColumnSample.FLAG_ICE : ClientColumnSample.FLAG_SNOW) : 0);
        int top = BuiltInRegistries.BLOCK.getId(world.state(world.top[i]).getBlock());
        int under = BuiltInRegistries.BLOCK.getId(world.state(world.under[i]).getBlock());
        return new ClientColumnSample(surface, kind == 0 ? surface : fluidY, world.biome[i], top, 0, 0, 0, 0, kind, flags, 0,
                under, BuiltInRegistries.BLOCK.getId(Blocks.STONE), ClientColumnSample.NO_SPAN, ClientColumnSample.NO_SPAN,
                ClientColumnSample.NO_SPAN, ClientColumnSample.NO_SPAN);
    }

    static boolean snowAt(Biome[] climates, int index, BlockPos pos) {
        return index >= 0 && index < climates.length && climates[index].getPrecipitationAt(pos.immutable()) == Biome.Precipitation.SNOW;
    }

    static ClientTerrainSampler sampler(World world, Biome[] climates) {
        return sampler(world, climates, null);
    }

    static ClientTerrainSampler sampler(World world, Biome[] climates, JsonObject seasonTags) {
        var profile = new DimensionProfile(Level.OVERWORLD.location(), SEED, MIN_Y, TOP_Y - MIN_Y,
                "noise", "overworld", 1);
        var names = List.copyOf(world.biomes);
        var registry = new net.minecraft.core.MappedRegistry<Biome>(net.minecraft.core.registries.Registries.BIOME,
                com.mojang.serialization.Lifecycle.stable());
        var holders = new ArrayList<net.minecraft.core.Holder<Biome>>();
        for (int i = 0; i < names.size(); i++) {
            var key = net.minecraft.resources.ResourceKey.create(net.minecraft.core.registries.Registries.BIOME,
                    ResourceLocation.parse(names.get(i)));
            holders.add(registry.register(key, climates[i], net.minecraft.core.RegistrationInfo.BUILT_IN));
        }
        registry.freeze();
        if (seasonTags != null) {
            var tags = new HashMap<net.minecraft.tags.TagKey<Biome>, List<Holder<Biome>>>();
            for (var entry : seasonTags.entrySet()) {
                if (!entry.getKey().startsWith("eclipticseasons:rain")) continue;
                var members = new ArrayList<Holder<Biome>>();
                for (var value : entry.getValue().getAsJsonArray()) {
                    int idx = names.indexOf(value.getAsString());
                    if (idx >= 0) members.add(holders.get(idx));
                }
                tags.put(net.minecraft.tags.TagKey.create(Registries.BIOME, ResourceLocation.parse(entry.getKey())), members);
            }
            registry.bindTags(tags);
        }
        var source = new BiomeSource() {
            @Override protected com.mojang.serialization.MapCodec<? extends BiomeSource> codec() {
                throw new UnsupportedOperationException();
            }
            @Override protected java.util.stream.Stream<net.minecraft.core.Holder<Biome>> collectPossibleBiomes() {
                return holders.stream();
            }
            @Override public net.minecraft.core.Holder<Biome> getNoiseBiome(int x, int y, int z, Climate.Sampler ignored) {
                int i = world.quartBiome(x, y, z);
                return i < 0 ? null : holders.get(i);
            }
        };
        return new ClientTerrainSampler(SEED, profile) {
            @Override BiomeSource biomeSourceContext() { return source; }
            @Override net.minecraft.core.Holder<Biome> noiseBiome(int x, int y, int z) {
                return source.getNoiseBiome(x, y, z, null);
            }
            @Override List<String> cacheBiomes() { return names; }
            @Override net.minecraft.core.Holder<Biome> cacheBiomeHolder(int i) { return holders.get(i); }
            @Override boolean supportsFarDecorations() { return true; }
            @Override ClientColumnSample sampleDisplay(int x, int z) { return RealWorldReplay.sample(world, climates, x, z); }
        };
    }

    // ------------------------------------------------------------------ templates

    record TreeRule(String feature, String nbt, int trunk, BlockState leaves, double count) { }
    // BWG placed-feature counts with the pass factor used by CanopyViewRenderer.
    static final double PASS = 1.30517578125 / 1.5;
    static Map<String, List<TreeRule>> rules() {
        var map = new LinkedHashMap<String, List<TreeRule>>();
        map.put("biomeswevegone:skyris_vale", List.of(
                new TreeRule("skyris_trees", "skyris/skyris_canopy_1", 10, PINK_LEAVES, 1.5 * PASS),
                new TreeRule("sparse_blue_spruce_trees", "spruce/spruce_tree_canopy1", 9, BLUE_LEAVES, .4 * PASS)));
        map.put("biomeswevegone:maple_taiga", List.of(
                new TreeRule("maple_taiga_trees", "maple/maple_canopy1", 5, RED_LEAVES, 4.5 * PASS)));
        return map;
    }

    static PredictionFarDecorations service(ClientTerrainSampler sampler, World world, Path bwg,
                                            Map<String, Double> trunks, int[] palette) throws Exception {
        var model = new PredictionFarDecoration(sampler, true, 8);
        try (var zip = new ZipFile(bwg.toFile())) {
            palette[PINK] = CanopyViewRenderer.texture(zip, "skyris/leaves");
            palette[BLUE] = CanopyViewRenderer.texture(zip, "blue_spruce_leaves");
            palette[RED] = CanopyViewRenderer.texture(zip, "red_maple_leaves");
            var table = rules();
            var conifer = CanopyViewRenderer.tree(zip, "pine/pine_canopy1", 8, OTHER_LEAVES);
            for (int i = 0; i < world.biomes.size(); i++) {
                var list = new ArrayList<PredictionFarDecoration.Rule>();
                for (var rule : table.getOrDefault(world.biomes.get(i), List.of()))
                    list.add(CanopyViewRenderer.rule(rule.feature(), rule.count(),
                            CanopyViewRenderer.tree(zip, rule.nbt(), rule.trunk(), rule.leaves())));
                // Biomes without a calibrated rule use their measured trunk density with a green conifer.
                double density = trunks.getOrDefault(world.biomes.get(i), 0.0);
                if (list.isEmpty() && density > .05) list.add(CanopyViewRenderer.rule("replay_conifer_" + i, density, conifer));
                if (!list.isEmpty()) model.biomeRules.put(i, list);
            }
        }
        var service = new PredictionFarDecorations(sampler);
        var models = PredictionFarDecorations.class.getDeclaredField("models");
        models.setAccessible(true);
        models.set(service, model);
        return service;
    }

    /** Real trunk bases per 16x16 per biome over the replay footprint. */
    static Map<String, Double> trunkDensity(World world) {
        var trunks = new HashMap<String, Integer>();
        var columns = new HashMap<String, Integer>();
        for (int z = FZ0; z < FZ0 + FSPAN; z++) for (int x = FX0; x < FX0 + FSPAN; x++)
            if (world.known(x, z)) columns.merge(world.biomes.get(world.biome[world.at(x, z)]), 1, Integer::sum);
        for (int[] v : world.vegetation.values())
            for (int i = 0; i < v.length; i += 4) {
                int x = v[i], y = v[i + 1], z = v[i + 2];
                if (x < FX0 || z < FZ0 || x >= FX0 + FSPAN || z >= FZ0 + FSPAN || !world.known(x, z)) continue;
                if (y == world.ground[world.at(x, z)] && world.state(v[i + 3]).is(BlockTags.LOGS))
                    trunks.merge(world.biomes.get(world.biome[world.at(x, z)]), 1, Integer::sum);
            }
        var result = new TreeMap<String, Double>();
        columns.forEach((name, count) -> result.put(name, trunks.getOrDefault(name, 0) * 256.0 / count));
        return result;
    }

    // ------------------------------------------------------------------ tiles

    static ClientColumnSample[] halo(World world, Biome[] climates, int baseX, int baseZ, int axis, int step) {
        int grid = axis + 2;
        var samples = new ClientColumnSample[grid * grid];
        for (int j = 0; j < grid; j++) for (int i = 0; i < grid; i++)
            samples[j * grid + i] = sample(world, climates, baseX + (i - 1) * step, baseZ + (j - 1) * step);
        return samples;
    }
    static ClientColumnSample[] display(ClientColumnSample[] halo, int axis) {
        var display = new ClientColumnSample[(axis + 1) * (axis + 1)];
        for (int z = 0; z <= axis; z++) for (int x = 0; x <= axis; x++) display[z * (axis + 1) + x] = halo[(z + 1) * (axis + 2) + x + 1];
        return display;
    }
    static PredictionTileKey key(int baseX, int baseZ, int span) {
        return new PredictionTileKey(Level.OVERWORLD, Math.floorDiv(baseX, span), Math.floorDiv(baseZ, span),
                Integer.numberOfTrailingZeros(span / 64));
    }

    /** Off models the in-game stamp: all twelve captured stamp chunks carry no snow, even on cold samples. */
    static Map<BlockPos, BlockState> predicted(World world, int baseX, int baseZ, int span, boolean snow) {
        var blocks = placement(world, baseX, baseZ, span);
        if (!snow) blocks.values().removeIf(state -> state.is(Blocks.SNOW));
        return blocks;
    }

    static Map<BlockPos, BlockState> placement(World world, int baseX, int baseZ, int span) {
        var blocks = new HashMap<BlockPos, BlockState>();
        for (int cz = Math.floorDiv(baseZ, 16); cz < Math.floorDiv(baseZ + span, 16); cz++)
            for (int cx = Math.floorDiv(baseX, 16); cx < Math.floorDiv(baseX + span, 16); cx++) {
                int[] v = world.vegetation.get(World.chunk(cx, cz));
                if (v != null) for (int i = 0; i < v.length; i += 4)
                    blocks.put(new BlockPos(v[i], v[i + 1], v[i + 2]), world.state(v[i + 3]));
            }
        return blocks;
    }

    PredictionVegetation.Tile placementForReplay(int x, int z, int span, boolean far) throws Exception {
        // The replay has no freeze receipt for a stripped stamp. A far fallback
        // never executes freeze, even when replaying an otherwise complete world.
        boolean suppressed = liveWeather && (far || !placementSnow);
        var blocks = predicted(world, x, z, span, placementSnow && !suppressed);
        return suppressed ? PredictionVegetation.Tile.of(blocks, x, z, span, 1, 1)
                : verified(world, blocks, x, z, span);
    }

    /** Restore each source once. Keep the returned maps intact so the production display cache
     * alone decides which chunks completed freeze and which still need climate fallback. */
    @SuppressWarnings("unchecked")
    PredictionVegetation restoreFormalWeather() throws Exception {
        var lookup = VanillaRegistries.createLookup();
        var settings = lookup.lookupOrThrow(Registries.NOISE_SETTINGS).getOrThrow(NoiseGeneratorSettings.OVERWORLD);
        var source = sampler.biomeSourceContext();
        if (Boolean.getBoolean("replay.detachedSeason")) {
            // Only the formal pass sees the two mod return hooks. Keep the
            // reference climate, snowless mask and display sampler independent.
            var root = JsonParser.parseString(Files.readString(Path.of(System.getProperty("replay.registries")))).getAsJsonObject();
            var tags = root.getAsJsonObject("registry_tags").getAsJsonObject("minecraft:worldgen/biome");
            var detached = climates.clone();
            for (int i = 0; i < detached.length; i++) {
                var proxy = mock(Biome.class, withSettings().stubOnly().spiedInstance(climates[i]).defaultAnswer(CALLS_REAL_METHODS));
                doReturn(false).when(proxy).hasPrecipitation();
                doAnswer(call -> (boolean)call.callRealMethod() && proxy.hasPrecipitation())
                        .when(proxy).shouldSnow(any(), any());
                detached[i] = proxy;
            }
            source = sampler(world, detached, tags).biomeSourceContext();
        }
        var capturedSource = source;
        var generator = new NoiseBasedChunkGenerator(source, settings);
        var random = RandomState.create(settings.value(), lookup.lookupOrThrow(Registries.NOISE), SEED);
        class MissingRegion extends RuntimeException { }
        var terrain = new ClientTerrainSampler(SEED, sampler.profile()) {
            @Override public ClientColumnSample sampleSurface(int x, int z) {
                if (!world.known(x, z)) throw new MissingRegion();
                return RealWorldReplay.sample(world, climates, x, z);
            }
            @Override Holder<Biome> noiseBiome(int x, int y, int z) {
                // Chunk biome reads clamp the vertical quart, including at the bottom filter position.
                var biome = capturedSource.getNoiseBiome(x, Math.clamp(y, MIN_Y >> 2, (TOP_Y - 1) >> 2), z, null);
                if (biome == null) throw new MissingRegion();
                return biome;
            }
            @Override NoiseBasedChunkGenerator generatorContext() { return generator; }
            @Override RandomState randomStateContext() { return random; }
            @Override BiomeSource biomeSourceContext() { return capturedSource; }
            @Override RegistryAccess decorationAccess() { return RegistryAccess.EMPTY; }
        };
        var vegetation = new PredictionVegetation(terrain, null, false);
        var restore = PredictionVegetation.class.getDeclaredMethod("restoreWeather",
                int.class, int.class, Map.class, BooleanSupplier.class);
        restore.setAccessible(true);
        var cache = PredictionVegetation.class.getDeclaredField("chunks");
        cache.setAccessible(true);
        var chunks = (Map<Long, Map<BlockPos, BlockState>>) cache.get(vegetation);
        for (int z = FZ0; z < FZ0 + FSPAN; z += 16) for (int x = FX0; x < FX0 + FSPAN; x += 16) {
            int cx = x >> 4, cz = z >> 4;
            if (!world.loaded.contains(World.chunk(cx, cz))) continue;
            var blocks = predicted(world, x, z, 16, false);
            try {
                blocks = (Map<BlockPos, BlockState>) restore.invoke(vegetation, cx, cz, blocks,
                        (BooleanSupplier) RealWorldReplay::yes);
            } catch (java.lang.reflect.InvocationTargetException failure) {
                // A missing biome at the eligibility check leaves the original stamp unverified.
                if (!(failure.getCause() instanceof MissingRegion)) throw failure;
            }
            chunks.put(PredictionVegetationDisplayCache.chunkKey(cx, cz), blocks);
        }
        long placedSnow = 0;
        for (var blocks : chunks.values()) for (var block : blocks.values()) if (block.is(Blocks.SNOW)) placedSnow++;
        System.out.println("REPLAY formalFreeze sourceChunks=" + chunks.size() + " placedSnow=" + placedSnow);
        return vegetation;
    }

    /** Exact placement with the freeze result marked as run for each loaded chunk of the tile. */
    static PredictionVegetation.Tile verified(World world, Map<BlockPos, BlockState> blocks, int baseX, int baseZ, int span)
            throws Exception {
        var tile = PredictionVegetation.Tile.of(blocks, baseX, baseZ, span, 1, 1);
        Constructor<?> weather = null;
        for (var c : PredictionVegetation.Tile.class.getDeclaredConstructors())
            if (c.getParameterCount() == 2 && c.getParameterTypes()[0] == PredictionVegetation.Tile.class) weather = c;
        if (weather == null) return tile;
        var chunks = new LongOpenHashSet();
        for (int cz = Math.floorDiv(baseZ, 16); cz < Math.floorDiv(baseZ + span, 16); cz++)
            for (int cx = Math.floorDiv(baseX, 16); cx < Math.floorDiv(baseX + span, 16); cx++)
                if (world.loaded.contains(World.chunk(cx, cz))) chunks.add(PredictionVegetationDisplayCache.chunkKey(cx, cz));
        weather.setAccessible(true);
        return (PredictionVegetation.Tile) weather.newInstance(tile, chunks);
    }

    static ClientColumnSample[] withWeather(ClientColumnSample[] samples, Tile tile, PredictionVegetation.Tile plants) throws Exception {
        for (var m : PredictionSnowCover.class.getDeclaredMethods())
            if (m.getName().equals("withWeather") && m.getParameterCount() == 4) {
                m.setAccessible(true);
                return (ClientColumnSample[]) m.invoke(null, samples, tile, plants, null);
            }
        return samples;
    }
    static boolean farCompletionCarriesWeather() {
        for (var c : PredictionFarDecorations.class.getDeclaredClasses()) if (c.getSimpleName().equals("Completion")) return true;
        return false;
    }
    static boolean hasWeather() {
        for (var m : PredictionSnowCover.class.getDeclaredMethods()) if (m.getName().equals("withWeather")) return true;
        return false;
    }

    /** One published tile: raw content, samples after weather, and the display projection. */
    record Published(String stage, Tile raw, ClientColumnSample[] samples, Tile display) { }

    /** Tile kinds follow the manager: template preview, far completion on that preview, exact vegetation, bare terrain. */
    record Stage(String name, int span, int axis, String kind) {
        int step() { return span / axis; }
        boolean exactFootprint() { return span <= 256; }
    }
    static final List<Stage> STAGES = List.of(
            new Stage("P0", 1024, 8, "preview"),      // first preview: resident 8x8 grid of the wide parent
            new Stage("P1p", 1024, 64, "terrain"),   // parent refinement; PredictionFarPolicy gives a step-16 1024 tile no templates
            new Stage("P1c", 256, 64, "preview"),    // real child publication: surface tile templates at step 4
            new Stage("FC", 512, 64, "far"),         // far completion beyond the exact radius (vpr27 passes fallback weather)
            new Stage("F", 256, 64, "exact"),        // formal vegetation at step 4
            new Stage("F0", 64, 64, "exact"));       // formal vegetation at step 1

    // ------------------------------------------------------------------ section reads

    /** cls/top: highest occupied voxel; crown: highest occupied voxel that is not snow (AIR when none). */
    record Lod(int step, int nx, int nz, int[] cls, int[] top, int[] crown, int sections, BitSet snowyCrowns) {
        Lod(int step, int nx, int nz, int[] cls, int[] top, int[] crown, int sections) {
            this(step, nx, nz, cls, top, crown, sections, null);
        }
        int index(int x, int z) { return Math.floorDiv(z - FZ0, step) * nx + Math.floorDiv(x - FX0, step); }
    }
    static Lod read(PredictionVoxySource source, int step) {
        return read(source, step, Boolean.getBoolean("replay.canopyMetrics") ? new Canopy(FSPAN / step * (FSPAN / step)) : null);
    }

    // Scan downward through the displayed voxels. Record only gaps bounded by leaves
    // in this column, across section boundaries, excluding wood and snow from air.
    private static final class Canopy {
        final int[] first, occupied, depth, air;
        final BitSet snowyCrowns;
        int[] exportOffsets;
        byte[] exportVoxels;
        Canopy(int size) {
            first = new int[size];
            Arrays.fill(first, Integer.MIN_VALUE);
            snowyCrowns = new BitSet(size);
            occupied = new int[size];
            depth = new int[size];
            air = new int[size];
        }
        void visit(int i, int y, int value) {
            if (exportOffsets != null && exportOffsets[i] >= 0) exportVoxels[exportOffsets[i] + y] = (byte) value;
            if (occupied[i] == 0) {
                // Until the highest leaf, remember the last snow voxel, even across a section boundary.
                if (value == SNOW) first[i] = y;
                if (!isLeaf(value)) return;
                if (first[i] == y + 1) snowyCrowns.set(i);
                first[i] = y;
            }
            occupied[i]++;
            if (isLeaf(value)) {
                depth[i] = first[i] - y + 1;
                air[i] = depth[i] - occupied[i];
            }
        }
    }

    private static Lod read(PredictionVoxySource source, int step, Canopy canopy) {
        int lod = Integer.numberOfTrailingZeros(step), side = 32 * step, nx = FSPAN / step, nz = FSPAN / step, sections = 0;
        int[] cls = new int[nx * nz], top = new int[nx * nz], crown = new int[nx * nz];
        Arrays.fill(top, Integer.MIN_VALUE);
        Arrays.fill(crown, -1);
        for (int sx = Math.floorDiv(FX0, side); sx <= Math.floorDiv(FX0 + FSPAN - 1, side); sx++)
            for (int sz = Math.floorDiv(FZ0, side); sz <= Math.floorDiv(FZ0 + FSPAN - 1, side); sz++)
                for (int sy = Math.floorDiv(TOP_Y - 1, side); sy >= Math.floorDiv(MIN_Y, side); sy--) {
                    var data = source.section(VoxyPredictionBridge.position(lod, sx, sy, sz), MAPPER);
                    if (data == null) continue;
                    sections++;
                    for (int z = 0; z < 32; z++) {
                        int iz = sz * 32 + z - FZ0 / step;
                        if (iz < 0 || iz >= nz) continue;
                        for (int x = 0; x < 32; x++) {
                            int ix = sx * 32 + x - FX0 / step;
                            int i = iz * nx + ix;
                            if (ix < 0 || ix >= nx || (canopy == null && crown[i] != -1)) continue;
                            for (int y = 31; y >= 0; y--) {
                                int value = (int) (data[y << 10 | z << 5 | x] >>> 27 & 255);
                                if (value == 0) continue;
                                if (canopy != null) canopy.visit(i, sy * 32 + y, value);
                                if (top[i] == Integer.MIN_VALUE) {
                                    cls[i] = value;
                                    top[i] = (sy * 32 + y) * step;
                                }
                                if (value != SNOW && crown[i] == -1) {
                                    crown[i] = value;
                                    if (canopy == null) break;
                                }
                            }
                        }
                    }
                }
        for (int i = 0; i < crown.length; i++) if (crown[i] == -1) crown[i] = AIR;
        return new Lod(step, nx, nz, cls, top, crown, sections, canopy == null ? null : canopy.snowyCrowns);
    }

    // Capture the same section reads as metrics. Keep only this stage and step in memory.
    private static Lod readStage(PredictionVoxySource source, String stage, Lod truth, DataOutputStream columns) throws IOException {
        int step = truth.step();
        if (columns == null) return read(source, step);
        int y0 = Math.floorDiv(MIN_Y, 32 * step) * 32;
        int height = (Math.floorDiv(TOP_Y - 1, 32 * step) + 1) * 32 - y0;
        int size = truth.cls().length, count = 0;
        var canopy = new Canopy(size);
        var masks = new byte[size];
        canopy.exportOffsets = new int[size];
        Arrays.fill(canopy.exportOffsets, -1);
        for (int i = 0; i < size; i++) {
            if (truth.top()[i] == Integer.MIN_VALUE) continue;
            int x = FX0 + i % truth.nx() * step, z = FZ0 + i / truth.nx() * step;
            if (AREAS.get(0).contains(x, z)) masks[i] |= 1;
            if (AREAS.get(1).contains(x, z)) masks[i] |= 2;
            // y is the signed LOD voxel coordinate, including any section padding.
            if (masks[i] != 0) canopy.exportOffsets[i] = count++ * height - y0;
        }
        canopy.exportVoxels = new byte[count * height];
        var lod = read(source, step, canopy);
        columns.writeUTF(stage);
        columns.writeInt(step);
        columns.writeInt(y0 * step);
        columns.writeInt(height);
        columns.writeInt(count);
        for (int i = 0; i < size; i++) {
            if (masks[i] == 0) continue;
            columns.writeInt(FX0 + i % truth.nx() * step);
            columns.writeInt(FZ0 + i / truth.nx() * step);
            columns.writeByte(masks[i]);
            writeSurface(columns, truth, i);
            writeSurface(columns, lod, i);
            columns.write(canopy.exportVoxels, canopy.exportOffsets[i] + y0, height);
        }
        return lod;
    }

    private static void writeSurface(DataOutputStream columns, Lod lod, int i) throws IOException {
        columns.writeByte(lod.cls()[i]);
        columns.writeInt(lod.top()[i]);
        columns.writeByte(lod.crown()[i]);
        columns.writeBoolean(lod.snowyCrowns().get(i));
    }

    // ------------------------------------------------------------------ metrics

    static final int[] LEAF_CLASSES = {PINK, BLUE, RED, LEAF};
    static boolean isLeaf(int c) { return c == PINK || c == BLUE || c == RED || c == LEAF; }
    private static char surface(int c) { return c == SNOW ? 'S' : isLeaf(c) ? 'L' : 'O'; }

    // Keep a three-class row-major profile for direct column comparison across builds.
    private void displayRows(List<String> rows, String stage, PredictionVoxySource source, Lod truth) {
        int step = truth.step();
        var canopy = new Canopy(truth.cls().length);
        var lod = read(source, step, canopy);
        for (var area : AREAS) {
            if (area.name().equals("S")) continue;
            int matches = 0, pink = 0, blue = 0, pinkCrown = 0, blueCrown = 0, air = 0, depth = 0;
            var profile = new StringBuilder();
            for (int iz = 0; iz < lod.nz(); iz++) for (int ix = 0; ix < lod.nx(); ix++) {
                int x = FX0 + ix * step, z = FZ0 + iz * step;
                if (!area.contains(x, z)) continue;
                int i = iz * lod.nx() + ix;
                if (truth.top()[i] == Integer.MIN_VALUE || lod.top()[i] == Integer.MIN_VALUE)
                    throw new IllegalStateException("Uncovered " + stage + " step=" + step + " x=" + x + " z=" + z);
                char top = surface(lod.cls()[i]);
                profile.append(top);
                if (top == surface(truth.cls()[i])) matches++;
                if (lod.cls()[i] == PINK) pink++;
                if (lod.cls()[i] == BLUE) blue++;
                if (lod.crown()[i] == PINK) pinkCrown++;
                if (lod.crown()[i] == BLUE) blueCrown++;
                air += canopy.air[i];
                depth += canopy.depth[i];
            }
            rows.add(stage + "\t" + area.name() + "\t" + step + "\t" + matches + "\t" + air + "\t" + depth
                    + "\t" + pink + "\t" + blue + "\t" + pinkCrown + "\t" + blueCrown + "\t" + profile);
        }
    }
    static String pct(int a, int b) { return b == 0 ? "-" : String.format(Locale.ROOT, "%.1f", 100.0 * a / b); }
    static final String METRIC_HEADER = "version\tstage\tarea\tstep\tcolumns\ttruthSnow\tpredSnow\tbothSnow\tsnowAgree%\tsnowRecall%"
            + "\tsnowPrecision%\ttruthLeaf\tpredLeaf\tbothLeaf\tleafRecall%\ttruthPink\tpredPink\tbothPink\tpinkRecall%"
            + "\ttruthBlue\tpredBlue\tbothBlue\tblueRecall%\ttruthRed\tpredRed\tbothRed\tredRecall%"
            + "\ttruthGreenLeaf\tpredGreenLeaf\tbothGreenLeaf\tgreenLeafRecall%\ttruthGrass\tpredGrass\tpredEmpty\tpredBare\textraLeaf\tmissingLeaf";

    static final String TRUTH_HEADER = "version\ttruthSnow\tarea\tstep\tcolumns\tsnowTop\tleafTop\tpinkTop\tblueTop"
            + "\tredTop\tgreenTop\tcrownLeaf\tcrownPink\tcrownBlue\tcrownRed\tcrownGreen";

    /** Reduced real blocks only: top class counts, and the class under a snow cap. */
    static String truthRow(String version, String snowMode, Area area, Lod lod) {
        int n = 0;
        int[] top = new int[10], crown = new int[10];
        for (int iz = 0; iz < lod.nz(); iz++) for (int ix = 0; ix < lod.nx(); ix++) {
            int i = iz * lod.nx() + ix;
            if (!area.contains(FX0 + ix * lod.step(), FZ0 + iz * lod.step()) || lod.top()[i] == Integer.MIN_VALUE) continue;
            n++;
            top[lod.cls()[i]]++;
            crown[lod.crown()[i]]++;
        }
        return String.join("\t", version, snowMode, area.name(), Integer.toString(lod.step()), Integer.toString(n),
                Integer.toString(top[SNOW]), Integer.toString(top[PINK] + top[BLUE] + top[RED] + top[LEAF]),
                Integer.toString(top[PINK]), Integer.toString(top[BLUE]), Integer.toString(top[RED]), Integer.toString(top[LEAF]),
                Integer.toString(crown[PINK] + crown[BLUE] + crown[RED] + crown[LEAF]), Integer.toString(crown[PINK]),
                Integer.toString(crown[BLUE]), Integer.toString(crown[RED]), Integer.toString(crown[LEAF]));
    }

    static final String TRANSITION_HEADER = "version\tfrom\tto\tarea\tstep\tcolumns\tchanged\tlostCorrect\tgainedCorrect"
            + "\tsnowLost\tleafLost";

    /** Cells that change between two consecutive stages, judged against truth. */
    static String transition(String version, String from, String to, Area area, Lod truth, Lod before, Lod after) {
        int n = 0, changed = 0, lost = 0, gained = 0, snowLost = 0, leafLost = 0;
        for (int iz = 0; iz < truth.nz(); iz++) for (int ix = 0; ix < truth.nx(); ix++) {
            int i = iz * truth.nx() + ix;
            if (!area.contains(FX0 + ix * truth.step(), FZ0 + iz * truth.step()) || truth.top()[i] == Integer.MIN_VALUE) continue;
            n++;
            int t = truth.cls()[i], a = before.cls()[i], b = after.cls()[i];
            if (a == b) continue;
            changed++;
            if (a == t) lost++;
            if (b == t) gained++;
            if (a == SNOW) snowLost++;
            if (isLeaf(a) && !isLeaf(b)) leafLost++;
        }
        return String.join("\t", version, from, to, area.name(), Integer.toString(truth.step()), Integer.toString(n),
                Integer.toString(changed), Integer.toString(lost), Integer.toString(gained), Integer.toString(snowLost),
                Integer.toString(leafLost));
    }

    private static final String CANOPY_HEADER = "version\tstage\tarea\tstep\tcolumns\ttruthSnow\tpredSnow\ttruthLeaf\tpredLeaf"
            + "\ttruthSnowPct\tpredSnowPct\ttruthLeafPct\tpredLeafPct\tmatched\tmatchedPct\ttruthSnowyCrown"
            + "\tpredSnowyCrown\tcrownHits\tcrownRecallPct\tmissing";

    private static String percent(int numerator, int denominator) {
        return denominator == 0 ? "-" : String.format(Locale.ROOT, "%.4f", 100.0 * numerator / denominator);
    }

    static String metrics(String version, String stage, Area area, Lod truth, Lod predicted) {
        return metrics(version, stage, area, truth, predicted, null);
    }

    private static String metrics(String version, String stage, Area area, Lod truth, Lod predicted, List<String> canopy) {
        int n = 0, tSnow = 0, pSnow = 0, bothSnow = 0, agreeSnow = 0, tLeaf = 0, pLeaf = 0, bothLeaf = 0, empty = 0;
        int matched = 0, tCap = 0, pCap = 0, hits = 0;
        int[] t = new int[10], p = new int[10], both = new int[10];
        for (int iz = 0; iz < truth.nz(); iz++) for (int ix = 0; ix < truth.nx(); ix++) {
            int x = FX0 + ix * truth.step(), z = FZ0 + iz * truth.step();
            int i = iz * truth.nx() + ix;
            if (!area.contains(x, z) || truth.top()[i] == Integer.MIN_VALUE) continue;
            int a = truth.cls()[i], b = predicted.cls()[i];
            n++;
            if (predicted.top()[i] == Integer.MIN_VALUE) empty++;
            if (canopy != null) {
                if (predicted.top()[i] != Integer.MIN_VALUE && surface(a) == surface(b)) matched++;
                boolean tc = truth.snowyCrowns().get(i), pc = predicted.snowyCrowns().get(i);
                if (tc) tCap++;
                if (pc) pCap++;
                if (tc && pc) hits++;
            }
            boolean ts = a == SNOW, ps = b == SNOW, tl = isLeaf(a), pl = isLeaf(b);
            if (ts) tSnow++;
            if (ps) pSnow++;
            if (ts && ps) bothSnow++;
            if (ts == ps) agreeSnow++;
            if (tl) tLeaf++;
            if (pl) pLeaf++;
            if (tl && pl) bothLeaf++;
            t[a]++; p[b]++;
            if (a == b) both[a]++;
        }
        if (canopy != null) canopy.add(String.join("\t", version, stage, area.name(), Integer.toString(truth.step()),
                Integer.toString(n), Integer.toString(tSnow), Integer.toString(pSnow), Integer.toString(tLeaf), Integer.toString(pLeaf),
                percent(tSnow, n), percent(pSnow, n), percent(tLeaf, n), percent(pLeaf, n), Integer.toString(matched),
                percent(matched, n), Integer.toString(tCap), Integer.toString(pCap), Integer.toString(hits), percent(hits, tCap),
                Integer.toString(empty)));
        var line = new StringBuilder(String.join("\t", version, stage, area.name(), Integer.toString(truth.step()),
                Integer.toString(n), Integer.toString(tSnow), Integer.toString(pSnow), Integer.toString(bothSnow),
                pct(agreeSnow, n), pct(bothSnow, tSnow), pct(bothSnow, pSnow), Integer.toString(tLeaf), Integer.toString(pLeaf),
                Integer.toString(bothLeaf), pct(bothLeaf, tLeaf)));
        for (int c : LEAF_CLASSES) line.append('\t').append(t[c]).append('\t').append(p[c]).append('\t').append(both[c])
                .append('\t').append(pct(both[c], t[c]));
        line.append('\t').append(t[GRASS]).append('\t').append(p[GRASS]).append('\t').append(empty);
        line.append('\t').append(p[GROUND] + p[GRASS]).append('\t').append(pLeaf - bothLeaf).append('\t').append(tLeaf - bothLeaf);
        return line.toString();
    }

    private static final String TILE_HEADER = "version\tstage\tlod\ttileX\ttileZ\tspan\tgroundLogBases\trawBoxes\tdisplayBoxes"
            + "\trawStoredBoxes\tdisplayStoredBoxes\trawVoxelBytes\textraDisplayBytes\tresidentVoxelBytes";

    // Same input proxy as trunkDensity. A wide trunk may have multiple bases.
    private int groundLogBases(Tile tile) {
        if (!tile.surfaceComplete()) return 0;
        int bases = 0;
        for (int z = tile.baseZ(); z < tile.baseZ() + tile.span(); z += 16)
            for (int x = tile.baseX(); x < tile.baseX() + tile.span(); x += 16) {
                var blocks = world.vegetation.get(World.chunk(x >> 4, z >> 4));
                if (blocks == null) continue;
                for (int i = 0; i < blocks.length; i += 4)
                    if (world.known(blocks[i], blocks[i + 2])
                            && blocks[i + 1] == world.ground[world.at(blocks[i], blocks[i + 2])]
                            && world.state(blocks[i + 3]).is(BlockTags.LOGS)) bases++;
            }
        return bases;
    }

    // FarRings voxel accounting for the formal stages (no projection levels).
    // Read after the display steps so lazy page indexes are charged once materialized.
    private void tileMetrics(List<String> rows, Stage stage, List<Published> published) {
        long bases = 0, boxes = 0, bytes = 0;
        for (var p : published) {
            Tile raw = p.raw(), display = p.display();
            int trunks = groundLogBases(raw);
            long voxel = Math.max(256L + 4L * raw.columns().length, raw.terrainBytes()) + raw.boxes().residentBytesBeyond(null);
            long extra = 0;
            if (display != raw) {
                extra = 96L + display.boxes().residentBytesBeyond(raw.boxes());
                if (display.columns() != raw.columns())
                    extra += Math.max(16L + 4L * display.columns().length, display.terrainBytes() - raw.terrainBytes());
            }
            var key = raw.key();
            rows.add(version + "\t" + stage.name() + "\t" + key.lod() + "\t" + key.tileX() + "\t" + key.tileZ()
                    + "\t" + raw.span() + "\t" + trunks + "\t" + raw.boxCount() + "\t" + display.boxCount()
                    + "\t" + raw.boxes().storedBoxes() + "\t" + display.boxes().storedBoxes()
                    + "\t" + voxel + "\t" + extra + "\t" + (voxel + extra));
            bases += trunks;
            boxes += display.boxCount();
            bytes += voxel + extra;
        }
        double count = published.size();
        System.out.printf(Locale.ROOT, "TILES %s %s n=%d meanGroundLogBases=%.2f meanDisplayBoxes=%.2f meanResidentVoxelBytes=%.2f%n",
                version, stage.name(), published.size(), bases / count, boxes / count, bytes / count);
    }

    // ------------------------------------------------------------------ acceptance

    static final int[] ACCEPT_STEPS = {1, 2, 4, 8, 16};
    static final String SHARE_HEADER = "version\tinput\tarea\tstep\tcolumns\t" + String.join("\t", CLASS_NAMES)
            + "\tsnowlessCells\tsnowlessSnow";
    static final String ACCEPT_HEADER = "version\tinput\tarea\tstep\tmetric\treference\tshare\trelative\texpected\tcount"
            + "\ttolerance\tpass";

    /** {columns, one count per class, snowless cells, snowless cells shown as snow}. */
    static int[] shareCounts(Area area, Lod lod, boolean[] snowless) {
        int[] count = new int[CLASS_NAMES.length + 3];
        for (int iz = 0; iz < lod.nz(); iz++) for (int ix = 0; ix < lod.nx(); ix++) {
            int i = iz * lod.nx() + ix;
            if (!area.contains(FX0 + ix * lod.step(), FZ0 + iz * lod.step()) || lod.top()[i] == Integer.MIN_VALUE) continue;
            count[0]++;
            count[1 + lod.cls()[i]]++;
            if (snowless != null && allSnowless(snowless, ix * lod.step(), iz * lod.step(), lod.step())) {
                count[CLASS_NAMES.length + 1]++;
                if (lod.cls()[i] == SNOW) count[CLASS_NAMES.length + 2]++;
            }
        }
        return count;
    }

    static boolean allSnowless(boolean[] snowless, int x0, int z0, int step) {
        for (int z = z0; z < z0 + step; z++) for (int x = x0; x < x0 + step; x++)
            if (x >= FSPAN || z >= FSPAN || !snowless[z * FSPAN + x]) return false;
        return true;
    }

    static String shareRow(String version, String input, Area area, int step, int[] count) {
        var line = new StringBuilder(String.join("\t", version, input, area.name(), Integer.toString(step)));
        for (int value : count) line.append('\t').append(value);
        return line.toString();
    }

    static int leaf(int[] count) { return count[1 + PINK] + count[1 + BLUE] + count[1 + RED] + count[1 + LEAF]; }
    static int bare(int[] count) { return count[1 + GRASS] + count[1 + GROUND]; }

    /** Pass when the count is within the relative tolerance of the expected count, or within two standard deviations
     * of it when fewer than about 20 cells are expected; a share above 0.2% must never vanish. */
    static String acceptance(String version, String input, Area area, int step, String metric, double reference,
                             int count, int columns, double tolerance, boolean nonZero, boolean upperOnly) {
        double share = columns == 0 ? 0 : (double) count / columns, expected = reference * columns;
        double slack = Math.max(tolerance * expected, 2 * Math.sqrt(expected));
        double error = upperOnly ? count - expected : Math.abs(count - expected);
        boolean pass = error <= slack && !(nonZero && reference > .002 && expected >= 1 && count == 0);
        String relative = reference == 0 ? "-" : String.format(Locale.ROOT, "%+.1f", 100 * (share / reference - 1));
        return String.join("\t", version, input, area.name(), Integer.toString(step), metric,
                String.format(Locale.ROOT, "%.4f", reference), String.format(Locale.ROOT, "%.4f", share), relative,
                String.format(Locale.ROOT, "%.1f", expected), Integer.toString(count),
                String.format(Locale.ROOT, "%.2f", tolerance), pass ? "PASS" : "FAIL");
    }

    static String falseSnow(String version, String input, Area area, int step, int[] count) {
        int cells = count[CLASS_NAMES.length + 1], snow = count[CLASS_NAMES.length + 2];
        double share = cells == 0 ? 0 : (double) snow / cells;
        return String.join("\t", version, input, area.name(), Integer.toString(step), "falseSnow", "0.0000",
                String.format(Locale.ROOT, "%.4f", share), "-", "0.0", Integer.toString(snow), "0.01",
                share <= .01 ? "PASS" : "FAIL");
    }

    /** Lines of every metric for one input, area and step; shares refer to the step-1 truth. */
    static List<String> acceptanceLines(String version, String input, Area area, int step, int[] count, int[] truth1,
                                        int[] truthSame) {
        var lines = new ArrayList<String>();
        int columns = count[0];
        double t = truth1[0];
        lines.add(acceptance(version, input, area, step, "leaf", leaf(truth1) / t, leaf(count), columns, .15, false, false));
        for (int c : new int[]{PINK, BLUE, RED})
            lines.add(acceptance(version, input, area, step, CLASS_NAMES[c], truth1[1 + c] / t, count[1 + c], columns, .35,
                    true, false));
        lines.add(acceptance(version, input, area, step, "snow", truth1[1 + SNOW] / t, count[1 + SNOW], columns, .15, false, false));
        lines.add(acceptance(version, input, area, step, "bare", bare(truth1) / t, bare(count), columns, .15, false, false));
        lines.add(acceptance(version, input, area, step, "walls", leaf(truth1) / t, leaf(count), columns, .15, false, true));
        lines.add(falseSnow(version, input, area, step, count));
        if (truthSame != null) lines.add(acceptance(version, input, area, step, "crownSnow",
                truthSame[0] == 0 ? 0 : (double) truthSame[1 + SNOW] / truthSame[0], count[1 + SNOW], columns, .15, false, false));
        return lines;
    }

    /** Columns whose step-1 truth top is not snow and whose biome cannot snow on that top. */
    boolean[] snowless(Lod truth1) {
        var result = new boolean[FSPAN * FSPAN];
        var pos = new BlockPos.MutableBlockPos();
        for (int z = 0; z < FSPAN; z++) for (int x = 0; x < FSPAN; x++) {
            int wx = FX0 + x, wz = FZ0 + z, i = z * FSPAN + x;
            if (!world.known(wx, wz) || truth1.top()[i] == Integer.MIN_VALUE || truth1.cls()[i] == SNOW) continue;
            result[i] = !snowAt(climates, world.biome[world.at(wx, wz)], pos.set(wx, truth1.top()[i] + 1, wz));
        }
        return result;
    }

    /** The freeze emulation of the version on the classpath, or null before it existed. */
    static java.lang.reflect.Method crownSnowMethod() {
        for (var m : PredictionSnowCover.class.getDeclaredMethods())
            if (m.getName().equals("crownSnow") && m.getParameterCount() == 3) {
                m.setAccessible(true);
                return m;
            }
        return null;
    }

    Map<Integer, Lod> strippedLods(String label, java.lang.reflect.Method freeze) throws Exception {
        var lods = new LinkedHashMap<Integer, Lod>();
        try (var source = new PredictionVoxySource()) {
            source.window(FAR_CAMERA.x(), FAR_CAMERA.z(), 32768);
            for (int z = FZ0; z < FZ0 + FSPAN; z += 256) for (int x = FX0; x < FX0 + FSPAN; x += 256) {
                var tile = truthTile(world, x, z, truthSnowFeature, true);
                source.put(freeze == null ? tile : (Tile) freeze.invoke(null, tile, sampler, null));
            }
            for (int step : STEPS) lods.put(step, read(source, step));
            if (Boolean.parseBoolean(System.getProperty("replay.truth", "true"))) render(source, label + "-" + version, "");
        }
        return lods;
    }

    /** Truth, truth without snow on vegetation, and that stripped truth after the version's own freeze emulation. */
    void acceptance(Map<Integer, Lod> truth, boolean[] snowless) throws Exception {
        var inputs = new LinkedHashMap<String, Map<Integer, Lod>>();
        inputs.put("truth", truth);
        inputs.put("stripped", strippedLods("stripped", null));
        var freeze = crownSnowMethod();
        if (freeze != null) inputs.put("freeze", strippedLods("freeze", freeze));
        var shares = new ArrayList<String>();
        shares.add(SHARE_HEADER);
        var lines = new ArrayList<String>();
        lines.add(ACCEPT_HEADER);
        for (var input : inputs.entrySet()) for (var area : AREAS) {
            if (area.name().equals("S")) continue;
            int[] truth1 = shareCounts(area, truth.get(1), snowless);
            for (int step : ACCEPT_STEPS) {
                int[] count = shareCounts(area, input.getValue().get(step), snowless);
                shares.add(shareRow(version, input.getKey(), area, step, count));
                lines.addAll(acceptanceLines(version, input.getKey(), area, step, count, truth1,
                        input.getKey().equals("freeze") ? shareCounts(area, truth.get(step), snowless) : null));
            }
        }
        Files.write(out.resolve("shares-" + version + ".tsv"), shares);
        Files.write(out.resolve("acceptance-" + version + ".tsv"), lines);
        for (var line : lines) if (line.endsWith("FAIL")) System.out.println("ACCEPT " + line);
    }

    // ------------------------------------------------------------------ run

    final Path out = Path.of(System.getProperty("replay.out", "build/replay"));
    final String version = System.getProperty("replay.version", "dev");
    final int[] palette = {0, 0, 0, 0, 0xf4f8ff, 0x75a052, 0x523e39, 0x3d5c3a, 0x3f76e4, 0x8b8378};
    World world;
    Biome[] climates;
    ClientTerrainSampler sampler;
    PredictionFarDecorations service;
    PredictionVegetation formalWeather;
    PredictionVegetation.Tile lastFallback;
    final boolean liveWeather = Boolean.getBoolean("replay.liveWeather");
    final boolean canopyMetrics = Boolean.getBoolean("replay.canopyMetrics");
    boolean placementSnow = !"false".equals(System.getProperty("replay.placementSnow"));
    final boolean truthSnowFeature = "feature".equals(System.getProperty("replay.truthSnow"));

    // Standalone paired-build replay. Leave the normal JUnit replay and its output unchanged.
    private boolean compareDisplay;
    public static void main(String[] args) throws Exception {
        var loaded = Path.of(PredictionVoxyBoxes.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        if (!Files.isSameFile(loaded, Path.of(System.getProperty("replay.classes"))))
            throw new IllegalStateException("Unexpected box implementation from " + loaded);
        System.out.println("REPLAY classes=" + loaded);
        System.setProperty("replay.liveWeather", "true");
        System.setProperty("replay.placementSnow", "false");
        System.setProperty("replay.render", "false");
        var run = new RealWorldReplay();
        run.compareDisplay = !run.canopyMetrics;
        run.replay();
    }

    @Test void replay() throws Exception {
        dev.xantha.vss.testutil.TerrainPredictionFixtures.bootstrap();
        FarVanillaTags.bootstrap();
        Path regions = Path.of(System.getProperty("replay.region"));
        Path bwg = Path.of(System.getProperty("replay.bwg"));
        String registries = System.getProperty("replay.registries", "");
        var only = new HashSet<>(Arrays.asList(System.getProperty("replay.stages", "").split(",")));
        only.remove("");
        boolean formalFreeze = Boolean.getBoolean("replay.formalFreeze");
        boolean columnDeltas = Boolean.getBoolean("replay.columnDeltas");
        if (columnDeltas && !canopyMetrics) throw new IllegalArgumentException("Column deltas require replay.canopyMetrics=true");
        if (canopyMetrics && !formalFreeze) throw new IllegalArgumentException("Canopy metrics require replay.formalFreeze=true");
        var areas = formalFreeze ? AREAS.subList(0, 2) : AREAS;
        var steps = formalFreeze || compareDisplay ? new int[]{1, 2, 4, 8} : STEPS;
        if (formalFreeze) {
            placementSnow = false;
            if (only.isEmpty()) only.addAll(List.of("P1p", "F", "F0"));
            else if (!Set.of("P1p", "F", "F0").containsAll(only))
                throw new IllegalArgumentException("Formal freeze replay supports P1p,F,F0");
        }
        Files.createDirectories(out);
        long started = System.nanoTime();
        // The lod-4 tile plus one 128-block halo cell on the negative side.
        world = World.load(regions, AX0 - 128, AZ0 - 128, ASPAN + 129, ASPAN + 129);
        System.out.printf(Locale.ROOT, "REPLAY world chunks=%d main=%d missing=%d vegetationBlocks=%d biomes=%s states=%d seconds=%.1f%n",
                world.chunks, world.loaded.size(), world.missing, world.vegetationBlocks, world.biomes, world.states.size(),
                (System.nanoTime() - started) / 1e9);
        System.out.println("REPLAY unmapped modded blocks (drawn as stone) " + world.unknown);
        long unknownColumns = 0;
        for (int z = FZ0; z < FZ0 + FSPAN; z++) for (int x = FX0; x < FX0 + FSPAN; x++) if (!world.known(x, z)) unknownColumns++;
        System.out.println("REPLAY footprint unknownColumns=" + unknownColumns);
        String columnsOut = System.getProperty("replay.columns", "");
        if (!columnsOut.isEmpty()) exportColumns(Path.of(columnsOut), regions);
        climates = climates(world.biomes, registries.isEmpty() ? null : Path.of(registries), bwg, formalFreeze);
        sampler = sampler(world, climates);
        if (formalFreeze) {
            formalWeather = restoreFormalWeather();
        } else {
            var density = trunkDensity(world);
            System.out.println("REPLAY trunkDensity " + density);
            service = service(sampler, world, bwg, density, palette);
            var vegetation = mock(PredictionVegetation.class);
            when(vegetation.tileForRendering(anyInt(), anyInt(), anyInt(), anyInt(), anyBoolean(), any(), any())).thenAnswer(call -> {
                int x = call.getArgument(0), z = call.getArgument(1), span = call.getArgument(2);
                return lastFallback = placementForReplay(x, z, span, true);
            });
            var field = PredictionFarDecorations.class.getDeclaredField("vegetation");
            field.setAccessible(true);
            field.set(service, vegetation);
        }
        System.out.println("REPLAY api withWeather=" + hasWeather() + " farCompletionWeather=" + farCompletionCarriesWeather()
                + " liveWeather=" + liveWeather + " placementSnow=" + placementSnow + " truthSnow=" + (truthSnowFeature ? "feature" : "run"));
        String capture = System.getProperty("replay.capture", "");
        if (!capture.isEmpty()) captureCheck(Path.of(capture));

        var metricLines = new ArrayList<String>();
        metricLines.add(METRIC_HEADER);
        var canopyRows = canopyMetrics ? new ArrayList<String>() : null;
        var tileRows = new ArrayList<String>();
        if (canopyMetrics) {
            canopyRows.add(CANOPY_HEADER);
            tileRows.add(TILE_HEADER);
        }
        var provenance = new ArrayList<String>();
        provenance.add("version\tstage\tkind\tlod\ttileSpan\trequestedSpacing\tdecorationStep\tapproximate\tsurfaceComplete"
                + "\tboxes\tdisplayStep\tnonNullSections\tsubdivisionAllowedH\tsubdivisionAllowedT");
        var transitions = new ArrayList<String>();
        transitions.add(TRANSITION_HEADER);
        Map<Integer, Lod> previous = null;
        String previousStage = null;
        var trace = new ArrayList<String>();
        trace.add("version\tstage\ttileStep\tx\tz\ttruthGroundY\ttruthSnow\ttruthTop\tsampleY\tsamplerSnow\tbiome\tsnowAt"
                + "\tverified\tdiffers\trawSnowRun\tpreviewSnowRun\tregionStateAtY\tmatchingBox\tdisplayOffset"
                + "\tdisplayedGroundY\tdisplayColumnSnowRun\tshown(step:pred/truth@topVoxelBaseY)");

        var truth = new LinkedHashMap<Integer, Lod>();
        var display = new ArrayList<String>();
        try (var source = new PredictionVoxySource()) {
            source.window(FAR_CAMERA.x(), FAR_CAMERA.z(), 32768);
            for (int z = FZ0; z < FZ0 + FSPAN; z += 256) for (int x = FX0; x < FX0 + FSPAN; x += 256)
                source.put(truthTile(world, x, z, truthSnowFeature));
            var table = new ArrayList<String>();
            table.add(TRUTH_HEADER);
            for (int step : steps) {
                var lod = read(source, step);
                truth.put(step, lod);
                for (var area : areas) table.add(truthRow(version, truthSnowFeature ? "feature" : "run", area, lod));
            }
            Files.write(out.resolve("truth-" + version + ".tsv"), table);
            if (Boolean.parseBoolean(System.getProperty("replay.truth", "true"))) render(source, "truth-" + version, "");
        }
        System.out.printf(Locale.ROOT, "REPLAY truth ready seconds=%.1f%n", (System.nanoTime() - started) / 1e9);
        boolean[] snowless = formalFreeze || Boolean.getBoolean("replay.acceptance") ? snowless(truth.get(1)) : null;
        var stageShares = new ArrayList<String>();
        stageShares.add(SHARE_HEADER);
        if (!formalFreeze && snowless != null && !Boolean.getBoolean("replay.stagesOnly")) {
            acceptance(truth, snowless);
            System.out.printf(Locale.ROOT, "REPLAY acceptance ready seconds=%.1f%n", (System.nanoTime() - started) / 1e9);
        }

        // The settled view holds the terrain parent and formal children.
        // FC is a distinct intermediate view, not a second set of settled trees.
        try (var settled = new PredictionVoxySource();
             var columns = columnDeltas ? new DataOutputStream(new BufferedOutputStream(new GZIPOutputStream(
                     Files.newOutputStream(out.resolve("columns-" + version + ".bin.gz")), 65536), 65536)) : null) {
            settled.window(FAR_CAMERA.x(), FAR_CAMERA.z(), 32768);
            for (var stage : STAGES) {
                if (!only.isEmpty() && !only.contains(stage.name())) continue;
                var published = new ArrayList<Published>();
                try (var source = new PredictionVoxySource()) {
                    source.window(FAR_CAMERA.x(), FAR_CAMERA.z(), 32768);
                    int x0 = stage.exactFootprint() ? FX0 : AX0, z0 = stage.exactFootprint() ? FZ0 : AZ0;
                    int span = stage.exactFootprint() ? FSPAN : ASPAN;
                    for (int z = z0; z < z0 + span; z += stage.span()) for (int x = x0; x < x0 + span; x += stage.span()) {
                        var p = compose(stage, x, z);
                        published.add(p);
                        source.put(p.display());
                        if (stage.name().equals("P1p") || stage.name().equals("F") || stage.name().equals("F0")) settled.put(p.display());
                    }
                    if (compareDisplay) {
                        // The terrain-only parent contributes to settled, but has no canopy of its own.
                        if (!stage.name().equals("P1p")) {
                            for (int step : steps) displayRows(display, stage.name(), source, truth.get(step));
                            System.out.printf(Locale.ROOT, "REPLAY display %s tiles=%d seconds=%.1f%n", stage.name(),
                                    published.size(), (System.nanoTime() - started) / 1e9);
                        }
                        continue;
                    }
                    var first = published.getFirst().display();
                    int boxes = 0;
                    for (var p : published) boxes += p.display().features().size();
                    var lods = new LinkedHashMap<Integer, Lod>();
                    for (int displayStep : steps) {
                        var lod = readStage(source, stage.name(), truth.get(displayStep), columns);
                        lods.put(displayStep, lod);
                        stageShares(stageShares, stage.name(), lod, snowless);
                        for (var area : areas) metricLines.add(metrics(version, stage.name(), area, truth.get(displayStep), lod, canopyRows));
                        provenance.add(String.join("\t", version, stage.name(), stage.kind(), Integer.toString(first.key().lod()),
                                Integer.toString(stage.span()), Integer.toString(stage.step()), Integer.toString(first.decorationStep()),
                                Boolean.toString(first.approximateDecorations()), Boolean.toString(first.surfaceComplete()),
                                Integer.toString(boxes), Integer.toString(displayStep), Integer.toString(lod.sections()),
                                ready(source, displayStep, -22080, 6680), ready(source, displayStep, -22300, 6850)));
                    }
                    if (canopyMetrics) tileMetrics(tileRows, stage, published);
                    if (previous != null) for (int displayStep : steps) for (var area : areas)
                        transitions.add(transition(version, previousStage, stage.name(), area, truth.get(displayStep),
                                previous.get(displayStep), lods.get(displayStep)));
                    previous = lods;
                    previousStage = stage.name();
                    for (var p : published) traceSnow(trace, p, truth, lods);
                    render(source, version, stage.name());
                }
                System.out.printf(Locale.ROOT, "REPLAY stage %s tiles=%d seconds=%.1f%n", stage.name(), published.size(),
                        (System.nanoTime() - started) / 1e9);
            }
            if (compareDisplay) {
                for (int step : steps) displayRows(display, "settled", settled, truth.get(step));
                Files.write(out.resolve("display.tsv"), display);
                System.out.println("REPLAY display rows=" + display.size());
                return;
            }
            if (only.isEmpty() || only.containsAll(List.of("P1p", "F", "F0"))) {
                for (int displayStep : steps) {
                    var lod = readStage(settled, "settled", truth.get(displayStep), columns);
                    stageShares(stageShares, "settled", lod, snowless);
                    if (snowless != null && displayStep == 1) {
                        exposedColours(truth.get(1), lod);
                        if (formalFreeze) {
                            // Pair a saved footprint with the exact same denominators.
                            var mask = new byte[snowless.length];
                            for (int j=0; j<mask.length; j++) mask[j] = (byte)((snowless[j] ? 1 : 0)
                                    | (truth.get(1).cls()[j] == SNOW ? 2 : 0) | (lod.cls()[j] == SNOW ? 4 : 0));
                            Files.write(out.resolve("snow-mask-" + version + ".bin"), mask);
                        }
                    }
                    for (var area : areas) metricLines.add(metrics(version, "settled", area, truth.get(displayStep), lod, canopyRows));
                    if (previous != null) for (var area : areas)
                        transitions.add(transition(version, previousStage, "settled", area, truth.get(displayStep),
                                previous.get(displayStep), lod));
                    provenance.add(String.join("\t", version, "settled", "P1p+F+F0", "-", "-", "-", "-", "-", "-", "-",
                            Integer.toString(displayStep), Integer.toString(lod.sections()),
                            ready(settled, displayStep, -22080, 6680), ready(settled, displayStep, -22300, 6850)));
                }
                render(settled, version, "settled");
            }
        }
        if (canopyMetrics) {
            Files.write(out.resolve("canopy-" + version + ".tsv"), canopyRows);
            Files.write(out.resolve("tiles-" + version + ".tsv"), tileRows);
            for (var line : canopyRows) System.out.println("CANOPY " + line);
        }
        if (snowless != null) Files.write(out.resolve("stage-shares-" + version + ".tsv"), stageShares);
        Files.write(out.resolve("metrics-" + version + ".tsv"), metricLines);
        Files.write(out.resolve("provenance-" + version + ".tsv"), provenance);
        Files.write(out.resolve("transitions-" + version + ".tsv"), transitions);
        Files.write(out.resolve("snowtrace-H-" + version + ".tsv"), trace);
        for (var line : metricLines) if (!line.contains("\tS\t")) System.out.println("METRIC " + line);
        System.out.printf(Locale.ROOT, "REPLAY done version=%s seconds=%.1f%n", version, (System.nanoTime() - started) / 1e9);
    }

    // Count exact top-class transitions, not just net changes in colour shares.
    private void exposedColours(Lod truth, Lod settled) {
        var area = AREAS.get(1);
        for (int colour : new int[]{PINK, BLUE}) {
            int original = 0, hidden = 0, gained = 0, stillLeaf = 0, columnCold = 0;
            for (int z = area.z0(); z < area.z1(); z++) for (int x = area.x0(); x < area.x1(); x++) {
                int i = truth.index(x,z);
                if (truth.cls()[i] != colour) {
                    if (settled.cls()[i] == colour) gained++;
                    continue;
                }
                original++;
                if (settled.cls()[i] != SNOW) continue;
                hidden++;
                if (settled.crown()[i] == colour) stillLeaf++;
                if (snowAt(climates, world.biome[world.at(x,z)], new BlockPos(x,truth.top()[i]+1,z))) columnCold++;
            }
            System.out.printf("REPLAY exposed %s truth=%d toSnow=%d sameLeafBelow=%d columnCold=%d gained=%d%n",
                    CLASS_NAMES[colour], original, hidden, stillLeaf, columnCold, gained);
        }
    }

    private void stageShares(List<String> rows, String stage, Lod lod, boolean[] snowless) {
        if (snowless == null || lod.step() > 16) return;
        for (var area : AREAS) if (!area.name().equals("S"))
            rows.add(shareRow(version, stage, area, lod.step(), shareCounts(area, lod, snowless)));
    }

    /** Subdivision readiness; requestDetail answers true outside LODs 1..4 without judging anything. */
    static String ready(PredictionVoxySource source, int step, int x, int z) {
        int lod = Integer.numberOfTrailingZeros(step), side = 32 * step;
        if (lod < 1 || lod > 4) return "-";
        return "" + source.requestDetail(VoxyPredictionBridge.position(lod, Math.floorDiv(x, side), Math.floorDiv(160, side),
                Math.floorDiv(z, side)), RealWorldReplay::noRealColumn);
    }
    static boolean noRealColumn(int chunkX, int chunkZ) { return false; }

    /** Manager sequence per kind, see PredictionTileManager's surface branch. */
    Published compose(Stage stage, int baseX, int baseZ) throws Exception {
        int axis = stage.axis(), step = stage.step();
        var halo = halo(world, climates, baseX, baseZ, axis, step);
        var display = display(halo, axis);
        var terrain = PredictionVoxySource.build(key(baseX, baseZ, stage.span()), halo, axis + 2, step, sampler,
                PredictionVegetation.Tile.EMPTY, null, false);
        Tile raw = terrain;
        ClientColumnSample[] samples = display;
        switch (stage.kind()) {
            case "preview" -> raw = service.preview(terrain, display, null, true, RealWorldReplay::none, RealWorldReplay::yes);
            case "far" -> {
                var preview = service.preview(terrain, display, null, true, RealWorldReplay::none, RealWorldReplay::yes);
                lastFallback = null;
                raw = service.build(preview, null, true, RealWorldReplay::none, RealWorldReplay::yes);
                // vpr27 hands the fallback's freeze result to the mesh samples; earlier versions pass EMPTY.
                var plants = farCompletionCarriesWeather() && lastFallback != null ? lastFallback : PredictionVegetation.Tile.EMPTY;
                samples = withWeather(display, raw, plants);
                lastFallback = null;
            }
            case "exact" -> {
                var plants = formalWeather == null ? placementForReplay(baseX, baseZ, stage.span(), false)
                        : formalWeather.cachedDisplayForRendering(baseX, baseZ, stage.span(), step, RealWorldReplay::none);
                raw = terrain.withVegetation(plants, null, true);
                samples = withWeather(display, raw, plants);
            }
            default -> { }
        }
        return new Published(stage.name(), raw, samples, PredictionSnowCover.preview(raw, samples, sampler));
    }
    static boolean none(long key) { return false; }
    static boolean yes() { return true; }

    /** Truth: real columns with the ground snow layer as a terrain run; everything else above ground as features. */
    static Tile truthTile(World world, int baseX, int baseZ) {
        return truthTile(world, baseX, baseZ, false);
    }

    /** snowAsFeature keeps ground snow as a placed block, like a verified formal placement with its matching box. */
    static Tile truthTile(World world, int baseX, int baseZ, boolean snowAsFeature) {
        return truthTile(world, baseX, baseZ, snowAsFeature, false);
    }

    /** stripCrownSnow removes every snow layer above the ground, as a placement without a freeze pass would. */
    static Tile truthTile(World world, int baseX, int baseZ, boolean snowAsFeature, boolean stripCrownSnow) {
        int span = 256;
        var columns = new Column[span * span];
        for (int z = 0; z < span; z++) for (int x = 0; x < span; x++) {
            int wx = baseX + x, wz = baseZ + z;
            var runs = new ArrayList<Run>();
            String biome = "minecraft:plains";
            if (world.known(wx, wz)) {
                int i = world.at(wx, wz), g = world.ground[i];
                biome = world.biomes.get(world.biome[i]);
                runs.add(new Run(MIN_Y, g - 4, Blocks.STONE.defaultBlockState()));
                runs.add(new Run(g - 4, g - 1, world.state(world.under[i])));
                runs.add(new Run(g - 1, g, world.state(world.top[i])));
                if (world.fluid[i] != 0) runs.add(new Run(g, world.fluidY[i], (world.fluid[i] == 2 ? Blocks.LAVA : Blocks.WATER).defaultBlockState()));
                else if (world.groundSnow[i] && !snowAsFeature) runs.add(new Run(g, g + 1, Blocks.SNOW.defaultBlockState()));
            }
            columns[z * span + x] = new Column(List.copyOf(runs), biome);
        }
        var blocks = placement(world, baseX, baseZ, span);
        if (!snowAsFeature) blocks.entrySet().removeIf(e -> groundSnowLayer(world, e.getKey(), e.getValue()));
        if (stripCrownSnow) blocks.entrySet().removeIf(e -> e.getValue().is(Blocks.SNOW)
                && !groundSnowLayer(world, e.getKey(), e.getValue()));
        var plants = PredictionVegetation.Tile.of(blocks, baseX, baseZ, span, 1, 1);
        return new Tile(key(baseX, baseZ, span), baseX, baseZ, span, span, 1, columns, List.of(), 256L + 4L * columns.length)
                .withVegetation(plants, null, true);
    }
    static boolean groundSnowLayer(World world, BlockPos pos, BlockState state) {
        return state.is(Blocks.SNOW) && world.known(pos.getX(), pos.getZ()) && world.ground[world.at(pos.getX(), pos.getZ())] == pos.getY();
    }

    // ------------------------------------------------------------------ snow trace

    // Replay also runs against earlier builds with a different weather layout or no weather proof.
    private static int weatherFlag(String name) throws ReflectiveOperationException {
        if (!hasWeather()) return 0;
        var field = PredictionSnowCover.class.getDeclaredField(name);
        field.setAccessible(true);
        return field.getInt(null);
    }

    void traceSnow(List<String> trace, Published p, Map<Integer, Lod> truth, Map<Integer, Lod> lods) throws Exception {
        int verified = weatherFlag("WEATHER_VERIFIED"), differs = weatherFlag("WEATHER_DIFFERS");
        var raw = p.raw();
        int axis = raw.axis(), step = raw.step(), stride = axis + 1;
        var hill = AREAS.getFirst();
        java.lang.reflect.Method offset = null;
        for (var m : Tile.class.getDeclaredMethods()) if (m.getName().equals("previewOffset") && m.getParameterCount() == 4) offset = m;
        if (offset != null) offset.setAccessible(true);
        int start = raw.cityFeatures() + raw.templateFeatures();
        var features = raw.features();
        for (int z = 0; z < axis; z++) for (int x = 0; x < axis; x++) {
            int bx = raw.baseX() + x * step, bz = raw.baseZ() + z * step;
            if (!hill.contains(bx, bz) || step < 8 && (Math.floorMod(bx, 8) != 0 || Math.floorMod(bz, 8) != 0)) continue;
            var s = p.samples()[z * stride + x];
            if (s == null || !world.known(bx, bz)) continue;
            int y = s.surfaceY(), i = world.at(bx, bz), cell = z * axis + x;
            boolean matching = false;
            for (int b = start; b < features.size() && !matching; b++) {
                var box = features.get(b);
                matching = box.state().is(Blocks.SNOW) && box.minX() <= x * step && x * step < box.maxX()
                        && box.minZ() <= z * step && z * step < box.maxZ() && box.minY() <= y && y < box.maxY();
            }
            var column = p.display().columns()[cell];
            int groundY = Integer.MIN_VALUE;
            boolean finalSnow = false;
            for (var run : column.runs()) {
                if (run.state().is(Blocks.SNOW)) { if (run.bottom() >= groundY) finalSnow = true; }
                else if (run.top() > groundY) { groundY = run.top(); finalSnow = false; }
            }
            var shown = new StringBuilder();
            for (int displayStep : lods.keySet()) {
                var lod = lods.get(displayStep);
                int k = lod.index(bx, bz);
                shown.append(displayStep).append(':').append(CLASS_NAMES[lod.cls()[k]]).append('/')
                        .append(CLASS_NAMES[truth.get(displayStep).cls()[k]]).append('@').append(lod.top()[k]).append(' ');
            }
            String formal = world.nameAbove(bx, y, bz);
            trace.add(String.join("\t", version, p.stage(), Integer.toString(step), Integer.toString(bx), Integer.toString(bz),
                    Integer.toString(world.ground[i]), Boolean.toString(world.groundSnow[i] || classify(world.state(world.top[i])) == SNOW),
                    CLASS_NAMES[truth.get(1).cls()[truth.get(1).index(bx, bz)]], Integer.toString(y), Boolean.toString(s.snow()),
                    world.biomes.get(s.biomeIndex()), Boolean.toString(snowAt(climates, s.biomeIndex(), new BlockPos(bx, y, bz))),
                    Boolean.toString((s.flags() & verified) != 0), Boolean.toString((s.flags() & differs) != 0),
                    Boolean.toString(snowRun(raw.columns()[cell], y)), Boolean.toString(snowRun(column, y)),
                    formal == null ? "-" : formal, Boolean.toString(matching),
                    offsetOf(offset, raw, raw.columns()[cell], bx, bz),
                    Integer.toString(groundY), Boolean.toString(finalSnow), shown.toString().trim()));
        }
    }
    /** Display offset of a step-1 mesh at this world column; the interpolation grid may not cover tile edges. */
    static String offsetOf(java.lang.reflect.Method offset, Tile raw, Column column, int bx, int bz) {
        if (offset == null) return "-";
        try {
            return String.valueOf(offset.invoke(raw, column, bx, bz, 1));
        } catch (ReflectiveOperationException | RuntimeException e) {
            return "edge";
        }
    }
    static boolean snowRun(Column column, int y) {
        for (var run : column.runs()) if (run.state().is(Blocks.SNOW) && run.bottom() == y) return true;
        return false;
    }

    // ------------------------------------------------------------------ capture check

    /** In-game sampler columns and in-game vegetation of each capture against the region truth. */
    void captureCheck(Path root) throws IOException {
        List<Path> dirs;
        try (var list = Files.list(root)) { dirs = list.filter(Files::isDirectory).sorted().toList(); }
        var lines = new ArrayList<String>();
        lines.add("capture\tspacing\tx\tz\tgameSurfaceY\tgameSnow\tgameBiome\tgameTop\ttruthGroundY\ttruthSnow\ttruthBiome\ttruthTop");
        for (Path dir : dirs) {
            Path columns = dir.resolve("columns.jsonl.gz");
            if (Files.isRegularFile(columns)) try (var in = new BufferedReader(new InputStreamReader(
                    new GZIPInputStream(Files.newInputStream(columns)), StandardCharsets.UTF_8))) {
                for (String line; (line = in.readLine()) != null; ) {
                    var e = JsonParser.parseString(line).getAsJsonObject();
                    int x = e.get("x").getAsInt(), z = e.get("z").getAsInt();
                    var resolved = e.getAsJsonObject("resolved");
                    int flags = resolved != null && resolved.has("flags") ? resolved.get("flags").getAsInt() : 0;
                    boolean known = world.known(x, z);
                    int i = known ? world.at(x, z) : -1;
                    lines.add(String.join("\t", dir.getFileName().toString(), e.get("spacing").getAsString(), Integer.toString(x),
                            Integer.toString(z), e.get("y").getAsString(), Boolean.toString((flags & 1) != 0), e.get("biome").getAsString(),
                            e.get("topBlock").getAsString(), known ? Integer.toString(world.ground[i]) : "-",
                            known ? Boolean.toString(world.groundSnow[i]) : "-", known ? world.biomes.get(world.biome[i]) : "-",
                            known ? world.stateNames.get(world.top[i]) : "-"));
                }
            }
            Path plants = dir.resolve("vegetation.jsonl.gz");
            if (Files.isRegularFile(plants)) try (var in = new BufferedReader(new InputStreamReader(
                    new GZIPInputStream(Files.newInputStream(plants)), StandardCharsets.UTF_8))) {
                for (String line; (line = in.readLine()) != null; ) {
                    var e = JsonParser.parseString(line).getAsJsonObject();
                    int snow = 0, snowAtGround = 0, same = 0, total = 0;
                    for (var item : e.getAsJsonArray("blocks")) {
                        var row = item.getAsJsonArray();
                        int x = row.get(0).getAsInt(), y = row.get(1).getAsInt(), z = row.get(2).getAsInt();
                        String state = row.get(3).getAsString();
                        total++;
                        String real = world.nameAbove(x, y, z);
                        if (real != null && state.contains("\"" + real + "\"")) same++;
                        if (state.contains("\"minecraft:snow\"")) {
                            snow++;
                            if (world.known(x, z) && world.ground[world.at(x, z)] == y) snowAtGround++;
                        }
                    }
                    lines.add(String.join("\t", dir.getFileName().toString(), "vegetation", e.get("chunkX").getAsString(),
                            e.get("chunkZ").getAsString(), "blocks=" + total, "sameAsReal=" + same, "snow=" + snow,
                            "snowAtRealGround=" + snowAtGround, "", "", "", ""));
                }
            }
        }
        Files.write(out.resolve("capture-check.tsv"), lines);
        for (var line : lines) System.out.println("CAPTURE " + line);
    }

    /** Real columns of the measured footprint and of each capture's 2x2 chunks, for joins with in-game outputs. */
    void exportColumns(Path file, Path regions) throws IOException {
        var lines = new ArrayList<String>();
        lines.add("source\tx\tz\tgroundY\ttop\tsnow\tbiome\tfluid\tcrown\tcrownY\tlog\tlogY");
        dumpColumns(lines, "footprint", world, FX0, FZ0, FSPAN, FSPAN);
        String capture = System.getProperty("replay.capture", "");
        if (!capture.isEmpty()) {
            List<Path> dirs;
            try (var list = Files.list(Path.of(capture))) { dirs = list.filter(Files::isDirectory).sorted().toList(); }
            for (Path dir : dirs) {
                var manifest = JsonParser.parseString(Files.readString(dir.resolve("manifest.json"))).getAsJsonObject();
                // RustReferenceCapture stamps the 2x2 chunks starting at the origin's chunk.
                int x0 = Math.floorDiv(manifest.get("originX").getAsInt(), 16) * 16;
                int z0 = Math.floorDiv(manifest.get("originZ").getAsInt(), 16) * 16;
                dumpColumns(lines, dir.getFileName().toString(), World.load(regions, x0, z0, 32, 32), x0, z0, 32, 32);
            }
        }
        Files.write(file, lines);
        System.out.println("REPLAY columns rows=" + (lines.size() - 1) + " file=" + file);
    }

    static void dumpColumns(List<String> lines, String source, World world, int x0, int z0, int w, int l) {
        var crown = new HashMap<Long, int[]>();
        var log = new HashMap<Long, int[]>();
        for (int cz = Math.floorDiv(z0, 16); cz <= Math.floorDiv(z0 + l - 1, 16); cz++)
            for (int cx = Math.floorDiv(x0, 16); cx <= Math.floorDiv(x0 + w - 1, 16); cx++) {
                int[] v = world.vegetation.get(World.chunk(cx, cz));
                if (v == null) continue;
                for (int i = 0; i < v.length; i += 4) {
                    long column = World.chunk(v[i], v[i + 2]);
                    String name = world.stateNames.get(v[i + 3]);
                    if (world.state(v[i + 3]).is(Blocks.SNOW)) continue;
                    int[] best = crown.get(column);
                    if (best == null || v[i + 1] > best[0]) crown.put(column, new int[]{v[i + 1], v[i + 3]});
                    if (name.endsWith("_log") || name.endsWith("_wood") || name.endsWith("_stem")) {
                        int[] wood = log.get(column);
                        if (wood == null || v[i + 1] > wood[0]) log.put(column, new int[]{v[i + 1], v[i + 3]});
                    }
                }
            }
        for (int z = z0; z < z0 + l; z++) for (int x = x0; x < x0 + w; x++) {
            if (!world.known(x, z)) {
                lines.add(String.join("\t", source, Integer.toString(x), Integer.toString(z), "-", "-", "-", "-", "-", "-", "-", "-", "-"));
                continue;
            }
            int i = world.at(x, z);
            int[] c = crown.get(World.chunk(x, z)), g = log.get(World.chunk(x, z));
            lines.add(String.join("\t", source, Integer.toString(x), Integer.toString(z), Integer.toString(world.ground[i]),
                    world.stateNames.get(world.top[i]), world.groundSnow[i] ? "1" : "0", world.biomes.get(world.biome[i]),
                    Integer.toString(world.fluid[i]), c == null ? "-" : world.stateNames.get(c[1]), c == null ? "-" : Integer.toString(c[0]),
                    g == null ? "-" : world.stateNames.get(g[1]), g == null ? "-" : Integer.toString(g[0])));
        }
    }

    // ------------------------------------------------------------------ renders

    static final CanopyViewRenderer.Camera FAR_CAMERA = new CanopyViewRenderer.Camera(-22185.5, 300, 5823.5, 30, 70);
    static final CanopyViewRenderer.Camera SEAM_CAMERA = new CanopyViewRenderer.Camera(-22185.5, 300, 6619.2, 30, 70);

    void render(PredictionVoxySource source, String label, String stage) throws IOException {
        if (formalWeather != null || System.getProperty("replay.render", "true").equals("false")) return;
        // Use the same reducer for the reference and prediction. A reference
        // saved by a different build can have very different crown coverage.
        if (Boolean.getBoolean("replay.settledOnly") && !stage.equals("settled")
                && !label.equals("truth-" + version)) return;
        Path dir = Path.of(System.getProperty("replay.renders", out.resolve("renders").toString()));
        Files.createDirectories(dir);
        for (var entry : List.of(Map.entry("far", FAR_CAMERA), Map.entry("seam", SEAM_CAMERA))) {
            var camera = entry.getValue();
            var view = new CanopyViewRenderer.Raster(palette, camera);
            apron(view, world, camera);
            for (int lod = 0; lod <= 6; lod++) {
                int side = 32 << lod;
                for (int sx = Math.floorDiv(FX0, side); sx <= Math.floorDiv(FX0 + FSPAN - 1, side); sx++)
                    for (int sz = Math.floorDiv(FZ0, side); sz <= Math.floorDiv(FZ0 + FSPAN - 1, side); sz++)
                        drawSection(view, source, camera, lod, sx, sz);
            }
            if (camera == FAR_CAMERA) centralField(view, label, stage);
            view.save(dir.resolve(entry.getKey() + "-" + label + (stage.isEmpty() ? "" : "-" + stage) + ".png"));
        }
    }

    // The central field on the 1280x800 far image. Classify the supersamples
    // before downsampling so shaded sides cannot be mistaken for leaf tops.
    private static void centralField(CanopyViewRenderer.Raster view, String label, String stage) {
        int snow = 0, leaves = 0, dark = 0, n = 0;
        for (int y = 170*2; y < 199*2; y++) for (int x = 500*2; x < 641*2; x++) {
            int tag = view.tags[y * CanopyViewRenderer.Raster.W + x];
            n++;
            if (tag == SNOW) snow++;
            else if (isLeaf(tag)) leaves++;
            else if (tag == DARK) dark++;
        }
        System.out.printf("REPLAY field %s %s samples=%d snow=%d leaf=%d dark=%d%n", label, stage, n, snow, leaves, dark);
    }

    /** Voxy-like level choice: the display step doubles with each doubling of distance past 64 blocks. */
    static int stepFor(CanopyViewRenderer.Camera camera, int x, int z) {
        double dx = x + 32 - camera.x(), dz = z + 32 - camera.z(), dy = camera.y() - 150;
        int d = (int) (Math.sqrt(dx * dx + dz * dz + dy * dy) / 64);
        return Math.max(1, Math.min(64, Integer.highestOneBit(Math.max(1, d))));
    }

    static void drawSection(CanopyViewRenderer.Raster view, PredictionVoxySource source, CanopyViewRenderer.Camera camera,
                            int lod, int sx, int sz) {
        int step = 1 << lod, side = 32 * step, sy0 = Math.floorDiv(MIN_Y, side), sy1 = Math.floorDiv(TOP_Y - 1, side);
        boolean any = false;
        for (int bz = sz * side; bz < sz * side + side && !any; bz += 64) for (int bx = sx * side; bx < sx * side + side; bx += 64)
            if (bx >= FX0 && bz >= FZ0 && bx < FX0 + FSPAN && bz < FZ0 + FSPAN && stepFor(camera, bx, bz) == step) { any = true; break; }
        if (!any) return;
        int layers = (sy1 - sy0 + 1) * 32;
        byte[] volume = new byte[layers * 32 * 32];
        for (int sy = sy0; sy <= sy1; sy++) {
            var data = source.section(VoxyPredictionBridge.position(lod, sx, sy, sz), MAPPER);
            if (data == null) continue;
            for (int y = 0; y < 32; y++) {
                int ly = (sy - sy0) * 32 + y;
                for (int z = 0; z < 32; z++) for (int x = 0; x < 32; x++)
                    volume[(ly * 32 + z) * 32 + x] = (byte) (data[y << 10 | z << 5 | x] >>> 27 & 255);
            }
        }
        for (int ly = 0; ly < layers; ly++) for (int z = 0; z < 32; z++) for (int x = 0; x < 32; x++) {
            int i = (ly * 32 + z) * 32 + x, c = volume[i];
            if (c == 0) continue;
            int a = (sx * 32 + x) * step, b = sy0 * side + ly * step, d = (sz * 32 + z) * step;
            if (a < FX0 || d < FZ0 || a >= FX0 + FSPAN || d >= FZ0 + FSPAN) continue;
            if (stepFor(camera, Math.floorDiv(a, 64) * 64, Math.floorDiv(d, 64) * 64) != step) continue;
            if (d + step <= camera.z() + 1) continue;
            if (ly == layers - 1 || volume[i + 1024] == 0) view.top(a, b + step, d, step, c);
            if (z == 0 || volume[i - 32] == 0) view.front(a, b, d, step, c);
            if (a + step < camera.x() && (x == 31 || volume[i + 1] == 0)) view.side(a + step, b, d, step, c);
            if (a > camera.x() && (x == 0 || volume[i - 1] == 0)) view.side(a, b, d, step, c);
        }
    }

    /** Real ground and the real top class outside the replay footprint, the same for every version. */
    static void apron(CanopyViewRenderer.Raster view, World world, CanopyViewRenderer.Camera camera) {
        for (var entry : world.apron.entrySet()) {
            int cx = (int) (entry.getKey() >> 32), cz = (int) (long) entry.getKey();
            int x = cx * 16, z = cz * 16;
            if (x + 16 > FX0 && z + 16 > FZ0 && x < FX0 + FSPAN && z < FZ0 + FSPAN) continue;
            if (z + 16 <= camera.z() + 1) continue;
            int[] a = entry.getValue();
            int[] b = world.apron.getOrDefault(World.chunk(cx + 1, cz), a);
            int[] c = world.apron.getOrDefault(World.chunk(cx + 1, cz + 1), a);
            int[] d = world.apron.getOrDefault(World.chunk(cx, cz + 1), a);
            int shade = Math.clamp(80 + (a[0] - d[0]) * 3 + (a[0] - b[0]), 40, 100);
            int material = a[2] != AIR ? a[2] : a[1] == AIR ? GROUND : a[1];
            view.quad(view.project(x, a[0], z), view.project(x + 16, b[0], z), view.project(x + 16, c[0], z + 16),
                    view.project(x, d[0], z + 16), material, shade * .01);
        }
    }
}
