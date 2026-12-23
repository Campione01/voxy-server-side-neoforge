package dev.xantha.vss.client.prediction;

import static dev.xantha.vss.client.prediction.PredictionTeleportSchedulingTest.*;
import static org.junit.jupiter.api.Assertions.*;

import dev.xantha.vss.client.prediction.PredictionTileManager.*;
import dev.xantha.vss.config.VSSClientConfig;
import dev.xantha.vss.networking.payloads.WorldgenProfileS2CPayload.DimensionProfile;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

/** Who the hold on distant full grids exempts, when it ends, and whose turn follows. */
class PredictionOuterHoldTest {
    private static final long MARGIN_NANOS = TimeUnit.SECONDS.toNanos(20);
    private final CountDownLatch release = new CountDownLatch(1);
    private final VSSClientConfig saved = VSSClientConfig.CONFIG;
    private PredictionTileManager manager;
    private ThreadPoolExecutor pool;

    @BeforeAll static void bootstrap() { ClientTerrainSamplerTest.bootstrapMinecraft(); }

    @BeforeEach void configure() {
        VSSClientConfig.CONFIG = new VSSClientConfig();
        VSSClientConfig.CONFIG.predictionDecorations = false;
    }

    @AfterEach void cleanup() throws Exception {
        try { if (manager!=null) manager.close(); }
        finally { release.countDown(); VSSClientConfig.CONFIG=saved; PredictionCacheTestFiles.awaitBackgroundClose(); }
    }

    // One blocked worker keeps every admitted task in the queue, for the test to run or drop.
    private void open(ResourceKey<Level> dimension,PredictionDiskCache disk,PredictionCpuBudget cpu) throws Exception {
        var profile = new DimensionProfile(dimension.location(),42,-64,384,"noise","minecraft:overworld",123);
        var sampler = new ClientTerrainSampler(42,profile) {
            @Override int initialTerrainCellAxis(int lod) { return PredictionWorkOrder.initialCellAxis(lod); }
            @Override public ClientColumnSample sampleForLod(int x,int z,int step) { return PredictionVoxelFixtures.sample(68); }
            @Override public ClientColumnSample sampleSurface(int x,int z) { return sampleForLod(x,z,1); }
            @Override public ClientColumnSample samplePreview(int x,int z,int step) { return sampleForLod(x,z,step); }
            @Override ClientColumnSample sampleInterior(int x,int z) { return sampleForLod(x,z,1); }
        };
        manager = new PredictionTileManager(dimension,sampler,new PredictionMemoryBudget(
                512L*PredictionMemoryBudget.MIB,0,()->Long.MAX_VALUE,System::nanoTime,1),disk,cpu);
        set(manager,"layout",VssLodLayout.of(8192,6,true,false));
        set(manager,"workView",PredictionWorkView.of(8,80,8,0,0,1,70,1.6));
        set(manager,"cameraBlockX",8D);
        set(manager,"cameraBlockZ",8D);
        set(manager,"unifiedVoxy",true);
        set(manager,"admissionBatch",true);
        set(manager,"loadingDisplayProgress",new PredictionLoadingProgress(234,172,0,0));
        ((PredictionDispatch<?>)get(manager,"dispatch")).close();
        pool = (ThreadPoolExecutor)get(manager,"executor");
        pool.setCorePoolSize(1);
        pool.setMaximumPoolSize(1);
        var entered = new CountDownLatch(1);
        pool.execute(new PredictionTask(null,0,0,()->{
            entered.countDown();
            try { release.await(20,TimeUnit.SECONDS); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }));
        assertTrue(entered.await(5,TimeUnit.SECONDS));
    }

    private void open() throws Exception { open(Level.OVERWORLD,null,PredictionCpuBudget.fixed(4)); }

    private PredictionTileKey outer(int z) throws Exception {
        return new PredictionTileKey((ResourceKey<Level>)get(manager,"dimension"),0,z,4);
    }
    private PredictionTileKey want(PredictionTileKey key) throws Exception {
        residents(manager).put(key,tile(manager.layout(),key,8));
        keys(manager,"desiredKeys").add(key);
        keys(manager,"voxyDetailTargets").add(key);
        return key;
    }
    private String offer(PredictionTileKey key) throws Exception {
        return invoke(manager,"enqueue",key,0,0,false,false).toString();
    }
    private String turn() throws Exception {
        invoke(get(manager,"waits"),"nextTurn");
        return invoke(manager,"serviceVoxyDetails",0,0,Long.MAX_VALUE).toString();
    }
    private PredictionTask queued(PredictionTileKey expected) throws Exception {
        assertEquals(1,pool.getQueue().size());
        var task=(PredictionTask)pool.getQueue().remove();
        assertEquals(expected,get(task,"key"));
        return task;
    }
    private void drop(PredictionTileKey expected) throws Exception {
        queued(expected).releaseAdmission();
        keys(manager,"pending").remove(expected);
    }
    private void build(PredictionTileKey expected) throws Exception {
        queued(expected).run();
        assertEquals(0,manager.pendingCount());
        assertEquals(64,residents(manager).get(expected).cellAxis());
    }
    private Set<PredictionTileKey> held() throws Exception { return keys(manager,"outerUpgrades"); }
    private void quietFor(long nanos) throws Exception { set(manager,"heldSinceNanos",System.nanoTime()-nanos); }

    @Test void endUpgradesDoNotWaitForTheVoid() throws Exception {
        open(Level.END,null,PredictionCpuBudget.fixed(4));
        var key=want(outer(3));
        assertEquals("QUEUED",offer(key));
        assertTrue(held().isEmpty());
        build(key);
    }

    // Shows part of the grid (0,5) of level 4 and of the tile (1,21) of level 2 below it.
    private void lookThroughATelescope() throws Exception {
        set(manager,"buildFocus",new VssLodFocus(384,5504,64,1000));
    }

    @Test void aTelescopeTargetDoesNotWaitForCoverage() throws Exception {
        open();
        var other=want(outer(3));
        var seen=want(outer(5));
        for (var key:List.of(other,seen)) assertEquals("DEFERRED",offer(key));
        lookThroughATelescope();
        assertEquals("QUEUED",offer(seen));
        build(seen); // The worker checks the hold again.
        assertEquals("DEFERRED",offer(other));
        assertEquals(Set.of(other),held());
    }

    @SuppressWarnings("unchecked")
    @Test void aTelescopeGoesAheadOfHolesAndHeldGrids() throws Exception {
        open();
        var grid=want(outer(3));
        want(outer(5));
        var target=new PredictionTileKey(Level.OVERWORLD,1,21,2);
        var hole=outer(6);
        for (var key:List.of(target,hole)) {
            keys(manager,"desiredKeys").add(key);
            keys(manager,"voxyDetailTargets").add(key);
        }
        assertEquals("DEFERRED",offer(grid));
        lookThroughATelescope();
        var work=(Deque<PredictionTileKey>)get(manager,"voxyDetailWork");
        for (int covered:new int[]{172,211}) { // Below and above the coverage gate.
            set(manager,"loadingDisplayProgress",new PredictionLoadingProgress(234,covered,0,0));
            work.clear();
            work.addAll(List.of(target,hole,grid)); // The planner puts telescope demand first.
            invoke(get(manager,"waits"),"nextTurn");
            assertEquals(true,invoke(manager,"serviceGenerationTurn",0,0,Long.MAX_VALUE));
            queued(target).run();
        }
        assertEquals(Set.of(grid),held());
    }

    @Test void coverageThatStandsStillReleasesUpgradesInRefusalOrder() throws Exception {
        open();
        var first=want(outer(3));
        var second=want(outer(4));
        for (var key:List.of(first,second)) assertEquals("DEFERRED",offer(key));
        quietFor(PredictionTileManager.COVERAGE_STALL_NANOS-MARGIN_NANOS);
        var since=get(manager,"heldSinceNanos");
        assertEquals("DEFERRED",offer(first));
        assertEquals(since,get(manager,"heldSinceNanos"),"another refusal does not restart the timer");
        assertEquals("DEFERRED",turn());
        assertEquals(List.of(first,second),List.copyOf(held()));

        quietFor(PredictionTileManager.COVERAGE_STALL_NANOS);
        assertEquals("DEFERRED",offer(second),"the first refusal keeps its place");
        for (var key:List.of(first,second)) {
            assertEquals("QUEUED",turn());
            build(key); // Coverage is still low when the worker checks again.
        }
        assertTrue(held().isEmpty());
    }

    // Ten frontier parents away from the held grids. Publish through the ordinary loading lane.
    private void publish(int covered) throws Exception {
        var frontier=new ArrayList<PredictionTileKey>();
        for (int x=0;x<10;x++) frontier.add(new PredictionTileKey(Level.OVERWORLD,x,-20,3));
        for (var key:frontier) {
            if (frontier.indexOf(key)<covered) residents(manager).put(key,tile(manager.layout(),key,8));
            else residents(manager).remove(key);
            manager.markCoverageDirty(key);
        }
        set(manager,"mediumCoverage",new PredictionMediumCoverage(Set.copyOf(frontier),Set.copyOf(frontier)));
        var pipeline=new PredictionPlanningPipeline(Runnable::run,(dimension,now)->null);
        set(manager,"planning",pipeline);
        assertTrue(pipeline.loading.request((PredictionLoadingPreparation.Input)invoke(manager,"loadingInput",
                invoke(manager,"schedulingInput",System.nanoTime()))));
        invoke(manager,"publishLoadingWork");
        var progress=(PredictionLoadingProgress)get(manager,"loadingDisplayProgress");
        assertEquals(10,progress.coverageTotal());
        assertEquals(covered,progress.coverageReady());
    }

    @Test void onlyNewCoverageRenewsTheHold() throws Exception {
        open();
        set(manager,"loadingDisplayProgress",PredictionLoadingProgress.INITIALIZING);
        var key=want(outer(3));
        assertEquals("DEFERRED",offer(key));
        quietFor(PredictionTileManager.COVERAGE_STALL_NANOS);
        assertEquals("QUEUED",offer(key),"an unplanned frontier reaches the exit too");
        drop(key);

        publish(3);
        assertEquals("DEFERRED",offer(key));
        quietFor(PredictionTileManager.COVERAGE_STALL_NANOS);
        for (int covered:new int[]{2,3}) {
            publish(covered);
            assertEquals("QUEUED",offer(key),"losing or regaining old coverage is not progress");
            drop(key);
        }
        publish(4);
        assertEquals("DEFERRED",offer(key));

        quietFor(PredictionTileManager.COVERAGE_STALL_NANOS);
        publish(9);
        assertEquals("QUEUED",offer(key));
        drop(key);
        publish(8);
        assertEquals("DEFERRED",offer(key),"a later drop is timed on its own");
    }

    @Test void relocationHoldsUpgradesAgain() throws Exception {
        open();
        var key=want(outer(3));
        assertEquals("DEFERRED",offer(key));
        quietFor(PredictionTileManager.COVERAGE_STALL_NANOS);
        invoke(manager,"abandonOldViewWork");
        assertTrue(held().isEmpty());
        want(key);
        assertEquals("DEFERRED",offer(key));
        assertEquals(Set.of(key),held());
    }

    // The head has no renderer demand. Its last grid step is ordinary, not urgent, work.
    private PredictionTileKey ordinaryHead() throws Exception {
        var head=outer(3);
        residents(manager).put(head,tile(manager.layout(),head,32));
        keys(manager,"desiredKeys").add(head);
        set(manager,"ordinaryTargets",Map.of(head,64));
        set(manager,"terrainTargets",Map.of(head,64));
        return head;
    }

    @SuppressWarnings("unchecked")
    private PredictionTileKey behind(PredictionTileKey head) throws Exception {
        var next=want(outer(4));
        for (var key:List.of(head,next)) assertEquals("DEFERRED",offer(key));
        ((Deque<PredictionTileKey>)get(manager,"voxyDetailWork")).add(next);
        set(manager,"loadingDisplayProgress",new PredictionLoadingProgress(234,211,0,0));
        return next;
    }

    @Test void urgentUpgradePassesAHeadTheCpuBudgetRefused() throws Exception {
        var cpu=new PredictionCpuBudget(()->2,System::nanoTime); // One of the two is for urgent work only.
        open(Level.OVERWORLD,null,cpu);
        var head=ordinaryHead();
        try (var detail=cpu.tryAcquire(false)) {
            assertNotNull(detail);
            var next=behind(head);
            assertEquals("QUEUED",turn());
            drop(next);
            assertEquals(Set.of(head),held());
        }
        assertEquals("QUEUED",turn(),"the head still has the next detail seat");
        drop(head);
    }

    /** The tiles of one landmass that the generator has not decided can be more than a turn looks at. */
    @SuppressWarnings("unchecked")
    @Test void tilesThatMayNotTryAgainYetLeaveTheTurnToTheOthers() throws Exception {
        open();
        var holes=new ArrayList<PredictionTileKey>();
        for (int z=3;z<8;z++) for (int x=-2;x<2;x++) holes.add(new PredictionTileKey(Level.OVERWORLD,x,z,4));
        keys(manager,"desiredKeys").addAll(holes);
        keys(manager,"voxyDetailTargets").addAll(holes);
        var other=holes.removeLast();
        var retries=(Map<PredictionTileKey,Long>)get(manager,"deferredUntil");
        long later=System.nanoTime()+TimeUnit.MINUTES.toNanos(1);
        for (var key:holes) retries.put(key,later);
        var work=(Deque<PredictionTileKey>)get(manager,"voxyDetailWork");
        for (boolean fair:new boolean[]{false,true}) { // A fair turn reads the lane from its end.
            work.clear();
            if (fair) work.add(other);
            work.addAll(holes);
            if (!fair) work.add(other);
            set(manager,"fairGenerationAdmission",fair);
            assertEquals("QUEUED",turn());
            drop(other);
            assertEquals(holes,List.copyOf(work),"behind the others, in their order");
        }
        set(manager,"fairGenerationAdmission",false);
        assertEquals("DEFERRED",turn());

        var grid=want(new PredictionTileKey(Level.OVERWORLD,2,5,4));
        retries.put(grid,later);
        work.addFirst(grid);
        assertEquals("DEFERRED",turn());
        assertEquals(Set.of(grid),held(),"its hold is timed from now on");

        retries.clear();
        assertEquals("QUEUED",turn());
        drop(holes.getFirst());
    }

    @Test void upgradePassesAHeadWaitingForTheCacheLane(@TempDir Path directory) throws Exception {
        var disk=new PredictionDiskCache(directory,1);
        open(Level.OVERWORLD,disk,PredictionCpuBudget.fixed(4));
        var head=ordinaryHead();
        var next=behind(head);
        invoke(disk,"rememberTerrain",PredictionDiskCache.Key.terrain(head.tileX(),head.tileZ(),head.lod()),
                new PredictionDiskCache.TerrainHint(64,0));
        for (int x=0;x<8;x++) keys(manager,"cachePending").add(new PredictionTileKey(Level.OVERWORLD,x,20,0));
        assertEquals("QUEUED",turn());
        drop(next);
        assertEquals(Set.of(head),held());
    }
}
