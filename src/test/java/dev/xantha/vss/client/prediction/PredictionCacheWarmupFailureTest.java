package dev.xantha.vss.client.prediction;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.google.gson.JsonObject;
import dev.xantha.vss.common.VSSLogger;
import dev.xantha.vss.networking.payloads.WorldgenProfileS2CPayload.DimensionProfile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicReference;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.biome.FixedBiomeSource;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

/** An early-cache preparation failure must be visible, and must never leak the prepared cache. */
class PredictionCacheWarmupFailureTest {
    private static HolderLookup.Provider lookup;
    private static final DimensionProfile PROFILE =
            new DimensionProfile(Level.OVERWORLD.location(), 42, -64, 384, "noise", "minecraft:overworld", 123);
    @TempDir Path directory;

    @BeforeAll static void bootstrap() {
        ClientTerrainSamplerTest.bootstrapMinecraft();
        lookup = VanillaRegistries.createLookup();
    }

    private PredictionCacheStorage storage() throws Exception {
        Files.createDirectories(directory.resolve("minecraft").resolve("overworld").resolve("seed-2a"));
        var storage = mock(PredictionCacheStorage.class);
        when(storage.base()).thenReturn(directory);
        return storage;
    }

    private static void route() {
        var plains = lookup.lookupOrThrow(Registries.BIOME).getOrThrow(Biomes.PLAINS);
        PredictionCacheSampler.Warmup.terraBlender(true);
        PredictionCacheSampler.Warmup.routed(PROFILE, new FixedBiomeSource(plains), new JsonObject(), null, null, null);
    }

    @Test void aFailedPreparationIsReportedInsteadOfLookingLikeACacheMiss() throws Exception {
        var storage = storage();
        when(storage.openExisting(any())).thenThrow(new IllegalStateException("backend binding rejected the draft"));
        var full = new ClientTerrainSampler(42, PROFILE);
        var accepted = new AtomicReference<ClientTerrainSampler>();
        try (var log = mockStatic(VSSLogger.class)) {
            try (var warmup = new PredictionCacheSampler.Warmup(storage, 0, 0)) {
                route();
                PredictionCacheSampler.Warmup.verified(full, (key, sampler) -> accepted.set(sampler));
            }
            assertNull(accepted.get(), "no early cache without a prepared draft");
            log.verify(() -> VSSLogger.warn(contains("backend binding rejected the draft")));
        } finally { full.close(); }
    }

    @Test void withoutAPositionTheCacheIsOpenedAndNothingIsReadAhead() throws Exception {
        var storage = storage();
        var prepared = mock(PredictionDiskCache.class);
        when(storage.openExisting(any())).thenReturn(prepared);
        var joined = new java.util.concurrent.CompletableFuture<net.minecraft.core.BlockPos>();
        try (var warmup = new PredictionCacheSampler.Warmup(storage, null, joined)) { route(); }
        verify(storage).openExisting(any());
        verify(prepared, never()).prime(anyInt(), anyInt());
        verify(prepared).primeAt(joined);
        verify(prepared).close();
    }

    @Test void anUnexpectedErrorAfterOpeningStillClosesThePreparedCacheAndIsNotSwallowed() throws Exception {
        var storage = storage();
        var prepared = mock(PredictionDiskCache.class);
        doThrow(new AssertionError("prime invariant")).when(prepared).prime(anyInt(), anyInt());
        when(storage.openExisting(any())).thenReturn(prepared);
        var warmup = new PredictionCacheSampler.Warmup(storage, 0, 0);
        Throwable escaped = null;
        try {
            route();
        } finally {
            try { warmup.close(); } catch (Throwable thrown) { escaped = thrown; }
        }
        verify(prepared).close();
        assertTrue(escaped instanceof AssertionError, "an unexpected error must not become an ordinary cache miss: " + escaped);
    }

    @Test void aFailingCleanupDoesNotHideTheErrorThatCausedIt() throws Exception {
        var storage = storage();
        var prepared = mock(PredictionDiskCache.class);
        doThrow(new AssertionError("prime invariant")).when(prepared).prime(anyInt(), anyInt());
        doThrow(new IllegalStateException("close failed")).when(prepared).close();
        when(storage.openExisting(any())).thenReturn(prepared);
        var warmup = new PredictionCacheSampler.Warmup(storage, 0, 0);
        Throwable escaped = null;
        try {
            route();
        } finally {
            try { warmup.close(); } catch (Throwable thrown) { escaped = thrown; }
        }
        assertTrue(escaped instanceof AssertionError, "the cleanup failure replaced the original error: " + escaped);
        assertEquals("close failed", escaped.getSuppressed()[0].getMessage());
    }
}
