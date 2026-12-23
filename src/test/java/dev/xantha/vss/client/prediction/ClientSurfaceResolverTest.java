package dev.xantha.vss.client.prediction;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import dev.xantha.vss.testutil.TerrainPredictionFixtures;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.function.Function;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.util.KeyDispatchDataCodec;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.levelgen.*;
import org.junit.jupiter.api.*;

class ClientSurfaceResolverTest {
    @BeforeAll static void bootstrap() { TerrainPredictionFixtures.bootstrap(); }

    @Test void reusedChunkContextReadsTheCurrentTerrain() throws Exception {
        var source = mock(SurfaceRules.RuleSource.class, invocation -> {
            if (!invocation.getMethod().getName().equals("apply")) return null;
            Object context = invocation.getArgument(0);
            var field = context.getClass().getDeclaredField("chunk"); field.setAccessible(true);
            var chunk = (ChunkAccess) field.get(context);
            Class<?> rule = Class.forName("net.minecraft.world.level.levelgen.SurfaceRules$SurfaceRule");
            return Proxy.newProxyInstance(rule.getClassLoader(), new Class<?>[]{rule}, (proxy, method, args) ->
                    chunk.getHeight(Heightmap.Types.WORLD_SURFACE_WG, 3, 3) >= 90
                            ? Blocks.GRASS_BLOCK.defaultBlockState() : Blocks.DIRT.defaultBlockState());
        });
        var base = TerrainPredictionFixtures.noise().generatorSettings().value();
        var settings = new NoiseGeneratorSettings(base.noiseSettings(), base.defaultBlock(), base.defaultFluid(),
                base.noiseRouter(), source, base.spawnTarget(), base.seaLevel(), base.disableMobGeneration(),
                base.isAquifersEnabled(), base.oreVeinsEnabled(), base.useLegacyRandomSource());
        var c = PredictionJavaExteriorTest.context(settings);
        var resolver = new ClientSurfaceResolver(c.generator(), c.random(), c.heights(),
                TerrainPredictionFixtures.access().registryOrThrow(Registries.BIOME));
        int stone = BuiltInRegistries.BLOCK.getId(Blocks.STONE);
        var sample = PredictionColumnVolume.sample(60, 20, y -> stone, block -> 0).asSample();
        try (var request = resolver.request()) {
            for (boolean preview : new boolean[]{false, true}) {
                assertEquals(BuiltInRegistries.BLOCK.getId(Blocks.DIRT), (preview
                        ? resolver.resolvePreview(sample, 3, 3, (x,z) -> 80)
                        : resolver.resolve(sample, 3, 3, (x,z) -> 80)).topBlockIndex());
                assertEquals(BuiltInRegistries.BLOCK.getId(Blocks.GRASS_BLOCK), (preview
                        ? resolver.resolvePreview(sample, 7, 7, (x,z) -> 96)
                        : resolver.resolve(sample, 7, 7, (x,z) -> 96)).topBlockIndex());
            }
        }
    }

    @Test void rulesBoundAtCreationUseActualChunksForExactPreviewAndInterior() throws Exception {
        var bound = new ArrayList<ChunkPos>();
        // Models UTF CellCondition: bind the chunk once when the rule is created,
        // then read local coordinates against that chunk on every apply.
        var source = mock(SurfaceRules.RuleSource.class, invocation -> {
            if (!invocation.getMethod().getName().equals("apply")) return null;
            Object context = invocation.getArgument(0);
            var field = context.getClass().getDeclaredField("chunk"); field.setAccessible(true);
            var position = ((ChunkAccess) field.get(context)).getPos(); bound.add(position);
            Class<?> rule = Class.forName("net.minecraft.world.level.levelgen.SurfaceRules$SurfaceRule");
            return Proxy.newProxyInstance(rule.getClassLoader(), new Class<?>[]{rule}, (proxy, method, args) ->
                    ((position.x + position.z) & 1) == 0 ? Blocks.GRASS_BLOCK.defaultBlockState() : Blocks.DIRT.defaultBlockState());
        });
        var base = TerrainPredictionFixtures.noise().generatorSettings().value();
        var settings = new NoiseGeneratorSettings(base.noiseSettings(), base.defaultBlock(), base.defaultFluid(),
                base.noiseRouter(), source, base.spawnTarget(), base.seaLevel(), base.disableMobGeneration(),
                base.isAquifersEnabled(), base.oreVeinsEnabled(), base.useLegacyRandomSource());
        var c = PredictionJavaExteriorTest.context(settings);
        var resolver = new ClientSurfaceResolver(c.generator(), c.random(), c.heights(),
                TerrainPredictionFixtures.access().registryOrThrow(Registries.BIOME));
        int stone = BuiltInRegistries.BLOCK.getId(Blocks.STONE);
        var sample = PredictionColumnVolume.sample(60, 20, y -> stone, block -> 0).asSample();
        for (int x : new int[]{3, 19, -13, 1635, 3}) {
            int z = -29;
            int expected = BuiltInRegistries.BLOCK.getId((((x >> 4) + (z >> 4)) & 1) == 0 ? Blocks.GRASS_BLOCK : Blocks.DIRT);
            assertEquals(expected, resolver.resolve(sample, x, z, (bx,bz) -> 80).topBlockIndex());
            assertEquals(expected, resolver.resolvePreview(sample, x, z, (bx,bz) -> 80).topBlockIndex());
            assertEquals(expected, resolver.resolveInterior(sample, x, z, (bx,bz) -> 80).topBlockIndex());
        }
        assertEquals(8, bound.size(), "exact/interior share four chunk contexts; previews have their own four");
        assertFalse(bound.contains(new ChunkPos(0,0)));
        for (int x = 0; x < 32; x++) resolver.resolve(sample, x * 16, 0, (bx,bz) -> 80);
        var field = ClientSurfaceResolver.class.getDeclaredField("workers"); field.setAccessible(true);
        assertTrue(((java.util.Map<?,?>) ((ThreadLocal<?>) field.get(resolver)).get()).size() <= 8,
                "travelling through chunks must not retain every rule context");
        try (var request = resolver.request()) {
            try (var nested = resolver.request()) { resolver.resolve(sample, 3, -29, (bx,bz) -> 80); }
            assertFalse(((java.util.Map<?,?>) ((ThreadLocal<?>) field.get(resolver)).get()).isEmpty());
        }
        assertTrue(((java.util.Map<?,?>) ((ThreadLocal<?>) field.get(resolver)).get()).isEmpty(),
                "task completion releases chunk-bound rules and upstream pooled tiles");
    }

    /** A rule that chooses its block from the rule context it is bound to. */
    private static SurfaceRules.RuleSource rule(Function<Object, Function<BlockPos, BlockState>> bind) {
        return mock(SurfaceRules.RuleSource.class, invocation -> {
            if (!invocation.getMethod().getName().equals("apply")) return null;
            var block = bind.apply(invocation.getArgument(0));
            Class<?> rule = Class.forName("net.minecraft.world.level.levelgen.SurfaceRules$SurfaceRule");
            return Proxy.newProxyInstance(rule.getClassLoader(), new Class<?>[]{rule}, (proxy, method, args) ->
                    block.apply(new BlockPos((int) args[0], (int) args[1], (int) args[2])));
        });
    }

    private static Object read(Object context, String name) { return read(context.getClass(), context, name); }

    private static Object read(Class<?> declaring, Object owner, String name) {
        try {
            var field = declaring.getDeclaredField(name);
            field.setAccessible(true);
            return field.get(owner);
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError(failure);
        }
    }

    private static ClientSurfaceResolver resolver(SurfaceRules.RuleSource source) {
        var base = TerrainPredictionFixtures.noise().generatorSettings().value();
        var c = PredictionJavaExteriorTest.context(new NoiseGeneratorSettings(base.noiseSettings(), base.defaultBlock(),
                base.defaultFluid(), base.noiseRouter(), source, base.spawnTarget(), base.seaLevel(),
                base.disableMobGeneration(), base.isAquifersEnabled(), base.oreVeinsEnabled(), base.useLegacyRandomSource()));
        return new ClientSurfaceResolver(c.generator(), c.random(), c.heights(),
                TerrainPredictionFixtures.access().registryOrThrow(Registries.BIOME));
    }

    private static ClientColumnSample stone() {
        int stone = BuiltInRegistries.BLOCK.getId(Blocks.STONE);
        return PredictionColumnVolume.sample(60, 20, y -> stone, block -> 0).asSample();
    }

    private static Block top(ClientColumnSample sample) { return BuiltInRegistries.BLOCK.byId(sample.topBlockIndex()); }

    @Test void blocksARuleWritesToItsChunkStayInThatChunk() {
        var at = new BlockPos(0, 70, 0);
        var starts = new ArrayList<LevelChunkSection[]>();
        var resolver = resolver(rule(context -> {
            var chunk = (ChunkAccess) read(context, "chunk");
            // Read from the field: a worker chunk takes sections of its own when it is asked for them.
            starts.add(((LevelChunkSection[]) read(ChunkAccess.class, chunk, "sections")).clone());
            var before = chunk.getBlockState(at);
            if (chunk.getPos().x == 0) chunk.setBlockState(at, Blocks.GLASS.defaultBlockState(), false);
            var after = chunk.getBlockState(at);
            return pos -> before.isAir() ? after : Blocks.BARRIER.defaultBlockState();
        }));
        try (var request = resolver.request()) {
            for (boolean preview : new boolean[]{false, true}) for (int x : new int[]{3, 19, 35, 3}) {
                var result = preview ? resolver.resolvePreview(stone(), x, 3, (bx, bz) -> 80) : resolver.resolve(stone(), x, 3, (bx, bz) -> 80);
                assertSame(x < 16 ? Blocks.GLASS : Blocks.AIR, top(result), x + " " + preview);
            }
        }
        assertEquals(6, starts.size(), "three chunks for exact columns and three for previews");
        for (var sections : starts) for (int i = 0; i < sections.length; i++)
            assertSame(starts.getFirst()[i], sections[i], "every worker chunk starts with the same empty sections");
    }

    @Test void previewsOfOneRequestKeepTheirOwnPreliminaryHeightsAndDensityCaches() {
        var surface = SurfaceRules.sequence(
                SurfaceRules.ifTrue(SurfaceRules.abovePreliminarySurface(), SurfaceRules.state(Blocks.GRASS_BLOCK.defaultBlockState())),
                SurfaceRules.state(Blocks.DIRT.defaultBlockState()));
        // Every column is at y 80. Far below the preliminary surface of every second chunk, the rule leaves dirt.
        ClientTerrainSampler.TerrainFunction terrain = (x, z) -> (x >> 4 & 1) == 0 ? 80 : 200;
        var heights = resolver(surface);
        try (var request = heights.request()) {
            for (int x : new int[]{3, 19, 4, 35, 20, -13, -29, 51})
                assertSame((x >> 4 & 1) == 0 ? Blocks.GRASS_BLOCK : Blocks.DIRT, top(heights.resolvePreview(stone(), x, 5, terrain)), "" + x);
        }

        // Lithostitched wraps a density function while its condition is bound: the flat cache answers for whole quarts of
        // the chunk it belongs to and for single blocks elsewhere.
        DensityFunction eastward = new DensityFunction.SimpleFunction() {
            @Override public double compute(DensityFunction.FunctionContext at) { return at.blockX(); }
            @Override public double minValue() { return -1e6; }
            @Override public double maxValue() { return 1e6; }
            @Override public KeyDispatchDataCodec<? extends DensityFunction> codec() { throw new UnsupportedOperationException(); }
        };
        var noises = new ArrayList<Object>();
        var densities = resolver(rule(context -> {
            var noise = read(context, "noiseChunk");
            noises.add(noise);
            DensityFunction wrapped;
            try {
                var wrap = NoiseChunk.class.getDeclaredMethod("wrap", DensityFunction.class);
                wrap.setAccessible(true);
                wrapped = (DensityFunction) wrap.invoke(noise, DensityFunctions.flatCache(eastward));
            } catch (ReflectiveOperationException failure) {
                throw new AssertionError(failure);
            }
            return pos -> (wrapped.compute(new DensityFunction.SinglePointContext(pos.getX(), pos.getY(), pos.getZ()))
                    == (pos.getX() & ~3) ? Blocks.GRASS_BLOCK : Blocks.DIRT).defaultBlockState();
        }));
        try (var request = densities.request()) {
            for (int x : new int[]{3, 21, 5, -13, 1639}) {
                assertSame(Blocks.GRASS_BLOCK, top(densities.resolve(stone(), x, 3, terrain)), "exact " + x);
                assertSame(Blocks.GRASS_BLOCK, top(densities.resolvePreview(stone(), x, 3, terrain)), "preview " + x);
            }
        }
        assertEquals(8, noises.size(), "each of the four chunks binds an exact worker, then a preview worker");
        for (int i = 3; i < 8; i += 2) assertSame(noises.get(1), noises.get(i), "previews of one request share a NoiseChunk");
        assertEquals(5, new HashSet<>(noises).size(), "exact workers keep their own");
        try (var request = densities.request()) { densities.resolvePreview(stone(), 3, 3, terrain); }
        assertNotSame(noises.get(1), noises.getLast(), "the next request makes a new one");
    }
}
