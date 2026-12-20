package dev.xantha.vss.client.prediction;

import static org.junit.jupiter.api.Assertions.*;

import dev.xantha.vss.client.prediction.PredictionDiskCache.Key;
import dev.xantha.vss.client.prediction.PredictionTileManager.PredictionTileKey;
import java.io.DataOutputStream;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.zip.DeflaterOutputStream;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

class PredictionWidePrefetchTest {
    @TempDir Path directory;
    @BeforeAll static void bootstrap() { ClientTerrainSamplerTest.bootstrapMinecraft(); }
    @AfterEach void cleanup() throws Exception { PredictionCacheTestFiles.awaitBackgroundClose(); }

    @Test void loginKeepsNearAndLargeLayeredRecordBeyondThreeByThree() throws Exception {
        try (var disk = new PredictionDiskCache(directory, 77, null, "00".repeat(32))) {
            var near = Key.voxels(0, 0, 0);
            var plain = Key.voxels(-2, 0, 3);
            var preview = Key.voxels(-2, 1, 3);
            record(disk, near, false, true, 4096);
            record(disk, plain, false, true, 4096);
            record(disk, preview, true, true, 15_199_938);
            disk.prime(0, 0);
            Map<?, ?> held = held(disk);
            assertTrue(held.containsKey(near));
            assertTrue(held.containsKey(preview), "a tiny bare neighbour must not displace a wide preview");
            assertFalse(held.containsKey(plain));
            assertEquals(PredictionDiskCache.TerrainHint.UNCHECKED, disk.cachedTerrainHint(terrain(preview)).voxelQuality());
            try (var lease = disk.lease(preview)) {
                var saved = disk.readVoxels(lease, tile(preview), 3, new byte[32]);
                assertNotNull(saved);
                assertEquals(1, PredictionVoxelCache.stage(saved.voxels()));
            }
            assertFalse(held.containsKey(preview));
        }
    }

    @Test void firstVisibleHolesReplaceOffscreenReserveByCoveragePerByte() throws Exception {
        try (var disk = new PredictionDiskCache(directory, 77)) {
            var hidden = Key.voxels(-2, 0, 3);
            var narrow = Key.voxels(5, 0, 3);
            var large = Key.voxels(5, 0, 4);
            var efficient = Key.voxels(6, 0, 4);
            var excluded = Key.voxels(7, 0, 4);
            record(disk, hidden, true, false, 4096);
            record(disk, narrow, true, false, 16384);
            record(disk, large, true, false, 49152);
            record(disk, efficient, true, false, 24576);
            record(disk, excluded, true, false, 4096);
            disk.prime(0, 0);
            Map<?, ?> held = held(disk);
            assertTrue(held.containsKey(hidden), "warmup must reach the outer ring before camera handoff");
            disk.sealReadAhead();
            disk.startupOrigin(0, 0);
            // Keep the regression runnable against the original one-argument probe API.
            var probe = PredictionDiskCache.class.getDeclaredMethod("probeTerrain", Collection.class, int.class);
            probe.invoke(disk, List.of(terrain(narrow), terrain(large), terrain(efficient), terrain(excluded)), 3);
            assertEquals(java.util.Set.of(efficient), held(disk).keySet());
            disk.invalidate(List.of(terrain(efficient)));
            assertTrue(held.isEmpty());
            disk.endReadAhead();
            disk.flush();
        }
    }

    private static Key terrain(Key key) { return Key.terrain(key.x(), key.z(), key.detail()); }
    private static PredictionTileKey tile(Key key) {
        return new PredictionTileKey(Level.OVERWORLD, key.x(), key.z(), key.detail());
    }

    private static Map<?, ?> held(PredictionDiskCache disk) throws Exception {
        disk.flush();
        PredictionCacheTestFiles.awaitBackgroundClose();
        var field = PredictionDiskCache.class.getDeclaredField("readAhead");
        field.setAccessible(true);
        return (Map<?, ?>) field.get(disk);
    }

    // Write the real V13 stream and pad the file after zlib EOF to model
    // compressed lengths independently of the fixture's small feature count.
    private static void record(PredictionDiskCache disk, Key key, boolean layered, boolean catalog, int length)
            throws Exception {
        var t = PredictionVoxelCacheTest.tile(tile(key), 8, false);
        if (layered) {
            var raw = t.data().voxyTile;
            var leaves = Blocks.SPRUCE_LEAVES.defaultBlockState();
            var eight = PredictionVoxyBoxes.of(List.of(new PredictionVoxySource.Box(8, 72, 0, 16, 80, 8, leaves)));
            var sixteen = PredictionVoxyBoxes.of(List.of(new PredictionVoxySource.Box(0, 64, 0, 16, 80, 16, leaves)));
            t.samples()[1] = PredictionVoxelFixtures.sample(80);
            var levels = new PredictionFarProjection.Levels(eight, sixteen, 64, 80,
                    new PredictionPreviewGround.Surface(raw, t.samples()));
            t.data().voxyTile = new PredictionVoxySource.Tile(t.key(), raw.baseX(), raw.baseZ(), raw.span(),
                    raw.axis(), raw.step(), raw.columns(), raw.features(), raw.terrainBytes(),
                    false, 1, null, true, raw.step(), 1, levels);
        }
        Path file = disk.file(key);
        Files.createDirectories(file.getParent());
        try (var out = new DataOutputStream(new DeflaterOutputStream(Files.newOutputStream(file)))) {
            out.writeInt(0x56535044);
            out.writeInt(13);
            out.writeLong(77);
            out.writeInt(4);
            out.writeInt(key.x());
            out.writeInt(key.z());
            out.writeInt(key.detail());
            PredictionVoxelCache.write(out, PredictionVoxelCache.Data.snapshot(t), 3, new byte[32],
                    catalog ? new byte[32] : null, disk);
        }
        try (var padded = new RandomAccessFile(file.toFile(), "rw")) {
            assertTrue(padded.length() <= length);
            padded.setLength(length);
        }
    }
}
