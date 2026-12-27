package dev.xantha.vss.client.prediction;

import static org.junit.jupiter.api.Assertions.*;
import dev.xantha.vss.api.VoxelColumnData;
import dev.xantha.vss.common.PositionUtil;
import dev.xantha.vss.config.VSSClientConfig;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.world.level.Level;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

class PredictionCaptureHandoffTest {
    @TempDir Path directory;
    private int distance;
    @BeforeAll static void bootstrap() { ClientTerrainSamplerTest.bootstrapMinecraft(); }
    @BeforeEach void configure() { distance=VSSClientConfig.CONFIG.predictionDistanceBlocks; VSSClientConfig.CONFIG.predictionDistanceBlocks=4096; }
    @AfterEach void restore() throws Exception { VSSClientConfig.CONFIG.predictionDistanceBlocks=distance; PredictionCacheTestFiles.awaitBackgroundClose(); }


    @Test void staleChildProofRequiresOneTerrainRepairBeforeDecorating() throws Exception {
        try (var manager = manager(source(), null)) {
            var key = key(0, 0, 2);
            var children = PredictionParentLodTest.children(key);
            manager.ready.putAll(children);
            var parent = PredictionParentLodTest.tile(key, 10, 64);
            var input = PredictionParentLod.capture(key, 8, manager.layout(), children, Set.of(), Map.of());
            parent.data().parentLod = PredictionParentLod.reduce(input).proof();
            manager.ready.put(key, parent);
            assertFalse(manager.requireFreshParent(key));
            var child = input.sources()[0].key();
            manager.ready.put(child, PredictionParentLodTest.tile(child, 42, 70));
            assertTrue(manager.requireFreshParent(key));
            assertTrue(manager.dirtyTiles.contains(key));
            assertFalse(manager.urgentDirty(key));
            assertTrue(manager.terrainBuildNeeded(key));
            assertFalse(manager.surfaceBuildReady(key));
            long epoch = manager.captureEpochs.get(key);
            assertTrue(manager.requireFreshParent(key));
            assertEquals(epoch, manager.captureEpochs.get(key).longValue());
            assertSame(parent, manager.ready.get(key));
        }
    }

    @Test void repeatedMaskedSnapshotReleasesBarrierWithoutRebuildingSameGround() throws Exception {
        try (var manager = manager(source(), null)) {
            var key = key(0, 0, 0);
            manager.awaitExactColumns(new long[]{pack(1,1)}, new long[]{1});
            assertTrue(manager.captureExactColumn(1,1,data(1)));
            awaitIdle(manager);
            manager.ready.put(key, PredictionVoxelFixtures.tile(0,0,0,manager.layout()));
            Set<PredictionTileManager.PredictionTileKey> surfaceReady = field(manager, "surfaceReady");
            surfaceReady.add(key);
            manager.awaitExactColumns(new long[]{pack(1,1)}, new long[]{2});
            assertTrue(manager.requiresExactCapture(1,1));
            assertTrue(manager.captureExactColumn(1,1,data(2)));
            awaitIdle(manager);
            assertFalse(manager.requiresExactCapture(1,1));
            assertFalse(manager.dirtyTiles.contains(key));
            assertTrue(surfaceReady.contains(key));
            manager.revokeAuthoritative(1,1);
            manager.awaitExactColumns(new long[]{pack(1,1)}, new long[]{3});
            assertTrue(manager.captureExactColumn(1,1,data(3)));
            awaitIdle(manager);
            assertTrue(manager.dirtyTiles.contains(key));
            assertFalse(surfaceReady.contains(key));
        }
    }

    @Test void retiredEditReleasesPendingMaskAndDoesNotInvalidateTwice() throws Exception {
        try (var manager = manager(source(), null)) {
            var key = key(0, 0, 0);
            manager.ready.put(key, PredictionVoxelFixtures.tile(0,0,0,manager.layout()));
            long[] column = {pack(1,1)};
            manager.awaitExactColumns(column, new long[]{7});
            Set<Long> masks = field(manager, "pendingExclusions");
            assertTrue(masks.contains(column[0]));
            manager.retireExactColumns(column);
            assertTrue(masks.isEmpty());
            assertTrue(manager.dirtyTiles.contains(key));
            long epoch = manager.captureEpochs.get(key);
            manager.retireExactColumns(column);
            assertEquals(epoch, manager.captureEpochs.get(key).longValue());
        }
    }

    @Test void residentFootprintIncludesBothBordersAndNegativeCoordinates() {
        var key = key(-1, -1, 4);
        assertTrue(PredictionTileManager.captureTouchesResident(key, 16, -65, -1));
        assertTrue(PredictionTileManager.captureTouchesResident(key, 16, 0, -1));
        assertFalse(PredictionTileManager.captureTouchesResident(key, 16, -66, -1));
        assertFalse(PredictionTileManager.captureTouchesResident(key, 16, -1, 1));
        assertTrue(PredictionTileManager.captureTouchesResident(key, 64, -1, 3));
    }

    @Test void backgroundCaptureCoalescesWithoutStarvingOrdinaryWork() {
        var key = key(0, 0, 3);
        var refresh = new PredictionCaptureRefresh();
        for (long t = 0; t < 1_000_000_000L; t += 100_000_000L) {
            refresh.changed(key, t, false, true);
            assertTrue(refresh.defer(key, t));
        }
        assertFalse(refresh.defer(key, 1_000_000_000L));
        refresh.changed(key, 1_010_000_000L, false, false);
        assertFalse(refresh.defer(key, 1_010_000_000L));
    }

    @Test void noticePreservesResidentTerrainAndPlantsAndBlocksEveryBuildLaneUntilCommit() throws Exception {
        var source=source();
        try (var manager=manager(source,null)) {
            var key=key(0,0,0);
            Set<PredictionTileManager.PredictionTileKey> desired=field(manager,"desiredKeys"); desired.add(key);
            var resident=PredictionVoxelFixtures.tile(0,0,0,manager.layout());
            Map<PredictionTileManager.PredictionTileKey,PredictionTileManager.PredictionTile> ready=field(manager,"ready");ready.put(key,resident);
            Set<PredictionTileManager.PredictionTileKey> surfaces=field(manager,"surfaceReady"); surfaces.add(key);
            Set<PredictionTileManager.PredictionTileKey> dirty=field(manager,"dirtyTiles");
            manager.awaitExactColumns(new long[]{pack(0,0)},new long[]{20});
            assertSame(resident,manager.readyTiles().iterator().next());
            assertTrue(surfaces.contains(key),"waiting must not remove completed vegetation");
            assertFalse(dirty.contains(key),"notice alone must not schedule a replacement");
            enqueue(manager,key,false,false); enqueue(manager,key,true,false); enqueue(manager,key,false,true);
            assertEquals(0,manager.pendingCount(),"all lanes use the same input barrier");
            assertFalse(current(manager,key));
            assertTrue(manager.captureExactColumn(0,0,data(20)));
            awaitIdle(manager);
            assertFalse(manager.requiresExactCapture(0,0));
            assertTrue(dirty.contains(key),"new data commits before rebuild becomes eligible");
            assertSame(resident,manager.readyTiles().iterator().next(),"old geometry survives until a replacement publishes");
        }
    }

    @Test void overlappingDirtyColumnsCoalesceAndDoNotBlockUnrelatedWorkOrFutureKeys() throws Exception {
        try (var manager=manager(source(),null)) {
            var key=key(0,0,0);var unrelated=key(1000,1000,0);
            Set<PredictionTileManager.PredictionTileKey> desired=field(manager,"desiredKeys"); desired.addAll(Set.of(key,unrelated));
            manager.awaitExactColumns(new long[]{pack(0,0),pack(1,0)},new long[]{10,11});
            assertFalse(current(manager,key),"a newly requested tile must also wait, even without a previous resident");
            assertTrue(current(manager,unrelated));
            assertTrue(manager.captureExactColumn(0,0,data(10))); awaitIdle(manager);
            assertFalse(current(manager,key),"the overlapping dependency is still in transit");
            assertTrue(manager.captureExactColumn(1,0,data(11))); awaitIdle(manager);
            assertTrue(current(manager,key));
        }
    }

    @Test void newerNoticeDuringCaptureIoCannotReleaseWaitOrPublishOldSamples() throws Exception {
        try (var disk=new PredictionDiskCache(directory,77);var manager=manager(source(),disk)) {
            PredictionCapturedTerrain terrain=field(manager,"capturedTerrain");
            var leaf=new PredictionDiskCache.Key(3,0,0,0);
            Map<PredictionDiskCache.Key,Boolean> regions=field(terrain,"regions");regions.put(leaf,true);
            var entered=new CountDownLatch(1);
            var release=new CompletableFuture<PredictionCapturedTerrain.Node>() {
                @Override public PredictionCapturedTerrain.Node join() { entered.countDown(); return super.join(); }
            };
            Map<PredictionDiskCache.Key,CompletableFuture<PredictionCapturedTerrain.Node>> decoding=field(terrain,"decoding");decoding.put(leaf,release);
            manager.awaitExactColumns(new long[]{pack(0,0)},new long[]{10});
            assertTrue(manager.captureExactColumn(0,0,data(10)));
            try {
                assertTrue(entered.await(5,TimeUnit.SECONDS),"capture has passed extraction and entered IO");
                manager.awaitExactColumns(new long[]{pack(0,0)},new long[]{11});
            } finally { release.complete(null); }
            awaitIdle(manager);
            assertTrue(manager.requiresExactCapture(0,0));
            VssLodSampleCache samples=field(manager,"sampleCache");assertEquals(0,samples.size());
            assertFalse(manager.captureExactColumn(0,0,data(10)),"an old response cannot satisfy the new watermark");
            assertFalse(manager.captureLocalColumn(0,0,data(Long.MAX_VALUE),true),"client clocks cannot settle server watermarks");
            assertTrue(manager.captureExactColumn(0,0,data(11)));awaitIdle(manager);
            assertFalse(manager.requiresExactCapture(0,0));assertEquals(256,samples.size());
        }
    }

    @Test void fullQueueReportsDirtyCaptureBackpressureAndCanRetryWithoutLosingTheWait() throws Exception {
        Map<Object,Object> managers=stateMap();Object previous=managers.get(Level.OVERWORLD);
        try (var manager=manager(source(),null)) {
            managers.put(Level.OVERWORLD,manager);
            Set<Long> pending=field(manager,"pendingCaptures");
            for(int i=0;i<32;i++)pending.add(pack(i+10,0));
            manager.awaitExactColumns(new long[]{pack(0,0)},new long[]{10});
            assertFalse(ClientPredictionState.onExactColumn(Level.OVERWORLD,0,0,data(10)),"network processor must retry a rejected dirty snapshot");
            assertTrue(manager.requiresExactCapture(0,0));
            pending.clear();
            assertTrue(manager.captureExactColumn(0,0,data(10)));awaitIdle(manager);
            assertFalse(manager.requiresExactCapture(0,0));
        } finally { if(previous==null)managers.remove(Level.OVERWORLD);else managers.put(Level.OVERWORLD,previous); }
    }

    @Test void failedExtractionRetainsBoundedSnapshotAndRetriesWhileOtherCapturesProgress() throws Exception {
        var failures=new AtomicInteger(1);
        var source=new ClientTerrainSampler(42,PredictionDecorationQueryTest.PROFILE) {
            @Override public ClientColumnSample samplePreview(int x,int z,int step) {
                if(x==8 && failures.getAndDecrement()>0)throw new IllegalStateException("injected temporary capture failure");
                return PredictionVoxelFixtures.sample(120);
            }
        };
        try (var manager=manager(source,null)) {
            manager.awaitExactColumns(new long[]{pack(0,0),pack(1,0)},new long[]{10,10});
            assertTrue(manager.captureExactColumn(0,0,data(10)));assertTrue(manager.captureExactColumn(1,0,data(10)));
            long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);
            while(manager.requiresExactCapture(1,0) && System.nanoTime()<deadline) { manager.serviceCaptures();Thread.sleep(5); }
            assertFalse(manager.requiresExactCapture(1,0),"a failed column cannot hold up unrelated capture extraction");
            Map<Long,VoxelColumnData> retained=field(manager,"latestCaptures");
            synchronized(manager) { assertNotNull(retained.get(pack(0,0)),"failed snapshot stays in the bounded inbox"); }
            awaitIdle(manager);
            assertFalse(manager.requiresExactCapture(0,0));
            assertTrue(retained.isEmpty());assertEquals(0L,((Number)field(manager,"pendingCaptureBytes")).longValue());
        }
    }

    @Test void identicalSampledGroundStillRefreshesEditedVegetationAndSparseParents() throws Exception {
        VSSClientConfig.CONFIG.predictionDistanceBlocks=65536;
        try (var manager=manager(source(),null)) {
            assertTrue(manager.captureExactColumn(1,1,data(1)));awaitIdle(manager);
            var ancestor=key(0,0,6);
            Set<PredictionTileManager.PredictionTileKey> pending=field(manager,"pending");pending.add(ancestor);
            Set<PredictionTileManager.PredictionTileKey> surfaces=field(manager,"surfaceReady");surfaces.add(ancestor);
            manager.awaitExactColumns(new long[]{pack(1,1)},new long[]{2});
            assertTrue(manager.isAuthoritative(1,1));
            assertTrue(manager.isRenderAuthoritative(1,1),"notice uses the same coordinate encoding as ownership queries");
            assertTrue(manager.revokeAuthoritative(1,1));
            assertFalse(manager.isRenderAuthoritative(1,1));
            assertFalse(PredictionTileManager.captureIntersectsGrid(ancestor,manager.layout(),1,1));
            assertTrue(surfaces.contains(ancestor));
            assertTrue(manager.captureExactColumn(1,1,data(2)));awaitIdle(manager);
            assertTrue(manager.isRenderAuthoritative(1,1),"committed edits restore queryable ownership");
            Set<PredictionTileManager.PredictionTileKey> dirty=field(manager,"dirtyTiles");
            assertTrue(dirty.contains(ancestor));assertFalse(surfaces.contains(ancestor));
        }
    }

    @Test void committedEditSuppressesPredictedPlantsOnlyInItsRealColumnDuringSurfacePublication() throws Exception {
        var fixture=new PredictionVegetationLocalInvalidationTest.Fixture();
        try(var manager=manager(fixture.terrain,null)) {
            manager.awaitExactColumns(new long[]{pack(1,1)},new long[]{2});
            assertTrue(manager.captureExactColumn(1,1,data(2)));awaitIdle(manager);
            var key=key(0,0,0);
            Set<PredictionTileManager.PredictionTileKey> desired=field(manager,"desiredKeys");desired.add(key);
            Set<PredictionTileManager.PredictionTileKey> surfaces=field(manager,"surfaceDesired");surfaces.add(key);
            Map<PredictionTileManager.PredictionTileKey,PredictionTileManager.PredictionTile> ready=field(manager,"ready");
            ready.put(key,PredictionVoxelFixtures.tile(0,0,0,manager.layout()));
            enqueue(manager,key,true,false);
            long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(10);
            Set<PredictionTileManager.PredictionTileKey> completed=field(manager,"surfaceReady");
            while(!completed.contains(key) && System.nanoTime()<deadline)Thread.sleep(5);
            assertTrue(completed.contains(key),manager.surfaceDiagnostics());
            var plants=ready.get(key).data().voxyTile.features();
            assertTrue(plants.stream().anyMatch(box->box.minX()==0 && box.minZ()==0),"unmodified neighboring plants still publish");
            assertFalse(plants.stream().anyMatch(box->box.minX()>=16 && box.minX()<32 && box.minZ()>=16 && box.minZ()<32),
                    "the real edited column must not regain generated plants at surface publication");
        }
    }

    @Test void taskQueuedBeforeNoticeCannotReadTheNewEpochAndPublishOldInput() throws Exception {
        var release=new CountDownLatch(1);
        var calls=new AtomicInteger();
        var samplerMethod=PredictionFirstCoverageTest.class.getDeclaredMethod("sampler",AtomicInteger.class,CountDownLatch.class,CountDownLatch.class);
        samplerMethod.setAccessible(true);
        var source=(ClientTerrainSampler)samplerMethod.invoke(null,calls,null,null);
        try(var manager=manager(source,null)) {
            var key=key(0,0,manager.layout().levelCount()-1);
            Set<PredictionTileManager.PredictionTileKey> desired=field(manager,"desiredKeys");desired.add(key);
            ThreadPoolExecutor executor=field(manager,"executor");
            var entered=new CountDownLatch(executor.getCorePoolSize());
            for(int i=0;i<executor.getCorePoolSize();i++)executor.execute(()->{
                entered.countDown();try{release.await();}catch(InterruptedException failure){Thread.currentThread().interrupt();}
            });
            assertTrue(entered.await(5,TimeUnit.SECONDS));
            enqueue(manager,key,false,false);assertEquals(1,manager.pendingCount());
            manager.awaitExactColumns(new long[]{pack(0,0)},new long[]{20});
            release.countDown();
            long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);
            while(manager.pendingCount()!=0 && System.nanoTime()<deadline)Thread.sleep(5);
            assertEquals(0,manager.pendingCount());assertEquals(0,manager.readyCount());assertEquals(0,calls.get());
            assertTrue(manager.captureExactColumn(0,0,data(20)));awaitIdle(manager);
            enqueue(manager,key,false,false);
            deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(10);
            while(manager.pendingCount()!=0 && System.nanoTime()<deadline)Thread.sleep(5);
            assertEquals(1,manager.readyCount(),manager.surfaceDiagnostics());
        } finally { release.countDown(); }
    }

    @Test void finalPublicationRejectsWaitingInputEvenWhenEpochMatches() throws Exception {
        try(var manager=manager(source(),null)) {
            var key=key(0,0,0);
            Set<PredictionTileManager.PredictionTileKey> desired=field(manager,"desiredKeys");desired.add(key);
            manager.awaitExactColumns(new long[]{pack(0,0)},new long[]{20});
            var tile=PredictionVoxelFixtures.tile(0,0,0,manager.layout());
            var publish=PredictionTileManager.class.getDeclaredMethod("publishTile",PredictionTileManager.PredictionTile.class,
                    PredictionMemoryBudget.Reservation.class,long.class,long.class,boolean.class,boolean.class,boolean.class,PredictionRelief.class);
            publish.setAccessible(true);
            assertEquals(false,publish.invoke(manager,tile,null,0L,0L,false,false,false,null));
            assertEquals(0,manager.readyCount());
            manager.retireExactColumns(new long[]{pack(0,0)});
            assertFalse(manager.requiresExactCapture(0,0));assertTrue(current(manager,key));
        }
    }

    @Test void requestPruningAndSessionResetRetireTheirPredictionWaits() throws Exception {
        Map<Object,Object> managers=stateMap();Object previous=managers.get(Level.OVERWORLD);
        try(var prediction=manager(source(),null)) {
            managers.put(Level.OVERWORLD,prediction);
            var network=new dev.xantha.vss.networking.client.LodRequestManager("retire");
            var dimension=network.getClass().getDeclaredField("lastDimension");dimension.setAccessible(true);dimension.set(network,Level.OVERWORLD);
            long column=pack(300,0);
            network.onDirtyColumns(new long[]{column},new long[]{200});
            prediction.awaitExactColumns(new long[]{column},new long[]{200});
            assertTrue(prediction.requiresExactCapture(300,0));
            var prune=network.getClass().getDeclaredMethod("pruneAround",int.class,int.class,int.class);prune.setAccessible(true);
            prune.invoke(network,0,0,160);
            assertEquals(0,network.dirtyColumnTimestamp(column));assertFalse(prediction.requiresExactCapture(300,0));
            column=pack(1,0);
            network.onDirtyColumns(new long[]{column},new long[]{200});
            prediction.awaitExactColumns(new long[]{column},new long[]{200});
            var reset=network.getClass().getDeclaredMethod("resetRequestState");reset.setAccessible(true);reset.invoke(network);
            assertEquals(0,network.dirtyColumnTimestamp(column));assertFalse(prediction.requiresExactCapture(1,0));
        } finally { if(previous==null)managers.remove(Level.OVERWORLD);else managers.put(Level.OVERWORLD,previous); }
    }

    private static VoxelColumnData data(long version) { return new VoxelColumnData(new VoxelColumnData.SectionData[0],version,true); }
    private static long pack(int x,int z) { return PositionUtil.packPosition(x,z); }
    private static PredictionTileManager.PredictionTileKey key(int x,int z,int lod) { return new PredictionTileManager.PredictionTileKey(Level.OVERWORLD,x,z,lod); }
    private static ClientTerrainSampler source() { return new ClientTerrainSampler(42,PredictionDecorationQueryTest.PROFILE) {
        @Override public ClientColumnSample samplePreview(int x,int z,int step) { return PredictionVoxelFixtures.sample(120); }
    }; }
    private static PredictionTileManager manager(ClientTerrainSampler source,PredictionDiskCache disk) {
        return new PredictionTileManager(Level.OVERWORLD,source,new PredictionMemoryBudget(2048L*PredictionMemoryBudget.MIB,0,()->Long.MAX_VALUE,System::nanoTime,1),disk);
    }
    private static void enqueue(PredictionTileManager manager,PredictionTileManager.PredictionTileKey key,boolean surface,boolean cache) throws Exception {
        var method=PredictionTileManager.class.getDeclaredMethod("enqueue",PredictionTileManager.PredictionTileKey.class,int.class,int.class,boolean.class,boolean.class);method.setAccessible(true);method.invoke(manager,key,0,0,surface,cache);
    }
    private static boolean current(PredictionTileManager manager,PredictionTileManager.PredictionTileKey key) throws Exception {
        Map<PredictionTileManager.PredictionTileKey,Long> epochs=field(manager,"captureEpochs");
        var method=PredictionTileManager.class.getDeclaredMethod("captureCurrent",PredictionTileManager.PredictionTileKey.class,long.class,long.class);method.setAccessible(true);
        return (boolean)method.invoke(manager,key,epochs.getOrDefault(key,0L),0L);
    }
    private static void awaitIdle(PredictionTileManager manager) throws Exception {
        long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(10);
        while(System.nanoTime()<deadline) {
            manager.serviceCaptures();
            Set<Long> captures=field(manager,"pendingCaptures");
            if(captures.isEmpty() && manager.pendingCount()==0)return;
            // Some tests use synthetic tile membership without an actual queued task.
            if(captures.isEmpty())return;
            Thread.sleep(5);
        }
        fail(manager.surfaceDiagnostics());
    }
    @SuppressWarnings("unchecked") private static <T>T field(Object object,String name) throws Exception { var f=object.getClass().getDeclaredField(name);f.setAccessible(true);return(T)f.get(object); }
    @SuppressWarnings("unchecked") private static Map<Object,Object> stateMap() throws Exception { var f=ClientPredictionState.class.getDeclaredField("MANAGERS");f.setAccessible(true);return(Map<Object,Object>)f.get(null); }

    private static PredictionTileManager.PredictionTile purePreview(PredictionTileManager.PredictionTileKey key) {
        var tile = PredictionVoxelCacheTest.tile(key,64,false);
        var raw = tile.data().voxyTile;
        PredictionFarProjection.Levels levels = null;
        if (raw.step() == 16) {
            var leaves = net.minecraft.world.level.block.Blocks.SPRUCE_LEAVES.defaultBlockState();
            var eight = PredictionVoxyBoxes.of(List.of(new PredictionVoxySource.Box(8,72,0,16,80,8,leaves)));
            var sixteen = PredictionVoxyBoxes.of(List.of(new PredictionVoxySource.Box(0,64,0,16,80,16,leaves)));
            tile.samples()[1] = PredictionVoxelFixtures.sample(80);
            levels = new PredictionFarProjection.Levels(eight, sixteen, 64, 80,
                    new PredictionPreviewGround.Surface(raw, tile.samples()));
        }
        tile.data().voxyTile = new PredictionVoxySource.Tile(key,raw.baseX(),raw.baseZ(),raw.span(),64,raw.step(),
                raw.columns(),raw.features(),raw.terrainBytes(),false,1,null,true,raw.step(),1,levels);
        return tile;
    }

    @Test void firstArrivalOutsideRefinedRidgeLeavesItsPublishedAndStoredPreviewAlone() throws Exception {
        VSSClientConfig.CONFIG.predictionDistanceBlocks=8192;
        var terrain = new ClientTerrainSampler(42,PredictionDecorationQueryTest.PROFILE) {
            @Override int initialTerrainCellAxis(int lod) { return PredictionWorkOrder.initialCellAxis(lod); }
            @Override public ClientColumnSample samplePreview(int x,int z,int step) { return PredictionVoxelFixtures.sample(120); }
        };
        var key = key(-22,7,4);
        var tile = purePreview(key);
        var record = PredictionDiskCache.Key.voxels(-22,7,4);
        int settings = PredictionVoxelCache.SURFACE_PREVIEW_VERSION | PredictionVegetation.runtimeSettings(Level.OVERWORLD.location());
        var identity = PredictionVoxelCache.identity(terrain);
        try (var disk=new PredictionDiskCache(directory,77); var manager=manager(terrain,disk)) {
            Map<PredictionTileManager.PredictionTileKey,PredictionTileManager.PredictionTile> ready=field(manager,"ready");
            ready.put(key,tile);
            Set<PredictionTileManager.PredictionTileKey> dirty=field(manager,"dirtyTiles");
            try (var lease=disk.lease(record)) {
                assertTrue(disk.writeVoxelsLater(lease,tile,settings,identity).get(5,TimeUnit.SECONDS));
            }
            // 80 blocks north, inside the initial 128-block halo but outside the actual 16-block grid.
            assertTrue(manager.captureExactColumn(-1370,443,data(1))); awaitIdle(manager); disk.flush();
            assertFalse(dirty.contains(key),"a first observation outside the refined grid cannot revoke the ridge");
            try (var lease=disk.lease(record)) {
                assertNotNull(disk.readVoxels(lease,key,settings,identity));
            }
            // The previous mip immediately north of the tile is a real dependency.
            assertTrue(manager.captureExactColumn(-1370,447,data(2))); awaitIdle(manager); disk.flush();
            assertTrue(dirty.contains(key));
            try (var lease=disk.lease(record)) {
                assertNull(disk.readVoxels(lease,key,settings,identity));
            }
        }
    }

    @Test void initialSeamSnapshotDoesNotCancelAdjacentPreviewButEditsAndFormalSupportStillCount() throws Exception {
        try (var manager=manager(source(),null)) {
            var preview=key(-174,52,1);
            var formal=key(-173,52,1);
            Map<PredictionTileManager.PredictionTileKey,PredictionTileManager.PredictionTile> ready=field(manager,"ready");
            ready.put(preview,purePreview(preview));
            ready.put(formal,PredictionVoxelCacheTest.tile(formal,64,true));
            Set<PredictionTileManager.PredictionTileKey> dirty=field(manager,"dirtyTiles");
            assertTrue(manager.captureLocalColumn(-1385,413,data(1),false)); awaitIdle(manager);
            assertFalse(dirty.contains(preview),"a terrain arrival is not a 64-block placement edit");
            assertTrue(dirty.contains(formal),"formal stamps use neighbouring captured soil");
            manager.invalidate(-1385,413);
            assertTrue(dirty.contains(preview),"explicit notices still revoke placement across the halo");
        }
    }

    /** A finish of templates alone, as the near preload mode publishes it. With exact plants it is a mixed one. */
    private static PredictionTileManager.PredictionTile finishedTemplates(PredictionTileManager.PredictionTileKey key,
                                                                          boolean exact) {
        var tile = purePreview(key);
        var raw = tile.data().voxyTile;
        tile.data().voxyTile = new PredictionVoxySource.Tile(key,raw.baseX(),raw.baseZ(),raw.span(),raw.axis(),raw.step(),
                raw.columns(),raw.features(),raw.terrainBytes(),true,raw.cityFeatures(),null,true,raw.decorationStep(),
                raw.templateFeatures(),raw.levels());
        tile.data().templatesOnly = !exact;
        return tile;
    }

    @Test void realTerrainOutsideTheGridOfAFinishWithTemplatesAloneChangesNothing() throws Exception {
        try (var manager=manager(source(),null)) {
            var templates=key(0,0,0);
            var mixed=key(1,0,0);
            for (var tile:List.of(finishedTemplates(templates,false),finishedTemplates(mixed,true))) installPreview(manager,tile);
            Set<PredictionTileManager.PredictionTileKey> dirty=field(manager,"dirtyTiles");
            Set<PredictionTileManager.PredictionTileKey> plants=field(manager,"surfaceReady");
            Map<PredictionTileManager.PredictionTileKey,Long> epochs=field(manager,"captureEpochs");
            plants.addAll(Set.of(templates,mixed));
            // One chunk away from both, within the halo of 64 blocks.
            assertTrue(manager.captureExactColumn(3,5,data(1))); awaitIdle(manager);
            assertFalse(dirty.contains(templates),"templates stand on the tile's own grid");
            assertTrue(plants.contains(templates));
            assertEquals(0L,epochs.getOrDefault(templates,0L));
            assertTrue(dirty.contains(mixed),"exact plants read the ground around the tile");
            // The next one touches the row of samples around the grid.
            assertTrue(manager.captureExactColumn(3,4,data(2))); awaitIdle(manager);
            assertTrue(dirty.contains(templates));
            dirty.clear();
            manager.invalidate(3,5);
            assertTrue(dirty.contains(templates),"an edit masks plants across the halo");
        }
    }

    @Test void terrainThatNoTileReadsDoesNotRestartThePlanning() throws Exception {
        try (var manager=manager(source(),null)) {
            installPreview(manager,finishedTemplates(key(0,0,0),false));
            long before=((Number)field(manager,"loadingStateVersion")).longValue();
            assertTrue(manager.captureExactColumn(3,5,data(1))); awaitIdle(manager);
            assertEquals(before,((Number)field(manager,"loadingStateVersion")).longValue());
            assertTrue(manager.captureExactColumn(3,4,data(2))); awaitIdle(manager);
            assertNotEquals(before,((Number)field(manager,"loadingStateVersion")).longValue());
        }
    }

    // Enter the same locked handoff as drainCaptures after its synchronous
    // terrain IO. Holding COMMITS before that IO would block the capture itself.
    private static void firstArrival(PredictionTileManager manager, int x, int z) throws Exception {
        var ctor = Class.forName(PredictionTileManager.class.getName() + "$FirstTerrainArrival")
                .getDeclaredConstructor(long.class);
        ctor.setAccessible(true);
        var change = PredictionTileManager.class.getDeclaredMethod("capturedTerrainChanged",
                it.unimi.dsi.fastutil.longs.LongSet.class, boolean.class);
        change.setAccessible(true);
        synchronized (manager) { change.invoke(manager, ctor.newInstance(pack(x,z)), true); }
    }

    private static ClientTerrainSampler ridgeTerrain(int initialAxis) {
        return new ClientTerrainSampler(42,PredictionDecorationQueryTest.PROFILE) {
            @Override int initialTerrainCellAxis(int lod) { return initialAxis; }
        };
    }

    @Test void firstArrivalLeavesTheLevelsThatReadNoCapturesAlone() throws Exception {
        VSSClientConfig.CONFIG.predictionDistanceBlocks=8192;
        // Like the staged surface sampler: complete columns, so its grids never read area mips of captures.
        var terrain = new ClientTerrainSampler(42,PredictionDecorationQueryTest.PROFILE) {
            @Override boolean stagedSurface() { return true; }
            @Override boolean interiorTerrain() { return true; }
            @Override boolean basicInteriorTerrain() { return false; }
        };
        var identity = PredictionVoxelCache.identity(terrain);
        try (var disk = new PredictionDiskCache(directory,77); var manager = manager(terrain,disk)) {
            int settings = field(manager,"surfaceSettings"), levels = manager.layout().levelCount();
            assertEquals(8,levels);
            Set<PredictionTileManager.PredictionTileKey> dirty = field(manager,"dirtyTiles");
            Map<PredictionTileManager.PredictionTileKey,Long> epochs = field(manager,"captureEpochs");
            for (int lod=0; lod<levels; lod++) {
                var tile = PredictionVoxelCache.persistable(PredictionVoxelCacheTest.tile(key(0,0,lod),64,false),
                        new PredictionDecorationRange(false,0,0,0));
                installPreview(manager,tile);
                try (var lease = disk.lease(PredictionDiskCache.Key.voxels(0,0,lod))) {
                    assertTrue(disk.writeVoxelsLater(lease,tile,settings,identity).get(10,TimeUnit.SECONDS));
                }
            }
            assertTrue(manager.captureExactColumn(1,1,data(1))); awaitIdle(manager); disk.flush();
            for (int lod=0; lod<levels; lod++) {
                boolean reads = lod<4; // Cells of up to 8 blocks read exact columns.
                assertEquals(reads,dirty.contains(key(0,0,lod)),"level "+lod);
                assertEquals(reads ? 1L : 0L,epochs.getOrDefault(key(0,0,lod),0L),"level "+lod);
                try (var lease = disk.lease(PredictionDiskCache.Key.voxels(0,0,lod))) {
                    assertEquals(reads,disk.readVoxels(lease,key(0,0,lod),settings,identity)==null,"record of level "+lod);
                }
            }
            manager.invalidate(1,1);
            disk.flush();
            for (int lod=0; lod<levels; lod++) {
                assertTrue(dirty.contains(key(0,0,lod)),"an edit also masks predicted plants on level "+lod);
                try (var lease = disk.lease(PredictionDiskCache.Key.voxels(0,0,lod))) {
                    assertNull(disk.readVoxels(lease,key(0,0,lod),settings,identity),"record of level "+lod);
                }
            }
        }
    }

    private static void installPreview(PredictionTileManager manager, PredictionTileManager.PredictionTile tile)
            throws Exception {
        var range = PredictionTileManager.class.getDeclaredField("decorationRange");
        range.setAccessible(true);
        range.set(manager, new PredictionDecorationRange(true,8192,0,0));
        Map<PredictionTileManager.PredictionTileKey,PredictionTileManager.PredictionTile> ready=field(manager,"ready");
        ready.put(tile.key(),tile);
    }

    @Test void revokedArrivalWriteSurvivesImmediateExitAndReopen() throws Exception {
        var terrain = ridgeTerrain(8);
        var identity = PredictionVoxelCache.identity(terrain);
        var tile = purePreview(key(0,0,4));
        var record = PredictionDiskCache.Key.voxels(0,0,4);
        var disk = new PredictionDiskCache(directory,77);
        int settings;
        CompletableFuture<Boolean> original;
        try (var gate = new PredictionDeferredCacheWriteTest.DiskGate();
             var manager = manager(terrain,disk)) {
            installPreview(manager,tile);
            settings = field(manager,"surfaceSettings");
            try (var lease = disk.lease(record)) {
                original = disk.writeVoxelsLater(lease,tile,settings,identity);
            }
            assertFalse(original.isDone());
            firstArrival(manager,2,-5);
            assertFalse(((Set<?>)field(manager,"dirtyTiles")).contains(tile.key()));
            // close() precedes gate release: no planner tick or synchronous flush can rescue the record.
        }
        assertFalse(original.get(10,TimeUnit.SECONDS));
        ((CompletableFuture<?>)field(disk,"finished")).get(10,TimeUnit.SECONDS);
        try (var reopened = new PredictionDiskCache(directory,77); var lease = reopened.lease(record)) {
            var saved = reopened.readVoxels(lease,tile.key(),settings,identity);
            assertNotNull(saved,"a revoked write must be replaced before the next session");
            assertTrue(saved.voxels().approximateDecorations());
            assertEquals(16,saved.voxels().step());
            assertNotNull(saved.voxels().levels());
        }
    }

    @Test void revokedArrivalReadStampProtectsIdleThenRewritesWhenOutsideDependencySet() throws Exception {
        var terrain = ridgeTerrain(64);
        var identity = PredictionVoxelCache.identity(terrain);
        var tile = purePreview(key(0,0,4));
        var record = PredictionDiskCache.Key.voxels(0,0,4);
        try (var disk = new PredictionDiskCache(directory,77); var lease = disk.lease(record)) {
            int settings = 3 | PredictionVoxelCache.SURFACE_PREVIEW_VERSION
                    | PredictionVegetation.runtimeSettings(Level.OVERWORLD.location());
            assertTrue(disk.writeVoxelsLater(lease,tile,settings,identity).get(10,TimeUnit.SECONDS));
        }
        var disk = new PredictionDiskCache(directory,77);
        try (var manager = manager(terrain,disk)) {
            int settings = field(manager,"surfaceSettings");
            try (var lease = disk.lease(record)) {
                var saved = disk.readVoxels(lease,tile.key(),settings,identity);
                assertNotNull(saved);
                installPreview(manager,saved.restore(2,false,null));
            }
            Set<PredictionTileManager.PredictionTileKey> stored = field(manager,"storedTiles");
            stored.add(tile.key());
            var writes = (java.util.concurrent.atomic.LongAdder)field(disk,"writes");
            long count = writes.sum();
            firstArrival(manager,2,-5);
            disk.flush();
            assertEquals(count,writes.sum(),"a successful read protects an idle stamp without a write");
            try (var lease = disk.lease(record)) {
                assertNotNull(disk.readVoxels(lease,tile.key(),settings,identity));
            }
            // The 128-block disk halo includes this chunk, but the dependency
            // set does not. This also exercises the filtered replay path.
            manager.invalidate(2,-5);
            disk.flush();
            assertFalse(((Set<?>)field(manager,"dirtyTiles")).contains(tile.key()));
            try (var lease = disk.lease(record)) {
                assertNotNull(disk.readVoxels(lease,tile.key(),settings,identity),
                        "invalidateChunks must restore omitted residents");
            }
            assertTrue(stored.contains(tile.key()));
        }
    }

    @Test void coveredEditCannotRestoreARevokedDependentResident() throws Exception {
        VSSClientConfig.CONFIG.predictionDistanceBlocks = 1024;
        var terrain = ridgeTerrain(64);
        var identity = PredictionVoxelCache.identity(terrain);
        try (var disk = new PredictionDiskCache(directory,77); var manager = manager(terrain,disk)) {
            // Keep one resident beyond the active layout to model a covered key
            // filtered out of captureDependencies while the disk halo still includes it.
            var key = key(0,0,manager.layout().levelCount());
            var tile = PredictionVoxelCache.persistable(PredictionVoxelCacheTest.tile(key,64,false),
                    new PredictionDecorationRange(false,0,0,0));
            installPreview(manager,tile);
            int settings = field(manager,"surfaceSettings");
            var record = PredictionDiskCache.Key.voxels(0,0,key.lod());
            try (var lease = disk.lease(record)) {
                assertTrue(disk.writeVoxelsLater(lease,tile,settings,identity).get(10,TimeUnit.SECONDS));
            }
            Set<PredictionTileManager.PredictionTileKey> stored = field(manager,"storedTiles");
            stored.add(key);
            // Only the second column touches the 64-block edit halo, beyond the 32-block grid.
            manager.invalidate(new long[]{pack(2,-5),pack(2,-4)});
            disk.flush();
            assertFalse(((Set<?>)field(manager,"dirtyTiles")).contains(key));
            try (var lease = disk.lease(record)) {
                assertNull(disk.readVoxels(lease,key,settings,identity),
                        "a filtered resident must not put the pre-edit record back on disk");
            }
            assertFalse(stored.contains(key));
        }
    }

    @Test void netherFirstCaptureClearsRevokedStorageWithoutDirtyingVolumes() throws Exception {
        var profile = new dev.xantha.vss.networking.payloads.WorldgenProfileS2CPayload.DimensionProfile(
                Level.NETHER.location(),42,0,256,"noise","minecraft:nether",77);
        var terrain = new ClientTerrainSampler(42,profile) {
            @Override public ClientColumnSample samplePreview(int x,int z,int step) {
                return PredictionVoxelFixtures.sample(64);
            }
        };
        var budget = new PredictionMemoryBudget(256L*PredictionMemoryBudget.MIB,0,()->Long.MAX_VALUE,System::nanoTime,1);
        try (var disk = new PredictionDiskCache(directory,77);
             var manager = new PredictionTileManager(Level.NETHER,terrain,budget,disk);
             var lease = disk.lease(PredictionDiskCache.Key.terrain(0,0,0))) {
            var key = new PredictionTileManager.PredictionTileKey(Level.NETHER,0,0,0);
            var tile = PredictionVoxelCacheTest.tile(key,8,true);
            installPreview(manager,tile);
            assertTrue(disk.writeTerrainLater(lease,PredictionDeferredCacheWriteTest.terrain(8,64)).get(10,TimeUnit.SECONDS));
            Set<PredictionTileManager.PredictionTileKey> stored = field(manager,"storedTiles");
            stored.add(key);
            assertTrue(manager.captureExactColumn(1,1,data(1)));
            awaitIdle(manager);
            disk.flush();
            assertFalse(lease.valid(),"the first capture revoked the cached grid");
            assertFalse(((Set<?>)field(manager,"dirtyTiles")).contains(key));
            assertFalse(stored.contains(key),"an unchanged generated volume no longer has a backing record");
        }
    }

    @Test void aTagChangeCannotResignAnOldResidentBeforeTheManagerReset() throws Exception {
        var terrain = ridgeTerrain(64);
        try (var disk = new PredictionDiskCache(directory,77); var manager = manager(terrain,disk)) {
            var key = key(0,0,4);
            installPreview(manager,purePreview(key));
            Set<PredictionTileManager.PredictionTileKey> stored = field(manager,"storedTiles");
            stored.add(key);
            // Only the client thread observes the changed tags; do not replace the suite's global tag cache.
            long next = PredictionVegetationTraits.generation()+1;
            try (var tags = org.mockito.Mockito.mockStatic(PredictionVegetationTraits.class,org.mockito.Mockito.CALLS_REAL_METHODS)) {
                tags.when(PredictionVegetationTraits::generation).thenReturn(next);
                manager.invalidate(2,-5);
                disk.flush();
                assertFalse(((Set<?>)field(manager,"dirtyTiles")).contains(key));
                assertFalse(stored.contains(key),"the old resident must not be rewritten under the next tags");
                assertEquals(0L,((java.util.concurrent.atomic.LongAdder)field(disk,"writes")).sum());
            }
        }
    }

    @Test void oversizeTerrainCallbackRequiresAStillCommittedGrid() throws Exception {
        // Invoke the actual fallback callback after IO, without allocating millions of features.
        // Identify it by its captured arguments, independent of the compiler's lambda numbering.
        var parameters = new Class<?>[]{PredictionTileManager.PredictionTileKey.class,
                long.class,long.class,long.class,Boolean.class};
        var callback = Arrays.stream(PredictionTileManager.class.getDeclaredMethods())
                .filter(method -> method.isSynthetic() && method.getName().startsWith("lambda$persistTerrain$")
                        && Arrays.equals(parameters,method.getParameterTypes()))
                .findFirst().orElseThrow();
        callback.setAccessible(true);
        try (var disk = new PredictionDiskCache(directory,77); var manager = manager(source(),disk)) {
            var key = key(0,0,0);
            var tile = PredictionVoxelCacheTest.tile(key,8,true);
            installPreview(manager,tile);
            Set<PredictionTileManager.PredictionTileKey> stored = field(manager,"storedTiles");
            for (boolean revoke : new boolean[]{false,true}) {
                boolean written;
                try (var lease = disk.lease(PredictionDiskCache.Key.terrain(0,0,0))) {
                    written = disk.writeTerrainLater(lease,PredictionDeferredCacheWriteTest.terrain(8,64))
                            .get(10,TimeUnit.SECONDS);
                }
                assertTrue(written);
                if (revoke) disk.invalidateCapture(1,1);
                callback.invoke(manager,key,tile.revision(),0L,0L,written);
                assertEquals(!revoke,stored.remove(key),"the fallback must still exist when its callback takes the lock");
            }
        }
    }

    @Test void revokedArrivalPendingNeighbourStillInvalidatesWhileOnlyIdlePreviewIsRewritten() throws Exception {
        var terrain = ridgeTerrain(8);
        var identity = PredictionVoxelCache.identity(terrain);
        var busy = purePreview(key(-1,0,4));
        var idle = purePreview(key(0,0,4));
        var disk = new PredictionDiskCache(directory,77);
        try (var manager = manager(terrain,disk)) {
            int settings = field(manager,"surfaceSettings");
            Set<PredictionTileManager.PredictionTileKey> pending = field(manager,"pending");
            Set<PredictionTileManager.PredictionTileKey> stored = field(manager,"storedTiles");
            Set<PredictionTileManager.PredictionTileKey> dirty = field(manager,"dirtyTiles");
            for (var tile : List.of(busy,idle)) {
                installPreview(manager,tile);
                stored.add(tile.key());
            }
            pending.add(busy.key());
            try (var gate = new PredictionDeferredCacheWriteTest.DiskGate()) {
                firstArrival(manager,0,-5);
                assertTrue(dirty.contains(busy.key()),"pending work still has the larger dependency halo");
                assertFalse(stored.contains(busy.key()));
                assertFalse(dirty.contains(idle.key()));
                assertFalse(stored.contains(idle.key()),"do not retire a skipped resident before its replacement commits");
            } finally { pending.remove(busy.key()); }
            disk.flush();
            assertTrue(stored.contains(idle.key()));
            assertFalse(stored.contains(busy.key()));
            try (var lease = disk.lease(PredictionDiskCache.Key.voxels(0,0,4))) {
                assertNotNull(disk.readVoxels(lease,idle.key(),settings,identity));
            }
            try (var lease = disk.lease(PredictionDiskCache.Key.voxels(-1,0,4))) {
                assertNull(disk.readVoxels(lease,busy.key(),settings,identity));
            }
        }
    }
}
