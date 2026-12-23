package dev.xantha.vss.client.prediction;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonObject;
import com.mojang.serialization.JsonOps;
import com.mojang.serialization.MapCodec;
import dev.xantha.vss.testutil.TerrainPredictionFixtures;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import net.minecraft.core.MappedRegistry;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.RegistryOps;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.synth.NormalNoise;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

/**
 * The sampler without rivers and lakes that VSS keeps beside the one of a REALISTIC world, with -PvssReTerraForgedJar. Both come
 * from the client's own decoder.
 */
@EnabledIfSystemProperty(named = "vss.reTerraForgedJar", matches = ".+")
class RtfProvisionalTerrainTest {
    @BeforeAll static void applyRtfsMixins() throws Exception { RtfPreviewNoiseTest.applyRtfsMixins(); }

    @Test void neitherSamplerChangesWhatTheOtherReads() throws Exception {
        Assumptions.assumeTrue(RtfFluvialColumnsTest.realistic(), "this release has no REALISTIC hydrology");
        RtfPreviewNoiseTest.inGame(Scene.class, "apart", false);
    }

    @Test void theWorldTakesTheProvisionalSamplerWithIt() throws Exception {
        Assumptions.assumeTrue(RtfFluvialColumnsTest.realistic(), "this release has no REALISTIC hydrology");
        RtfPreviewNoiseTest.inGame(Scene.class, "release", false);
    }

    @Test void aWorldWithoutHydrologyHasNone() throws Exception { RtfPreviewNoiseTest.inGame(Scene.class, "absent", false); }

    static final class Scene {
        private static final int X0 = RtfWaterIceTest.Scene.X0, Z0 = RtfWaterIceTest.Scene.Z0, SEA = RtfWaterIceTest.Scene.SEA;
        private static final String THREAD = "vss-provisional-terrain";

        /** A snapshot of the server's generator. The overlay is held here because RTF's registry holds it weakly. */
        private record World(ClientWorldgenRegistries registries, JsonObject generator, Object overlay) {
            /** The level as the client opens it. */
            ClientTerrainSampler open() {
                return ClientWorldgenProfileDecoder.decodeJavaSampler(RtfWaterIceTest.Scene.PROFILE, generator, registries, registries.access(),
                        new RtfWaterIceTest.Scene.Bands());
            }
        }

        private static World world(boolean realistic) throws Exception {
            var rtf = RtfWaterIceTest.Scene.rtf(realistic);
            registerCodec("cell", "CellSampler$Marker");
            registerCodec("clamp_to_nearest_unit", "ClampToNearestUnit");
            var vanilla = TerrainPredictionFixtures.access();
            var own = LegacyRtfRuntimeTest.snapshot(Scene.class.getClassLoader(), rtf.preset());
            var registries = new LinkedHashMap<Object, Registry<?>>();
            vanilla.registries().forEach(entry -> registries.put(entry.key(), entry.value()));
            for (var key : List.of(LegacyRtfRuntime.PRESETS, LegacyRtfRuntime.NOISES)) registries.put(key, own.registryOrThrow(key));
            var snapshot = TerrainPredictionFixtures.emptyRegistries();
            vanilla.registryOrThrow(Registries.NOISE).entrySet().forEach(entry -> snapshot.getAsJsonObject("noises").add(entry.getKey().location().toString(),
                    NormalNoise.NoiseParameters.DIRECT_CODEC.encodeStart(JsonOps.INSTANCE, entry.getValue()).getOrThrow()));
            var worldgen = ClientWorldgenRegistries.decode(snapshot, new RegistryAccess.ImmutableRegistryAccess(List.copyOf(registries.values())));
            var generator = new JsonObject();
            generator.add("settings", NoiseGeneratorSettings.DIRECT_CODEC.encodeStart(RegistryOps.create(JsonOps.INSTANCE, vanilla), rtf.settings()).getOrThrow());
            generator.addProperty("vss_freeterraforged", true);
            generator.addProperty("vss_freeterraforged_variant", "reterraforged");
            generator.addProperty("vss_rtf_overworld_settings", true);
            return new World(worldgen, generator, rtf.overlay());
        }

        @SuppressWarnings({"unchecked", "rawtypes"})
        private static void registerCodec(String id, String type) throws Exception {
            var registry = BuiltInRegistries.DENSITY_FUNCTION_TYPE;
            var key = ResourceLocation.fromNamespaceAndPath("reterraforged", id);
            if (registry.containsKey(key)) return;
            var frozen = MappedRegistry.class.getDeclaredField("frozen");
            frozen.setAccessible(true);
            frozen.setBoolean(registry, false);
            Registry.register(registry, key, (MapCodec) RtfWaterIceTest.Scene.type("densityfunction." + type).getField("CODEC").get(null));
            frozen.setBoolean(registry, true);
        }

        private static ClientTerrainSampler provisional(ClientTerrainSampler sampler) throws InterruptedException {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
            while (true) {
                try { return sampler.provisional(); }
                catch (PredictionWorkDeferred building) {
                    assertFalse(building.input, "the sampler is on its way, not the generator's answer");
                    assertTrue(System.nanoTime() - deadline < 0, "the provisional sampler was never built");
                    Thread.sleep(5);
                }
            }
        }

        private static Object context(ClientTerrainSampler sampler) throws Exception { return RtfWaterIceTest.Scene.context(sampler.randomStateContext()); }
        private static Object part(Object context, String field) throws Exception { return context.getClass().getField(field).get(context); }

        /** The previews of a stretch of columns, all a provisional sampler is asked for, with RTF's own samples of height and climate. */
        private static List<Object> read(ClientTerrainSampler sampler) {
            var result = new ArrayList<Object>();
            var router = sampler.randomStateContext().router();
            for (int dx = -128; dx <= 128; dx += 16) for (int dz = -128; dz <= 128; dz += dz >= 0 && dz < 16 ? 1 : 16) {
                int x = X0 + dx, z = Z0 + dz;
                var point = new DensityFunction.SinglePointContext(x, 80, z);
                result.add(sampler.samplePreview(x, z));
                result.add(router.finalDensity().compute(point));
                result.add(router.temperature().compute(point));
            }
            return result;
        }

        private static List<ClientColumnSample> exact(ClientTerrainSampler sampler) {
            var result = new ArrayList<ClientColumnSample>();
            for (int dx = -128; dx <= 128; dx += 32) for (int dz = -128; dz <= 128; dz += dz >= 0 && dz < 16 ? 1 : 16)
                result.add(sampler.sampleSurface(X0 + dx, Z0 + dz));
            return result;
        }

        static void apart() throws Exception {
            var world = world(true);
            var first = world.open();
            var dry = provisional(first);
            assertNotNull(dry);
            Object context = context(first), dryContext = context(dry);
            assertNotSame(context, dryContext);
            for (String part : List.of("lookup", "cache", "generator")) assertNotSame(part(context, part), part(dryContext, part), part);
            assertNull(dry.provisional(), "it decides everything at once itself");

            var provisionalFirst = read(dry);
            var afterProvisional = read(first);
            var exactAfterProvisional = exact(first);
            var second = world.open();
            var normalFirst = read(second);
            var exactFirst = exact(second);
            var afterNormal = read(provisional(second));
            assertEquals(normalFirst, afterProvisional, "the world's terrain after the provisional sampler read the same columns");
            assertEquals(exactFirst, exactAfterProvisional, "the world's exact columns after the provisional sampler read them");
            assertEquals(provisionalFirst, afterNormal, "the provisional terrain after the world's sampler read the same columns");

            int different = 0;
            for (int i = 0; i < normalFirst.size(); i++) {
                if (!normalFirst.get(i).equals(provisionalFirst.get(i))) different++;
                if (provisionalFirst.get(i) instanceof ClientColumnSample sample && sample.hasFluid()) assertEquals(SEA, sample.fluidY(), "water above the sea");
            }
            assertTrue(different > normalFirst.size() / 4, "the landscape changes the terrain: " + different + " of " + normalFirst.size());
            assertNull(hidden(part(dryContext, "cache"), "late"), "provisional terrain asked for a tile");
            assertNotNull(tile(context, "provideAtChunkIfPresent"), "the world's sampler reads tiles");
        }

        /** RTF's tile at the origin of the scene, by one of the methods of its cache. */
        private static Object tile(Object context, String method) throws Exception {
            Object tiles = part(context, "cache");
            return tiles.getClass().getMethod(method, int.class, int.class).invoke(tiles, X0 >> 4, Z0 >> 4);
        }

        private static Object hidden(Object owner, String field) throws Exception {
            var hidden = owner.getClass().getDeclaredField(field);
            hidden.setAccessible(true);
            return hidden.get(owner);
        }

        private static boolean polling(ClientTerrainSampler sampler) throws Exception {
            return !((Future<?>) hidden(hidden(part(context(sampler), "cache"), "cache"), "poll")).isCancelled();
        }

        static void release() throws Exception {
            var world = world(true);
            var sampler = world.open();
            var dry = provisional(sampler);
            assertTrue(polling(sampler));
            assertFalse(polling(dry), "RTF looks after a cache of tiles that nobody reads");
            assertNotNull(tile(context(dry), "provideAtChunk"), "a tile that is asked for all the same");
            assertNull(tile(context(dry), "provideAtChunkIfPresent"), "that tile is not kept with others");
            PredictionResources.releaseSampler(new PredictionSurfaceTerrainSampler(sampler));
            assertFalse(polling(sampler), "RTF still polls a cache of a world that is gone");
            assertThrows(CancellationException.class, () -> dry.samplePreview(X0, Z0));
            assertThrows(CancellationException.class, sampler::provisional);

            // One that is finished after its world is gone.
            var finish = new CountDownLatch(1);
            var closed = new CountDownLatch(1);
            var gone = bare(world);
            gone.prepareProvisional(() -> {
                try { finish.await(); } catch (InterruptedException impossible) { throw new AssertionError(impossible); }
                return new ClientTerrainSampler(1, RtfWaterIceTest.Scene.PROFILE) { @Override public void close() { closed.countDown(); } };
            });
            gone.prepareProvisional(() -> { throw new AssertionError("built twice"); });
            assertThrows(PredictionWorkDeferred.class, gone::provisional);
            gone.close();
            finish.countDown();
            assertTrue(closed.await(30, TimeUnit.SECONDS), "a late provisional sampler stays open");

            var failing = bare(world);
            failing.prepareProvisional(() -> { throw new IllegalStateException("the test's failure"); });
            assertNull(provisional(failing));
            failing.close();
        }

        /** The level's sampler before the decoder asks for a provisional one. */
        private static FreeTerraForgedTerrainSampler bare(World world) {
            var opened = world.open();
            return new FreeTerraForgedTerrainSampler(opened.profile(), opened.generatorContext(), opened.randomStateContext(),
                    LevelHeightAccessor.create(RtfWaterIceTest.Scene.MIN_Y, RtfWaterIceTest.Scene.HEIGHT), world.registries, world.registries.access());
        }

        static void absent() throws Exception {
            var sampler = world(false).open();
            assertNull(sampler.provisional());
            assertTrue(Thread.getAllStackTraces().keySet().stream().noneMatch(thread -> thread.getName().equals(THREAD)));
            assertTrue(sampler.samplePreview(X0, Z0).surfaceY() > RtfWaterIceTest.Scene.MIN_Y);
            sampler.close();
        }
    }
}
