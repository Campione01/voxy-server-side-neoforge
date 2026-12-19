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
class PredictionStagedRejoinTest {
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
        var runs=new PredictionVoxyBoxes.Builder();
        runs.addRange(raw.boxes(),0,1);
        for (int i=0;i<5000;i++) {
            int y=i%2==0?-64:71;
            runs.add(i%512,y,i/512,i%512+1,y+3,i/512+1,leaves);
        }
        t.data().voxyTile = new Tile(key, raw.baseX(), raw.baseZ(), raw.span(), raw.axis(), raw.step(),
                raw.columns(), runs.build(), raw.terrainBytes(), complete, 1, null, true, 64, 5000, levels);
        return t;
    }

    @Test void emptyHorizonPublishesTerrainThenPreviewWithOneRestore() throws Exception {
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
            assertEquals(5000, raw.templateFeatures());
            assertEquals(64, raw.decorationStep());
            assertEquals(1L, ((java.util.concurrent.atomic.LongAdder)get(m, "voxelRestores")).sum());
            assertEquals(2L, ((java.util.concurrent.atomic.LongAdder)get(m, "publishedTileCount")).sum());
        }
    }

    @Test void noEarlyTerrainFromTruncatedPreviewOrWrongIdentity() throws Exception {
        byte[] identity=new byte[32];
        try (var disk=new PredictionDiskCache(directory,77);var lease=disk.lease(recordKey)) {
            assertTrue(disk.writeVoxelsLater(lease,preview(false),3,identity).get(5,TimeUnit.SECONDS));
            var observed=new ArrayList<PredictionVoxelCache.Data>();
            try (var ignored=PredictionVoxelCache.staged(key,observed::add)) {
                byte[] changed=identity.clone();
                changed[0]++;
                assertNull(disk.readVoxels(lease,key,3,changed));
                var bytes=PredictionCacheTestFiles.read(disk,recordKey);
                PredictionCacheTestFiles.write(disk,recordKey,Arrays.copyOf(bytes,bytes.length-2));
                assertNull(disk.readVoxels(lease,key,3,identity));
                assertTrue(observed.isEmpty());
            }
        }
    }

    @Test void firstPublicationKeepsCitiesAndDropsOnlyTheUnfinishedLayers() throws Exception {
        byte[] identity=new byte[32];
        var tile=preview(false);
        var seen=new ArrayList<PredictionVoxelCache.Data>();
        try (var disk=new PredictionDiskCache(directory,77);var lease=disk.lease(recordKey)) {
            assertTrue(disk.writeVoxelsLater(lease,tile,3,identity).get(5,TimeUnit.SECONDS));
            try (var ignored=PredictionVoxelCache.staged(key,seen::add)) {
                var full=disk.readVoxels(lease,key,3,identity);
                assertEquals(1,seen.size());
                var bare=seen.getFirst();
                assertEquals(1,bare.voxels().features().size());
                assertFalse(bare.voxels().surfaceComplete());
                assertFalse(bare.voxels().approximateDecorations());
                assertNull(bare.voxels().levels());
                assertNull(bare.cacheIdentity());
                assertNotSame(bare.samples(),full.samples());
                assertEquals(tile.data().voxyTile.features(),full.voxels().features());
                assertNotNull(full.cacheIdentity());
            }
            assertNotNull(disk.readVoxels(lease,key,3,identity));
            assertEquals(1,seen.size());
        }
    }

    @Test void visibleAncestorsGetFourthAndEighthSlotsBeforeTheBackgroundTail() throws Exception {
        var profile=new DimensionProfile(Level.OVERWORLD.location(),42L,-64,384,"noise","overworld",77);
        var sampler=new ClientTerrainSampler(42,profile);
        var keys=new ArrayList<PredictionTileKey>();
        for(int i=0;i<10;i++)keys.add(new PredictionTileKey(Level.OVERWORLD,i,0,0));
        keys.add(key);
        keys.add(new PredictionTileKey(Level.OVERWORLD,3,0,4));
        keys.add(new PredictionTileKey(Level.OVERWORLD,9,0,4));
        try (var disk=new PredictionDiskCache(directory,77)) {
            for(var k:keys)try(var lease=disk.lease(PredictionDiskCache.Key.voxels(k.tileX(),k.tileZ(),k.lod()))) {
                assertTrue(disk.writeVoxelsLater(lease,PredictionVoxelCacheTest.tile(k,8,false),3,new byte[32]).get(5,TimeUnit.SECONDS));
            }
        }
        try (var disk=new PredictionDiskCache(directory,77); var manager=new PredictionTileManager(Level.OVERWORLD,
                sampler,new PredictionMemoryBudget(1024L*PredictionMemoryBudget.MIB,0,()->Long.MAX_VALUE,System::nanoTime,1),disk)) {
            set(manager,"layout",VssLodLayout.of(16384,6,true,false));
            var bands=new HashMap<PredictionTileKey,Integer>();
            for(var k:keys)bands.put(k,PredictionWorkView.VISIBLE);
            bands.put(keys.getLast(),PredictionWorkView.BUFFER);
            set(manager,"viewBands",bands);
            ((Set<PredictionTileKey>)get(manager,"desiredKeys")).addAll(keys);
            disk.probeTerrain(keys.stream().map(k->PredictionDiskCache.Key.terrain(k.tileX(),k.tileZ(),k.lod())).toList());
            disk.flush();
            var pool=(java.util.concurrent.ThreadPoolExecutor)get(manager,"cacheExecutor");
            pool.setCorePoolSize(1);pool.setMaximumPoolSize(1);
            var release=new java.util.concurrent.CountDownLatch(1);
            var started=new java.util.concurrent.CountDownLatch(1);
            pool.execute(()->{started.countDown();try{release.await(10,TimeUnit.SECONDS);}
                catch(InterruptedException ex){Thread.currentThread().interrupt();}});
            try {
                assertTrue(started.await(5,TimeUnit.SECONDS));
                try {
                    var install=PredictionTileManager.class.getDeclaredMethod("queueRestores",List.class);
                    install.setAccessible(true);
                    install.invoke(manager,keys);
                } catch(NoSuchMethodException baseline) {
                    ((Deque<PredictionTileKey>)get(manager,"cacheCandidates")).addAll(keys);
                }
                var dispatch=PredictionTileManager.class.getDeclaredMethod("restoreCached",int.class,int.class);
                dispatch.setAccessible(true);
                for(int i=0;i<13 && manager.pendingCount()<8;i++)dispatch.invoke(manager,0,0);
                var expected=new HashSet<>(keys.subList(0,6));
                expected.addAll(keys.subList(10,12));
                assertEquals(expected,get(manager,"cachePending"));
            } finally { release.countDown(); }
        }
    }
}
