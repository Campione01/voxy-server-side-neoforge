package dev.xantha.vss.client.prediction;

import static dev.xantha.vss.client.prediction.PredictionPlanningTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

import dev.xantha.vss.client.prediction.PredictionTileManager.*;
import dev.xantha.vss.client.prediction.PredictionVoxySource.*;
import dev.xantha.vss.config.VSSClientConfig;
import dev.xantha.vss.networking.payloads.WorldgenProfileS2CPayload.DimensionProfile;
import dev.xantha.vss.testutil.VssLogLines;
import java.io.*;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.*;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.levelgen.*;
import net.minecraft.world.level.levelgen.feature.ConfiguredFeature;
import net.minecraft.world.level.levelgen.feature.Feature;
import net.minecraft.world.level.levelgen.feature.configurations.NoneFeatureConfiguration;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

/** V13 records must restore what was displayed, and must not be offered again when they cannot help. */
@SuppressWarnings("unchecked")
class PredictionV13RestoreTest {
    private static HolderLookup.Provider lookup;
    private static final PredictionTileKey KEY = new PredictionTileKey(Level.OVERWORLD, 0, 0, 0);
    private static final byte[] ID = new byte[32];
    private final PredictionDecorationRange full = new PredictionDecorationRange(true, 8192, 0, 0);
    private final boolean farDecorations = VSSClientConfig.CONFIG.predictionFarDecorations;
    @TempDir Path directory;

    @BeforeAll static void bootstrap() {
        ClientTerrainSamplerTest.bootstrapMinecraft();
        lookup = VanillaRegistries.createLookup();
    }

    @AfterEach void cleanup() throws Exception {
        VSSClientConfig.CONFIG.predictionFarDecorations = farDecorations;
        PredictionCacheTestFiles.awaitBackgroundClose();
    }

    /** A layered template preview whose slope was derived from its own samples. */
    private static PredictionTile preview(int axis, boolean complete) {
        var t = PredictionVoxelCacheTest.tile(KEY, axis, false);
        var raw = t.data().voxyTile;
        var leaves = Blocks.SPRUCE_LEAVES.defaultBlockState();
        var eight = PredictionVoxyBoxes.of(List.of(new Box(8, 72, 0, 16, 80, 8, leaves)));
        var sixteen = PredictionVoxyBoxes.of(List.of(new Box(0, 64, 0, 16, 80, 16, leaves)));
        t.samples()[1] = PredictionVoxelFixtures.sample(80);
        var levels = new PredictionFarProjection.Levels(eight, sixteen, 64, 80,
                new PredictionPreviewGround.Surface(raw, t.samples()));
        t.data().voxyTile = new Tile(KEY, raw.baseX(), raw.baseZ(), raw.span(), raw.axis(), raw.step(),
                raw.columns(), raw.features(), raw.terrainBytes(), complete, 1, null, true, raw.step(), 1, levels);
        return t;
    }

    private static PredictionDiskCache.Key record() {
        return PredictionDiskCache.Key.voxels(KEY.tileX(), KEY.tileZ(), KEY.lod());
    }

    private void write(Path dir, PredictionTile tile) throws Exception {
        try (var disk = new PredictionDiskCache(dir, 77); var lease = disk.lease(record())) {
            assertTrue(disk.writeVoxelsLater(lease, tile, 3, ID).get(5, TimeUnit.SECONDS));
        }
    }

    private PredictionVoxelCache.Data roundTrip(PredictionTile tile, String name) throws Exception {
        var dir = directory.resolve(name);
        write(dir, PredictionVoxelCache.persistable(tile, full));
        try (var disk = new PredictionDiskCache(dir, 77); var lease = disk.lease(record())) {
            var saved = disk.readVoxels(lease, KEY, 3, ID);
            assertNotNull(saved);
            return saved;
        }
    }

    private static boolean verified(ClientColumnSample sample) {
        return PredictionSnowCover.terrainSample(sample) != sample;
    }

    private static boolean displayed(ClientColumnSample s) {
        return s != null && !s.captured() && !s.cityGround() && !s.hasFluid() && s.hasSurface()
                && (s.flags() & ClientColumnSample.FLAG_CAPTURE_MIP) == 0;
    }

    /** Every displayed point has a weather result, or the tile is left for exact placement to verify it. */
    private static void weatherSettled(PredictionTile tile) {
        if (!tile.data().voxyTile.surfaceComplete() || tile.data().weatherPending) return;
        int axis = tile.cellAxis();
        for (int z = 0; z < axis; z++) for (int x = 0; x < axis; x++) {
            var s = tile.samples()[z * (axis + 1) + x];
            if (displayed(s)) assertTrue(verified(s), "complete exact plants without a weather result at " + x + "," + z);
        }
    }

    private static byte[] inflate(byte[] record) throws IOException {
        try (var input = new java.util.zip.InflaterInputStream(new ByteArrayInputStream(record))) {
            return input.readAllBytes();
        }
    }

    private static byte[] deflate(byte[] raw) throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (var output = new java.util.zip.DeflaterOutputStream(bytes)) { output.write(raw); }
        return bytes.toByteArray();
    }

    /** Our own record as it was written before the marker: version 13 without the bit. */
    private static byte[] beforeTheMarker(byte[] ours) {
        final int version = 4, settings = 36;
        var old = ByteBuffer.wrap(ours.clone()).putInt(version, 13);
        return old.putInt(settings, old.getInt(settings) & ~PredictionVoxelCache.SPLIT_SAMPLE_FLAGS).array();
    }

    /** Version 12 plus the template step and count, both ahead of the bounds. */
    private static byte[] inTheOtherLayout(byte[] old, boolean catalog) {
        int bounds = catalog ? 82 + 32 : 82;
        return ByteBuffer.allocate(old.length + 8).put(old, 0, bounds).putInt(8).putInt(1)
                .put(old, bounds, old.length - bounds).array();
    }

    @Test void finishedTemplatesWrittenByTheOtherLayoutOfThirteenAreAColdRead() throws Exception {
        var dir = directory.resolve("other");
        var exact = PredictionVoxelCacheTest.tile(KEY, 8, true);
        write(dir, exact);
        try (var disk = new PredictionDiskCache(dir, 77); var lease = disk.lease(record())) {
            var ours = beforeTheMarker(inflate(PredictionCacheTestFiles.read(disk, record())));
            PredictionCacheTestFiles.write(disk, record(), deflate(inTheOtherLayout(ours, false)));
            for (boolean templates : new boolean[]{true, false}) assertNull(disk.readVoxels(lease, KEY, 3, ID, templates));
            assertTrue(disk.startupSummary().contains("layout=2}, errors=0"), disk.startupSummary());
            // Without them it is our own record from before the marker, and still readable.
            PredictionCacheTestFiles.write(disk, record(), deflate(ours));
            var saved = disk.readVoxels(lease, KEY, 3, ID);
            assertEquals(exact.data().voxyTile.features(), saved.voxels().features());
            assertTrue(saved.voxels().surfaceComplete());
        }
    }

    /** New feature numbers leave the terrain of our records usable. A record in the other layout has none to keep. */
    @Test void newFeatureNumbersKeepOurTerrainAndStillReadTheOtherLayoutCold() throws Exception {
        String templates = "a".repeat(64), kept = "keeps the saved distant terrain";
        var dir = directory.resolve("renumbered");
        var exact = PredictionVoxelCacheTest.tile(KEY, 8, true);
        try (var disk = new PredictionDiskCache(dir, 77, null, PredictionVoxelCache.plantIdentity(templates, "1".repeat(64)));
             var lease = disk.lease(record())) {
            assertTrue(disk.writeVoxelsLater(lease, exact, 3, ID).get(5, TimeUnit.SECONDS));
        }
        try (var disk = new PredictionDiskCache(dir, 77, null, PredictionVoxelCache.plantIdentity(templates, "2".repeat(64)));
             var lease = disk.lease(record()); var log = new VssLogLines()) {
            var current = inflate(PredictionCacheTestFiles.read(disk, record()));
            var ours = beforeTheMarker(current);
            PredictionCacheTestFiles.write(disk, record(), deflate(inTheOtherLayout(ours, true)));
            assertNull(disk.readVoxels(lease, KEY, 3, ID));
            assertTrue(disk.startupSummary().contains("layout=1}, errors=0"), disk.startupSummary());
            assertEquals(List.of(), log.containing(kept), "nothing was kept yet");
            for (var record : List.of(ours, current)) {
                PredictionCacheTestFiles.write(disk, record(), deflate(record));
                var saved = disk.readVoxels(lease, KEY, 3, ID).voxels();
                assertArrayEquals(exact.data().voxyTile.columns(), saved.columns());
                assertEquals(exact.data().voxyTile.features().subList(0, 1), saved.features(), "only the structure stays");
                assertFalse(saved.surfaceComplete(), "the plants have to be placed again");
            }
            assertEquals(1, log.containing(kept).size());
        }
    }

    @Test void finishedTemplatesKeepTheirLayersAndTheirMarkForMixedPlacement() throws Exception {
        var live = preview(8, true);
        live.data().templatesOnly = live.data().completedTemplates = true;
        assertSame(live, PredictionVoxelCache.persistable(live, full));
        var dir = directory.resolve("finished");
        write(dir, live);
        try (var disk = new PredictionDiskCache(dir, 77); var lease = disk.lease(record())) {
            var finished = disk.readVoxels(lease, KEY, 3, ID, true).restore(2, false);
            assertTrue(finished.data().completedTemplates && finished.data().templatesOnly);
            assertTrue(finished.data().voxyTile.surfaceComplete());
            assertArrayEquals(live.data().cacheContentIdentity, finished.data().cacheContentIdentity);
            var mixed = disk.readVoxels(lease, KEY, 3, ID, false).restore(3, false);
            // The mark tells the manager that mixed placement still has to run: see PredictionTemplateRecordTest.
            assertTrue(mixed.data().completedTemplates && mixed.data().templatesOnly);
            for (var restored : List.of(finished, mixed)) {
                assertEquals(live.data().voxyTile.features(), restored.data().voxyTile.features());
                assertEquals(live.data().voxyTile.levels(), restored.data().voxyTile.levels());
            }
        }
    }

    @Test void layeredRestoreBuildsTheMainFeatureIndexOnce() throws Exception {
        var live = preview(8, true);
        var dir = directory.resolve("once");
        write(dir, live);
        try (var disk = new PredictionDiskCache(dir, 77); var lease = disk.lease(record());
             var indexes = mockStatic(PredictionVoxyFeatures.class, CALLS_REAL_METHODS)) {
            var saved = disk.readVoxels(lease, KEY, 3, ID);
            assertNotNull(saved);
            assertEquals(live.data().voxyTile.levels(), saved.voxels().levels());
            assertEquals(live.data().voxyTile.features(), saved.voxels().features());
            assertEquals(live.data().voxyTile.boxCount(), saved.voxels().boxCount());
            // Every decoded Tile with a null index asks the factory for its main index.
            indexes.verify(() -> PredictionVoxyFeatures.of(any()), times(1));
        }
    }

    @Test void disabledFarDecorationsDoNotKeepOfferingTheSamePreviewRecord() {
        var saved = PredictionVoxelCache.Data.snapshot(preview(8, true));
        var hint = new PredictionDiskCache.TerrainHint(8, PredictionVoxelCache.quality(saved));
        VSSClientConfig.CONFIG.predictionFarDecorations = false;
        // The manager strips the templates of a preview record when far decorations are off.
        var stripped = saved.terrainOnly();
        var resident = stripped.restore(1, false);
        assertFalse(PredictionVoxelCache.improves(stripped, resident));
        assertFalse(hint.sameAxisUpgrade(resident), "the record cannot improve its own terrain-only restore");
        VSSClientConfig.CONFIG.predictionFarDecorations = true;
        assertTrue(hint.sameAxisUpgrade(resident), "turning far decorations back on makes the record useful again");
    }

    @Test void cachedPreviewKeepsPartialExactPlantsAndIsNoUpgradeOverThem() {
        var resident = PredictionVoxelCacheTest.tile(KEY, 8, false);
        var exact = resident.data().voxyTile;
        assertTrue(exact.hasVegetation() && !exact.surfaceComplete() && !exact.approximateDecorations());
        var finer = PredictionVoxelCache.Data.snapshot(preview(16, true));
        assertTrue(PredictionVoxelCache.improves(finer, resident), "a finer grid improves the terrain");
        var restored = finer.restore(2, false, resident).data().voxyTile;
        assertEquals(16, restored.axis());
        assertFalse(restored.approximateDecorations(), "templates must not replace real plants");
        assertEquals(exact.features(), restored.features());
        assertFalse(restored.surfaceComplete());
        var same = PredictionVoxelCache.Data.snapshot(preview(8, true));
        assertFalse(PredictionVoxelCache.improves(same, resident), "at the same grid the templates add nothing");
        assertFalse(new PredictionDiskCache.TerrainHint(8, PredictionVoxelCache.quality(same)).sameAxisUpgrade(resident));
    }

    @Test void persistedPreviewRestoresTheSlopeItDisplays() throws Exception {
        var built = preview(8, true);
        // Terrain refreshed on the same grid after the preview was built; the tile keeps the earlier slope.
        var refreshed = built.samples().clone();
        refreshed[1] = PredictionVoxelFixtures.sample(64);
        var shown = new PredictionTile(KEY, built.heights(), built.groundHeights(), refreshed, built.data(),
                built.depthBound(), 0, 1, built.cellAxis(), built.spacingBlocks());
        var restored = roundTrip(shown, "slope").restore(2, false).data().voxyTile;
        var displayed = shown.data().voxyTile;
        if (restored.approximateDecorations()) {
            assertEquals(displayed.slope(), restored.slope(), "trees must stand on the slope that was displayed");
            for (int z = 0; z < 8; z++) for (int x = 0; x < 8; x++) {
                var column = displayed.columns()[z * 8 + x];
                assertEquals(displayed.previewOffset(column, x * 8 + 3, z * 8 + 5, 1),
                        restored.previewOffset(column, x * 8 + 3, z * 8 + 5, 1));
            }
        } else {
            assertFalse(restored.hasVegetation(), "a preview that cannot be reproduced is saved as terrain only");
        }
    }

    @Test void finerRestoreOverExactPlantsKeepsOrSchedulesTheirWeather() {
        var resident = verifiedExact();
        weatherSettled(resident);
        var finer = PredictionVoxelCache.Data.snapshot(PredictionVoxelCacheTest.tile(KEY, 16, false));
        var restored = finer.restore(2, false, resident);
        assertEquals(resident.data().voxyTile.features(), restored.data().voxyTile.features());
        assertTrue(verified(restored.samples()[0]), "points on the old grid keep their result");
        weatherSettled(restored);
    }

    @Test void finerRestoreOverExactPlantsSchedulesPlacementAndIsNotSaved() throws Exception {
        var profile = new DimensionProfile(Level.OVERWORLD.location(), 42L, -64, 384, "noise", "overworld", 77);
        var sampler = new ClientTerrainSampler(42L, profile) {
            @Override boolean supportsFarDecorations() { return true; }
        };
        int settings = 3 | PredictionVoxelCache.SURFACE_PREVIEW_VERSION | PredictionVegetation.runtimeSettings(profile.dimension());
        var identity = PredictionVoxelCache.identity(sampler);
        var dir = directory.resolve("manager");
        var finer = PredictionVoxelCacheTest.tile(KEY, 16, false);
        try (var disk = new PredictionDiskCache(dir, 77); var lease = disk.lease(record())) {
            assertTrue(disk.writeVoxelsLater(lease, finer, settings, identity).get(5, TimeUnit.SECONDS));
        }
        var resident = verifiedExact();
        try (var disk = new PredictionDiskCache(dir, 77); var m = new PredictionTileManager(Level.OVERWORLD,
                sampler, new PredictionMemoryBudget(512L * PredictionMemoryBudget.MIB, 0, () -> Long.MAX_VALUE, System::nanoTime, 1), disk)) {
            set(m, "unifiedVoxy", true);
            set(m, "decorationRange", full);
            for (var name : List.of("desiredKeys", "terrainLeaves")) ((Set<PredictionTileKey>) get(m, name)).add(KEY);
            set(m, "terrainTargets", Map.of(KEY, 16));
            set(m, "ordinaryTargets", Map.of(KEY, 16));
            ((Map<PredictionTileKey, PredictionTile>) get(m, "ready")).put(KEY, resident);
            ((Set<PredictionTileKey>) get(m, "surfaceReady")).add(KEY);
            disk.probeTerrain(List.of(PredictionDiskCache.Key.terrain(0, 0, 0)));
            disk.flush();
            var enqueue = PredictionTileManager.class.getDeclaredMethod("enqueue", PredictionTileKey.class,
                    int.class, int.class, boolean.class, boolean.class);
            enqueue.setAccessible(true);
            assertEquals("QUEUED", enqueue.invoke(m, KEY, 0, 0, false, true).toString());
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (m.pendingCount() > 0 && System.nanoTime() < until) Thread.sleep(5);
            assertEquals(0, m.pendingCount());
            var restored = ((Map<PredictionTileKey, PredictionTile>) get(m, "ready")).get(KEY);
            assertEquals(16, restored.cellAxis());
            assertEquals(resident.data().voxyTile.features(), restored.data().voxyTile.features());
            weatherSettled(restored);
            assertFalse(((Set<?>) get(m, "surfaceReady")).contains(KEY), "placement must run again for the new grid points");
        }
        try (var disk = new PredictionDiskCache(dir, 77); var lease = disk.lease(record())) {
            var saved = disk.readVoxels(lease, KEY, settings, identity);
            assertEquals(finer.data().voxyTile.features(), saved.voxels().features(), "the unverified merge is not saved");
        }
    }

    @Test void cacheRoundTripRestoresTheDisplayedTileAndItsUpgradeEligibility() throws Exception {
        var sampler = sampler(0.8F);
        // A layered preview and an exact tile with verified weather, each through a full round trip.
        for (var live : List.of(preview(8, true), verifiedExact())) {
            var saved = roundTrip(live, "round" + live.data().voxyTile.approximateDecorations());
            assertEquivalent(live, saved.restore(2, false), sampler);
            assertFalse(PredictionVoxelCache.improves(saved, live), "a record of the resident is not an upgrade");
            assertFalse(new PredictionDiskCache.TerrainHint(live.cellAxis(), PredictionVoxelCache.quality(saved))
                    .sameAxisUpgrade(live));
        }
        // A finer cached preview restored over an existing resident with exact plants and verified weather.
        var resident = verifiedExact();
        var finer = roundTrip(preview(16, true), "finer");
        assertTrue(PredictionVoxelCache.improves(finer, resident));
        var merged = finer.restore(3, false, resident);
        var tile = merged.data().voxyTile;
        assertEquals(16, merged.cellAxis());
        assertArrayEquals(finer.voxels().columns(), tile.columns(), "terrain comes from the finer record");
        assertFalse(tile.approximateDecorations());
        assertEquals(resident.data().voxyTile.features(), tile.features(), "the exact plants stay");
        weatherSettled(merged);
        assertTrue(merged.data().weatherPending, "new grid points wait for placement; a pending merge is never saved");
        assertFalse(PredictionVoxelCache.improves(finer, merged), "the same record must not be restored again");
        assertFalse(new PredictionDiskCache.TerrainHint(16, PredictionVoxelCache.quality(finer)).sameAxisUpgrade(merged));
    }

    @Test void aLaterRestoreOverAPendingMergeKeepsItPending() {
        var merged = refining(2).restore(2, false, verifiedExact());
        assertTrue(merged.data().weatherPending);
        var later = refining(1);
        assertTrue(PredictionVoxelCache.improves(later, merged), "more finished terrain outranks the retained plants");
        var restored = later.restore(3, false, merged);
        assertEquals(merged.data().voxyTile.features(), restored.data().voxyTile.features());
        assertTrue(restored.data().weatherPending, "the retained plants still wait for their weather");
        weatherSettled(restored);
    }

    @Test void publicationsOverAPendingMergeKeepItPendingUntilPlacementVerifiesIt() throws Exception {
        var sampler = sampler(0.8F);
        try (var disk = new PredictionDiskCache(directory.resolve("pending"), 77); var m = new PredictionTileManager(Level.OVERWORLD,
                sampler, new PredictionMemoryBudget(512L * PredictionMemoryBudget.MIB, 0, () -> Long.MAX_VALUE, System::nanoTime, 1), disk)) {
            set(m, "unifiedVoxy", true);
            set(m, "generationReady", true);
            set(m, "decorationRange", full);
            int finest = m.layout().cellAxis(0);
            assertTrue(finest > 16, "a finer terrain grid exists");
            for (var name : List.of("desiredKeys", "terrainLeaves", "surfaceDesired")) ((Set<PredictionTileKey>) get(m, name)).add(KEY);
            set(m, "terrainTargets", Map.of(KEY, finest));
            set(m, "ordinaryTargets", Map.of(KEY, finest));
            var ready = (Map<PredictionTileKey, PredictionTile>) get(m, "ready");
            var surfaceReady = (Set<PredictionTileKey>) get(m, "surfaceReady");
            var enqueue = PredictionTileManager.class.getDeclaredMethod("enqueue", PredictionTileKey.class,
                    int.class, int.class, boolean.class, boolean.class);
            enqueue.setAccessible(true);
            // A cache-only placement finds no cached chunks; the tile stays pending and generation places it.
            ready.put(KEY, pendingMerge());
            assertEquals("QUEUED", enqueue.invoke(m, KEY, 0, 0, true, true).toString());
            var placed = settle(m, ready);
            assertEquals(16, placed.cellAxis());
            weatherSettled(placed);
            assertTrue(surfaceReady.contains(KEY));
            // A finer terrain build keeps the exact placement, pending until placement covers the finer grid.
            surfaceReady.remove(KEY);
            ready.put(KEY, pendingMerge());
            // Forget the chunks placed above, so the terrain build brings no weather of its own.
            set(m, "vegetation", null);
            assertEquals("QUEUED", enqueue.invoke(m, KEY, 0, 0, false, false).toString());
            var finer = settle(m, ready);
            assertTrue(finer.cellAxis() > 16, m.surfaceDiagnostics());
            weatherSettled(finer);
            assertTrue(surfaceReady.contains(KEY));
        }
    }

    private static PredictionTile pendingMerge() {
        var merged = PredictionVoxelCache.Data.snapshot(PredictionVoxelCacheTest.tile(KEY, 16, false))
                .restore(2, false, verifiedExact());
        assertTrue(merged.data().weatherPending);
        return merged;
    }

    /** Waits until no job is queued and the resident no longer waits for placement. */
    private static PredictionTile settle(PredictionTileManager m, Map<PredictionTileKey, PredictionTile> ready)
            throws InterruptedException {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while ((m.pendingCount() > 0 || ready.get(KEY).data().weatherPending) && System.nanoTime() < until) Thread.sleep(5);
        var tile = ready.get(KEY);
        assertTrue(tile.data().voxyTile.surfaceComplete() && !tile.data().voxyTile.approximateDecorations());
        assertFalse(tile.data().weatherPending, "placement never ran: " + m.surfaceDiagnostics());
        return tile;
    }

    /** An exact axis-16 record whose terrain refinement still has the given number of unfinished points. */
    private static PredictionVoxelCache.Data refining(int unfinished) {
        var tile = PredictionVoxelCacheTest.tile(KEY, 16, false);
        var progress = new ClientColumnSample[18 * 18];
        for (int i = 0; i < progress.length; i++) progress[i] = i < unfinished ? pendingSample() : PredictionVoxelFixtures.sample(64);
        var data = PredictionVoxelCache.Data.snapshot(tile);
        return new PredictionVoxelCache.Data(data.voxels(), data.heights(), data.groundHeights(), data.samples(),
                data.bounds(), null, progress);
    }

    private static ClientColumnSample pendingSample() {
        return new ClientColumnSample(64, 64, 0, PredictionMaterialPalette.grassBlockIndex(), 0, 0, 0, 0, 0,
                ClientColumnSample.FLAG_SURFACE_ONLY | ClientColumnSample.FLAG_SURFACE_PENDING, 0,
                PredictionMaterialPalette.dirtIndex(), PredictionMaterialPalette.stoneIndex(),
                ClientColumnSample.NO_SPAN, ClientColumnSample.NO_SPAN, ClientColumnSample.NO_SPAN, ClientColumnSample.NO_SPAN);
    }

    private static void assertEquivalent(PredictionTile live, PredictionTile restored, ClientTerrainSampler sampler) {
        var a = live.data().voxyTile;
        var b = restored.data().voxyTile;
        assertEquals(live.cellAxis(), restored.cellAxis());
        assertArrayEquals(PredictionSnowCover.preview(a, live.samples(), sampler).columns(),
                PredictionSnowCover.preview(b, restored.samples(), sampler).columns(), "displayed terrain");
        assertEquals(a.features(), b.features());
        assertEquals(a.levels(), b.levels());
        assertEquals(a.slope(), b.slope());
        assertEquals(a.approximateDecorations(), b.approximateDecorations());
        assertEquals(a.surfaceComplete(), b.surfaceComplete());
        assertEquals(a.templateFeatures(), b.templateFeatures());
        assertEquals(a.decorationStep(), b.decorationStep());
        assertEquals(live.data().weatherPending, restored.data().weatherPending);
        for (int i = 0; i < live.samples().length; i++) {
            assertEquals(verified(live.samples()[i]), verified(restored.samples()[i]), "weather result at " + i);
            assertEquals(live.samples()[i], restored.samples()[i]);
        }
        assertEquals(PredictionVoxelCache.quality(live), PredictionVoxelCache.quality(restored));
    }

    /** Exact complete plants on an 8-step grid, placed by the real freeze pass, so every point has a weather result. */
    private static PredictionTile verifiedExact() {
        var source = new PredictionVegetation(sampler(0.8F), null, false);
        for (int cx = 0; cx < 4; cx++) for (int cz = 0; cz < 4; cz++) source.chunk(cx, cz);
        var plants = source.cachedDisplayForRendering(0, 0, 64, 1, ignored -> false);
        var base = PredictionVoxelCacheTest.tile(KEY, 8, true);
        var raw = base.data().voxyTile.withVegetation(plants, null, true);
        var samples = PredictionSnowCover.withWeather(base.samples(), raw, plants, null);
        var data = PredictionVoxelData.forVoxy(raw);
        data.retainedSampleObjects = 1;
        return new PredictionTile(KEY, base.heights(), base.groundHeights(), samples, data, base.depthBound(), 0, 1, 8, 8);
    }

    /** The display biome predicts snow; the real warm biome's freeze pass decides there is none. */
    private static ClientTerrainSampler sampler(float temperature) {
        var freeze = new PlacedFeature(Holder.direct(new ConfiguredFeature<>(
                Feature.FREEZE_TOP_LAYER, NoneFeatureConfiguration.INSTANCE)), List.of());
        var generation = new BiomeGenerationSettings.PlainBuilder();
        generation.addFeature(GenerationStep.Decoration.TOP_LAYER_MODIFICATION, Holder.direct(freeze));
        var biome = new Biome.BiomeBuilder().hasPrecipitation(true).temperature(temperature).downfall(.5F)
                .specialEffects(new BiomeSpecialEffects.Builder().fogColor(0).waterColor(0).waterFogColor(0).skyColor(0).build())
                .mobSpawnSettings(MobSpawnSettings.EMPTY).generationSettings(generation.build()).build();
        var source = new FixedBiomeSource(Holder.direct(biome));
        var settings = lookup.lookupOrThrow(Registries.NOISE_SETTINGS).getOrThrow(NoiseGeneratorSettings.OVERWORLD);
        var generator = new NoiseBasedChunkGenerator(source, settings);
        var random = RandomState.create(settings.value(), lookup.lookupOrThrow(Registries.NOISE), 42);
        var preview = lookup.lookupOrThrow(Registries.BIOME).getOrThrow(Biomes.SNOWY_PLAINS);
        return new ClientTerrainSampler(42, PredictionDecorationQueryTest.PROFILE) {
            @Override public ClientColumnSample sampleSurface(int x, int z) { return PredictionVoxelFixtures.sample(64); }
            @Override public ClientColumnSample samplePreview(int x, int z, int step) { return PredictionVoxelFixtures.sample(64); }
            @Override int surfaceColorForLod(int x, int y, int z, boolean preview) { return 0xff669944; }
            @Override List<String> cacheBiomes() { return List.of("minecraft:snowy_plains"); }
            @Override Holder<Biome> cacheBiomeHolder(int index) { return preview; }
            @Override NoiseBasedChunkGenerator generatorContext() { return generator; }
            @Override RandomState randomStateContext() { return random; }
            @Override BiomeSource biomeSourceContext() { return source; }
            @Override RegistryAccess decorationAccess() { return RegistryAccess.EMPTY; }
        };
    }
}
