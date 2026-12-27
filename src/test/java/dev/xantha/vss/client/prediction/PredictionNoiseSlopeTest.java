package dev.xantha.vss.client.prediction;

import static org.junit.jupiter.api.Assertions.*;

import com.mojang.serialization.Lifecycle;
import com.sun.management.ThreadMXBean;
import dev.xantha.vss.networking.payloads.WorldgenProfileS2CPayload.DimensionProfile;
import dev.xantha.vss.testutil.TerrainPredictionFixtures;
import dev.xantha.vss.testutil.VoxyMixinHarness;
import java.lang.management.ManagementFactory;
import java.util.*;
import net.minecraft.core.*;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.worldgen.features.TreeFeatures;
import net.minecraft.data.worldgen.placement.PlacementUtils;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.*;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.levelgen.*;
import net.minecraft.world.level.levelgen.placement.*;
import net.minecraft.world.level.levelgen.synth.NormalNoise;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

/** Standalone JVM with the released Lithostitched modifier and the production prediction mixin. */
@EnabledIfSystemProperty(named = "vss.lithostitchedJar", matches = ".+")
class PredictionNoiseSlopeTest {
    private static final String SLOPE = "dev.worldgen.lithostitched.worldgen.placementmodifier.NoiseSlopePlacement";
    private static final String FEATURE = "regions_unexplored:tree/group/redwoods_primary";
    private static final long SEED = 20261216L;
    private static final int BX = 8192, BZ = -8192, SPAN = 256, STEP = 4;
    private static ClientTerrainSampler terrain;
    private static PlacedFeature placed;

    @BeforeAll static void setup() throws Exception {
        TerrainPredictionFixtures.bootstrap();
        FarVanillaTags.bootstrap();
        var harness = new VoxyMixinHarness(System.getProperty("vss.lithostitchedJar"), """
                {"required":true,"minVersion":"0.8","package":"dev.xantha.vss.mixin","compatibilityLevel":"JAVA_21",
                 "client":["client.LithostitchedNoiseSlopePredictionMixin"],"injectors":{"defaultRequire":1}}
                """);
        harness.initialize();
        Class.forName("com.llamalad7.mixinextras.MixinExtrasBootstrap").getMethod("init").invoke(null);
        // A standalone JVM has no Lithostitched deferred registry. Supply a
        // registered, unsupported type for the old parser's type().getKey()
        // dispatch only. Keep count() and getPositions() from the released jar.
        var node = new org.objectweb.asm.tree.ClassNode();
        new org.objectweb.asm.ClassReader(harness.apply(SLOPE)).accept(node, 0);
        var getter = node.methods.stream().filter(m -> m.name.equals("type")).findFirst().orElseThrow();
        getter.instructions.clear();
        getter.localVariables = null;
        getter.tryCatchBlocks.clear();
        String owner = org.objectweb.asm.Type.getInternalName(PlacementModifierType.class);
        getter.visitFieldInsn(org.objectweb.asm.Opcodes.GETSTATIC, owner, "HEIGHT_RANGE", "L" + owner + ";");
        getter.visitInsn(org.objectweb.asm.Opcodes.ARETURN);
        var writer = new org.objectweb.asm.ClassWriter(org.objectweb.asm.ClassWriter.COMPUTE_MAXS);
        node.accept(writer);
        var type = new ClassLoader(PredictionNoiseSlopeTest.class.getClassLoader()) {
            Class<?> define(byte[] bytes) { return defineClass(SLOPE, bytes, 0, bytes.length); }
        }.define(writer.toByteArray());

        // Regions Unexplored's primary redwood density, modifier order and count. A vanilla
        // giant spruce supplies real tree generation and soil checks without loading RU.
        var vanilla = TerrainPredictionFixtures.access();
        var noises = new MappedRegistry<NormalNoise.NoiseParameters>(Registries.NOISE, Lifecycle.stable());
        vanilla.registryOrThrow(Registries.NOISE).holders().forEach(h ->
                noises.register(h.key(), h.value(), RegistrationInfo.BUILT_IN));
        var key = ResourceKey.create(Registries.NOISE, ResourceLocation.parse("regions_unexplored:tree_density"));
        noises.register(key, new NormalNoise.NoiseParameters(-7, 2.5), RegistrationInfo.BUILT_IN);
        var slope = (PlacementModifier) type.getConstructor(ResourceKey.class, int.class, int.class, double.class, double.class)
                .newInstance(key, 2, 2, 1.0, 0.0);
        var spruce = vanilla.registryOrThrow(Registries.CONFIGURED_FEATURE).getHolderOrThrow(TreeFeatures.MEGA_SPRUCE);
        placed = new PlacedFeature(spruce, List.of(slope, CountPlacement.of(4), InSquarePlacement.spread(),
                SurfaceWaterDepthFilter.forMaxDepth(0), HeightmapPlacement.onHeightmap(Heightmap.Types.OCEAN_FLOOR),
                PlacementUtils.filteredByBlockSurvival(Blocks.SPRUCE_SAPLING), BiomeFilter.biome()));
        var features = new MappedRegistry<PlacedFeature>(Registries.PLACED_FEATURE, Lifecycle.stable());
        Registry.register(features, ResourceLocation.parse(FEATURE), placed);
        var access = new RegistryAccess.ImmutableRegistryAccess(List.of(noises.freeze(), features.freeze()));
        var generation = new BiomeGenerationSettings.PlainBuilder();
        generation.addFeature(GenerationStep.Decoration.VEGETAL_DECORATION, Holder.direct(placed));
        var biome = Holder.direct(new Biome.BiomeBuilder().hasPrecipitation(true).temperature(.7f).downfall(.5f)
                .specialEffects(new BiomeSpecialEffects.Builder().fogColor(0).waterColor(0).waterFogColor(0).skyColor(0).build())
                .mobSpawnSettings(MobSpawnSettings.EMPTY).generationSettings(generation.build()).build());
        var source = new FixedBiomeSource(biome);
        var settings = TerrainPredictionFixtures.noise().generatorSettings();
        var generator = new NoiseBasedChunkGenerator(source, settings);
        var state = RandomState.create(settings.value(), access.lookupOrThrow(Registries.NOISE), SEED);
        var profile = new DimensionProfile(Level.OVERWORLD.location(), SEED, -64, 384, "noise", "minecraft:overworld", 1);
        var ground = PredictionVoxelFixtures.sample(64);
        terrain = new ClientTerrainSampler(SEED, profile) {
            @Override public ClientColumnSample sample(int x, int z) { return ground; }
            @Override NoiseBasedChunkGenerator generatorContext() { return generator; }
            @Override RandomState randomStateContext() { return state; }
            @Override RegistryAccess decorationAccess() { return access; }
            @Override BiomeSource biomeSourceContext() { return source; }
            @Override List<String> cacheBiomes() { return List.of("regions_unexplored:redwoods"); }
            @Override Holder<Biome> cacheBiomeHolder(int index) { return biome; }
        };
    }

    @Test void farAnchorsUsePredictedNoiseSlope() {
        var model = new PredictionFarDecoration(terrain, true, 8);
        model.initialize(() -> true);
        assertTrue(model.replaced.contains(placed), () -> "noise_slope left on full placement " + model.initialization());
        var actual = model.session().generate(BX, BZ, SPAN, STEP, true).anchors();
        // Independently run the original placement on a decoration level at each chunk origin.
        var level = new PredictionDecorationLevel(terrain, terrain, terrain.decorationAccess(), 0, 0);
        var placement = new PlacementContext(level, terrain.generatorContext(), Optional.of(placed));
        var random = new WorldgenRandom(new XoroshiroRandomSource(0));
        var counts = new HashMap<BlockPos,Integer>();
        var planted = new HashMap<BlockPos,Integer>();
        var bySite = new HashMap<BlockPos,PredictionFarDecoration.Anchor>();
        for (var tree : actual) {
            if (tree.x()<BX || tree.x()>=BX+SPAN || tree.z()<BZ || tree.z()>=BZ+SPAN) continue;
            var key = new BlockPos(tree.x(),tree.y(),tree.z());
            assertNull(bySite.put(key,tree), "duplicate tree at " + key);
            planted.merge(new BlockPos(tree.x() & ~15,terrain.profile().minY(),tree.z() & ~15),1,Integer::sum);
        }
        int attempts = 0, rejected = 0;
        for (int z=BZ; z<BZ+SPAN; z+=16) for (int x=BX; x<BX+SPAN; x+=16) {
            var origin = new BlockPos(x,terrain.profile().minY(),z);
            long seed = random.setDecorationSeed(SEED,x,z);
            random.setFeatureSeed(seed,0,9);
            int count;
            try (var sites = placed.placement().getFirst().getPositions(placement,random,origin)) {
                count = Math.toIntExact(sites.count()) * 4;
            }
            counts.put(origin,count);
            int blocked = 0;
            var occupied = new HashSet<BlockPos>();
            for (int i=0; i<count; i++) {
                attempts++;
                var site = new BlockPos(x+random.nextInt(16),64,z+random.nextInt(16));
                if (occupied.contains(site)) { rejected++; blocked++; continue; }
                var tree = bySite.remove(site);
                assertNotNull(tree,"missing unobstructed slope attempt " + site);
                int rotation = (int)PredictionFarDecoration.mix(tree.id()^41)&3;
                for (var span : model.rotated(tree.model(),rotation))
                    if (span.state().blocksMotion()) occupied.add(site.offset(span.x(),0,span.z()));
            }
            assertEquals(count - blocked, planted.getOrDefault(origin,0), "slope density after obstructions at " + origin);
        }
        assertTrue(new HashSet<>(counts.values()).size()>2, "the slope must vary across the tile");
        assertTrue(rejected>0 && rejected<attempts, "only attempts on earlier crowns should be lost");
        assertTrue(bySite.isEmpty(),"unexplained sites: " + bySite.size());
        System.out.println("SLOPE attempts="+attempts+" occupied="+rejected);
    }

    @Test void measureFarBuild() {
        var key = new PredictionTileManager.PredictionTileKey(Level.OVERWORLD, BX / SPAN, BZ / SPAN, 2);
        var columns = new PredictionVoxySource.Column[(SPAN / STEP) * (SPAN / STEP)];
        Arrays.fill(columns, new PredictionVoxySource.Column(List.of(
                new PredictionVoxySource.Run(-64, 64, Blocks.GRASS_BLOCK.defaultBlockState())), terrain.cacheBiomes().getFirst()));
        var base = new PredictionVoxySource.Tile(key, BX, BZ, SPAN, SPAN / STEP, STEP, columns, List.of(), columns.length * 16L);
        var service = new PredictionFarDecorations(terrain);
        var bean = (ThreadMXBean) ManagementFactory.getThreadMXBean();
        assertTrue(bean.isCurrentThreadCpuTimeSupported() && bean.isThreadAllocatedMemorySupported());
        if (!bean.isThreadCpuTimeEnabled()) bean.setThreadCpuTimeEnabled(true);
        if (!bean.isThreadAllocatedMemoryEnabled()) bean.setThreadAllocatedMemoryEnabled(true);
        long bytes = bean.getCurrentThreadAllocatedBytes(), cpu = bean.getCurrentThreadCpuTime();
        var result = service.build(base, null, true, ignored -> false, () -> true);
        cpu = bean.getCurrentThreadCpuTime() - cpu;
        bytes = bean.getCurrentThreadAllocatedBytes() - bytes;
        assertFalse(result.features().isEmpty(), service::diagnostics);
        System.out.printf(Locale.ROOT, "N1_FAR_BUILD seed=%d x=%d z=%d span=%d step=%d cpuNs=%d allocatedBytes=%d boxes=%d templateBoxes=%d%n",
                SEED, BX, BZ, SPAN, STEP, cpu, bytes, result.features().size(), result.templateFeatures());
    }
}
