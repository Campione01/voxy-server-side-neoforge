package dev.xantha.vss.client.prediction;

import static org.junit.jupiter.api.Assertions.*;

import com.mojang.serialization.MapCodec;
import dev.xantha.vss.networking.payloads.WorldgenProfileS2CPayload.DimensionProfile;
import dev.xantha.vss.testutil.TerrainPredictionFixtures;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.List;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import java.util.stream.Stream;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeManager;
import net.minecraft.world.level.biome.BiomeSource;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.UpgradeData;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.DensityFunctions;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.NoiseRouter;
import net.minecraft.world.level.levelgen.RandomState;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

/**
 * Ice of a REALISTIC landscape as VSS predicts it and as ReTerraForged's own placement leaves it, with -PvssReTerraForgedJar.
 * All water stands at a height where the temperature alone would freeze every column.
 */
@EnabledIfSystemProperty(named = "vss.reTerraForgedJar", matches = ".+")
class RtfWaterIceTest {
    @BeforeAll static void applyRtfsMixins() throws Exception { RtfPreviewNoiseTest.applyRtfsMixins(); }

    @Test void predictedIceIsWhereRtfPlacesIt() throws Exception {
        Assumptions.assumeTrue(RtfFluvialColumnsTest.realistic(), "this release has no REALISTIC hydrology");
        RtfPreviewNoiseTest.inGame(Scene.class, "ice", false);
    }

    @Test void theTemperatureDecidesWhereRtfPlacesNoWater() throws Exception { RtfPreviewNoiseTest.inGame(Scene.class, "sea", false); }

    @Test void predictedChannelRoofMatchesWorldGeneration() throws Exception {
        Assumptions.assumeTrue(RtfPreviewNoiseTest.released(Scene.WORLD + "surface.fluvial.ChannelRoof"),
                "this release has no channel roof pass");
        RtfPreviewNoiseTest.inGame(Scene.class, "roof", false);
    }

    static final class Scene {
        private static final String WORLD = "raccoonman.reterraforged.world.worldgen.";
        static final long SEED = 918273645123L;
        static final int SEA = 63, MIN_Y = -64, HEIGHT = 384, OWNED = 96;
        private static final int LAND = 180, WATER = 179, SEABED = 40;
        static final int X0 = 1600, Z0 = -800;
        /** Biomes change from snowy plains to windswept hills at this column. */
        private static final int HILLS = 8;

        /** One stretch of the compared chunk along x, by its row. A snowy plain freezes a river, a cold hill only where it is high. */
        private enum Row {
            LAND, CREEK, TARN_CREEK, RIVER, LAKE, LAKE_IN_WARM_LAND, SEA;
            static Row at(int dz) {
                return switch (dz) {
                    case 1 -> CREEK;
                    case 3 -> TARN_CREEK;
                    case 5, 6, 7 -> RIVER;
                    case 9, 10 -> LAKE;
                    case 12, 13 -> LAKE_IN_WARM_LAND;
                    default -> dz < 15 ? LAND : SEA;
                };
            }
            boolean ownWater() { return this != LAND && this != SEA; }
            int ground() { return this == SEA ? SEABED : this == RIVER || this == LAKE || this == LAKE_IN_WARM_LAND ? WATER - 3 : Scene.LAND; }
        }

        static Class<?> type(String name) throws ClassNotFoundException { return Class.forName(WORLD + name); }

        private static Object call(Class<?> owner, Object target, String name, Object... arguments) throws Exception {
            for (Method method : owner.getMethods()) {
                if (!method.getName().equals(name) || method.getParameterCount() != arguments.length) continue;
                try { return method.invoke(target, arguments); }
                catch (InvocationTargetException failure) {
                    if (failure.getCause() instanceof Error error) throw error;
                    throw (Exception) failure.getCause();
                }
            }
            throw new NoSuchMethodException(owner.getName() + "." + name);
        }

        private static void set(Object target, String field, Object value) throws Exception { target.getClass().getField(field).set(target, value); }

        private static Holder<Biome> biome(ResourceKey<Biome> key) {
            return TerrainPredictionFixtures.access().registryOrThrow(Registries.BIOME).getHolderOrThrow(key);
        }

        private record Landscape(Object levels, AtomicBoolean inMemory, short channelFloor) implements InvocationHandler {
            private float height(int block) throws Exception { return (float) levels.getClass().getMethod("scale", int.class).invoke(levels, block); }

            /** What the prediction add-on makes of a read for which RTF would wait. */
            private void require() { if (!inMemory.get()) throw PredictionWorkDeferred.awaiting(0); }

            @Override public Object invoke(Object proxy, Method method, Object[] arguments) throws Throwable {
                switch (method.getName()) {
                    case "hashCode": return System.identityHashCode(proxy);
                    case "equals": return proxy == arguments[0];
                    case "toString": return "test landscape";
                    case "ready": return inMemory.get();
                    case "owns": require(); return Math.abs((float) arguments[0] - X0) <= OWNED && Math.abs((float) arguments[1] - Z0) <= OWNED;
                    case "mark": require(); mark(arguments[0], (int) (float) arguments[1], (int) (float) arguments[2]); return null;
                    case "compose": require(); compose(arguments[0], Row.at((int) (float) arguments[2] - Z0)); return true;
                    default: return InvocationHandler.invokeDefault(proxy, method, arguments);
                }
            }

            private void mark(Object cell, int x, int z) throws Exception {
                Class<?> marks = type("cell.fluvial.FluvialMarks");
                Row row = Row.at(z - Z0);
                switch (row) {
                    case CREEK, TARN_CREEK -> {
                        Class<?> role = type("hydrology.rill.RillPlan$Role");
                        Object column = type("hydrology.rill.RillPlan$Column").getConstructor(int.class, int.class, int.class, int.class, role)
                                .newInstance(x, z, WATER - 2, WATER, role.getField(row.name()).get(null));
                        call(marks, null, "rill", cell, column, height(WATER));
                    }
                    case RIVER -> {
                        call(marks, null, "channel", cell, 10.0F);
                        if (channelFloor != 0) set(cell, "fluvialClass", channelFloor);
                    }
                    case LAKE, LAKE_IN_WARM_LAND -> call(marks, null, "lake", cell, true, height(WATER));
                    case SEA -> call(marks, null, "dry", cell, type("cell.fluvial.FluvialLandform").getField("SEA").get(null));
                    case LAND -> { }
                }
                // Keeps the tile filters off, so that a tile's cell and a lone cell are the same.
                set(cell, "erosionMask", true);
            }

            private void compose(Object cell, Row row) throws Exception {
                set(cell, "height", height(row.ground()));
                if (row.ownWater()) set(cell, "fluvialWaterLevel", height(WATER));
                if (row == Row.LAKE_IN_WARM_LAND) set(cell, "fluvialLakeLandBiome", biome(Biomes.PLAINS).value());
            }
        }

        static final class Bands extends BiomeSource {
            @Override protected MapCodec<? extends BiomeSource> codec() { return MapCodec.unit(this); }
            @Override protected Stream<Holder<Biome>> collectPossibleBiomes() { return Stream.of(biome(Biomes.SNOWY_PLAINS), biome(Biomes.WINDSWEPT_HILLS)); }
            @Override public Holder<Biome> getNoiseBiome(int x, int y, int z, Climate.Sampler climate) {
                return biome(x < X0 + HILLS >> 2 ? Biomes.SNOWY_PLAINS : Biomes.WINDSWEPT_HILLS);
            }
        }

        /** RTF's height density alone: the noise router's DEPTH, without caves. */
        private static NoiseRouter router(int resolution) throws Exception {
            var marked = LegacyRtfRuntimeTest.markedRouter(Scene.class.getClassLoader());
            var height = (DensityFunction) type("densityfunction.ClampToNearestUnit").getConstructor(DensityFunction.class, int.class)
                    .newInstance(marked.finalDensity(), resolution);
            var depth = DensityFunctions.add(DensityFunctions.yClampedGradient(MIN_Y, MIN_Y + HEIGHT, 1 - MIN_Y / 128.0, 1 - (MIN_Y + HEIGHT) / 128.0),
                    DensityFunctions.add(DensityFunctions.constant(-1.00375), DensityFunctions.mul(height, DensityFunctions.constant(2.0))));
            var cell = marked.temperature();
            return new NoiseRouter(cell, cell, cell, cell, cell, cell, cell, cell, cell, cell, depth, depth, cell, cell, cell);
        }

        static final DimensionProfile PROFILE = new DimensionProfile(ResourceLocation.withDefaultNamespace("overworld"), SEED, MIN_Y, HEIGHT, "noise",
                "minecraft:overworld", 1);

        /** RTF's settings of a world, and the hydrology a level of this process has registered for it: the test landscape, or null. */
        record Rtf(Object preset, Object overlay, NoiseGeneratorSettings settings) { }

        /** The overlay must be held as long as it is read because RTF's registry holds it weakly. */
        private record World(Object context, Object overlay, RandomState state, Supplier<FreeTerraForgedTerrainSampler> samplers) { }

        static Rtf rtf(boolean realistic) throws Exception {
            return rtf(realistic, (short) 0);
        }

        private static Rtf rtf(boolean realistic, short channelFloor) throws Exception {
            TerrainPredictionFixtures.bootstrap();
            FarVanillaTags.bootstrap();
            var loader = Scene.class.getClassLoader();
            Object preset = loader.loadClass("raccoonman.reterraforged.data.worldgen.preset.settings.Presets").getMethod("makeRTFDefault").invoke(null);
            Object properties = call(preset.getClass(), preset, "world");
            properties = properties.getClass().getField("properties").get(properties);
            int resolution = (int) call(properties.getClass(), properties, "terrainScaler");
            Object overlay = null;
            if (realistic) {
                Object rivers = call(preset.getClass(), preset, "rivers");
                var mode = rivers.getClass().getField("hydrologyMode");
                mode.set(rivers, mode.getType().getField("REALISTIC").get(null));
                var landscape = new Landscape(type("cell.heightmap.Levels").getConstructor(int.class, int.class)
                        .newInstance(resolution, SEA), new AtomicBoolean(true), channelFloor);
                Class<?> overlayType = type("cell.fluvial.FluvialOverlay"), registry = type("cell.fluvial.FluvialOverlayRegistry");
                overlay = Proxy.newProxyInstance(loader, new Class<?>[]{overlayType, type("cell.fluvial.FluvialOverlay$Lazy")}, landscape);
                registry.getMethod("register", overlayType, long.class, String.class, preset.getClass(), Object.class)
                        .invoke(registry.getMethod("global").invoke(null), overlay, SEED, "minecraft:overworld", preset, null);
            }
            var base = TerrainPredictionFixtures.noise().generatorSettings().value();
            return new Rtf(preset, overlay, new NoiseGeneratorSettings(base.noiseSettings(), base.defaultBlock(), base.defaultFluid(), router(resolution),
                    base.surfaceRule(), base.spawnTarget(), SEA, base.disableMobGeneration(), base.isAquifersEnabled(), base.oreVeinsEnabled(),
                    base.useLegacyRandomSource()));
        }

        private static World open(boolean realistic) throws Exception {
            return open(rtf(realistic));
        }

        private static World open(Rtf rtf) throws Exception {
            var vanilla = TerrainPredictionFixtures.access();
            var state = FreeTerraForgedCompat.create(true, true, LegacyRtfRuntimeTest.snapshot(Scene.class.getClassLoader(), rtf.preset), "reterraforged",
                    rtf.settings, true, () -> RandomState.create(rtf.settings, vanilla.lookupOrThrow(Registries.NOISE), SEED));
            return new World(context(state), rtf.overlay, state, () -> new FreeTerraForgedTerrainSampler(PROFILE,
                    new NoiseBasedChunkGenerator(new Bands(), Holder.direct(rtf.settings)), state, LevelHeightAccessor.create(MIN_Y, HEIGHT), null, vanilla));
        }

        static Object context(RandomState state) throws Exception {
            return Class.forName(LegacyRtfRuntime.STATE).getMethod("generatorContext").invoke(state);
        }

        /** The chunk as the noise stage leaves it, without the sea. */
        private static ProtoChunk ground() {
            var chunk = new ProtoChunk(new ChunkPos(X0 >> 4, Z0 >> 4), UpgradeData.EMPTY, LevelHeightAccessor.create(MIN_Y, HEIGHT),
                    TerrainPredictionFixtures.access().registryOrThrow(Registries.BIOME), null);
            fillGround(chunk);
            return chunk;
        }

        private static void fillGround(ProtoChunk chunk) {
            var pos = new BlockPos.MutableBlockPos();
            for (int dx = 0; dx < 16; dx++) for (int dz = 0; dz < 16; dz++)
                for (int y = MIN_Y; y <= Row.at(dz).ground(); y++) chunk.setBlockState(pos.set(X0 + dx, y, Z0 + dz), Blocks.STONE.defaultBlockState(), false);
        }

        static void roof() throws Exception {
            short floor = type("hydrology.v2.ColumnClass").getField("CHANNEL_FLOOR").getShort(null);
            var world = open(rtf(true, floor));
            var cap = new BlockPos(X0 + 5, WATER + 4, Z0 + 6);
            try (var sampler = world.samplers.get()) {
                var result = PredictionSurfaceStageLoopTest.compareSurface(sampler, new ChunkPos(cap), ChunkStatus.NOISE, chunk -> {
                    fillGround(chunk);
                    chunk.setBlockState(cap, Blocks.STONE.defaultBlockState(), false);
                });
                assertTrue(result.getBlockState(cap).isAir(), "the shell above the river must be removed");
                var surface = result.getBlockState(cap.below(4));
                assertTrue(surface.is(Blocks.WATER) || surface.is(Blocks.ICE), "the channel must contain water or ice");
            }
        }

        private static BiomeManager zoom(BiomeManager.NoiseBiomeSource biomes) { return new BiomeManager(biomes, BiomeManager.obfuscateSeed(SEED)); }

        static void ice() throws Exception {
            var world = open(true);
            var sampler = world.samplers.get();
            Class<?> placement = type("surface.fluvial.FluvialWaterPlacement");
            BlockState stone = Blocks.STONE.defaultBlockState();
            // What RTF's hook in the surface stage calls. A sparse stage knows no biome around the columns it builds.
            var chunk = ground();
            assertEquals(true, placement.getMethod("place", ChunkAccess.class, BiomeManager.class, world.context.getClass(), BlockState.class, RandomState.class)
                    .invoke(null, chunk, zoom((x, y, z) -> biome(Biomes.PLAINS)), world.context, stone, world.state));
            var reference = ground();
            assertEquals(true, placement.getMethod("place", ChunkAccess.class, BiomeManager.class, world.context.getClass(), BlockState.class)
                    .invoke(null, reference, zoom(sampler::noiseBiome), world.context, stone));
            var ice = new TreeMap<Row, Integer>();
            var differences = new TreeMap<String, String>();
            var placed = new PredictionVegetation(sampler).chunk(X0 >> 4, Z0 >> 4);
            for (int dz = 0; dz < 16; dz++) for (int dx = 0; dx < 16; dx++) {
                Row row = Row.at(dz);
                var top = new BlockPos(X0 + dx, WATER, Z0 + dz);
                assertEquals(row.ownWater(), sampler.decidesIce(top.getX(), top.getZ()), row + " " + dx);
                if (!row.ownWater()) continue;
                BlockState water = chunk.getBlockState(top);
                assertSame(reference.getBlockState(top), water, "the biomes of the state, " + row + " " + dx);
                boolean frozen = water.is(Blocks.ICE);
                assertTrue(frozen || water.is(Blocks.WATER) && water.getFluidState().isSource(), "standing water, " + row + " " + water);
                if (frozen) ice.merge(row, 1, Integer::sum);
                var sample = sampler.sampleSurface(top.getX(), top.getZ());
                assertEquals(WATER + 1, sample.fluidY());
                if (sample.ice() != frozen) differences.put("surface " + row + " " + dx, water.toString());
                // Previews read the biome of the quart, not the block's.
                if ((row != Row.RIVER || Math.abs(dx - HILLS) > 4) && sampler.samplePreview(top.getX(), top.getZ()).ice() != frozen)
                    differences.put("preview " + row + " " + dx, water.toString());
                if (placed.containsKey(top)) differences.put("freeze step " + row + " " + dx, placed.get(top).toString());
            }
            assertEquals(new TreeMap<String, String>(), differences);
            assertEquals(new TreeSet<>(List.of(Row.TARN_CREEK, Row.RIVER, Row.LAKE)), new TreeSet<>(ice.keySet()), "columns with ice " + ice);
            assertEquals(16, ice.get(Row.TARN_CREEK));
            assertEquals(32, ice.get(Row.LAKE));
            assertEquals(24, ice.get(Row.RIVER), 10, "the snowy half of three rows");

            // RTF forgets a landmass long before the tiles made from it. That must not freeze what it keeps liquid.
            ((Landscape) Proxy.getInvocationHandler(world.overlay)).inMemory.set(false);
            var later = world.samplers.get();
            for (int dz = 0; dz < 16; dz++) for (int dx = 0; dx < 16; dx++) {
                Row row = Row.at(dz);
                if (!row.ownWater() || row == Row.RIVER && Math.abs(dx - HILLS) <= 4) continue;
                var preview = later.samplePreview(X0 + dx, Z0 + dz);
                assertEquals(WATER + 1, preview.fluidY(), "water without the landscape, " + row + " " + dx);
                assertEquals(chunk.getBlockState(new BlockPos(X0 + dx, WATER, Z0 + dz)).is(Blocks.ICE), preview.ice(), "ice without the landscape, " + row + " " + dx);
            }
            ((Landscape) Proxy.getInvocationHandler(world.overlay)).inMemory.set(true);
            var land = new BlockPos(X0 + 2, LAND + 1, Z0);
            assertTrue(placed.get(land) != null && placed.get(land).is(Blocks.SNOW), "the freeze step ran: " + placed.get(land));
            seaFreezesByTemperature(sampler);
        }

        static void sea() throws Exception {
            var sampler = open(false).samplers.get();
            var frozen = new TreeSet<Boolean>();
            for (int dx = -512; dx < 512; dx += 16) for (int dz = -512; dz < 512; dz += 16) {
                var sample = sampler.sampleSurface(X0 + dx, Z0 + dz);
                if (!sample.hasFluid()) continue;
                assertFalse(sampler.decidesIce(X0 + dx, Z0 + dz));
                if (Math.abs(dx - HILLS) > 8) assertEquals(dx < HILLS, sample.ice(), "sea at " + dx + ", " + dz);
                frozen.add(sample.ice());
            }
            assertTrue(sampler.sampleSurface(X0, Z0).surfaceY() > MIN_Y, "terrain " + frozen);
        }

        private static void seaFreezesByTemperature(ClientTerrainSampler sampler) {
            for (int dx : new int[]{1, 14}) {
                var sample = sampler.sampleSurface(X0 + dx, Z0 + 15);
                assertEquals(SEA, sample.fluidY());
                assertEquals(dx < HILLS, sample.ice(), "sea at " + dx);
            }
        }
    }
}
