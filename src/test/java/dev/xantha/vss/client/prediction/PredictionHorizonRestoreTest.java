package dev.xantha.vss.client.prediction;

import static dev.xantha.vss.client.prediction.PredictionPlanningTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

import dev.xantha.vss.client.prediction.PredictionTileManager.*;
import dev.xantha.vss.client.prediction.PredictionVoxySource.*;
import dev.xantha.vss.networking.payloads.WorldgenProfileS2CPayload.DimensionProfile;
import java.io.*;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.TimeUnit;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

@SuppressWarnings("unchecked")
class PredictionHorizonRestoreTest {
    @BeforeAll static void bootstrap() { ClientTerrainSamplerTest.bootstrapMinecraft(); }
    @AfterEach void cleanup() throws Exception { PredictionCacheTestFiles.awaitBackgroundClose(); }
    @TempDir Path directory;
    private final PredictionTileKey key = new PredictionTileKey(Level.OVERWORLD, 4, 0, 3);
    private final PredictionDiskCache.Key recordKey = PredictionDiskCache.Key.voxels(4, 0, 3);
    private final PredictionDecorationRange full = new PredictionDecorationRange(true, 8192, 0, 0);

    private PredictionTile preview(boolean complete) {
        var t = PredictionVoxelCacheTest.tile(key, 8, false);
        var raw = t.data().voxyTile;
        var leaves = Blocks.SPRUCE_LEAVES.defaultBlockState();
        var eight = PredictionVoxyBoxes.of(List.of(new Box(8, 72, 0, 16, 80, 8, leaves)));
        var sixteen = PredictionVoxyBoxes.of(List.of(new Box(0, 64, 0, 16, 80, 16, leaves)));
        t.samples()[1] = PredictionVoxelFixtures.sample(80);
        var levels = new PredictionFarProjection.Levels(eight, sixteen, 64, 80,
                new PredictionPreviewGround.Surface(raw, t.samples()));
        t.data().voxyTile = new Tile(key, raw.baseX(), raw.baseZ(), raw.span(), raw.axis(), raw.step(),
                raw.columns(), raw.features(), raw.terrainBytes(), complete, 1, null, true, 64, 1, levels);
        return t;
    }

    @Test void plantingRevisionRejectsOldPreviewLayersBeforeHandoffOnly() throws Exception {
        int planting = 3 << 27;
        int settings = 3 | PredictionVoxelCache.SURFACE_PREVIEW_VERSION
                | PredictionVegetation.runtimeSettings(Level.OVERWORLD.location());
        int header = settings | PredictionVoxelCache.SPLIT_SAMPLE_FLAGS;
        assertEquals(0, settings & ((3 << 27) | PredictionVoxelCache.SPLIT_SAMPLE_FLAGS));
        var id = new byte[32];
        try (var disk = new PredictionDiskCache(directory, 77)) {
            var bare = PredictionVoxelCache.Data.snapshot(preview(false)).terrainOnly();
            var exact = PredictionVoxelCache.Data.snapshot(PredictionVoxelCacheTest.tile(key, 8, true));
            for (var data : List.of(PredictionVoxelCache.Data.snapshot(preview(false)),
                    PredictionVoxelCache.Data.snapshot(preview(true)), bare, exact)) {
                var bytes = new ByteArrayOutputStream();
                PredictionVoxelCache.write(new DataOutputStream(bytes), data, settings, id, null, disk);
                var current = bytes.toByteArray();
                var legacy = current.clone();
                // V13 starts with axis and settings. Only the planting revision differs.
                java.nio.ByteBuffer.wrap(legacy).putInt(4, header);
                if (data.voxels().approximateDecorations()) {
                    for (int revision : new int[]{0, 1, 2}) {
                        java.nio.ByteBuffer.wrap(legacy).putInt(4, header | (revision << 27));
                        try (var stage = PredictionVoxelCache.staged(key, ignored -> fail("published stale terrain"))) {
                            var rejected = assertThrows(IOException.class, () -> decode(legacy, settings, id, disk));
                            assertEquals("voxel settings changed", rejected.getMessage());
                        }
                    }
                    assertEquals(header | planting, java.nio.ByteBuffer.wrap(current).getInt(4));
                } else {
                    assertArrayEquals(current, legacy, "terrain and exact placements do not set planting bits");
                }
                var restored = decode(current, settings, id, disk);
                assertEquals(PredictionVoxelCache.stage(data.voxels()), PredictionVoxelCache.stage(restored.voxels()));
                assertEquals(data.voxels().features(), restored.voxels().features());
                assertArrayEquals(PredictionVoxelCache.contentIdentity(data, 0, new byte[32], null, disk),
                        restored.cacheIdentity());
            }
        }
    }

    private byte[] record(PredictionTile tile, PredictionDiskCache disk, boolean legacy) throws Exception {
        var bytes = new ByteArrayOutputStream();
        PredictionVoxelCache.write(new DataOutputStream(bytes), PredictionVoxelCache.Data.snapshot(tile),
                3, new byte[32], null, disk);
        var buffer = java.nio.ByteBuffer.wrap(bytes.toByteArray());
        assertNotEquals(0, buffer.getInt(4) & (1 << 29));
        if (legacy) buffer.putInt(4, buffer.getInt(4) & ~(1 << 29));
        return buffer.array();
    }

    private static ClientColumnSample flagged(ClientColumnSample s, int flags) {
        return new ClientColumnSample(s.surfaceY(),s.fluidY(),s.biomeIndex(),s.topBlockIndex(),
                s.structureIndex(),s.treeKind(),s.treeDensity(),s.treeHeight(),s.fluid(),s.flags() | flags,
                s.groundFeatureKind(),s.underBlockIndex(),s.deepBlockIndex(),s.surfaceBottom(),s.lowerTop(),
                s.lowerBottom(),s.spanFloor(),s.volume());
    }

    @Test void oldWeatherDowngradesOnlyPlacementAndNeverPublishesTheOldPreview() throws Exception {
        try (var disk = new PredictionDiskCache(directory,77);
             var stage = PredictionVoxelCache.staged(key, ignored -> fail("unvalidated early handoff"))) {
            for (var tile : List.of(preview(true), PredictionVoxelCacheTest.tile(key,8,true))) {
                var original = tile.samples()[0];
                tile.samples()[0] = flagged(original, (1 << 17) | (1 << 21));
                var restored = decode(record(tile,disk,true),3,new byte[32],disk);
                assertEquals(original,restored.samples()[0]);
                assertArrayEquals(tile.heights(),restored.heights());
                assertArrayEquals(tile.data().voxyTile.columns(),restored.voxels().columns());
                assertEquals(0,PredictionVoxelCache.stage(restored.voxels()));
                assertEquals(tile.data().voxyTile.features().subList(0,1),restored.voxels().features());
                assertNull(restored.voxels().levels());
                assertNull(restored.cacheIdentity());
            }
            var bytes = record(preview(false),disk,true);
            java.nio.ByteBuffer.wrap(bytes).putInt(4,3 | (2 << 27));
            assertEquals(0,PredictionVoxelCache.stage(decode(bytes,3,new byte[32],disk).voxels()));
            assertThrows(IOException.class,()->decode(bytes,4,new byte[32],disk));
            var other = new byte[32]; other[0]=1;
            assertThrows(IOException.class,()->decode(bytes,3,other,disk));
        }
    }

    @Test void oldProfileAndWeatherCollisionRejectsBodyOrHaloBeforeHandoff() throws Exception {
        try (var disk = new PredictionDiskCache(directory,77);
             var stage = PredictionVoxelCache.staged(key, ignored -> fail("ambiguous early handoff"))) {
            for (boolean halo:new boolean[]{false,true}) for(int step:new int[]{1,2,4}) {
                var tile = preview(false);
                var grid = tile.samples();
                if (halo) {
                    grid = new ClientColumnSample[100];
                    Arrays.fill(grid,tile.samples()[0]);
                    tile.data().surfaceRefinement=grid;
                }
                grid[0] = flagged(PredictionExteriorColumns.withProfile(grid[0],null,32,step),1 << 17);
                var bytes = record(tile,disk,true);
                var failure = assertThrows(IOException.class,()->decode(bytes,3,new byte[32],disk));
                assertEquals("voxel settings changed",failure.getMessage());
            }
        }
    }

    @Test void compatibleOldColumnsAndNewSplitFlagsPreserveTheWholeTile() throws Exception {
        try (var disk = new PredictionDiskCache(directory,77)) {
            for (boolean legacy:new boolean[]{true,false}) {
                var tile = preview(true);
                var profile = PredictionExteriorColumns.withProfile(tile.samples()[0],null,32,2);
                tile.samples()[0]=legacy ? profile : flagged(profile,(1 << 17) | (1 << 15));
                var restored=decode(record(tile,disk,legacy),3,new byte[32],disk);
                assertEquals(2,PredictionExteriorColumns.spacing(restored.samples()[0]));
                assertEquals(tile.samples()[0].flags(),restored.samples()[0].flags());
                assertEquals(2,PredictionVoxelCache.stage(restored.voxels()));
                assertEquals(tile.data().voxyTile.features(),restored.voxels().features());
                // Read as finished templates, but identified by the bytes of the record, which has no mark for them.
                assertTrue(restored.completedTemplates());
                assertArrayEquals(PredictionVoxelCache.contentIdentity(PredictionVoxelCache.Data.snapshot(tile),
                        0,new byte[32],null,disk), restored.cacheIdentity());
            }
        }
    }

    private PredictionVoxelCache.Data decode(byte[] bytes, int settings, byte[] id,
                                              PredictionDiskCache disk) throws IOException {
        try (var input = new DataInputStream(new ByteArrayInputStream(bytes))) {
            return PredictionVoxelCache.read(input, key, settings, id, null, disk, 13);
        }
    }

    @Test void rejoinPublishesLayeredHorizonWithoutSampling() throws Exception {
        var profile = new DimensionProfile(Level.OVERWORLD.location(), 42L, -64, 384, "noise", "overworld", 77);
        var sampler = new ClientTerrainSampler(42L, profile) {
            @Override boolean supportsFarDecorations() { return true; }
            @Override public ClientColumnSample samplePreview(int x, int z, int step) {
                throw new AssertionError("cache-only rejoin must not sample");
            }
        };
        int settings = 3 | PredictionVoxelCache.SURFACE_PREVIEW_VERSION | PredictionVegetation.runtimeSettings(profile.dimension());
        var identity = PredictionVoxelCache.identity(sampler);
        var original = preview(false);
        try (var disk = new PredictionDiskCache(directory, 77); var lease = disk.lease(recordKey)) {
            var saved = PredictionVoxelCache.persistable(original, full);
            assertTrue(disk.writeVoxelsLater(lease, saved, settings, identity).get(5, TimeUnit.SECONDS));
        }
        try (var disk = new PredictionDiskCache(directory, 77); var m = new PredictionTileManager(Level.OVERWORLD,
                sampler, new PredictionMemoryBudget(512L * PredictionMemoryBudget.MIB, 0, () -> Long.MAX_VALUE, System::nanoTime, 1), disk)) {
            set(m, "unifiedVoxy", true);
            set(m, "decorationRange", full);
            for (var name : List.of("desiredKeys", "terrainLeaves")) ((Set<PredictionTileKey>)get(m, name)).add(key);
            set(m, "terrainTargets", Map.of(key, 8));
            set(m, "ordinaryTargets", Map.of(key, 8));
            disk.probeTerrain(List.of(PredictionDiskCache.Key.terrain(4, 0, 3)));
            disk.flush();
            var enqueue = PredictionTileManager.class.getDeclaredMethod("enqueue", PredictionTileKey.class,
                    int.class, int.class, boolean.class, boolean.class);
            enqueue.setAccessible(true);
            assertEquals("QUEUED", enqueue.invoke(m, key, 0, 0, false, true).toString());
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (m.pendingCount() > 0 && System.nanoTime() < until) Thread.sleep(5);
            assertEquals(0, m.pendingCount());
            var raw = m.readyTiles().iterator().next().data().voxyTile;
            assertTrue(raw.approximateDecorations());
            assertFalse(raw.surfaceComplete());
            assertFalse(((Set<?>)get(m, "surfaceReady")).contains(key));
            assertEquals(original.data().voxyTile.features(), raw.features());
            assertEquals(original.data().voxyTile.levels(), raw.levels());
            assertEquals(1, raw.templateFeatures());
            assertEquals(64, raw.decorationStep());
            assertEquals(1L, ((java.util.concurrent.atomic.LongAdder)m.metrics.voxelRestores).sum());
        }
    }

    @Test void stagesAdvanceWithoutReplacingExactOrSavingClippedTrees() throws Exception {
        var first = preview(false);
        var mixed = preview(true);
        var clipped = PredictionVoxelCache.persistable(mixed, new PredictionDecorationRange(true, 2100, 0, 0));
        assertFalse(clipped.data().voxyTile.hasVegetation());
        assertFalse(clipped.data().voxyTile.surfaceComplete());
        // Only the structure box: a preview never upgrades exact plants, even partial ones.
        var bare = PredictionVoxelCache.Data.snapshot(PredictionVoxelCacheTest.tile(key, 8, false)).terrainOnly().restore(1, false);
        var exact = PredictionVoxelCacheTest.tile(key, 8, true);
        assertTrue(new PredictionDiskCache.TerrainHint(8, PredictionVoxelCache.quality(first)).sameAxisUpgrade(bare));
        assertFalse(new PredictionDiskCache.TerrainHint(8, PredictionVoxelCache.quality(mixed)).sameAxisUpgrade(exact));
        var id = new byte[32];
        try (var disk = new PredictionDiskCache(directory, 77); var lease = disk.lease(recordKey)) {
            for (var tile : List.of(bare, first, mixed))
                assertTrue(disk.writeVoxelsLater(lease, tile, 3, id).get(5, TimeUnit.SECONDS));
            var saved = disk.readVoxels(lease, key, 3, id);
            assertTrue(saved.voxels().approximateDecorations());
            assertTrue(saved.voxels().surfaceComplete());
            assertFalse(saved.restore(2, false, exact).data().voxyTile.approximateDecorations());
            assertTrue(disk.writeVoxelsLater(lease, exact, 3, id).get(5, TimeUnit.SECONDS));
            assertFalse(disk.writeVoxelsLater(lease, mixed, 3, id).join());
            id[0]++;
            assertNull(disk.readVoxels(lease, key, 3, id));
        }
    }

    @Test void oldVersionIsAnIdentityMissAndAbsentReadsAreNotTileCounts() throws Exception {
        try (var disk = new PredictionDiskCache(directory, 77); var lease = disk.lease(recordKey)) {
            disk.startupOrigin(0, 0);
            byte[] id = new byte[32];
            assertNull(disk.readVoxels(lease, key, 3, id));
            assertNull(disk.readVoxels(lease, key, 3, id));
            assertTrue(disk.startupSummary().contains("absentByRing[voxel4/terrain4/other]=[0, 0, 0, 2, 0, 0, 0, 0, 0]"));
            assertTrue(disk.writeVoxelsLater(lease, preview(true), 3, id).get(5, TimeUnit.SECONDS));
            disk.flush();
            byte[] raw;
            try (var input = new java.util.zip.InflaterInputStream(new ByteArrayInputStream(
                    PredictionCacheTestFiles.read(disk, recordKey)))) { raw = input.readAllBytes(); }
            java.nio.ByteBuffer.wrap(raw).putInt(4, 12);
            var bytes = new ByteArrayOutputStream();
            try (var output = new java.util.zip.DeflaterOutputStream(bytes)) { output.write(raw); }
            PredictionCacheTestFiles.write(disk, recordKey, bytes.toByteArray());
            assertNull(disk.readVoxels(lease, key, 3, id));
            assertTrue(disk.startupSummary().contains("errors=0"));
        }
    }
}
