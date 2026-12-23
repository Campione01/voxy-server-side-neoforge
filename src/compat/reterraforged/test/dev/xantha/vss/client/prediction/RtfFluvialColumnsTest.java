package dev.xantha.vss.client.prediction;

import static org.junit.jupiter.api.Assertions.*;

import dev.xantha.vss.networking.payloads.WorldgenProfileS2CPayload.DimensionProfile;
import dev.xantha.vss.testutil.TerrainPredictionFixtures;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.util.TreeMap;
import java.util.function.Supplier;
import java.util.zip.ZipFile;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.biome.BiomeManager;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.biome.FixedBiomeSource;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.UpgradeData;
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
 * Columns of a REALISTIC landscape as VSS predicts them and as ReTerraForged's own surface stage places them, with
 * -PvssReTerraForgedJar: a narrow rill, a river and a lake of a small overlay, read through the context VSS builds.
 */
@EnabledIfSystemProperty(named = "vss.reTerraForgedJar", matches = ".+")
class RtfFluvialColumnsTest {
    @BeforeAll static void applyRtfsMixins() throws Exception { RtfPreviewNoiseTest.applyRtfsMixins(); }

    static boolean realistic() throws Exception {
        try (var jar = new ZipFile(Path.of(System.getProperty("vss.reTerraForgedJar")).toFile())) {
            return jar.getEntry("raccoonman/reterraforged/world/worldgen/surface/fluvial/WaterSurfaceResolver.class") != null;
        }
    }

    @Test void groundAndWaterStandWhereRtfPlacesThem() throws Exception {
        Assumptions.assumeTrue(realistic(), "this release has no REALISTIC hydrology");
        RtfPreviewNoiseTest.inGame(Scene.class, "exact", false);
    }

    @Test void previewsShowTheWaterOfTheirGroundAndNeverTakeAnUnknownPlaceForDry() throws Exception {
        Assumptions.assumeTrue(realistic(), "this release has no REALISTIC hydrology");
        RtfPreviewNoiseTest.inGame(Scene.class, "preview", false);
    }

    static final class Scene {
        private static final String WORLD = "raccoonman.reterraforged.world.worldgen.";
        private static final long SEED = 918273645123L;
        private static final int SEA = 63, MIN_Y = -64, HEIGHT = 384, OWNED = 96;
        /** The compared chunk's corner. */
        static final int X0 = 1600, Z0 = -800;
        private static final int CREEK = 3, PLUNGE = 8, RIVER = 8, RIVER_END = 12, LAKE = 14, LAKE_END = 40;
        private static final int NONE = Integer.MIN_VALUE;

        /** The overlay's top solid block before RTF opens a rill, the top water block or NONE, and the rill's bed or NONE. */
        private record Site(int ground, int water, int rillBed) { }

        /** Land falling one block every four and three more at the plunge, with the creek running down it. */
        private static Site site(int dx, int dz) {
            int land = 100 - Math.floorDiv(dx, 4) - (dx >= PLUNGE ? 3 : 0);
            if (dz == CREEK) return new Site(land, land - 1, land - 3);
            if (dz >= RIVER && dz <= RIVER_END) return new Site(80, 84, NONE);
            if (dz >= LAKE && dz <= LAKE_END) return new Site(80, 88, NONE);
            return new Site(land, NONE, NONE);
        }

        private static Class<?> type(String name) throws ClassNotFoundException { return Class.forName(WORLD + name); }

        /** The method of this name and arity; a failure inside it is thrown as itself. */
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

        /** A landscape that owns a square around the chunk and sets every height in it. */
        static final class Landscape implements InvocationHandler {
            private final Object levels;
            private volatile boolean inMemory = true;
            Landscape(Object levels) { this.levels = levels; }

            /** What the prediction add-on makes of a read for which RTF would wait. */
            private void require() { if (!inMemory) throw PredictionWorkDeferred.awaiting(0); }

            private float height(int block) throws Exception { return (float) levels.getClass().getMethod("scale", int.class).invoke(levels, block); }

            @Override public Object invoke(Object proxy, Method method, Object[] arguments) throws Throwable {
                switch (method.getName()) {
                    case "hashCode": return System.identityHashCode(proxy);
                    case "equals": return proxy == arguments[0];
                    case "toString": return "test landscape";
                    case "ready": return inMemory;
                    case "owns": require(); return owns((float) arguments[0], (float) arguments[1]);
                    case "mark": require(); mark(arguments[0], (float) arguments[1], (float) arguments[2]); return null;
                    case "compose": require(); compose(arguments[0], (float) arguments[1], (float) arguments[2]); return true;
                    default: return InvocationHandler.invokeDefault(proxy, method, arguments);
                }
            }

            private static boolean owns(float x, float z) { return Math.abs(x - X0) <= OWNED && Math.abs(z - Z0) <= OWNED; }

            private void mark(Object cell, float x, float z) throws Exception {
                int dz = (int) z - Z0;
                Site site = site((int) x - X0, dz);
                Class<?> marks = type("cell.fluvial.FluvialMarks");
                if (site.rillBed != NONE) {
                    Class<?> role = type("hydrology.rill.RillPlan$Role");
                    Object column = type("hydrology.rill.RillPlan$Column").getConstructor(int.class, int.class, int.class, int.class, role)
                            .newInstance((int) x, (int) z, site.rillBed, site.water, role.getField((int) x - X0 == PLUNGE ? "PLUNGE" : "CREEK").get(null));
                    call(marks, null, "rill", cell, column, height(site.water));
                } else if (dz >= LAKE && site.water != NONE) call(marks, null, "lake", cell, true, height(site.water));
                else if (site.water != NONE) call(marks, null, "channel", cell, 10.0F);
                // Keeps the tile filters off, so that a tile's cell and a lone cell are the same.
                set(cell, "erosionMask", true);
            }

            private void compose(Object cell, float x, float z) throws Exception {
                Site site = site((int) x - X0, (int) z - Z0);
                set(cell, "height", height(site.ground));
                if (site.water != NONE) set(cell, "fluvialWaterLevel", height(site.water));
            }
        }

        /** RTF's height density alone: the noise router's DEPTH, without caves. */
        static NoiseRouter router(int resolution) throws Exception {
            var loader = Scene.class.getClassLoader();
            var marked = LegacyRtfRuntimeTest.markedRouter(loader);
            var height = (DensityFunction) type("densityfunction.ClampToNearestUnit").getConstructor(DensityFunction.class, int.class)
                    .newInstance(marked.finalDensity(), resolution);
            var depth = DensityFunctions.add(DensityFunctions.yClampedGradient(MIN_Y, MIN_Y + HEIGHT, 1 - MIN_Y / 128.0, 1 - (MIN_Y + HEIGHT) / 128.0),
                    DensityFunctions.add(DensityFunctions.constant(-1.00375), DensityFunctions.mul(height, DensityFunctions.constant(2.0))));
            var cell = marked.temperature();
            return new NoiseRouter(cell, cell, cell, cell, cell, cell, cell, cell, cell, cell, depth, depth, cell, cell, cell);
        }

        /** The overlay is held here because RTF's registry holds it weakly. */
        record World(Object context, Object overlay, Landscape landscape, Supplier<FreeTerraForgedTerrainSampler> samplers) { }

        static World open() throws Exception {
            TerrainPredictionFixtures.bootstrap();
            var loader = Scene.class.getClassLoader();
            Object preset = loader.loadClass("raccoonman.reterraforged.data.worldgen.preset.settings.Presets").getMethod("makeRTFDefault").invoke(null);
            Object rivers = call(preset.getClass(), preset, "rivers");
            var mode = rivers.getClass().getField("hydrologyMode");
            mode.set(rivers, mode.getType().getField("REALISTIC").get(null));
            Object properties = call(preset.getClass(), preset, "world");
            properties = properties.getClass().getField("properties").get(properties);
            int resolution = (int) call(properties.getClass(), properties, "terrainScaler");
            assertEquals(SEA, properties.getClass().getField("seaLevel").getInt(properties));
            Object levels = type("cell.heightmap.Levels").getConstructor(int.class, int.class).newInstance(resolution, SEA);
            Class<?> overlayType = type("cell.fluvial.FluvialOverlay");
            var landscape = new Landscape(levels);
            Object overlay = Proxy.newProxyInstance(loader, new Class<?>[]{overlayType, type("cell.fluvial.FluvialOverlay$Lazy")}, landscape);
            Class<?> registry = type("cell.fluvial.FluvialOverlayRegistry");
            registry.getMethod("register", overlayType, long.class, String.class, preset.getClass(), Object.class)
                    .invoke(registry.getMethod("global").invoke(null), overlay, SEED, "minecraft:overworld", preset, null);

            var rtf = LegacyRtfRuntimeTest.snapshot(loader, preset);
            var vanilla = TerrainPredictionFixtures.access();
            var base = TerrainPredictionFixtures.noise().generatorSettings().value();
            var settings = new NoiseGeneratorSettings(base.noiseSettings(), base.defaultBlock(), base.defaultFluid(), router(resolution), base.surfaceRule(),
                    base.spawnTarget(), SEA, base.disableMobGeneration(), base.isAquifersEnabled(), base.oreVeinsEnabled(), base.useLegacyRandomSource());
            var state = FreeTerraForgedCompat.create(true, true, rtf, "reterraforged", settings, true,
                    () -> RandomState.create(settings, vanilla.lookupOrThrow(Registries.NOISE), SEED));
            Object context = Class.forName(LegacyRtfRuntime.STATE).getMethod("generatorContext").invoke(state);
            assertSame(overlay, call(context.getClass(), context, "fluvialOverlay"), "VSS's context generates with the registered landscape");
            var generator = new NoiseBasedChunkGenerator(new FixedBiomeSource(plains()), Holder.direct(settings));
            var profile = new DimensionProfile(ResourceLocation.withDefaultNamespace("overworld"), MIN_Y, HEIGHT, "noise", "minecraft:overworld", SEED);
            return new World(context, overlay, landscape,
                    () -> new FreeTerraForgedTerrainSampler(profile, generator, state, LevelHeightAccessor.create(MIN_Y, HEIGHT), null, vanilla));
        }

        private static Holder<net.minecraft.world.level.biome.Biome> plains() {
            return TerrainPredictionFixtures.access().registryOrThrow(Registries.BIOME).getHolderOrThrow(Biomes.PLAINS);
        }

        /** The chunk as the noise stage leaves it, then through the calls RTF makes before its surface rules. */
        private static ProtoChunk placed(Object context) throws Exception {
            var chunk = new ProtoChunk(new ChunkPos(X0 >> 4, Z0 >> 4), UpgradeData.EMPTY, LevelHeightAccessor.create(MIN_Y, HEIGHT),
                    TerrainPredictionFixtures.access().registryOrThrow(Registries.BIOME), null);
            BlockState stone = Blocks.STONE.defaultBlockState();
            Object lookup = context.getClass().getField("lookup").get(context), levels = context.getClass().getField("levels").get(context);
            Object cell = type("cell.Cell").getConstructor().newInstance();
            var pos = new BlockPos.MutableBlockPos();
            for (int dx = 0; dx < 16; dx++) for (int dz = 0; dz < 16; dz++) {
                call(cell.getClass(), cell, "reset");
                call(lookup.getClass(), lookup, "applyCell", cell, X0 + dx, Z0 + dz, true, false);
                int floor = (int) levels.getClass().getMethod("scale", float.class).invoke(levels, cell.getClass().getField("height").getFloat(cell));
                for (int y = MIN_Y; y <= floor; y++) chunk.setBlockState(pos.set(X0 + dx, y, Z0 + dz), stone, false);
            }
            Class<?> placement = type("surface.fluvial.FluvialWaterPlacement");
            placement.getMethod("fillToFloors", ChunkAccess.class, context.getClass(), BlockState.class).invoke(null, chunk, context, stone);
            var biomes = new BiomeManager((x, y, z) -> plains(), 0L);
            assertEquals(true, placement.getMethod("place", ChunkAccess.class, BiomeManager.class, context.getClass(), BlockState.class)
                    .invoke(null, chunk, biomes, context, stone));
            return chunk;
        }

        private static int top(ProtoChunk chunk, int x, int z, boolean water) {
            for (int y = MIN_Y + HEIGHT - 1; y >= MIN_Y; y--) {
                var state = chunk.getBlockState(new BlockPos(x, y, z));
                if (!state.isAir() && state.getFluidState().isEmpty() != water) return y;
            }
            return NONE;
        }

        private static String column(ClientColumnSample sample) {
            return (sample.surfaceY() - 1) + "/" + (sample.hasFluid() ? sample.fluidY() - 1 : NONE);
        }

        private static boolean tile(Object context, int x, int z) throws Exception {
            Object cache = context.getClass().getField("cache").get(context);
            return call(cache.getClass(), cache, "provideAtChunkIfPresent", x >> 4, z >> 4) != null;
        }

        static void preview() throws Exception {
            var world = open();
            var cells = LegacyRtfDecidedCells.of(world.context);
            assertNotNull(cells);
            var water = new FreeTerraForgedWater(world.context);
            for (int dz : new int[]{CREEK, RIVER, LAKE}) {
                Object cell = cells.cellAt(X0, Z0 + dz);
                Site site = site(0, dz);
                assertEquals(site.water + 1, water.surfaceY(cell), "water of row " + dz);
                assertEquals(site.rillBed == NONE ? NONE : site.rillBed + 1, water.rillGroundY(cell), "rill bed of row " + dz);
            }
            assertNull(cells.cellAt(X0 + OWNED + 1, Z0 + CREEK), "land no landmass owns");
            assertFalse(tile(world.context, X0, Z0), "none of these reads made a terrain tile");

            var sampler = world.samplers.get();
            var exact = new String[256];
            for (int i = 0; i < exact.length; i++) exact[i] = column(sampler.sampleSurface(X0 + (i & 15), Z0 + (i >> 4)));
            // RTF forgets a landmass long before the tiles made from it. The ground still comes from the tile then.
            world.landscape.inMemory = false;
            previews(sampler, exact);
            int x = X0 + 80, z = Z0 + RIVER;
            assertFalse(tile(world.context, x, z));
            assertThrows(PredictionWorkDeferred.class, () -> sampler.previewWater(x, z, NONE, NONE), "nothing knows whether a river runs here");
            assertFalse(tile(world.context, x, z), "a question about water made a terrain tile");

            world.landscape.inMemory = true;
            assertEquals(site(x - X0, RIVER).water + 1, sampler.previewWater(x, z, NONE, NONE).waterY());
            assertNull(sampler.previewWater(x, Z0, NONE, NONE), "dry land");
            previews(sampler, exact);
            previews(world.samplers.get(), exact);
        }

        private static void previews(ClientTerrainSampler sampler, String[] exact) {
            for (int i = 0; i < exact.length; i++) {
                var preview = sampler.samplePreview(X0 + (i & 15), Z0 + (i >> 4));
                assertTrue(preview.approximate());
                assertEquals(exact[i], column(preview), "preview and exact column " + (i & 15) + "," + (i >> 4));
            }
        }

        static void exact() throws Exception {
            var world = open();
            var chunk = placed(world.context);
            var sampler = world.samplers.get();
            var differences = new TreeMap<String, String>();
            // RTF's grade at a plunge is the pool. Its settle hangs the sheet from the lip above, which no single cell knows.
            Site pool = site(PLUNGE, CREEK), lip = site(PLUNGE - 1, CREEK);
            var sheet = new TreeMap<>(java.util.Map.of(PLUNGE + "," + CREEK,
                    "VSS " + pool.rillBed + "/" + pool.water + " RTF " + pool.rillBed + "/" + lip.water));
            for (int dz = 0; dz < 16; dz++) for (int dx = 0; dx < 16; dx++) {
                int x = X0 + dx, z = Z0 + dz;
                var sample = sampler.sampleSurface(x, z);
                String mine = column(sample);
                String rtf = top(chunk, x, z, false) + "/" + top(chunk, x, z, true);
                if (!mine.equals(rtf)) differences.put(dx + "," + dz, "VSS " + mine + " RTF " + rtf);
            }
            assertEquals(sheet, differences, "top solid block/top water block");
        }
    }
}
