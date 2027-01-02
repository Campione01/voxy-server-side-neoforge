package dev.xantha.vss.client.prediction;

import static dev.xantha.vss.client.prediction.PredictionTeleportSchedulingTest.*;
import static org.junit.jupiter.api.Assertions.*;

import dev.xantha.vss.client.prediction.PredictionFarDecoration.*;
import dev.xantha.vss.client.prediction.PredictionTileManager.*;
import dev.xantha.vss.config.VSSClientConfig;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.TimeUnit;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Finished templates stay finished in the next session, unless their ground or the placement mode is another one. */
class PredictionTemplateRecordTest {
    private static final PredictionDecorationRange FULL = new PredictionDecorationRange(true, 8192, 8, 8);
    private final VSSClientConfig saved = VSSClientConfig.CONFIG;
    private final PredictionTileKey key = key(2, 0);
    private PredictionTileManager manager;
    @TempDir Path directory;

    @BeforeAll static void bootstrap() { PredictionCanopyTest.bootstrap(); }

    @AfterEach void restore() throws Exception {
        try { close(); }
        finally { VSSClientConfig.CONFIG = saved; }
    }

    private void close() throws Exception {
        try { if (manager != null) manager.close(); }
        finally {
            manager = null;
            PredictionCacheTestFiles.awaitBackgroundClose();
        }
    }

    private static final class Plain extends ClientTerrainSampler {
        Plain() { super(PredictionTeleportLoadingTest.PROFILE.seed(), PredictionTeleportLoadingTest.PROFILE); }
        @Override public ClientColumnSample sampleForLod(int x, int z, int step) { return PredictionVoxelFixtures.sample(64); }
        @Override public ClientColumnSample sampleSurface(int x, int z) { return sampleForLod(x, z, 1); }
        @Override public ClientColumnSample samplePreview(int x, int z, int step) { return sampleForLod(x, z, step); }
        @Override ClientColumnSample sampleDisplay(int x, int z) { return sampleForLod(x, z, 1); }
        @Override List<String> cacheBiomes() { return List.of("minecraft:taiga"); }
        @Override boolean supportsFarDecorations() { return true; }
        @Override boolean stagedSurface() { return false; }
        @Override boolean snowAt(int biome, BlockPos pos) { return pos.getY() >= 70; }
    }

    private static PredictionFarDecorations trees(ClientTerrainSampler sampler) throws Exception {
        var catalog = new PredictionFarDecoration(sampler, true, 8);
        var spans = new ArrayList<Span>();
        spans.add(new Span(0, 0, 0, 6, Blocks.SPRUCE_LOG.defaultBlockState()));
        for (int z = -2; z <= 2; z++) for (int x = -2; x <= 2; x++)
            spans.add(new Span(x, z, 6, 8, Blocks.SPRUCE_LEAVES.defaultBlockState()));
        var tree = new Template(spans, 8, true, Set.of());
        catalog.biomeRules.put(0, List.of(new Rule(123, 6, List.of(new Choice(null, 6, List.of(tree))), true)));
        var service = new PredictionFarDecorations(sampler);
        set(service, "models", catalog);
        return service;
    }

    /** @param preload radius of the near window in chunks; 0 leaves exact placement to the client (the mixed mode) */
    private void open(int preload) throws Exception {
        VSSClientConfig.CONFIG = new VSSClientConfig();
        VSSClientConfig.CONFIG.predictionDecorations = true;
        VSSClientConfig.CONFIG.predictionFarDecorations = true;
        var sampler = new Plain();
        manager = new PredictionTileManager(Level.OVERWORLD, sampler, new PredictionMemoryBudget(
                1024L*PredictionMemoryBudget.MIB, 0, () -> Long.MAX_VALUE, System::nanoTime, 1),
                new PredictionDiskCache(directory, 77), PredictionCpuBudget.fixed(1));
        set(manager, "farDecorations", trees(sampler));
        set(manager, "unifiedVoxy", true);
        set(manager, "nearPreload", preload == 0 ? PredictionNearPreload.OFF : new PredictionNearPreload(200, 200, preload));
        set(manager, "decorationRange", FULL);
        set(manager, "loadingDisplayProgress", new PredictionLoadingProgress(10, 9, 0, 0));
        set(manager, "surfaceDesired", Set.of(key));
        keys(manager, "desiredKeys").add(key);
        keys(manager, "voxyDetailTargets").add(key);
        assertEquals(preload > 0, invoke(manager, "templatesOnly"));
    }

    private static PredictionTile ground(PredictionTileKey key, int height) {
        int span = 64 << key.lod(), step = span/64;
        var samples = new ClientColumnSample[65*65];
        Arrays.fill(samples, PredictionVoxelFixtures.sample(height));
        var heights = new int[samples.length];
        Arrays.fill(heights, height);
        var column = new PredictionVoxySource.Column(List.of(new PredictionVoxySource.Run(-64, height-1,
                Blocks.STONE.defaultBlockState()), new PredictionVoxySource.Run(height-1, height,
                Blocks.GRASS_BLOCK.defaultBlockState())), "minecraft:taiga");
        var columns = new PredictionVoxySource.Column[64*64];
        Arrays.fill(columns, column);
        return new PredictionTile(key, heights, heights, samples, PredictionVoxelData.forVoxy(new PredictionVoxySource.Tile(
                key, key.tileX()*span, key.tileZ()*span, span, 64, step, columns, List.of(), 1024)),
                new PredictionDepthBound(-64, height), 0, 1, 64, step);
    }

    private PredictionTile build(boolean surface, boolean cacheOnly) throws Exception {
        long deadline = System.nanoTime()+TimeUnit.SECONDS.toNanos(20);
        var before = residents(manager).get(key);
        while (System.nanoTime() < deadline) {
            synchronized (manager) {
                if (manager.pendingCount() == 0) {
                    if (residents(manager).get(key) != before) break;
                    invoke(manager, "enqueue", key, 0, 0, surface, cacheOnly);
                }
            }
            Thread.sleep(2);
        }
        var tile = residents(manager).get(key);
        assertNotSame(before, tile, "nothing was published");
        assertEquals(0, manager.failedTileCount());
        ((PredictionDiskCache) get(manager, "diskCache")).flush();
        return tile;
    }

    private PredictionTile plant() throws Exception {
        residents(manager).put(key, ground(key, 64));
        var planted = build(true, false);
        assertTrue(planted.data().templatesOnly && planted.data().voxyTile.surfaceComplete());
        assertTrue(planted.data().voxyTile.templateFeatures() > 0);
        return planted;
    }

    private PredictionTile rejoin(int preload) throws Exception {
        close();
        open(preload);
        var disk = (PredictionDiskCache) get(manager, "diskCache");
        disk.probeTerrain(List.of(PredictionDiskCache.Key.terrain(key.tileX(), key.tileZ(), key.lod())));
        disk.flush();
        // Without a client the completion would start the next pass before the restored tile can be looked at.
        set(manager, "admissionBatch", true);
        return build(false, true);
    }

    private boolean plantsWait() throws Exception {
        synchronized (manager) { return (boolean) invoke(manager, "surfaceBuildReady", key); }
    }

    @Test void finishedTemplatesAreNotPlantedAgain() throws Exception {
        open(16);
        var planted = plant();
        var restored = rejoin(16);
        assertEquals(planted.data().voxyTile.features(), restored.data().voxyTile.features());
        assertTrue(restored.data().voxyTile.surfaceComplete() && restored.data().templatesOnly);
        assertTrue(keys(manager, "surfaceReady").contains(key));
        assertFalse(plantsWait());
        assertTrue(manager.surfaceDiagnostics().contains(",voxelRestores=1,restoresReplanted=0,"));
    }

    /** The plants of an edited chunk are left out for its real blocks. Voxy may turn out to have none, now or next time. */
    @ParameterizedTest @ValueSource(booleans = {false, true})
    void theGapOfAnEditedChunkIsPlantedInTheNextSession(boolean revokedBeforeTheSave) throws Exception {
        int span = 64 << key.lod(), chunkX = key.tileX()*span >> 4, chunkZ = key.tileZ()*span >> 4;
        open(16);
        var whole = plant().data().voxyTile;
        manager.invalidate(chunkX, chunkZ);
        keys(manager, "dirtyTiles").clear();
        var gap = plant();
        assertTrue(gap.data().voxyTile.templateFeatures() < whole.templateFeatures());
        if (revokedBeforeTheSave) {
            manager.revokeAuthoritative(chunkX, chunkZ);
            var disk = (PredictionDiskCache) get(manager, "diskCache");
            disk.invalidateChunks(it.unimi.dsi.fastutil.longs.LongSets.singleton(((long) chunkX << 32) | (chunkZ & 0xffffffffL)));
            disk.flush();
            invoke(manager, "persistVoxels", gap, ((java.util.concurrent.atomic.AtomicLong) get(manager, "meshRevision")).get(),
                    Objects.requireNonNullElse(((Map<?, ?>) get(manager, "captureEpochs")).get(key), 0L),
                    get(manager, "surfaceSettings"), invoke(manager, "voxelContentIdentity"));
            disk.flush();
        }
        var restored = rejoin(16);
        assertEquals(gap.data().voxyTile.features(), restored.data().voxyTile.features(), "it shows until then");
        assertTrue(plantsWait());
        set(manager, "admissionBatch", false);
        assertEquals(whole.features(), build(true, false).data().voxyTile.features());
        assertTrue(manager.surfaceDiagnostics().contains(",voxelRestores=1,restoresReplanted=1,"));
        assertTrue(rejoin(16).data().voxyTile.surfaceComplete());
        assertFalse(plantsWait());
    }

    @Test void anEditElsewhereLeavesTheTileFinished() throws Exception {
        open(16);
        manager.invalidate(1000, 1000);
        plant();
        assertTrue(rejoin(16).data().voxyTile.surfaceComplete());
        assertFalse(plantsWait());
    }

    @Test void aHalfPlantedTileIsPlantedAgain() throws Exception {
        open(16);
        var half = halfPlanted(64);
        residents(manager).put(key, half);
        invoke(manager, "persistVoxels", half, ((java.util.concurrent.atomic.AtomicLong) get(manager, "meshRevision")).get(),
                0L, get(manager, "surfaceSettings"), invoke(manager, "voxelContentIdentity"));
        var restored = rejoin(16);
        assertEquals(half.data().voxyTile.features(), restored.data().voxyTile.features());
        assertFalse(restored.data().voxyTile.surfaceComplete());
        assertFalse(keys(manager, "surfaceReady").contains(key));
        assertTrue(plantsWait());
        set(manager, "admissionBatch", false);
        var planted = build(true, false);
        assertTrue(planted.data().voxyTile.surfaceComplete());
        assertNotEquals(half.data().voxyTile.features(), planted.data().voxyTile.features());
    }

    /** The cache shows before the generator is there, and only a generator with templates turns their mode on. */
    @ParameterizedTest @ValueSource(booleans = {false, true})
    void templatesRestoredBeforeTheirModeAreFinishedInIt(boolean generator) throws Exception {
        open(16);
        plant();
        rejoin(0);
        assertFalse(keys(manager, "surfaceReady").contains(key));
        if (generator) {
            set(manager, "nearPreload", new PredictionNearPreload(200, 200, 16));
            set(manager, "generationReady", false);
            assertTrue(manager.enableGeneration(new Plain(), null));
        } else manager.setNearPreload(200, 200, 16);
        assertEquals(true, invoke(manager, "templatesOnly"));
        assertTrue(keys(manager, "surfaceReady").contains(key));
        assertFalse(plantsWait());
        manager.setNearPreload(0, 0, 0);
        assertTrue(plantsWait(), "the mixed mode still adds its exact plants");
    }

    @Test void theMixedModeStillAddsItsExactPlants() throws Exception {
        open(16);
        plant();
        var restored = rejoin(0);
        assertTrue(restored.data().templatesOnly);
        assertFalse(keys(manager, "surfaceReady").contains(key));
        assertTrue(plantsWait());
        set(manager, "admissionBatch", false);
        var mixed = build(true, false);
        assertFalse(mixed.data().templatesOnly, "only the exact pass publishes such a tile");
        assertTrue(mixed.data().voxyTile.surfaceComplete());
        assertTrue(keys(manager, "surfaceReady").contains(key));
    }

    @Test void plantsOfAnEarlierGroundArePlantedAgainInTheNextSession() throws Exception {
        open(16);
        plant();
        // The ground changes below the finished plants. This session keeps them as they are.
        var resident = residents(manager).get(key);
        var lower = ground(key, 60);
        synchronized (manager) {
            var moved = new PredictionTile(key, lower.heights(), lower.groundHeights(), lower.samples(),
                    lower.data(), resident.depthBound(), 0, 1, 64, 1);
            moved.data().voxyTile = moved.data().voxyTile.retainFeatures(resident.data().voxyTile);
            moved.data().templatesOnly = moved.data().completedTemplates = true;
            residents(manager).put(key, moved);
            keys(manager, "dirtyTiles").add(key);
        }
        var rebuilt = build(false, false);
        assertTrue(rebuilt.data().voxyTile.surfaceComplete() && rebuilt.data().templatesOnly);
        assertFalse(rebuilt.data().completedTemplates);
        assertNotEquals(PredictionVoxelFixtures.sample(60).surfaceY(), rebuilt.heights()[0], "the sampler's own ground");
        var restored = rejoin(16);
        assertArrayEquals(rebuilt.heights(), restored.heights());
        assertEquals(rebuilt.data().voxyTile.features(), restored.data().voxyTile.features(), "they show until then");
        assertFalse(restored.data().voxyTile.surfaceComplete());
        assertTrue(plantsWait());
        set(manager, "admissionBatch", false);
        var again = build(true, false);
        assertTrue(again.data().voxyTile.surfaceComplete() && again.data().completedTemplates);
        assertTrue(rejoin(16).data().voxyTile.surfaceComplete());
        assertFalse(plantsWait());
    }

    @Test void newGroundReplacesTheRecordOfTheFinishedTile() throws Exception {
        byte[] id = new byte[32];
        var diskKey = PredictionDiskCache.Key.voxels(key.tileX(), key.tileZ(), key.lod());
        try (var disk = new PredictionDiskCache(directory, 77); var lease = disk.lease(diskKey)) {
            for (int height : new int[]{64, 60}) {
                var tile = finished(height, false);
                tile.data().completedTemplates = height == 64;
                assertTrue(disk.writeVoxelsLater(lease, PredictionVoxelCache.persistable(tile, FULL), 3, id).get(10, TimeUnit.SECONDS));
                var read = disk.readVoxels(lease, key, 3, id);
                assertEquals(height, read.heights()[0]);
                assertEquals(height == 64, read.voxels().surfaceComplete());
            }
            // The record is a preview now, and other ground with plants of its own ranks no lower.
            var tile = halfPlanted(56);
            assertTrue(disk.writeVoxelsLater(lease, PredictionVoxelCache.persistable(tile, FULL), 3, id).get(10, TimeUnit.SECONDS));
            assertEquals(56, disk.readVoxels(lease, key, 3, id).heights()[0]);
        }
    }

    @Test void slicesUnderOlderPlantsWaitForACheckpointButFinishedPlantsDoNot() throws Exception {
        byte[] id = new byte[32];
        var diskKey = PredictionDiskCache.Key.voxels(key.tileX(), key.tileZ(), key.lod());
        var complete = PredictionVoxelFixtures.sample(64);
        var progress = new ClientColumnSample[66 * 66];
        java.util.Arrays.fill(progress, PredictionSurfaceRefinement.basic(complete));
        try (var disk = new PredictionDiskCache(directory, 77); var lease = disk.lease(diskKey)) {
            assertTrue(saveSlice(disk, lease, progress, true, id));
            progress[0] = complete;
            assertFalse(saveSlice(disk, lease, progress, true, id), "one column more is no checkpoint");
            assertTrue(saveSlice(disk, lease, progress, false, id), "the plants were finished on this ground");
            assertTrue(disk.readVoxels(lease, key, 3, id).voxels().surfaceComplete());
            progress[1] = complete;
            assertFalse(saveSlice(disk, lease, progress, true, id));
            java.util.Arrays.fill(progress, 0, 140, complete);
            assertTrue(saveSlice(disk, lease, progress, true, id), "a checkpoint still replaces the finished record");
            assertFalse(disk.readVoxels(lease, key, 3, id).voxels().surfaceComplete());
        }
    }

    private boolean saveSlice(PredictionDiskCache disk, PredictionDiskCache.Lease lease, ClientColumnSample[] progress,
                              boolean olderPlants, byte[] id) throws Exception {
        var tile = finished(64, false);
        tile.data().surfaceRefinement = progress.clone();
        tile.data().completedTemplates = !olderPlants;
        return disk.writeVoxelsLater(lease, PredictionVoxelCache.persistable(tile, FULL), 3, id).get(10, TimeUnit.SECONDS);
    }

    @Test void theEditedChunksAreOnlySearchedForATileThatWouldBeSavedAsFinished() {
        var asked = new java.util.concurrent.atomic.AtomicInteger();
        java.util.function.BooleanSupplier skipped = () -> { asked.incrementAndGet(); return true; };
        var older = finished(64, false);
        older.data().completedTemplates = false;
        for (var tile : List.of(ground(key, 64), older, halfPlanted(64), finished(64, true)))
            assertFalse(PredictionVoxelCache.persistable(tile, FULL, skipped).data().voxyTile.surfaceComplete());
        assertEquals(0, asked.get());
        assertFalse(PredictionVoxelCache.persistable(finished(64, false), FULL, skipped).data().voxyTile.surfaceComplete());
        assertEquals(1, asked.get());
    }

    @Test void templatesBesideExactPlantsStayAPreview() {
        var both = finished(64, true);
        assertFalse(PredictionVoxelCache.persistable(both, FULL).data().voxyTile.surfaceComplete());
        assertTrue(both.data().voxyTile.surfaceComplete(), "the resident tile is left alone");
        // A finished mixed placement stays finished in the mode that made it.
        both.data().templatesOnly = false;
        assertSame(both, PredictionVoxelCache.persistable(both, FULL));
        var restored = PredictionVoxelCache.Data.snapshot(both).restore(2, false);
        assertTrue(restored.data().voxyTile.surfaceComplete());
        assertFalse(restored.data().templatesOnly);
    }

    /** Read from a record beside the live tile: other ground, below plants that were finished on the old one. */
    @Test void templatesKeptOverARestoredGroundLoseTheirMark() throws Exception {
        var resident = finished(64, false);
        var kept = PredictionVoxelCache.Data.snapshot(ground(key, 60)).restore(2, false, resident);
        assertEquals(60, kept.heights()[0]);
        assertEquals(resident.data().voxyTile.features(), kept.data().voxyTile.features(), "they show until then");
        assertTrue(kept.data().voxyTile.surfaceComplete() && kept.data().templatesOnly);
        assertFalse(kept.data().completedTemplates);
        assertTrue(resident.data().completedTemplates);
        var read = roundTrip(kept, () -> false);
        assertEquals(kept.data().voxyTile.features(), read.voxels().features());
        assertFalse(read.completedTemplates() || read.voxels().surfaceComplete());
    }

    /** Wide finished templates without their coarse layers cannot be a preview. Only their ground is kept. */
    @Test void wideTemplatesAroundAnEditedChunkAreSavedAsTheirGround() throws Exception {
        var near = key(2, 0);
        var wide = finishedOn(key(2, 2), 64, false);
        assertEquals(4, wide.data().voxyTile.step());
        assertNull(wide.data().voxyTile.levels());
        assertTrue(roundTrip(wide, () -> false).completedTemplates());
        var around = roundTrip(wide, () -> true);
        assertFalse(around.completedTemplates() || around.voxels().surfaceComplete() || around.voxels().hasVegetation());
        assertArrayEquals(wide.data().voxyTile.columns(), around.voxels().columns());
        // With their layers, or on a grid that needs none, they show in the next session.
        var small = roundTrip(finishedOn(near, 64, false), () -> true);
        assertTrue(small.voxels().approximateDecorations() && small.voxels().hasVegetation());
        assertFalse(small.completedTemplates() || small.voxels().surfaceComplete());
    }

    /** Version 13 has no mark. Its finished templates may not pass for a mixed placement, and are one in their own mode. */
    @ParameterizedTest @ValueSource(ints = {0, 16})
    void finishedTemplatesWithoutAMarkStillGetTheirExactPlantsInTheMixedMode(int preload) throws Exception {
        open(16);
        plant();
        close();
        try (var disk = new PredictionDiskCache(directory, 77)) {
            var record = PredictionDiskCache.Key.voxels(key.tileX(), key.tileZ(), key.lod());
            byte[] raw;
            try (var input = new java.util.zip.InflaterInputStream(new java.io.ByteArrayInputStream(
                    PredictionCacheTestFiles.read(disk, record)))) { raw = input.readAllBytes(); }
            int marks = raw.length - 9; // Two empty layers follow it.
            assertEquals(1 << 1, raw[marks]);
            raw[marks] = 0;
            // V13 used planting revision 2, before the one-block snow revision in V114.
            var header = java.nio.ByteBuffer.wrap(raw);
            header.putInt(4, 13);
            int settingsOffset = 32 + Integer.BYTES; // Disk header, then voxel axis.
            int settings = header.getInt(settingsOffset);
            int plantingMask = 3 << 27;
            assertEquals(plantingMask, settings & plantingMask);
            header.putInt(settingsOffset, (settings & ~plantingMask) | (2 << 27));
            var bytes = new java.io.ByteArrayOutputStream();
            try (var output = new java.util.zip.DeflaterOutputStream(bytes)) { output.write(raw); }
            PredictionCacheTestFiles.write(disk, record, bytes.toByteArray());
        }
        var restored = rejoin(preload);
        assertTrue(restored.data().voxyTile.surfaceComplete() && restored.data().completedTemplates);
        assertEquals(preload == 0, plantsWait());
        if (preload != 0) return;
        set(manager, "admissionBatch", false);
        assertFalse(build(true, false).data().templatesOnly);
        // The mark is missing in the new record because the exact pass has run, so it does not run again.
        var mixed = rejoin(0);
        assertTrue(mixed.data().voxyTile.surfaceComplete());
        assertFalse(mixed.data().templatesOnly || mixed.data().completedTemplates);
        assertFalse(plantsWait());
    }

    /** A half planted tile of the template mode has no finished plants, whatever that mode is. */
    @Test void onlyPlantsThatWereFinishedReplaceAFinishedRecord() throws Exception {
        byte[] id = new byte[32];
        try (var disk = new PredictionDiskCache(directory, 77);
             var lease = disk.lease(PredictionDiskCache.Key.voxels(key.tileX(), key.tileZ(), key.lod()))) {
            assertTrue(write(disk, lease, finished(64, false), id));
            assertFalse(write(disk, lease, halfPlanted(60), id));
            assertTrue(disk.readVoxels(lease, key, 3, id).completedTemplates());
            var older = finished(60, false);
            older.data().completedTemplates = false;
            assertTrue(write(disk, lease, older, id));
            var read = disk.readVoxels(lease, key, 3, id);
            assertEquals(60, read.heights()[0]);
            assertFalse(read.completedTemplates() || read.voxels().surfaceComplete());
            // What counts now is the preview in the record, not the finished tile it was made from.
            assertTrue(write(disk, lease, halfPlanted(56), id));
            assertEquals(56, disk.readVoxels(lease, key, 3, id).heights()[0]);
        }
    }

    private static boolean write(PredictionDiskCache disk, PredictionDiskCache.Lease lease, PredictionTile tile, byte[] id)
            throws Exception {
        return disk.writeVoxelsLater(lease, PredictionVoxelCache.persistable(tile, FULL), 3, id).get(10, TimeUnit.SECONDS);
    }

    private PredictionVoxelCache.Data roundTrip(PredictionTile tile, java.util.function.BooleanSupplier plantsSkipped)
            throws Exception {
        var id = new byte[32];
        var at = tile.key();
        Path place = java.nio.file.Files.createTempDirectory(directory, "record");
        try (var disk = new PredictionDiskCache(place, 77);
             var lease = disk.lease(PredictionDiskCache.Key.voxels(at.tileX(), at.tileZ(), at.lod()))) {
            assertTrue(disk.writeVoxelsLater(lease, PredictionVoxelCache.persistable(tile, FULL, plantsSkipped), 3, id)
                    .get(10, TimeUnit.SECONDS));
            var read = disk.readVoxels(lease, at, 3, id, true);
            assertNotNull(read);
            return read;
        }
    }

    /** As the template mode publishes it before its last pass. */
    private PredictionTile halfPlanted(int height) {
        var tile = finished(height, false);
        tile.data().voxyTile = PredictionFarDecorations.asPreview(tile.data().voxyTile);
        tile.data().completedTemplates = false;
        return tile;
    }

    private PredictionTile finished(int height, boolean exact) { return finishedOn(key, height, exact); }

    private static PredictionTile finishedOn(PredictionTileKey key, int height, boolean exact) {
        var tile = ground(key, height);
        var raw = tile.data().voxyTile;
        var boxes = new ArrayList<>(List.of(new PredictionVoxySource.Box(4, height, 4, 8, height+20, 8,
                Blocks.OAK_LEAVES.defaultBlockState())));
        if (exact) boxes.add(new PredictionVoxySource.Box(20, height, 20, 21, height+1, 21, Blocks.POPPY.defaultBlockState()));
        tile.data().voxyTile = new PredictionVoxySource.Tile(key, raw.baseX(), raw.baseZ(), raw.span(), raw.axis(), raw.step(),
                raw.columns(), boxes, raw.terrainBytes(), true, 0, null, true, raw.step(), 1, null);
        tile.data().templatesOnly = true;
        tile.data().completedTemplates = !exact;
        return tile;
    }
}
