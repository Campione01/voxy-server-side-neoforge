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

    @Test void reorderedSessionsReuseOnlyEquivalentVoxels(@TempDir Path directory) throws Exception {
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
        String order = first.toString();
        var original = session(42,a,first);
        var rejoined = session(42,b,next);
        assertEquals(order,first.toString(),"identity sorting must not mutate replay order");
        assertNotEquals(original.profile().fingerprint(),rejoined.profile().fingerprint());
        assertFalse(Arrays.equals(original.profile().generatorData(),rejoined.profile().generatorData()));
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
        b.getAsJsonObject("settings").add("features",JsonParser.parseString("""
            ["spruce","pine"]
            """));
        assertEquals("generatorOrRouting",PredictionVoxelCache.differences(identity,
                PredictionVoxelCache.identity(session(42,b,next))));
    }
}
