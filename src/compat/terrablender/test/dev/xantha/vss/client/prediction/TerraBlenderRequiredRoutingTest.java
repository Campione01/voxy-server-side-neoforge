package dev.xantha.vss.client.prediction;

import static org.junit.jupiter.api.Assertions.*;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.mojang.serialization.JsonOps;
import dev.xantha.vss.networking.payloads.WorldgenProfileS2CPayload;
import dev.xantha.vss.networking.payloads.WorldgenProfileS2CPayload.DimensionProfile;
import dev.xantha.vss.testutil.TerrainPredictionFixtures;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.synth.NormalNoise;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class TerraBlenderRequiredRoutingTest {
    @BeforeAll static void bootstrap() { TerrainPredictionFixtures.bootstrap(); }
    @Test void requiredInvalidRegionRoutingCannotBecomePlainVanillaBiomes() {
        var source = new JsonObject(); source.addProperty("type", "minecraft:fixed"); source.addProperty("biome", "minecraft:plains");
        var generator = new JsonObject(); generator.add("biome_source", source); generator.add("vss_terrablender", new JsonObject());
        var profile = new DimensionProfile(Level.OVERWORLD.location(), 42, -64, 384, "noise", "minecraft:overworld", 0);
        var registries = ClientWorldgenRegistries.decode(TerrainPredictionFixtures.emptyRegistries(), TerrainPredictionFixtures.access());
        assertThrows(RuntimeException.class, () -> ClientWorldgenProfileDecoder.decodeJavaSampler(
                profile, generator, registries, TerrainPredictionFixtures.access()));
    }
    @Test void endRoutingCannotAttachToAnUnrelatedBiomeCodec() {
        var source = new JsonObject(); source.addProperty("type", "minecraft:fixed"); source.addProperty("biome", "minecraft:plains");
        var generator = new JsonObject(); generator.add("biome_source", source); generator.add("vss_terrablender_end", new JsonObject());
        var profile = new DimensionProfile(Level.OVERWORLD.location(), 42, -64, 384, "noise", "minecraft:overworld", 0);
        var registries = ClientWorldgenRegistries.decode(TerrainPredictionFixtures.emptyRegistries(), TerrainPredictionFixtures.access());
        var failure = assertThrows(IllegalArgumentException.class, () -> ClientWorldgenProfileDecoder.decodeJavaSampler(
                profile, generator, registries, TerrainPredictionFixtures.access()));
        assertTrue(failure.getMessage().contains("requires the End biome source"));
    }

    @Test void possibleBiomesKeepTheOrderOfTheRegions() {
        var expected = List.of("minecraft:plains", "minecraft:desert", "minecraft:taiga", "minecraft:swamp", "minecraft:jungle",
                "minecraft:savanna", "minecraft:badlands", "minecraft:beach");
        var groups = new JsonArray();
        for (String biome : expected.subList(1, expected.size())) {
            var point = new JsonArray();
            for (int coordinate = 0; coordinate < 13; coordinate++) point.add(0);
            var points = new JsonArray(); points.add(point);
            var group = new JsonObject(); group.addProperty("biome", biome); group.add("points", points); groups.add(group);
        }
        var region = new JsonObject();
        region.addProperty("base", false); region.addProperty("weight", 1); region.addProperty("weighted", true); region.add("groups", groups);
        var regions = new JsonArray(); regions.add(region);
        var section = new JsonObject(); section.addProperty("region_size", 4); section.add("regions", regions);
        var access = TerrainPredictionFixtures.access();
        var source = TerraBlenderBackend.buildRoutingSource(section, TerrainPredictionFixtures.noise().getBiomeSource(), 42,
                ClientWorldgenRegistries.decode(TerrainPredictionFixtures.emptyRegistries(), access));
        assertEquals(expected, source.possibleBiomes().stream().map(net.minecraft.core.Holder::getRegisteredName).toList());
    }

    @Test void liveRoutedProfilePublishesAfterAnOptionalBackendCancels() throws Exception {
        var terraBlender = new TerraBlenderBackend();
        String id = "test:cancelled-terrain-backend";
        var current = new AtomicBoolean(true);
        var retire = new AtomicBoolean(false);
        PredictionTerrainBackends.register(terraBlender);
        PredictionTerrainBackends.register(new PredictionTerrainBackend() {
            @Override public String id() { return id; }
            @Override public int priority() { return 100; }
            @Override public Optional<ClientTerrainSampler> open(DimensionProfile profile, long seed,
                    RegistryAccess registries) {
                if (retire.get()) current.set(false);
                throw new CancellationException("fixture backend cancelled");
            }
        });
        try (var session = ClientWorldgenProfileDecoder.prepare(routedProfile(),
                TerrainPredictionFixtures.access(), current::get)) {
            var published = new java.util.ArrayList<ClientTerrainSampler>();
            try {
                session.decode(Level.OVERWORLD, current::get, (dimension, sampler) -> published.add(sampler));
                assertEquals(1, published.size());
                assertEquals("terrablender", published.getFirst().terrainBackendOverride());
                assertTrue(published.getFirst().cacheBiomes().contains("minecraft:desert"));
            } finally {
                published.forEach(PredictionResources::releaseSampler);
            }
            retire.set(true);
            assertThrows(CancellationException.class, () -> session.decode(Level.OVERWORLD, current::get,
                    (dimension, sampler) -> fail("A superseded profile must not publish")));
        } finally {
            PredictionTerrainBackends.unregister(id);
            PredictionTerrainBackends.unregister(terraBlender.id());
        }
    }

    static WorldgenProfileS2CPayload routedProfile() {
        var source = new JsonObject();
        source.addProperty("type", "minecraft:fixed");
        source.addProperty("biome", "minecraft:plains");
        var generator = new JsonObject();
        generator.addProperty("type", "minecraft:noise");
        generator.add("biome_source", source);
        var lookup = VanillaRegistries.createLookup();
        var ops = lookup.createSerializationContext(JsonOps.INSTANCE);
        var settings = lookup.lookupOrThrow(Registries.NOISE_SETTINGS).getOrThrow(NoiseGeneratorSettings.OVERWORLD);
        generator.add("settings", NoiseGeneratorSettings.DIRECT_CODEC.encodeStart(ops, settings.value()).getOrThrow());

        var regions = new JsonArray();
        var region = new JsonObject();
        region.addProperty("base", false);
        region.addProperty("weight", 1);
        region.addProperty("weighted", true);
        var groups = new JsonArray();
        for (String biome : List.of("minecraft:desert", "test:one", "test:two", "test:three", "test:four",
                "test:five", "test:six", "test:seven")) {
            var group = new JsonObject();
            group.addProperty("biome", biome);
            var point = new JsonArray();
            for (int coordinate = 0; coordinate < 13; coordinate++) point.add(0);
            var points = new JsonArray();
            points.add(point);
            group.add("points", points);
            groups.add(group);
        }
        region.add("groups", groups);
        regions.add(region);
        var routing = new JsonObject();
        routing.addProperty("region_size", 4);
        routing.add("regions", regions);
        generator.add("vss_terrablender", routing);

        var snapshot = TerrainPredictionFixtures.emptyRegistries();
        lookup.lookupOrThrow(Registries.NOISE).listElements().forEach(holder -> snapshot.getAsJsonObject("noises")
                .add(holder.key().location().toString(), NormalNoise.NoiseParameters.DIRECT_CODEC
                        .encodeStart(ops, holder.value()).getOrThrow()));
        lookup.lookupOrThrow(Registries.DENSITY_FUNCTION).listElements().forEach(holder ->
                snapshot.getAsJsonObject("density_functions").add(holder.key().location().toString(),
                        DensityFunction.DIRECT_CODEC.encodeStart(ops, holder.value()).getOrThrow()));
        byte[] generatorBytes = generator.toString().getBytes(StandardCharsets.UTF_8);
        byte[] registryBytes = snapshot.toString().getBytes(StandardCharsets.UTF_8);
        var profile = new DimensionProfile(Level.OVERWORLD.location(), 42, -64, 384, "minecraft:noise",
                "minecraft:overworld", 1, 0, generatorBytes.length, generatorBytes);
        return new WorldgenProfileS2CPayload(WorldgenProfileS2CPayload.FORMAT_VERSION, 42, 1,
                0, registryBytes.length, registryBytes, List.of(profile));
    }
}
