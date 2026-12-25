package dev.xantha.vss.client.prediction;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.google.gson.JsonObject;
import com.mojang.serialization.Lifecycle;
import dev.xantha.vss.common.worldgen.WorldgenTemplateResources;
import dev.xantha.vss.networking.payloads.WorldgenProfileS2CPayload.DimensionProfile;
import dev.xantha.vss.testutil.TerrainPredictionFixtures;
import java.io.ByteArrayInputStream;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.function.Function;
import java.util.stream.Stream;
import java.util.zip.ZipFile;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderGetter;
import net.minecraft.core.HolderSet;
import net.minecraft.core.MappedRegistry;
import net.minecraft.core.RegistrationInfo;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.worldgen.BootstrapContext;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.server.packs.resources.Resource;
import net.minecraft.server.packs.resources.ResourceManager;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.TagKey;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeGenerationSettings;
import net.minecraft.world.level.biome.BiomeManager;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.biome.FixedBiomeSource;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.UpgradeData;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.levelgen.GenerationStep;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.WorldOptions;
import net.minecraft.world.level.levelgen.blending.Blender;
import net.minecraft.world.level.levelgen.feature.ConfiguredFeature;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;
import net.minecraft.world.level.lighting.LevelLightEngine;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

/**
 * Chunks with ReTerraForged's own decorators as the game generates them and as VSS predicts them, with
 * -PvssReTerraForgedJar: the trees of its chance forests and the ground its erosion strips.
 */
@EnabledIfSystemProperty(named = "vss.reTerraForgedJar", matches = ".+")
class RtfDecoratorsTest {
    @BeforeAll static void applyRtfsMixins() throws Exception { RtfPreviewNoiseTest.applyRtfsMixins(); }

    @Test void birchForestAndErosionAreTheServers() throws Exception { RtfPreviewNoiseTest.inGame(Scene.class, "birchForest", false); }

    @Test void firForestAndErosionAreTheServers() throws Exception { RtfPreviewNoiseTest.inGame(Scene.class, "windsweptForest", false); }

    @Test void distantTemplatesOfAChanceForestTakeNoTerrain() throws Exception { RtfPreviewNoiseTest.inGame(Scene.class, "templates", false); }

    static final class Scene {
        private static final String RTF = "raccoonman.reterraforged.";
        static final long SEED = 918273645123L;
        static final int SEA = 63, MIN_Y = -64, HEIGHT = 384;
        private static final int LEAST_ERODED_COLUMNS = 24, LEAST_TREE_BLOCKS = 150;

        /** RTF's forest in place of the biome's own trees, as its biome modifiers put it there. */
        private static final Map<ResourceKey<Biome>, String> FORESTS = Map.of(Biomes.BIRCH_FOREST, "birch_trees",
                Biomes.WINDSWEPT_FOREST, "fir_trees",Biomes.WINDSWEPT_HILLS, "windswept_hills_fir_trees");

        record World(NoiseBasedChunkGenerator generator, RandomState state, RegistryAccess access, Object context,
                             ClientTerrainSampler sampler, MinecraftServer server) { }

        static void birchForest() throws Exception { compare(Biomes.BIRCH_FOREST, "birch forest"); }

        /** The grove has the same firs, but on RTF 0.0.11's own presets its snow is never eroded, and firs do not grow on that. */
        static void windsweptForest() throws Exception { compare(Biomes.WINDSWEPT_FOREST, "windswept forest"); }

        /** The first chunk of a coarse walk whose real ground has both erosion and trees, against its prediction. */
        private static void compare(ResourceKey<Biome> biome, String name) throws Exception {
            boolean inSurface = RtfPreviewNoiseTest.erodesSurface();
            var world = open(biome);
            // The same land in a world of the older rules shows what the surface stage left before it eroded.
            var older = inSurface ? open(biome) : world;
            if (inSurface) {
                var preset = world.context.getClass().getField("preset");
                preset.set(world.context, preset.get(world.context).getClass().getMethod("forNewWorld").invoke(preset.get(world.context)));
            }
            var walked = new TreeMap<String, String>();
            for (int i = 0; i < 160; i++) {
                var at = new ChunkPos(i % 16 * 23 - 170, i / 16 * 29 + 5);
                int low = Integer.MAX_VALUE, high = Integer.MIN_VALUE;
                for (int dx = 0; dx < 16; dx += 5) for (int dz = 0; dz < 16; dz += 5) {
                    int y = world.sampler.surfaceY(at.getMinBlockX() + dx, at.getMinBlockZ() + dz);
                    low = Math.min(low, y);
                    high = Math.max(high, y);
                }
                if (low <= SEA || high - low < 9) continue;
                var region = Region.generate(world, at);
                var surface = columns(inSurface ? Region.generate(older, at).center() : region.center(), Map.of());
                world.generator.applyBiomeDecoration(region, region.center(), region.structures);
                var ground = columns(region.center(), region.written);
                var trees = trees(region.written);
                int eroded = 0;
                // The older world has no trees, whose places count as air in the ground.
                var before = inSurface ? without(surface, at, region.written) : surface;
                for (int column = 0; column < 256; column++) if (!before.get(column).equals(ground.get(column))) eroded++;
                walked.put(at.toString(), eroded + " eroded columns, " + trees.size() + " tree blocks");
                if (eroded < LEAST_ERODED_COLUMNS || trees.size() < LEAST_TREE_BLOCKS) continue;

                var terrain = new PredictionSurfaceTerrainSampler(world.sampler);
                assertEquals(ground, predicted(terrain, at, region.written), name + ": the ground of chunk " + at);
                var vegetation = new PredictionVegetation(terrain);
                assertEquals(trees, trees(vegetation.chunk(at.x, at.z)), () -> name + ": the trees of chunk " + at + "; " + vegetation.diagnostics());
                assertEquals(ground, predicted(terrain, at, region.written), name + ": decoration leaves the sampled ground alone");
                if (inSurface) someColumns(world, region, before, before, false);
                else someColumns(world, region, surface, ground, true);
                System.out.println("RTF " + name + " " + at + ": " + walked.get(at.toString()) + ", " + kinds(trees));
                return;
            }
            fail(name + ": no chunk with both, but " + walked);
        }

        private static List<List<BlockState>> without(List<List<BlockState>> columns, ChunkPos at, Map<BlockPos, BlockState> placed) {
            var result = new ArrayList<List<BlockState>>();
            columns.forEach(column -> result.add(new ArrayList<>(column)));
            for (var pos : placed.keySet()) if (new ChunkPos(pos).equals(at))
                result.get((pos.getZ() & 15) << 4 | pos.getX() & 15).set(pos.getY() - MIN_Y, Blocks.AIR.defaultBlockState());
            return result;
        }

        /**
         * A chunk of the surface stage may hold only some columns: they erode alike, and no other column is asked for its biome. Where
         * RTF's own surface stage has eroded, nothing erodes again.
         */
        private static void someColumns(World world, Region region, List<List<BlockState>> surface, List<List<BlockState>> ground, boolean erodes) {
            var at = region.center().getPos();
            var chunk = chunk(world, at);
            var pos = new BlockPos.MutableBlockPos();
            int filled = 0;
            for (int column = 0; column < 256; column += 7, filled++) for (int dy = 0; dy < HEIGHT; dy++) {
                var state = surface.get(column).get(dy);
                if (!state.isAir()) chunk.setBlockState(pos.set(at.getBlockX(column & 15), MIN_Y + dy, at.getBlockZ(column >> 4)), state, false);
            }
            var biome = world.generator.getBiomeSource().possibleBiomes().iterator().next();
            int[] asked = {0};
            world.sampler.finishGround(chunk, new BiomeManager((x, y, z) -> { asked[0]++; return biome; }, BiomeManager.obfuscateSeed(SEED)));
            var result = columns(chunk, region.written);
            for (int column = 0; column < 256; column++) assertEquals(column % 7 == 0 ? ground.get(column) : air(), result.get(column), "column " + column);
            assertEquals(erodes ? filled : 0, asked[0]);
        }

        /** Templates of distant trees are captured at an origin that is no place of the world, where RTF has no chance to ask for. */
        static void templates() throws Exception {
            var world = open(Biomes.WINDSWEPT_HILLS);
            var forest = world.generator.getBiomeSource().possibleBiomes().iterator().next().value().getGenerationSettings()
                    .features().get(GenerationStep.Decoration.VEGETAL_DECORATION.ordinal()).get(0).value();
            var far = new PredictionFarDecoration(world.sampler, false, 4);
            far.initialize(() -> true);
            assertTrue(far.replaced.contains(forest), "the forest has templates");
            assertEquals(0, far.templateFailures);
            Object cache = world.context.getClass().getField("cache").get(world.context);
            assertNull(cache.getClass().getMethod("provideAtChunkIfPresent", int.class, int.class).invoke(cache, 0, 0), "a capture made a terrain tile");
        }

        private static List<BlockState> air() { return java.util.Collections.nCopies(HEIGHT, Blocks.AIR.defaultBlockState()); }

        /** Every column from the bottom up. Blocks that features placed through the level, trees and their roots, count as air. */
        private static List<List<BlockState>> columns(ChunkAccess chunk, Map<BlockPos, BlockState> placed) {
            var result = new ArrayList<List<BlockState>>();
            var pos = new BlockPos.MutableBlockPos();
            for (int column = 0; column < 256; column++) {
                var states = new ArrayList<BlockState>();
                for (int y = MIN_Y; y < MIN_Y + HEIGHT; y++) {
                    pos.set(chunk.getPos().getBlockX(column & 15), y, chunk.getPos().getBlockZ(column >> 4));
                    states.add(placed.containsKey(pos) ? Blocks.AIR.defaultBlockState() : chunk.getBlockState(pos).getBlock().defaultBlockState());
                }
                result.add(states);
            }
            return result;
        }

        private static List<List<BlockState>> predicted(ClientTerrainSampler terrain, ChunkPos at, Map<BlockPos, BlockState> placed) {
            var result = new ArrayList<List<BlockState>>();
            var pos = new BlockPos.MutableBlockPos();
            for (int column = 0; column < 256; column++) {
                int x = at.getBlockX(column & 15), z = at.getBlockZ(column >> 4);
                var volume = terrain.sampleInterior(x, z).volume();
                var states = new ArrayList<BlockState>();
                for (int y = MIN_Y; y < MIN_Y + HEIGHT; y++) {
                    int block = volume.blockAt(y);
                    states.add(placed.containsKey(pos.set(x, y, z)) || block == ClientColumnSample.NO_BLOCK ? Blocks.AIR.defaultBlockState()
                            : BuiltInRegistries.BLOCK.byId(block).defaultBlockState());
                }
                result.add(states);
            }
            return result;
        }

        /** Trunks and crowns by place and kind of block. */
        private static Map<BlockPos, Block> trees(Map<BlockPos, BlockState> placed) {
            var result = new HashMap<BlockPos, Block>();
            placed.forEach((pos, state) -> { if (state.is(BlockTags.LOGS) || state.is(BlockTags.LEAVES)) result.put(pos, state.getBlock()); });
            return result;
        }

        private static Map<String, Integer> kinds(Map<BlockPos, Block> trees) {
            var result = new TreeMap<String, Integer>();
            trees.values().forEach(block -> result.merge(BuiltInRegistries.BLOCK.getKey(block).getPath(), 1, Integer::sum));
            return result;
        }

        static ProtoChunk chunk(World world, ChunkPos at) {
            return new ProtoChunk(at, UpgradeData.EMPTY, LevelHeightAccessor.create(MIN_Y, HEIGHT), world.access.registryOrThrow(Registries.BIOME), null);
        }

        /** What the biome under test grows in its vegetation step, given RTF's placed features by name. */
        interface Vegetation { Stream<Holder<PlacedFeature>> of(Biome biome, Function<String, Holder<PlacedFeature>> rtf); }

        private static World open(ResourceKey<Biome> key) throws Exception {
            return open(key, (biome, rtf) -> Stream.of(rtf.apply(FORESTS.get(key))));
        }

        static World open(ResourceKey<Biome> key, Vegetation vegetation) throws Exception {
            TerrainPredictionFixtures.bootstrap();
            var loader = Scene.class.getClassLoader();
            bindBlockTags(loader);
            Object preset = loader.loadClass(RTF + "data.worldgen.preset.settings.Presets").getMethod("makeRTFDefault").invoke(null);
            Object properties = preset.getClass().getMethod("world").invoke(preset);
            properties = properties.getClass().getField("properties").get(properties);
            int resolution = (int) properties.getClass().getMethod("terrainScaler").invoke(properties);
            assertEquals(SEA, properties.getClass().getField("seaLevel").getInt(properties));
            var rtf = LegacyRtfRuntimeTest.snapshot(loader, preset);
            var access = withForest(loader, preset, key, vegetation);
            var base = TerrainPredictionFixtures.noise().generatorSettings().value();
            // Aquifers and ore veins would read RTF's height as their noise.
            var settings = new NoiseGeneratorSettings(base.noiseSettings(), base.defaultBlock(), base.defaultFluid(),
                    RtfFluvialColumnsTest.Scene.router(resolution), base.surfaceRule(), base.spawnTarget(), SEA, base.disableMobGeneration(),
                    false, false, base.useLegacyRandomSource());
            var state = FreeTerraForgedCompat.create(true, true, rtf, "reterraforged", settings, true,
                    () -> RandomState.create(settings, access.lookupOrThrow(Registries.NOISE), SEED));
            var generator = new NoiseBasedChunkGenerator(new FixedBiomeSource(access.registryOrThrow(Registries.BIOME).getHolderOrThrow(key)), Holder.direct(settings));
            var profile = new DimensionProfile(ResourceLocation.withDefaultNamespace("overworld"), SEED, MIN_Y, HEIGHT, "noise", "minecraft:overworld", 1);
            var sampler = new FreeTerraForgedTerrainSampler(profile, generator, state, LevelHeightAccessor.create(MIN_Y, HEIGHT), null, access);
            var templates = templateFiles();
            var catalog = new JsonObject();
            templates.forEach((id, bytes) -> catalog.addProperty(WorldgenTemplateResources.key(id).toString(), Base64.getEncoder().encodeToString(bytes)));
            var field = ClientTerrainSampler.class.getDeclaredField("structureTemplates");
            field.setAccessible(true);
            field.set(sampler, catalog);
            Object context = Class.forName(LegacyRtfRuntime.STATE).getMethod("generatorContext").invoke(state);
            return new World(generator, state, access, context, sampler, server(loader, templates));
        }

        private static Map<ResourceLocation, byte[]> templateFiles() throws Exception {
            var result = new HashMap<ResourceLocation, byte[]>();
            try (var jar = new ZipFile(Path.of(System.getProperty("vss.reTerraForgedJar")).toFile())) {
                for (var entry : jar.stream().filter(e -> e.getName().startsWith("data/reterraforged/structures/") && e.getName().endsWith(".nbt")).toList())
                    result.put(ResourceLocation.fromNamespaceAndPath("reterraforged", entry.getName().substring("data/reterraforged/".length())),
                            jar.getInputStream(entry).readAllBytes());
            }
            return result;
        }

        /** A server that only answers RTF's question for its template manager. */
        private static MinecraftServer server(ClassLoader loader, Map<ResourceLocation, byte[]> templates) throws Exception {
            var resources = (ResourceManager) Proxy.newProxyInstance(loader, new Class<?>[]{ResourceManager.class}, (proxy, method, arguments) -> {
                if (!method.getName().equals("getResource")) throw new UnsupportedOperationException(method.toString());
                byte[] bytes = templates.get((ResourceLocation) arguments[0]);
                return bytes == null ? Optional.empty() : Optional.of(new Resource(null, () -> new ByteArrayInputStream(bytes)));
            });
            Object manager = loader.loadClass(RTF + "world.worldgen.feature.template.template.FeatureTemplateManager")
                    .getConstructor(ResourceManager.class).newInstance(resources);
            return mock(MinecraftServer.class, withSettings().extraInterfaces(loader.loadClass(RTF + "server.RTFMinecraftServer"))
                    .defaultAnswer(call -> call.getMethod().getReturnType().isInstance(manager) ? manager : RETURNS_DEFAULTS.answer(call)));
        }

        /** The vanilla tags and the two of RTF's datapack that its erosion reads. */
        private static void bindBlockTags(ClassLoader loader) throws Exception {
            FarVanillaTags.bootstrap();
            var tags = new HashMap<TagKey<Block>, List<Holder<Block>>>();
            BuiltInRegistries.BLOCK.getTags().forEach(tag -> tags.put(tag.getFirst(), tag.getSecond().stream().toList()));
            var erodible = new ArrayList<>(holders(Blocks.SNOW_BLOCK, Blocks.POWDER_SNOW, Blocks.GRAVEL));
            erodible.addAll(tags.get(BlockTags.DIRT));
            tags.put(tag(loader, "ERODIBLE"), erodible);
            tags.put(tag(loader, "ROCK"), holders(Blocks.GRANITE, Blocks.ANDESITE, Blocks.STONE, Blocks.DIORITE));
            BuiltInRegistries.BLOCK.bindTags(tags);
        }

        private static List<Holder<Block>> holders(Block... blocks) {
            return java.util.Arrays.stream(blocks).<Holder<Block>>map(BuiltInRegistries.BLOCK::wrapAsHolder).toList();
        }

        @SuppressWarnings("unchecked")
        private static TagKey<Block> tag(ClassLoader loader, String field) throws Exception {
            return (TagKey<Block>) loader.loadClass(RTF + "tags.RTFBlockTags").getField(field).get(null);
        }

        /** The vanilla registries, with RTF's erosion and the given vegetation as the only features of the biome under test. */
        @SuppressWarnings({"unchecked", "rawtypes"})
        private static RegistryAccess withForest(ClassLoader loader, Object preset, ResourceKey<Biome> key, Vegetation vegetation) throws Exception {
            var vanilla = TerrainPredictionFixtures.access();
            var configured = new MappedRegistry<ConfiguredFeature<?, ?>>(Registries.CONFIGURED_FEATURE, Lifecycle.stable());
            var placed = new MappedRegistry<PlacedFeature>(Registries.PLACED_FEATURE, Lifecycle.stable());
            Map<ResourceKey<?>, HolderGetter<?>> own = Map.of(Registries.CONFIGURED_FEATURE, configured.createRegistrationLookup(),
                    Registries.PLACED_FEATURE, placed.createRegistrationLookup());
            bootstrap(loader, "PresetConfiguredFeatures", preset, configured, own, vanilla);
            bootstrap(loader, "PresetPlacedFeatures", preset, placed, own, vanilla);
            configured.freeze();
            placed.freeze();
            var biomes = new MappedRegistry<Biome>(Registries.BIOME, Lifecycle.stable());
            for (var entry : vanilla.registryOrThrow(Registries.BIOME).entrySet()) {
                var biome = entry.getValue();
                if (entry.getKey().equals(key)) {
                    var features = new BiomeGenerationSettings.PlainBuilder();
                    // Since RTF 0.0.11 the surface stage erodes the ground, and there is no such feature.
                    placed.getHolder(name("erode")).ifPresent(erode -> features.addFeature(GenerationStep.Decoration.RAW_GENERATION, erode));
                    vegetation.of(biome, name -> feature(placed, name)).forEach(plant -> features.addFeature(GenerationStep.Decoration.VEGETAL_DECORATION, plant));
                    biome = withFeatures(biome, features.build());
                }
                biomes.register(entry.getKey(), biome, RegistrationInfo.BUILT_IN);
            }
            biomes.freeze();
            var registries = new ArrayList<Registry<?>>();
            vanilla.registries().forEach(entry -> registries.add(entry.key().equals(Registries.BIOME) ? biomes : entry.value()));
            return new RegistryAccess.ImmutableRegistryAccess(registries);
        }

        private static Holder<PlacedFeature> feature(Registry<PlacedFeature> placed, String name) {
            return placed.getHolderOrThrow(name(name));
        }

        private static ResourceKey<PlacedFeature> name(String name) {
            return ResourceKey.create(Registries.PLACED_FEATURE, ResourceLocation.fromNamespaceAndPath("reterraforged", name));
        }

        private static Biome withFeatures(Biome biome, BiomeGenerationSettings features) {
            return new Biome.BiomeBuilder().hasPrecipitation(biome.hasPrecipitation()).temperature(biome.getBaseTemperature())
                    .downfall(biome.getModifiedClimateSettings().downfall()).specialEffects(biome.getSpecialEffects())
                    .mobSpawnSettings(biome.getMobSettings()).generationSettings(features).build();
        }

        private static <T> void bootstrap(ClassLoader loader, String type, Object preset, MappedRegistry<T> registry,
                Map<ResourceKey<?>, HolderGetter<?>> own, RegistryAccess vanilla) throws Exception {
            var context = new BootstrapContext<T>() {
                @Override public Holder.Reference<T> register(ResourceKey<T> key, T value, Lifecycle lifecycle) {
                    return registry.register(key, value, RegistrationInfo.BUILT_IN);
                }
                @SuppressWarnings("unchecked")
                @Override public <S> HolderGetter<S> lookup(ResourceKey<? extends Registry<? extends S>> key) {
                    var game = vanilla.lookupOrThrow((ResourceKey<? extends Registry<S>>) key);
                    var added = (HolderGetter<S>) own.get(key);
                    return new HolderGetter<>() {
                        @Override public Optional<Holder.Reference<S>> get(ResourceKey<S> name) {
                            return added == null || name.location().getNamespace().equals("minecraft") ? game.get(name) : added.get(name);
                        }
                        @Override public Optional<HolderSet.Named<S>> get(TagKey<S> tag) { return game.get(tag); }
                    };
                }
            };
            loader.loadClass(RTF + "data.worldgen.preset." + type).getMethod("bootstrap", preset.getClass(), BootstrapContext.class).invoke(null, preset, context);
        }

        /** The game's own region over nine generated chunks and a ring that has only biomes. The mocked server supplies metadata only. */
        static class Region extends WorldGenRegion {
            private final Map<Long, ProtoChunk> chunks;
            private final ChunkPos at;
            /** What features placed through the level. RTF's erosion writes to the chunk itself. */
            final Map<BlockPos, BlockState> written = new HashMap<>();
            final StructureManager structures = new StructureManager(this, new WorldOptions(SEED, false, false), null);

            Region(ServerLevel server, Map<Long, ProtoChunk> chunks, ChunkPos at) {
                super(server, null, null, chunks.get(at.toLong()));
                this.chunks = chunks;
                this.at = at;
            }

            static Region generate(World world, ChunkPos at) {
                var chunks = new HashMap<Long, ProtoChunk>();
                ChunkPos.rangeClosed(at, 2).forEach(pos -> chunks.put(pos.toLong(), chunk(world, pos)));
                var region = new Region(server(world), chunks, at);
                region.fill(world, pos -> pos.getChessboardDistance(at) <= 1);
                return region;
            }

            static ServerLevel server(World world) {
                var server = mock(ServerLevel.class);
                var source = mock(ServerChunkCache.class);
                when(server.getSeed()).thenReturn(SEED);
                when(server.getChunkSource()).thenReturn(source);
                when(server.getServer()).thenReturn(world.server);
                when(server.registryAccess()).thenReturn(world.access);
                // Chunks are lit after their features, and water freezes only where no block light falls.
                var unlit = new LevelLightEngine(source, false, false);
                when(server.getLightEngine()).thenReturn(unlit);
                when(source.randomState()).thenReturn(world.state);
                return server;
            }

            /** Biomes for every chunk of the region, and terrain with its surface for the ones asked for. */
            void fill(World world, java.util.function.Predicate<ChunkPos> terrain) {
                for (var chunk : chunks.values()) {
                    chunk.fillBiomesFromNoise(world.generator.getBiomeSource(), world.state.sampler());
                    chunk.setPersistedStatus(ChunkStatus.BIOMES);
                }
                var near = chunks.values().stream().filter(chunk -> terrain.test(chunk.getPos())).toList();
                for (var chunk : near) {
                    world.generator.fillFromNoise(Blender.empty(), world.state, structures, chunk).join();
                    chunk.setPersistedStatus(ChunkStatus.NOISE);
                }
                for (var chunk : near) world.generator.buildSurface(this, structures, world.state, chunk);
                // From here on the game keeps the height maps that features read.
                for (var chunk : near) chunk.setPersistedStatus(ChunkStatus.CARVERS);
            }

            ProtoChunk center() { return chunks.get(at.toLong()); }

            @Override public ChunkAccess getChunk(int x, int z, ChunkStatus status, boolean required) {
                var chunk = chunks.get(ChunkPos.asLong(x, z));
                if (chunk == null) throw new IllegalStateException("outside the region: " + x + ", " + z);
                return chunk;
            }
            @Override public boolean hasChunk(int x, int z) { return chunks.containsKey(ChunkPos.asLong(x, z)); }
            @Override public boolean isOldChunkAround(ChunkPos pos, int radius) { return false; }
            @Override public int getMinBuildHeight() { return MIN_Y; }
            @Override public int getHeight() { return HEIGHT; }
            @Override public int getSeaLevel() { return SEA; }
            @Override public boolean ensureCanWrite(BlockPos pos) { return new ChunkPos(pos).getChessboardDistance(at) <= 1; }
            @Override public boolean setBlock(BlockPos pos, BlockState state, int flags, int depth) {
                if (!ensureCanWrite(pos)) return false;
                getChunk(pos).setBlockState(pos, state, false);
                written.put(pos.immutable(), state);
                return true;
            }
        }
    }
}
