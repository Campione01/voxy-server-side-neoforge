package dev.xantha.vss.client.prediction;

import static dev.xantha.vss.client.prediction.PredictionPlanningTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

import dev.xantha.vss.client.prediction.PredictionTileManager.*;
import dev.xantha.vss.client.prediction.PredictionVoxySource.*;
import dev.xantha.vss.networking.payloads.WorldgenProfileS2CPayload.DimensionProfile;
import static org.mockito.Mockito.*;
import net.minecraft.core.BlockPos;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.TimeUnit;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

@SuppressWarnings("unchecked")
class PredictionLastViewPriorityTest {
    @BeforeAll static void bootstrap() { ClientTerrainSamplerTest.bootstrapMinecraft(); }
    @AfterEach void cleanup() throws Exception { PredictionCacheTestFiles.awaitBackgroundClose(); }
    @TempDir Path directory;
    private static final PredictionDecorationRange FULL = new PredictionDecorationRange(true, 8192, 0, 0);

    private static PredictionTileManager manager(ClientTerrainSampler sampler, PredictionDiskCache disk) throws Exception {
        var manager = new PredictionTileManager(Level.OVERWORLD, sampler,
                new PredictionMemoryBudget(512L * PredictionMemoryBudget.MIB, 0, () -> Long.MAX_VALUE, System::nanoTime, 1), disk);
        set(manager, "decorationRange", FULL);
        set(manager, "unifiedVoxy", true);
        return manager;
    }

    private final PredictionTileKey child = new PredictionTileKey(Level.OVERWORLD, -2, 2, 0);
    private final PredictionTileKey parent = new PredictionTileKey(Level.OVERWORLD, -1, 1, 1);

    private ClientTerrainSampler sampler() {
        return new ClientTerrainSampler(42L,
                new DimensionProfile(Level.OVERWORLD.location(), 42L, -64, 384, "noise", "overworld", 77));
    }

    private static PredictionDiskCache.Key key(PredictionTileKey tile) {
        return PredictionDiskCache.Key.voxels(tile.tileX(), tile.tileZ(), tile.lod());
    }

    private void seed(ClientTerrainSampler sampler, PredictionTileKey hint) throws Exception {
        var disk = new PredictionDiskCache(directory, 77);
        int settings = 3 | PredictionVoxelCache.SURFACE_PREVIEW_VERSION
                | PredictionVegetation.runtimeSettings(Level.OVERWORLD.location());
        for (var k : List.of(child, parent)) try (var lease = disk.lease(key(k))) {
            assertTrue(disk.writeVoxelsLater(lease, PredictionVoxelCacheTest.tile(k,64,false),
                    settings, PredictionVoxelCache.identity(sampler)).get(10,TimeUnit.SECONDS));
        }
        disk.rememberView(0,0,List.of(PredictionDiskCache.Key.terrain(hint.tileX(),hint.tileZ(),hint.lod())));
        disk.finishWrites();
    }

    private void start(PredictionTileManager m, PredictionDiskCache disk) throws Exception {
        set(m,"admissionBatch",true);
        set(m,"startupCacheState","timeout");
        var queue=PredictionTileManager.class.getDeclaredMethod("queueLastView",double.class,double.class);
        queue.setAccessible(true);
        queue.invoke(m,0.,0.);
        disk.flush();
    }

    private static void drain(PredictionTileManager m) throws Exception {
        var run=PredictionTileManager.class.getDeclaredMethod("restoreCached",int.class,int.class);
        run.setAccessible(true);
        var queue=(Deque<?>)get(m,"rejoinCandidates");
        long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(10);
        while ((!queue.isEmpty() || m.pendingCount()>0) && System.nanoTime()<deadline) {
            ((PredictionDispatch.Waits<?>)get(m,"waits")).nextTurn();
            run.invoke(m,0,0);
            Thread.sleep(2);
        }
        assertEquals(0,m.pendingCount());
        assertTrue(queue.isEmpty());
    }

    @Test void bookmarkedParentWaitsForUnlistedFineCoverage() throws Exception {
        var sampler=sampler();
        seed(sampler,parent);
        var disk=new PredictionDiskCache(directory,77);
        try (var m=manager(sampler,disk)) {
            start(m,disk);
            ((Set<PredictionTileKey>)get(m,"desiredKeys")).add(parent);
            ((Deque<PredictionTileKey>)get(m,"cacheCandidates")).add(parent);
            drain(m);
            var ready=(Map<PredictionTileKey,PredictionTile>)get(m,"ready");
            assertNotNull(ready.get(child),"recover the missing subdivision key");
            assertNotNull(ready.get(parent));
            assertTrue(ready.get(child).revision()<ready.get(parent).revision(),"fine coverage must publish first");
            assertTrue(ready.get(child).data().voxyTile.hasVegetation());
        }
    }

    @Test void temporaryOcclusionAndBusyKeyDoNotConsumeTheHint() throws Exception {
        var sampler=sampler();
        seed(sampler,child);
        var disk=new PredictionDiskCache(directory,77);
        try (var m=manager(sampler,disk)) {
            set(m,"scheduledOccluded",Set.of(child));
            start(m,disk);
            var pending=(Set<PredictionTileKey>)get(m,"pending");
            pending.add(child);
            var run=PredictionTileManager.class.getDeclaredMethod("restoreCached",int.class,int.class);
            run.setAccessible(true);
            run.invoke(m,0,0);
            pending.remove(child);
            drain(m);
            assertTrue(((Map<?,?>)get(m,"ready")).containsKey(child),"startup visibility discarded a saved child");
        }
    }

    @Test void partialCacheSurfacePersistsWithoutClaimingCompletion() throws Exception {
        var sampler=sampler();
        var disk=new PredictionDiskCache(directory,77);
        try (var m=manager(sampler,disk)) {
            set(m,"admissionBatch",true);
            var bare=PredictionVoxelCache.Data.snapshot(PredictionVoxelCacheTest.tile(child,64,false))
                    .terrainOnly().restore(0,false);
            ((Set<PredictionTileKey>)get(m,"desiredKeys")).add(child);
            ((Map<PredictionTileKey,PredictionTile>)get(m,"ready")).put(child,bare);
            set(m,"surfaceDesired",Set.of(child));
            var vegetation=mock(PredictionVegetation.class);
            var plants=PredictionVegetation.Tile.of(Map.of(new BlockPos(-127,76,129),
                    Blocks.SPRUCE_LEAVES.defaultBlockState()),-128,128,64,1,1);
            when(vegetation.restoreForRendering(anyInt(),anyInt(),anyInt(),anyInt(),anyBoolean(),any(),any()))
                    .thenReturn(new PredictionVegetation.CachedTile(plants,false));
            set(m,"vegetation",vegetation);
            var enqueue=PredictionTileManager.class.getDeclaredMethod("enqueue",PredictionTileKey.class,
                    int.class,int.class,boolean.class,boolean.class);
            enqueue.setAccessible(true);
            assertEquals("QUEUED",enqueue.invoke(m,child,0,0,true,true).toString());
            drain(m);
            disk.flush();
            var raw=m.readyTiles().iterator().next().data().voxyTile;
            assertTrue(raw.hasVegetation() && !raw.surfaceComplete());
            try (var lease=disk.lease(key(child))) {
                var record=disk.readVoxels(lease,child,(int)get(m,"surfaceSettings"),PredictionVoxelCache.identity(sampler));
                assertNotNull(record,"displayed partial features must reach V13");
                assertTrue(record.voxels().hasVegetation());
                assertFalse(record.voxels().surfaceComplete());
            }
        }
    }
}
