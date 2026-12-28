package dev.xantha.vss.client.prediction;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.xantha.vss.client.prediction.PredictionTileManager.PredictionTileKey;
import dev.xantha.vss.networking.payloads.WorldgenProfileS2CPayload.DimensionProfile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.concurrent.TimeUnit;
import net.minecraft.world.level.Level;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class PredictionVoxelSessionIdentityTest {
    @BeforeAll static void bootstrap() { ClientTerrainSamplerTest.bootstrapMinecraft(); }
    @AfterEach void close() throws Exception { PredictionCacheTestFiles.awaitBackgroundClose(); }

    private static ClientTerrainSampler session(long seed, JsonObject generator, JsonObject registries) {
        byte[] bytes = generator.toString().getBytes(StandardCharsets.UTF_8);
        // Deliberately model the wire-sensitive fingerprint, not a constant shared fixture.
        long wire = Arrays.hashCode(registries.toString().getBytes(StandardCharsets.UTF_8));
        var profile = new DimensionProfile(Level.OVERWORLD.location(), seed, -80, 1104,
                "noise", "minecraft:overworld", wire, 0, bytes.length, bytes);
        var sampler = new ClientTerrainSampler(seed, profile);
        sampler.terrainBackendOverride("terrablender");
        PredictionBackendSelection.bind(sampler, generator, registries);
        return sampler;
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void reorderedSessionsReuseOnlyEquivalentVoxels(boolean managed, @TempDir Path directory) throws Exception {
        var a = JsonParser.parseString("""
            {"vss_surface_stage":true,"settings":{"sea_level":63,"features":["pine","spruce"]}}
            """).getAsJsonObject();
        var b = JsonParser.parseString("""
            {"settings":{"features":["pine","spruce"],"sea_level":63},"vss_surface_stage":true}
            """).getAsJsonObject();
        var first = JsonParser.parseString("""
            {"biomes":{"test:snow":1,"test:forest":2},"registry_tags":{"minecraft:worldgen/biome":{
              "test:trees":["test:snow","test:forest"]}}}
            """).getAsJsonObject();
        var next = JsonParser.parseString("""
            {"registry_tags":{"minecraft:worldgen/biome":{"test:trees":["test:forest","test:snow"]}},
             "biomes":{"test:forest":2,"test:snow":1}}
            """).getAsJsonObject();
        if (managed) {
            // Rejoining the same RTF world changed only the order of the biome tag on the wire.
            a.addProperty("vss_freeterraforged_variant", "reterraforged");
            a.addProperty("vss_rtf_managed_climate", "caves");
            b = a.deepCopy();
            next = first.deepCopy();
            next.getAsJsonObject("registry_tags").getAsJsonObject("minecraft:worldgen/biome")
                    .add("test:trees", JsonParser.parseString("[\"test:forest\",\"test:snow\"]"));
        }
        String order = first.toString();
        var original = session(42,a,first);
        var rejoined = session(42,b,next);
        assertEquals(order,first.toString(),"identity sorting must not mutate replay order");
        assertNotEquals(original.profile().fingerprint(),rejoined.profile().fingerprint());
        assertEquals(managed, Arrays.equals(original.profile().generatorData(),rejoined.profile().generatorData()));
        assertEquals(original.predictionCacheNamespace(),rejoined.predictionCacheNamespace());
        var identity = PredictionVoxelCache.identity(original);
        var restored = PredictionVoxelCache.identity(rejoined);
        assertArrayEquals(identity,restored);
        assertEquals(32,identity.length);
        var key = new PredictionTileKey(Level.OVERWORLD,-2,3,0);
        var diskKey = PredictionDiskCache.Key.voxels(-2,3,0);
        try (var disk = new PredictionDiskCache(directory,77); var lease = disk.lease(diskKey)) {
            assertTrue(disk.writeVoxelsLater(lease,PredictionVoxelCacheTest.tile(key,16,true),3,identity)
                    .get(10,TimeUnit.SECONDS));
        }
        try (var disk = new PredictionDiskCache(directory,77); var lease = disk.lease(diskKey)) {
            var saved = disk.readVoxels(lease,key,3,restored);
            assertNotNull(saved);
            assertTrue(saved.voxels().surfaceComplete());
            var changed = next.deepCopy();
            changed.getAsJsonObject("registry_tags").getAsJsonObject("minecraft:worldgen/biome")
                    .getAsJsonArray("test:trees").remove(1);
            var other = PredictionVoxelCache.identity(session(42,b,changed));
            assertEquals("registries",PredictionVoxelCache.differences(identity,other));
            assertNull(disk.readVoxels(lease,key,3,other));
        }
        assertEquals("world",PredictionVoxelCache.differences(identity,PredictionVoxelCache.identity(session(43,b,next))));
        if (managed) {
            var changed = b.deepCopy();
            changed.add("vss_rtf_managed_climate", JsonParser.parseString("{\"humidity\":0.75}"));
            assertEquals("generatorOrRouting", PredictionVoxelCache.differences(identity,
                    PredictionVoxelCache.identity(session(42, changed, next))));
        }
        b.getAsJsonObject("settings").add("features",JsonParser.parseString("""
            ["spruce","pine"]
            """));
        assertEquals("generatorOrRouting",PredictionVoxelCache.differences(identity,
                PredictionVoxelCache.identity(session(42,b,next))));
    }

    @Test void managedClimateKeepsChainAndSurfaceBindings() {
        String generator = "a".repeat(64), registry = "b".repeat(64);
        String chain = "c".repeat(64), surface = "d".repeat(64);
        String route = "session-block-mappings-r1:rtf-climate-r1:aquifer-material-r1:density-preview-height-r1:"
                + "rtf-features-r2:staged-worldgen-r6:" + generator + ":" + registry
                + "|vss-biome-chain-cache-128-r2:" + generator + ":" + registry
                + "|vss-rtf-biome-chain-140-r1:java-point-fallback-r1:active:" + chain
                + "|effective-surface-v2-biome-zoom:" + surface
                + "|sparse-surface-r2:t1,b1|preview-height-r2:p1|far-height-sampling-r1:corner|vss-rtf-terrain-identity-r2";
        var match = PredictionVoxelCache.CONTENT_ROUTE.matcher(route);
        assertTrue(match.matches());
        assertEquals(chain, match.group(3));
        assertEquals(surface, match.group(4));
        assertFalse(PredictionVoxelCache.CONTENT_ROUTE.matcher(route.replace("rtf-climate-r1:", "rtf-climate-r2:")).matches());
        assertFalse(PredictionVoxelCache.CONTENT_ROUTE.matcher(route.replace(registry + "|vss-rtf-biome", generator + "|vss-rtf-biome")).matches());
    }
}
