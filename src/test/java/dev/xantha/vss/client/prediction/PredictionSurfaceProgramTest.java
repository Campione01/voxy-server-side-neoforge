package dev.xantha.vss.client.prediction;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

import com.mojang.serialization.Lifecycle;
import dev.xantha.vss.testutil.TerrainPredictionFixtures;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.function.Function;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.MappedRegistry;
import net.minecraft.core.RegistrationInfo;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.worldgen.SurfaceRuleData;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.util.KeyDispatchDataCodec;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.UpgradeData;
import net.minecraft.world.level.levelgen.*;
import net.minecraft.world.level.levelgen.SurfaceRules.RuleSource;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Property;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import terrablender.worldgen.surface.NamespacedSurfaceRuleSource;

class PredictionSurfaceProgramTest {
    private static final ResourceKey<Biome> MOOR = biome("modded:moor"), GLADE = biome("modded:glade"), HILL = biome("other:hill");
    private static PredictionJavaExteriorTest.Context world;
    private static List<Holder<Biome>> biomes;

    @BeforeAll static void bootstrap() {
        TerrainPredictionFixtures.bootstrap();
        world = PredictionJavaExteriorTest.context(TerrainPredictionFixtures.noise().generatorSettings().value());
        var vanilla = TerrainPredictionFixtures.access().registryOrThrow(Registries.BIOME);
        var registry = new MappedRegistry<Biome>(Registries.BIOME, Lifecycle.stable());
        var values = new LinkedHashMap<ResourceKey<Biome>, ResourceKey<Biome>>();
        for (var key : List.of(Biomes.PLAINS, Biomes.DESERT, Biomes.BADLANDS, Biomes.FROZEN_OCEAN, Biomes.SWAMP, Biomes.STONY_PEAKS))
            values.put(key, key);
        values.put(MOOR, Biomes.TAIGA);
        values.put(GLADE, Biomes.FOREST);
        values.put(HILL, Biomes.SAVANNA);
        biomes = new ArrayList<>();
        values.forEach((key, value) -> biomes.add(registry.register(key, vanilla.getOrThrow(value), RegistrationInfo.BUILT_IN)));
        registry.freeze();
    }

    private static ResourceKey<Biome> biome(String name) {
        return ResourceKey.create(Registries.BIOME, ResourceLocation.parse(name));
    }

    private static Object read(Object context, String field) {
        try {
            var found = context.getClass().getDeclaredField(field);
            found.setAccessible(true);
            return found.get(context);
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError(failure);
        }
    }

    private static final List<String> POSITION = List.of("lastUpdateXZ", "lastUpdateY", "blockX", "blockZ", "surfaceDepth",
            "blockY", "waterHeight", "stoneDepthBelow", "stoneDepthAbove", "biome");

    private static List<Object> position(Object context) { return POSITION.stream().map(field -> read(context, field)).toList(); }

    /** Another mod's rule. It answers from its context and from what the context held when the rule was bound. */
    private static final class Opaque extends SurfaceRules implements SurfaceRules.RuleSource {
        final List<List<Object>> bound = new ArrayList<>();
        final Block block;
        final int every;
        boolean fails;

        Opaque(Block block, int every) {
            this.block = block;
            this.every = every;
        }

        @Override public SurfaceRule apply(Context context) {
            if (fails) throw new IllegalStateException("no binding");
            var start = position(context);
            bound.add(start);
            int x = (int) start.get(2), z = (int) start.get(3), depth = (int) start.get(4);
            return (bx, by, bz) -> Math.floorMod((int) read(context, "blockY") * 7 + bx - x * 3 + bz - z * 5 + depth, every) == 0
                    ? block.defaultBlockState() : null;
        }

        @Override public KeyDispatchDataCodec<? extends RuleSource> codec() { throw new UnsupportedOperationException(); }
    }

    private static SurfaceRules.ConditionSource opaqueCondition(int every) {
        return mock(SurfaceRules.ConditionSource.class, call -> {
            if (!call.getMethod().getName().equals("apply")) return null;
            Object context = call.getArgument(0);
            int x = (int) read(context, "blockX");
            var type = Class.forName("net.minecraft.world.level.levelgen.SurfaceRules$Condition");
            return Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, (proxy, method, args) ->
                    Math.floorMod((int) read(context, "blockX") - x * 3 + (int) read(context, "blockY"), every) != 0);
        });
    }

    private record Rules(RuleSource source, RuleSource dispatch, Opaque inBase, Opaque inMoor, Opaque inHill) { }

    /** The overworld rules and three mods' rules around the vanilla shapes, biome checks and dispatch the program compiles. */
    private static Rules rules() {
        Opaque inBase = new Opaque(Blocks.CALCITE, 11), inMoor = new Opaque(Blocks.MUD, 5), inHill = new Opaque(Blocks.TUFF, 3);
        var modded = new LinkedHashMap<String, RuleSource>();
        modded.put("modded", SurfaceRules.sequence(
                SurfaceRules.ifTrue(SurfaceRules.isBiome(MOOR), SurfaceRules.sequence(inMoor,
                        SurfaceRules.ifTrue(SurfaceRules.ON_FLOOR, SurfaceRules.state(Blocks.MOSS_BLOCK.defaultBlockState())),
                        SurfaceRules.ifTrue(SurfaceRules.not(SurfaceRules.yBlockCheck(VerticalAnchor.absolute(40), 0)),
                                SurfaceRules.state(Blocks.BASALT.defaultBlockState())))),
                SurfaceRules.ifTrue(SurfaceRules.not(SurfaceRules.not(SurfaceRules.isBiome(GLADE, HILL))),
                        SurfaceRules.ifTrue(SurfaceRules.noiseCondition(Noises.SURFACE, -0.1),
                                SurfaceRules.state(Blocks.PODZOL.defaultBlockState())))));
        modded.put("other", SurfaceRules.ifTrue(SurfaceRules.not(SurfaceRules.isBiome(MOOR)),
                SurfaceRules.ifTrue(opaqueCondition(4), inHill)));
        var dispatch = new NamespacedSurfaceRuleSource(SurfaceRules.sequence(
                SurfaceRules.ifTrue(SurfaceRules.not(SurfaceRules.isBiome(Biomes.DESERT)),
                        SurfaceRules.ifTrue(SurfaceRules.waterBlockCheck(-1, 0), inBase)),
                SurfaceRuleData.overworld()), modded);
        var source = SurfaceRules.sequence(
                SurfaceRules.ifTrue(SurfaceRules.verticalGradient("top_test", VerticalAnchor.absolute(88), VerticalAnchor.absolute(96)),
                        dispatch),
                SurfaceRules.ifTrue(SurfaceRules.steep(), SurfaceRules.state(Blocks.PACKED_ICE.defaultBlockState())),
                SurfaceRules.state(Blocks.SMOOTH_STONE.defaultBlockState()));
        return new Rules(source, dispatch, inBase, inMoor, inHill);
    }

    /** One chunk's rule context, moved the way SurfaceSystem.buildSurface moves it. */
    private static final class Evaluation {
        final Object context;
        final Object rule;

        @SuppressWarnings("unchecked")
        Evaluation(RuleSource source, ChunkPos pos) throws ReflectiveOperationException {
            var settings = world.generator().generatorSettings().value();
            var registry = TerrainPredictionFixtures.access().registryOrThrow(Registries.BIOME);
            var chunk = new ProtoChunk(pos, UpgradeData.EMPTY, world.heights(), registry, null) {
                @Override public int getHeight(Heightmap.Types type, int x, int z) { return 60 + (x * 7 + z * 13 & 31); }
            };
            var fluid = new Aquifer.FluidStatus(settings.seaLevel(), settings.defaultFluid());
            var noise = NoiseChunk.forChunk(chunk, world.random(), new DensityFunctions.BeardifierOrMarker() {
                @Override public double compute(DensityFunction.FunctionContext at) { return 0; }
                @Override public double minValue() { return 0; }
                @Override public double maxValue() { return 0; }
            }, settings, (x, y, z) -> fluid, net.minecraft.world.level.levelgen.blending.Blender.empty());
            var type = Class.forName("net.minecraft.world.level.levelgen.SurfaceRules$Context");
            var constructor = type.getDeclaredConstructor(SurfaceSystem.class, RandomState.class, ChunkAccess.class,
                    NoiseChunk.class, Function.class, Registry.class, WorldGenerationContext.class);
            constructor.setAccessible(true);
            Function<BlockPos, Holder<Biome>> at = p -> biomes.get(Math.floorMod((p.getX() >> 3) + (p.getZ() >> 3) * 5
                    + (p.getY() >> 5), biomes.size()));
            context = constructor.newInstance(world.random().surfaceSystem(), world.random(), chunk, noise, at, registry,
                    new WorldGenerationContext(world.generator(), world.heights()));
            rule = ((Function<Object, Object>) (Object) source).apply(context);
        }

        void column(int x, int z) throws ReflectiveOperationException { call(context, "updateXZ", x, z); }

        BlockState at(int above, int below, int water, int x, int y, int z) throws ReflectiveOperationException {
            call(context, "updateY", above, below, water, x, y, z);
            return (BlockState) call(rule, "tryApply", x, y, z);
        }

        private static Object call(Object target, String name, Object... numbers) throws ReflectiveOperationException {
            var types = new Class<?>[numbers.length];
            Arrays.fill(types, int.class);
            var owner = name.equals("tryApply") ? Class.forName("net.minecraft.world.level.levelgen.SurfaceRules$SurfaceRule")
                    : target.getClass();
            var method = owner.getDeclaredMethod(name, types);
            method.setAccessible(true);
            return method.invoke(target, numbers);
        }
    }

    private static final int[][] CHUNKS = {{0, 0}, {-3, 7}, {91, -64}, {92, -64}};

    @Test void preparedRulesPlaceTheSameBlocksAsTheirSource() throws Exception {
        var rules = rules();
        var whole = PredictionSurfaceProgram.whole().prepare(rules.source());
        var nested = PredictionSurfaceProgram.nested().prepare(rules.source());
        assertNotSame(rules.source(), whole);
        assertNotSame(rules.source(), nested);
        var seen = new HashSet<Block>();
        for (int[] chunk : CHUNKS) {
            var pos = new ChunkPos(chunk[0], chunk[1]);
            Evaluation expected = new Evaluation(rules.source(), pos), columns = new Evaluation(whole, pos), level = new Evaluation(nested, pos);
            for (int dx = 0; dx < 16; dx += 3) for (int dz = 0; dz < 16; dz += 3) {
                int x = pos.getMinBlockX() + dx, z = pos.getMinBlockZ() + dz;
                expected.column(x, z);
                columns.column(x, z);
                level.column(x, z);
                for (int y = 110, above = 1; y > -64; y -= 1 + (y & 3), above++) {
                    int below = 1 + (y * 5 & 7), water = (y & 16) == 0 ? Integer.MIN_VALUE : y + 3;
                    var state = expected.at(above & 15, below, water, x, y, z);
                    var where = x + "," + y + "," + z;
                    assertSame(state, columns.at(above & 15, below, water, x, y, z), where);
                    assertSame(state, level.at(above & 15, below, water, x, y, z), where);
                    if (state != null) seen.add(state.getBlock());
                }
            }
        }
        for (var block : List.of(Blocks.CALCITE, Blocks.MUD, Blocks.TUFF, Blocks.MOSS_BLOCK, Blocks.BASALT, Blocks.PODZOL,
                Blocks.PACKED_ICE, Blocks.SMOOTH_STONE, Blocks.GRASS_BLOCK, Blocks.BEDROCK, Blocks.DEEPSLATE, Blocks.SANDSTONE))
            assertTrue(seen.contains(block), "the columns never reached " + block + ": " + seen);
    }

    @Test void laterContextsBindARuleOnceAColumnReachesItAndAsIfTheContextWereNew() throws Exception {
        var rules = rules();
        var prepared = PredictionSurfaceProgram.whole().prepare(rules.source());
        var all = List.of(rules.inBase(), rules.inMoor(), rules.inHill());
        new Evaluation(prepared, new ChunkPos(0, 0));
        for (var rule : all) assertEquals(1, rule.bound.size(), "the first context binds every rule, as the source does");
        var fresh = rules.inBase().bound.getFirst();

        var evaluation = new Evaluation(prepared, new ChunkPos(2, 0));
        for (var rule : all) assertEquals(1, rule.bound.size(), "a later context binds nothing by itself");
        // Quart columns around x 37 hold plains, whose rules are the vanilla ones and inBase.
        int x = 37, y = 60, z = 0;
        while (!((Holder<?>) biomes.get(Math.floorMod((x >> 3) + (z >> 3) * 5 + (y >> 5), biomes.size()))).is(Biomes.PLAINS.location())) z += 8;
        for (int i = 0; i < 3; i++) {
            evaluation.column(x, z);
            evaluation.at(1, 9, Integer.MIN_VALUE, x, y, z);
        }
        assertEquals(2, rules.inBase().bound.size(), "reached: bound once for this context");
        assertEquals(1, rules.inMoor().bound.size(), "another biome's rule stays unbound");
        assertEquals(1, rules.inHill().bound.size(), "another namespace's rule stays unbound");
        assertEquals(fresh, rules.inBase().bound.getLast(), "bound as if the context had no position yet");
        assertEquals(List.of(x, z, y, 9, 1), List.of(read(evaluation.context, "blockX"), read(evaluation.context, "blockZ"),
                read(evaluation.context, "blockY"), read(evaluation.context, "stoneDepthBelow"),
                read(evaluation.context, "stoneDepthAbove")), "and its position is back afterwards");
    }

    @Test void aRuleThatCannotBeBoundFailsForEveryContextUntilItCan() {
        var rules = rules();
        var prepared = PredictionSurfaceProgram.whole().prepare(rules.source());
        rules.inHill().fails = true;
        for (int i = 0; i < 3; i++) {
            var pos = new ChunkPos(i, 0);
            assertThrows(IllegalStateException.class, () -> bind(rules.source(), pos));
            assertThrows(IllegalStateException.class, () -> bind(prepared, pos), "although no column asked for the rule");
        }
        rules.inHill().fails = false;
        assertDoesNotThrow(() -> bind(prepared, new ChunkPos(0, 0)));
    }

    private static void bind(RuleSource source, ChunkPos pos) throws Throwable {
        try {
            new Evaluation(source, pos);
        } catch (java.lang.reflect.InvocationTargetException wrapped) {
            throw wrapped.getCause();
        }
    }

    @Test void chunkRulesKeepTheVanillaRulesAndPrepareEachNestedDispatchOnce() throws Exception {
        var rules = rules();
        var prepared = PredictionSurfaceProgram.nested().prepare(rules.source());
        assertSame(prepared, PredictionSurfaceProgram.nested().prepare(rules.source()), "every surface stage passes the same object");
        assertEquals(rules.source().getClass(), prepared.getClass(), "ByePregen compiles the vanilla rules around the dispatch");
        List<?> before = component(rules.source(), "sequence"), after = component(prepared, "sequence");
        assertEquals(before.size(), after.size());
        assertSame(before.get(1), after.get(1));
        assertSame(before.get(2), after.get(2));
        assertSame(PredictionSurfaceProgramTest.<Object>component(before.get(0), "ifTrue"), component(after.get(0), "ifTrue"));
        assertNotSame(rules.dispatch(), component(after.get(0), "thenRun"));

        var vanilla = SurfaceRuleData.overworld();
        assertSame(vanilla, PredictionSurfaceProgram.nested().prepare(vanilla), "nothing to prepare");
        assertSame(rules.dispatch(), PredictionSurfaceProgram.nested().prepare(rules.dispatch()), "ByePregen knows a dispatch at the root");
        var single = new Opaque(Blocks.STONE, 1);
        assertSame(single, PredictionSurfaceProgram.whole().prepare(single));
    }

    @SuppressWarnings("unchecked")
    private static <T> T component(Object record, String name) throws ReflectiveOperationException {
        var method = record.getClass().getDeclaredMethod(name);
        method.setAccessible(true);
        return (T) method.invoke(record);
    }

    /** The VSS warnings that start with a text, while it is open. */
    private static final class Warnings extends AbstractAppender implements AutoCloseable {
        final List<String> lines = new ArrayList<>();
        private final Logger logger = (Logger) LogManager.getLogger("VSS");
        private final Level level = logger.getLevel();
        private final String prefix;

        Warnings(String prefix) {
            super("surface-program-test", null, null, false, Property.EMPTY_ARRAY);
            this.prefix = prefix;
            start();
            logger.addAppender(this);
            logger.setLevel(Level.WARN);
        }

        @Override public void append(LogEvent event) {
            var line = event.getMessage().getFormattedMessage();
            if (line.startsWith(prefix)) lines.add(line);
        }

        @Override public void close() {
            logger.removeAppender(this);
            logger.setLevel(level);
            stop();
        }
    }

    @Test void anOwnerWhoseRulesKeepChangingGetsThemUnprepared() {
        var owner = PredictionSurfaceProgram.whole();
        var sources = new ArrayList<RuleSource>();
        var prepared = new ArrayList<RuleSource>();
        try (var warnings = new Warnings("Prediction got more than")) {
            for (int i = 0; i < 8; i++) {
                sources.add(rules().source());
                prepared.add(owner.prepare(sources.get(i)));
                assertNotSame(sources.get(i), prepared.get(i));
                for (int turn = 0; turn < 20; turn++) {
                    int tree = turn % sources.size();
                    assertSame(prepared.get(tree), owner.prepare(sources.get(tree)), "trees that take turns are not new ones");
                }
            }
            assertEquals(List.of(), warnings.lines);
            for (int i = 0; i < 3; i++) {
                var next = rules().source();
                assertSame(next, owner.prepare(next));
                assertSame(prepared.get(i), owner.prepare(sources.get(i)), "the first eight stay prepared");
                assertNotSame(next, PredictionSurfaceProgram.whole().prepare(next), "other owners still prepare it");
            }
            assertEquals(1, warnings.lines.size(), "the owner logs it once: " + warnings.lines);

            var later = PredictionSurfaceProgram.whole();
            for (int i = 0; i < 10; i++) later.prepare(rules().source());
            assertEquals(2, warnings.lines.size(), "the next world's owner logs it again: " + warnings.lines);
        }
    }

    @Test void everyOwnerKeepsRulesOfUnknownShapeAndLogsThemOnce() {
        // TerraBlender's rule without the map a program reads.
        var unknown = List.of(rulesWithoutNamespaces(), rulesWithoutNamespaces());
        try (var warnings = new Warnings("Prediction does not know the shape of these surface rules")) {
            int owners = 0;
            for (int world = 0; world < 2; world++)
                for (var owner : List.of(PredictionSurfaceProgram.whole(), PredictionSurfaceProgram.nested())) {
                    for (int i = 0; i < 3; i++) for (var source : unknown) assertSame(source, owner.prepare(source));
                    assertEquals(++owners, warnings.lines.size(), "" + warnings.lines);
                }
        }
    }

    private static RuleSource rulesWithoutNamespaces() {
        return SurfaceRules.sequence(new NamespacedSurfaceRuleSource(SurfaceRuleData.overworld(), null),
                SurfaceRules.state(Blocks.STONE.defaultBlockState()));
    }
}
