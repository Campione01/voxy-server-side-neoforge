package dev.xantha.vss.client.prediction;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.mojang.serialization.Codec;
import dev.xantha.vss.client.prediction.feature.FeatureStampLevel;
import dev.xantha.vss.compat.confluence.PinePatch;
import dev.xantha.vss.networking.payloads.WorldgenProfileS2CPayload.DimensionProfile;
import dev.xantha.vss.testutil.TerrainPredictionFixtures;
import dev.xantha.vss.testutil.VoxyMixinHarness;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Path;
import java.util.*;
import java.util.function.Predicate;
import net.minecraft.core.*;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.worldgen.features.TreeFeatures;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.*;
import net.minecraft.tags.BlockTags;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.*;
import net.minecraft.world.level.block.*;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.*;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.chunk.*;
import net.minecraft.world.level.levelgen.*;
import net.minecraft.world.level.levelgen.feature.*;
import net.minecraft.world.level.levelgen.feature.configurations.FeatureConfiguration;
import net.minecraft.world.level.levelgen.feature.stateproviders.BlockStateProvider;
import net.minecraft.world.level.material.FluidState;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.objectweb.asm.*;
import org.objectweb.asm.tree.*;

@EnabledIfSystemProperty(named="vss.confluenceJar", matches=".+")
class ConfluencePineTest {
    private static final String PINE = "org.confluence.mod.common.worldgen.feature.PineTreeFeature";
    private static final String UTIL = "org.confluence.mod.util.OverworldUtils";
    private static final String VINE = "org.confluence.mod.common.block.natural.BaseDroopingPlantsHeadBlock";
    private static final long SEED = 20261216L;
    private static ConfiguredFeature<?,?> raw, patched;
    private static byte[] original;

    // Static IDs normally come from the Confluence entry point. Leave that
    // bootstrap out of both loaders. No edits to place(), dimension() or the
    // library leaf update. Both branches share the same carrier block states.
    private static final class Loader extends URLClassLoader {
        Loader(URL[] urls, ClassLoader parent) { super(urls,parent); }
        Class<?> define(String name, byte[] bytes) {
            var node = new ClassNode();
            new ClassReader(bytes).accept(node,0);
            node.methods.removeIf(m -> m.name.equals("<clinit>"));
            var out = new ClassWriter(0);
            node.accept(out);
            byte[] fixture = out.toByteArray();
            return defineClass(name,fixture,0,fixture.length);
        }
    }

    @BeforeAll static void setup() throws Exception {
        loadPine(true);
    }

    static void loadPine(boolean weave) throws Exception {
        PredictionCanopyTest.bootstrap();
        var jar = System.getProperty("vss.confluenceJar");
        var harness = new VoxyMixinHarness(jar, """
            {"required":true,"minVersion":"0.8","package":"dev.xantha.vss.mixin","compatibilityLevel":"JAVA_21",
             "plugin":"dev.xantha.vss.mixin.voxy.VoxyPredictionPlugin",
             "client":["client.ConfluencePinePredictionMixin"]}
            """);
        loadPine(weave, harness);
    }

    static void loadPine(boolean weave, VoxyMixinHarness harness) throws Exception {
        var jar = System.getProperty("vss.confluenceJar");
        try (var in = harness.getResourceAsStream(PINE.replace('.','/') + ".class")) {
            original = in.readAllBytes();
        }
        var woven = weave ? harness.apply(PINE) : null;
        var urls = new URL[]{Path.of(jar).toUri().toURL(), Path.of(System.getProperty("vss.confluenceLib")).toUri().toURL()};
        var common = new Loader(urls, ConfluencePineTest.class.getClassLoader());
        try (var in = harness.getResourceAsStream(UTIL.replace('.','/') + ".class")) {
            common.define(UTIL,in.readAllBytes());
        }
        var part = (Property<?>)common.loadClass(VINE).getField("PART").get(null);
        // Use a hanging vine with its native age and the mod's part property.
        // A wall vine would need attachment faces and would query unrelated neighbours.
        var vine = new StateDefinition.Builder<Block,BlockState>(Blocks.WEEPING_VINES)
                .add(BlockStateProperties.AGE_25, part)
                .create(Block::defaultBlockState,BlockState::new).any().setValue(BlockStateProperties.AGE_25, 0);
        raw = create(common,original,vine);
        patched = weave ? create(common,woven,vine) : null;
    }

    @SuppressWarnings({"unchecked","rawtypes"})
    private static ConfiguredFeature<?,?> create(Loader common, byte[] bytes, BlockState vine) throws Exception {
        var loader = new Loader(new URL[0], common);
        var type = loader.define(PINE,bytes);
        var configType = common.loadClass(PINE + "$Config");
        var config = (FeatureConfiguration)configType.getConstructors()[0].newInstance(
                BlockStateProvider.simple(Blocks.OAK_LOG), BlockStateProvider.simple(vine),
                BlockStateProvider.simple(Blocks.CHERRY_LEAVES),14,10);
        var op = (Feature)type.getConstructor(Codec.class).newInstance(configType.getField("CODEC").get(null));
        var pine = TerrainPredictionFixtures.access().registryOrThrow(Registries.CONFIGURED_FEATURE)
                .getHolderOrThrow(TreeFeatures.PINE).value();
        type.getField("original").set(null,pine);
        return new ConfiguredFeature(op,config);
    }

    static ConfiguredFeature<?,?> pine(boolean woven) { return woven ? patched : raw; }
    static boolean leaf(BlockState state) { return state.is(BlockTags.LEAVES); }

    private static ClientTerrainSampler terrain(ResourceKey<Level> dimension) {
        var profile = new DimensionProfile(dimension.location(),SEED,-64,384,"noise","minecraft:overworld",1);
        return new ClientTerrainSampler(SEED,profile) {
            @Override public ClientColumnSample sampleSurface(int x,int z) { return PredictionVoxelFixtures.sample(64); }
            @Override RegistryAccess decorationAccess() { return TerrainPredictionFixtures.access(); }
        };
    }

    // Real WorldGenRegion receiver, isolated column storage. The mock server
    // supplies constructor metadata and a dimension only, never a real world.
    private static final class Reference extends WorldGenRegion {
        private final Map<BlockPos,BlockState> edits = new HashMap<>();
        Reference(ServerLevel server, ChunkAccess center) { super(server,null,null,center); }
        @Override public boolean ensureCanWrite(BlockPos pos) { return true; }
        @Override public int getHeight() { return 384; }
        @Override public int getMinBuildHeight() { return -64; }
        @Override public BlockState getBlockState(BlockPos pos) {
            return edits.getOrDefault(pos, (pos.getY() >= 64 ? Blocks.AIR : pos.getY() == 63
                    ? Blocks.GRASS_BLOCK : Blocks.DIRT).defaultBlockState());
        }
        @Override public boolean isStateAtPosition(BlockPos pos, Predicate<BlockState> predicate) {
            return predicate.test(getBlockState(pos));
        }
        @Override public FluidState getFluidState(BlockPos pos) { return getBlockState(pos).getFluidState(); }
        @Override public BlockEntity getBlockEntity(BlockPos pos) { return null; }
        @Override public net.minecraft.world.ticks.LevelTickAccess<Block> getBlockTicks() {
            return net.minecraft.world.ticks.BlackholeTickAccess.emptyLevelList();
        }
        @Override public net.minecraft.world.ticks.LevelTickAccess<net.minecraft.world.level.material.Fluid> getFluidTicks() {
            return net.minecraft.world.ticks.BlackholeTickAccess.emptyLevelList();
        }
        @Override public boolean setBlock(BlockPos pos, BlockState state, int flags, int depth) {
            edits.put(pos.immutable(),state);
            return true;
        }
    }

    record Output(boolean placed, Map<BlockPos, BlockState> blocks, long next) {}
    private static Output run(ConfiguredFeature<?,?> pine, WorldGenLevel level, BlockPos pos, int draws) {
        var random = RandomSource.create(SEED);
        random.consumeCount(draws);
        boolean ok = pine.place(level,TerrainPredictionFixtures.noise(),random,pos);
        var map = level instanceof Reference ref ? ref.edits : ((FeatureStampLevel)level).placed();
        return new Output(ok,map,random.nextLong());
    }

    @Test void sameBlocksAndNextDrawAsGenerationRegion() {
        var server = mock(ServerLevel.class);
        var chunks = mock(ServerChunkCache.class);
        var center = mock(ChunkAccess.class);
        var generator = TerrainPredictionFixtures.noise();
        var noise = RandomState.create(generator.generatorSettings().value(),
                TerrainPredictionFixtures.access().lookupOrThrow(Registries.NOISE),SEED);
        when(server.getChunkSource()).thenReturn(chunks);
        when(server.getSeed()).thenReturn(SEED);
        var time = mock(net.minecraft.world.level.storage.LevelData.class);
        when(server.getLevelData()).thenReturn(time);
        when(chunks.randomState()).thenReturn(noise);
        // The control has ordinary surface terrain and a distinct dimension key.
        var other = ResourceKey.create(Registries.DIMENSION,
                net.minecraft.resources.ResourceLocation.parse("test:pine_control"));
        // For this seed the first bounded draw is 2, the seventh is 0.
        record Site(int x, int draws, ResourceKey<Level> dimension, boolean special) {}
        for (var site : List.of(new Site(-24,6,Level.OVERWORLD,true),
                new Site(8,0,Level.OVERWORLD,false), new Site(-24,6,other,false))) {
            int draws = site.draws();
            var dimension = site.dimension();
            var pos = new BlockPos(site.x(),64,8);
            var cp = new ChunkPos(pos);
            when(center.getPos()).thenReturn(cp);
            when(server.dimension()).thenReturn(dimension);
            var expected = run(raw,new Reference(server,center),pos,draws);
            if (dimension == other) {
                // A direct vanilla placement consumes no Confluence choice draw.
                var vanilla = TerrainPredictionFixtures.access().registryOrThrow(Registries.CONFIGURED_FEATURE)
                        .getHolderOrThrow(TreeFeatures.PINE).value();
                var direct = run(vanilla, new Reference(server,center), pos, draws);
                assertEquals(direct, expected, "a different dimension must not draw nextInt(4)");
            }
            boolean special = site.special();
            assertTrue(expected.placed());
            assertEquals(special,expected.blocks().containsValue(Blocks.OAK_LOG.defaultBlockState()));
            assertTrue(expected.blocks().values().stream().anyMatch(ConfluencePineTest::leaf));
            var sampler = terrain(dimension);
            for (FeatureStampLevel level : List.of(
                    new PredictionDecorationLevel(sampler,sampler,sampler.decorationAccess(),cp.x,cp.z),
                    new PredictionTemplateStampLevel(SEED,sampler,Blocks.GRASS_BLOCK.defaultBlockState(),false))) {
                assertEquals(0L,level.getLevelData().getGameTime());
                level.scheduleTick(pos, Blocks.SPRUCE_LEAVES, 1);
                assertFalse(level.getBlockTicks().hasScheduledTick(pos, Blocks.SPRUCE_LEAVES));
                var actual = run(patched,level,pos,draws);
                assertEquals(expected.placed(),actual.placed());
                assertEquals(expected.next(),actual.next(),"next draw after placement");
                assertEquals(expected.blocks().size(),actual.blocks().size());
                assertTrue(expected.blocks().equals(actual.blocks()),"positions and complete block states");
                if (special) assertTrue(actual.blocks().values().stream().anyMatch(state ->
                        state.is(Blocks.CHERRY_LEAVES) && state.getValue(LeavesBlock.DISTANCE) < 7),
                        "Magic Lib must propagate leaf distances on the prediction level");
                System.out.println("PINE " + level.getClass().getSimpleName() + " dimension=" + dimension.location()
                        + " special=" + special + " blocks=" + actual.blocks().size() + " next=" + actual.next());
            }
        }
    }

    @Test void changedRegionGateIsLeftUntouched() {
        var node = new ClassNode();
        new ClassReader(original).accept(node,0);
        var place = node.methods.stream().filter(m -> m.name.equals("place")).findFirst().orElseThrow();
        for (var insn : place.instructions) if (insn instanceof TypeInsnNode check
                && check.getOpcode()==Opcodes.INSTANCEOF) check.desc="net/minecraft/server/level/ServerLevel";
        PinePatch.apply(node);
        for (var insn : place.instructions) if (insn instanceof MethodInsnNode call)
            assertFalse(call.owner.endsWith("/PinePrediction"));
    }
}
