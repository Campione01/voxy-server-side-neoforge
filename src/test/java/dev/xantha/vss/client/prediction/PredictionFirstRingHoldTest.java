package dev.xantha.vss.client.prediction;

import static dev.xantha.vss.client.prediction.PredictionTeleportSchedulingTest.*;
import static org.junit.jupiter.api.Assertions.*;

import dev.xantha.vss.client.prediction.PredictionTileManager.*;
import dev.xantha.vss.config.VSSClientConfig;
import dev.xantha.vss.networking.payloads.WorldgenProfileS2CPayload.DimensionProfile;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

/**
 * Full grids wait for the base grids within 1,024 blocks in view and for the first plants from 512 blocks out,
 * and always leave two seats for short work. When they need not wait, the level 3 tiles within 2,048 blocks go first.
 */
class PredictionFirstRingHoldTest {
    private static final long MARGIN_NANOS = TimeUnit.SECONDS.toNanos(20);
    private final CountDownLatch release = new CountDownLatch(1);
    private final VSSClientConfig saved = VSSClientConfig.CONFIG;
    private PredictionTileManager manager;
    private ThreadPoolExecutor pool;

    @BeforeAll static void bootstrap() { ClientTerrainSamplerTest.bootstrapMinecraft(); }

    @AfterEach void cleanup() throws Exception {
        try { if (manager!=null) manager.close(); }
        finally { release.countDown(); VSSClientConfig.CONFIG=saved; PredictionCacheTestFiles.awaitBackgroundClose(); }
    }

    private void open(ResourceKey<Level> dimension,PredictionCpuBudget cpu) throws Exception { open(dimension,cpu,1); }

    // Blocked workers keep every admitted task in the queue, for the test to run or drop.
    private void open(ResourceKey<Level> dimension,PredictionCpuBudget cpu,int workers) throws Exception {
        open(dimension,null,cpu,workers);
    }
    private void open(ResourceKey<Level> dimension,PredictionDiskCache disk,PredictionCpuBudget cpu,int workers) throws Exception {
        var config = new VSSClientConfig();
        VSSClientConfig.CONFIG = config;
        config.predictionDecorations = true;
        config.predictionFarDecorations = true;
        config.predictionExactDistanceBlocks = 1024;
        var profile = new DimensionProfile(dimension.location(),42,-64,384,"noise","minecraft:overworld",123);
        var sampler = new ClientTerrainSampler(42,profile) {
            @Override int initialTerrainCellAxis(int lod) { return PredictionWorkOrder.initialCellAxis(lod); }
            @Override boolean supportsFarDecorations() { return true; }
            @Override boolean stagedSurface() { return true; }
        };
        manager = new PredictionTileManager(dimension,sampler,new PredictionMemoryBudget(
                512L*PredictionMemoryBudget.MIB,0,()->Long.MAX_VALUE,System::nanoTime,1),disk,cpu);
        set(manager,"layout",VssLodLayout.of(8192,6,true,false));
        set(manager,"workView",PredictionWorkView.of(8,80,8,0,0,1,70,1.6));
        set(manager,"cameraBlockX",8D);
        set(manager,"cameraBlockZ",8D);
        set(manager,"decorationRange",new PredictionDecorationRange(true,8192,8,8));
        set(manager,"unifiedVoxy",true);
        set(manager,"admissionBatch",true);
        covered(9);
        ((PredictionDispatch<?>)get(manager,"dispatch")).close();
        pool = (ThreadPoolExecutor)get(manager,"executor");
        block(pool,workers);
    }

    private void block(ThreadPoolExecutor pool,int workers) throws Exception {
        pool.setCorePoolSize(1);
        pool.setMaximumPoolSize(workers);
        pool.setCorePoolSize(workers);
        var entered = new CountDownLatch(workers);
        for (int n=0;n<workers;n++) pool.execute(new PredictionTask(null,0,0,()->{
            entered.countDown();
            try { release.await(20,TimeUnit.SECONDS); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }));
        assertTrue(entered.await(5,TimeUnit.SECONDS));
    }

    private void open() throws Exception { open(Level.OVERWORLD,PredictionCpuBudget.fixed(8)); }

    private void covered(int tenths) throws Exception {
        set(manager,"loadingDisplayProgress",new PredictionLoadingProgress(10,tenths,0,0));
    }

    // The camera stands at (8,8) and looks along +z. Level 3 tiles are 512 blocks wide, level 4 tiles 1024.
    private PredictionTileKey at(int x,int z,int lod) throws Exception {
        return new PredictionTileKey((ResourceKey<Level>)get(manager,"dimension"),x,z,lod);
    }
    private PredictionTileKey want(PredictionTileKey key) throws Exception {
        keys(manager,"desiredKeys").add(key);
        keys(manager,"voxyDetailTargets").add(key);
        return key;
    }
    /** Bare terrain on the base grid of eight cells. The renderer asks for the full grid. */
    private PredictionTileKey bare(PredictionTileKey key,long ageNanos) throws Exception {
        int step=manager.layout().tileBlocks(key.lod())/8;
        residents(manager).put(key,new PredictionTile(key,new int[0],new int[0],new ClientColumnSample[0],
                PredictionVoxelFixtures.flat(key,8,step,64),new PredictionDepthBound(64,64),System.nanoTime()-ageNanos,1,8,step));
        return want(key);
    }
    private PredictionTileKey bare(PredictionTileKey key) throws Exception { return bare(key,0); }
    /** The same grid with its first template plants. */
    private PredictionTileKey planted(PredictionTileKey key) throws Exception { return planted(key,8); }
    /** With 64 cells the tile has its final grid. */
    private PredictionTileKey planted(PredictionTileKey key,int cells) throws Exception {
        var parent=PredictionVoxelCacheTest.tile(key,cells,true);
        var raw=parent.data().voxyTile;
        parent.data().voxyTile=new PredictionVoxySource.Tile(key,raw.baseX(),raw.baseZ(),raw.span(),cells,raw.step(),
                raw.columns(),raw.features(),raw.terrainBytes(),true,1,null,true,raw.step(),1);
        residents(manager).put(key,parent);
        return want(key);
    }

    private void nextPass() throws Exception { invoke(get(manager,"waits"),"nextTurn"); }
    private String offer(PredictionTileKey key) throws Exception {
        nextPass();
        return invoke(manager,"enqueue",key,0,0,false,false).toString();
    }
    private String rendererLane() throws Exception {
        nextPass();
        return invoke(manager,"serviceVoxyDetails",0,0,Long.MAX_VALUE).toString();
    }
    private Object generationTurn() throws Exception {
        nextPass();
        return invoke(manager,"serviceGenerationTurn",0,0,Long.MAX_VALUE);
    }
    @SuppressWarnings("unchecked")
    private void queue(PredictionTileKey... work) throws Exception {
        var lane=(Deque<PredictionTileKey>)get(manager,"voxyDetailWork");
        lane.clear();
        lane.addAll(List.of(work));
    }
    @SuppressWarnings("unchecked")
    private void prepare(PredictionTileKey... work) throws Exception {
        var lane=(Collection<PredictionSchedulePreparation.Request>)get(manager,"preparedWork");
        for (var key:work) lane.add(new PredictionSchedulePreparation.Request(key,false,0,0));
    }
    private void hint(PredictionTileKey key) throws Exception { invoke(manager,"queueSurfaceCompletion",key); }

    private LegacyGridWait.Ticket waitForInput(PredictionTileKey key) throws Exception {
        // Here the producer is only told to forget a ticket.
        var waits=new LegacyGridWait((LegacyGridWait.Producer)Proxy.newProxyInstance(LegacyGridWait.class.getClassLoader(),
                new Class<?>[]{LegacyGridWait.Producer.class},(proxy,method,args)->null));
        set(manager,"gridWait",waits);
        var stamp=new LegacyGridWait.Stamp(key,(ClientTerrainSampler)get(manager,"sampler"),manager.layout(),
                (long)get(manager,"navigationGeneration"),((AtomicLong)get(manager,"meshRevision")).get(),0,
                (int)get(manager,"surfaceSettings"),residents(manager).get(key).revision(),
                64,manager.layout().tileBlocks(key.lod())/64,false,false);
        var samples=new ClientColumnSample[1];
        var hold=((PredictionSuspendedSamples)get(manager,"suspendedSamples")).reserveGrid(
                (PredictionCpuBudget)get(manager,"cpuBudget"),(PredictionMemoryBudget)get(manager,"memoryBudget"),samples,false);
        var mailbox=new LegacyGridWait.Mailbox(waits.notified);
        var ticket=new LegacyGridWait.Ticket(stamp,0,0,true,0,null,samples,hold,mailbox);
        ticket.subscription=new LegacyGridWait.Notice(null,"PENDING",mailbox.id,1,1,1);
        invoke(manager,"releaseGrid",ticket);
        assertFalse(ticket.ready);
        assertSame(ticket,waits.parked.get(key));
        return ticket;
    }

    private void inputArrived(LegacyGridWait.Ticket ticket) throws Exception {
        ticket.mailbox.accept(new LegacyGridWait.Notice(null,"READY",ticket.mailbox.id,1,1,1));
        invoke(manager,"drainGrids",Long.MAX_VALUE);
        assertTrue(ticket.ready);
    }

    /** This full grid gave its seat back to wait for a tile of the terrain mod, and the tile has come. */
    private LegacyGridWait.Ticket pause(PredictionTileKey key) throws Exception {
        var ticket=waitForInput(key);
        inputArrived(ticket);
        return ticket;
    }

    private PredictionTask take(PredictionTileKey expected) throws Exception {
        assertEquals(1,pool.getQueue().size());
        var task=(PredictionTask)pool.getQueue().remove();
        assertEquals(expected,get(task,"key"));
        return task;
    }
    private void drop(PredictionTileKey key) throws Exception {
        for (var task:List.copyOf(pool.getQueue())) {
            if (!key.equals(get(task,"key"))) continue;
            assertTrue(pool.getQueue().remove(task));
            ((PredictionTask)task).releaseAdmission();
            keys(manager,"pending").remove(key);
            keys(manager,"surfacePending").remove(key);
            return;
        }
        fail("not admitted: "+key);
    }

    @Test void fullGridsWaitForTheBaseAndPlantsOfTheFirstRing() throws Exception {
        open();
        var ring=want(at(0,2,3)); // 1016 blocks ahead, without terrain
        var near=bare(at(0,1,4));
        var medium=planted(at(1,4,3));
        var distant=bare(at(0,3,4));
        var grids=List.of(near,medium,distant);
        for (var key:grids) assertEquals("DEFERRED",offer(key));
        bare(ring);
        for (var key:grids) assertEquals("DEFERRED",offer(key),"the ring has terrain but no plants");
        assertEquals(0,manager.pendingCount());
        planted(ring,64); // With fewer cells its own full grid would go before the distant one.
        for (var key:grids) {
            assertEquals("QUEUED",offer(key));
            drop(key);
        }
    }

    /** The renderer lane admits these full grids one after the other, and each is published before the next turn. */
    private void fullGridsFollow(List<PredictionTileKey> order) throws Exception {
        for (var key:order) {
            assertEquals("QUEUED",rendererLane());
            take(key).releaseAdmission();
            keys(manager,"pending").remove(key);
            planted(key,64);
        }
    }

    @Test void nearGridsReturnFirstThenDistantOnesInRefusalOrder() throws Exception {
        open();
        var ring=bare(at(0,2,3));
        var closest=bare(at(0,1,4));
        var close=bare(at(0,2,4)); // 2040 blocks away
        var first=bare(at(0,4,4));
        var second=bare(at(0,3,4));
        for (var key:List.of(first,second,close,closest)) assertEquals("DEFERRED",offer(key));
        assertEquals("DEFERRED",rendererLane());
        planted(ring);
        fullGridsFollow(List.of(ring,closest,close,first,second));
        assertEquals("DEFERRED",rendererLane());
    }

    // The children are complete. The last plan of the view does not list the parent yet, so it is not asked for itself.
    private void finishChildren(PredictionTileKey parent) throws Exception {
        for (int i=0;i<4;i++) {
            var child=at(parent.tileX()*2+(i&1),parent.tileZ()*2+(i>>1),parent.lod()-1);
            residents(manager).put(child,tile(manager.layout(),child,64));
        }
    }

    @Test void aGridThatItsChildrenCoverMeanwhileLosesItsPlace() throws Exception {
        open();
        var ring=bare(at(0,2,3));
        var close=bare(at(0,2,4));
        var first=bare(at(0,4,4));
        var second=bare(at(0,3,4));
        var third=bare(at(0,5,4));
        for (var key:List.of(first,second,third,close)) assertEquals("DEFERRED",offer(key));
        planted(ring,64); // With fewer cells its own full grid would go before all of these.
        for (var key:List.of(close,first)) {
            finishChildren(key);
            assertEquals("DEFERRED",offer(key),"nothing is left to build for it");
        }
        assertEquals("QUEUED",offer(second),"it is the first that still has work");
        drop(second);
        assertEquals("QUEUED",rendererLane());
        take(third);
    }

    @Test void aMissingParentThatItsChildrenCoverIsNoGapOfTheRing() throws Exception {
        open();
        var ring=want(at(0,2,3));
        var grid=bare(at(0,3,4));
        assertEquals("DEFERRED",offer(grid));
        finishChildren(ring);
        assertEquals("DEFERRED",offer(ring),"no base grid will come");
        assertEquals("QUEUED",offer(grid));
    }

    @Test void nearStandInsGetTheFirstFullGridsOnceTheRingIsDone() throws Exception {
        open();
        var ring=bare(at(0,2,3));
        var near=bare(at(0,0,4)); // The player stands on it.
        var distant=bare(at(0,3,4));
        for (var key:List.of(distant,near)) assertEquals("DEFERRED",offer(key));
        // 8, 504, 1134, 1528 and 2040 blocks away. No lane has asked for their full grids yet.
        var closest=bare(at(-1,0,3));
        var close=planted(at(0,1,3));
        var outer=planted(at(1,2,3));
        var far=planted(at(0,3,3));
        var last=planted(at(0,4,3));
        // 1141 blocks away. Its own plants come before its full grid.
        var unplanted=bare(at(-2,2,3));
        assertEquals("DEFERRED",rendererLane());
        planted(ring);
        fullGridsFollow(List.of(closest,close,ring,outer,far,last,near,distant));
        assertEquals("DEFERRED",rendererLane());
        planted(unplanted);
        fullGridsFollow(List.of(unplanted));
    }

    @SuppressWarnings("unchecked")
    @Test void aStandInWhoseInputIsNotReadyLeavesItsTurnToTheNextOne() throws Exception {
        open();
        var near=bare(at(0,0,4));
        var closest=bare(at(-1,0,3));
        var close=planted(at(0,1,3));
        var ring=bare(at(0,2,3));
        assertEquals("DEFERRED",offer(near));
        planted(ring);
        var retries=(Map<PredictionTileKey,Long>)get(manager,"deferredUntil");
        retries.put(closest,System.nanoTime()+TimeUnit.MINUTES.toNanos(1));
        queue(closest);
        fullGridsFollow(List.of(close,ring,near));
        assertEquals("DEFERRED",rendererLane());
        assertEquals(List.of(closest),List.copyOf((Deque<PredictionTileKey>)get(manager,"voxyDetailWork")));
        retries.put(closest,System.nanoTime());
        assertEquals("QUEUED",rendererLane());
        take(closest);
    }

    @Test void nearStandInsWaitForTheRingToo() throws Exception {
        open();
        bare(at(0,2,3));
        var closest=bare(at(-1,0,3));
        var close=planted(at(0,1,3));
        var near=bare(at(0,1,4));
        assertEquals("DEFERRED",offer(near));
        assertEquals("DEFERRED",rendererLane());
        assertEquals(0,manager.pendingCount());
        quietFor(PredictionTileManager.COVERAGE_STALL_NANOS);
        fullGridsFollow(List.of(closest,close,near));
    }

    @Test void aDirtyStandInIsRepairedUpToItsFinalGrid() throws Exception {
        open();
        var ring=bare(at(0,2,3));
        var distant=bare(at(0,3,4));
        assertEquals("DEFERRED",offer(distant));
        planted(ring,64);
        var close=planted(at(0,1,3));
        for (int cells:new int[]{16,32,64}) {
            keys(manager,"dirtyTiles").add(close); // Another capture came after the last repair.
            assertEquals("QUEUED",rendererLane());
            assertEquals(cells,invoke(manager,"terrainCellAxis",close,residents(manager).get(close),64));
            take(close).releaseAdmission();
            keys(manager,"pending").remove(close);
            planted(close,cells);
        }
        fullGridsFollow(List.of(distant));
    }

    @Test void aDirtyTileUnderFinishedChildrenIsNoStandIn() throws Exception {
        open();
        var ring=bare(at(0,2,3));
        var distant=bare(at(0,3,4));
        assertEquals("DEFERRED",offer(distant));
        planted(ring,64);
        var covered=planted(at(0,1,3));
        keys(manager,"dirtyTiles").add(covered);
        for (var child:List.of(at(0,2,2),at(1,2,2),at(0,3,2),at(1,3,2))) planted(child,64);
        fullGridsFollow(List.of(distant));
    }

    @Test void aStandInThatItsChildrenCoverLosesItsPlace() throws Exception {
        open();
        var standIn=bare(at(-1,0,3));
        var distant=bare(at(0,3,4));
        assertEquals("DEFERRED",offer(distant),"the stand-in goes first");
        finishChildren(standIn);
        assertEquals("QUEUED",offer(distant));
        drop(distant);
        assertEquals("DEFERRED",rendererLane(),"nothing is left to build for it");
    }

    @Test void anL3TakesItsOwnPlantsBeforeItsFullGrid() throws Exception {
        open();
        // At 1134 blocks a full grid ends the wide preview. Beyond the exact distance it does not.
        plantsComeFirst(at(1,2,3));
        assertEquals("QUEUED",offer(bare(at(0,5,3))),"beyond the wide tiles that stand in for finer ones");
    }

    @Test void aWideTileBeyondTheExactDistanceTakesItsPlantsFirstToo() throws Exception {
        open();
        plantsComeFirst(at(0,4,3)); // 2040 blocks away
    }

    private void plantsComeFirst(PredictionTileKey key) throws Exception {
        assertEquals("DEFERRED",offer(bare(key)));
        bare(key,PredictionTileManager.COVERAGE_STALL_NANOS);
        assertEquals("QUEUED",offer(key),"plants that do not come cannot hold it forever");
        drop(key);
        assertEquals("DEFERRED",offer(bare(key)));
        assertEquals("QUEUED",offer(planted(key)));
        drop(key);
    }

    @Test void aTelescopeTargetDoesNotWait() throws Exception {
        open();
        want(at(0,2,3));
        var other=bare(at(0,1,4));
        var seen=bare(at(0,5,4));
        for (var key:List.of(other,seen)) assertEquals("DEFERRED",offer(key));
        set(manager,"buildFocus",new VssLodFocus(384,5504,64,1000));
        assertEquals("QUEUED",offer(seen));
        assertEquals("DEFERRED",offer(other));
    }

    @Test void theEndDoesNotWait() throws Exception {
        open(Level.END,PredictionCpuBudget.fixed(8));
        want(at(0,2,3));
        for (var key:List.of(bare(at(0,1,4)),bare(at(0,3,4)))) assertEquals("QUEUED",offer(key));
    }

    private void quietFor(long nanos) throws Exception { set(manager,"ringSinceNanos",System.nanoTime()-nanos); }

    @Test void onlyProgressOfTheRingRenewsTheWait() throws Exception {
        open();
        covered(8);
        var first=bare(at(0,2,3));
        var second=bare(at(-1,2,3));
        var grid=bare(at(0,1,4));
        assertEquals("DEFERRED",offer(grid));
        quietFor(PredictionTileManager.COVERAGE_STALL_NANOS-MARGIN_NANOS);
        assertEquals("DEFERRED",offer(grid));
        quietFor(PredictionTileManager.COVERAGE_STALL_NANOS);
        covered(9);
        assertEquals("DEFERRED",offer(grid),"only covered terrain can ask for all its plants");
        quietFor(PredictionTileManager.COVERAGE_STALL_NANOS);
        planted(first);
        assertEquals("DEFERRED",offer(grid),"one gap less");

        quietFor(PredictionTileManager.COVERAGE_STALL_NANOS);
        for (int tenths:new int[]{8,9}) {
            covered(tenths);
            assertEquals("QUEUED",offer(grid),"coverage renews the wait once");
            drop(grid);
        }
        bare(first);
        assertEquals("QUEUED",offer(grid));
        drop(grid);
        planted(first);
        assertEquals("QUEUED",offer(grid),"losing and regaining plants is not progress");
        drop(grid);

        planted(second);
        assertEquals("QUEUED",offer(grid));
        drop(grid);
        bare(second);
        assertEquals("DEFERRED",offer(grid),"a later gap is timed on its own");
    }

    @Test void aQueuedGridChecksTheRingAgainBeforeItsFirstLease() throws Exception {
        open();
        var grid=bare(at(0,1,4));
        assertEquals("QUEUED",offer(grid));
        var ring=want(at(0,2,3));
        nextPass();
        take(grid).run();
        assertEquals(0,manager.pendingCount());
        assertEquals(0,manager.failedTileCount(),"the build did not start");
        assertEquals("DEFERRED",offer(grid));
        planted(ring);
        assertEquals("QUEUED",offer(grid));
    }

    private void leavesTwoSeats(PredictionCpuBudget cpu,int seats) throws Exception {
        open(Level.OVERWORLD,cpu);
        var grids=new ArrayList<PredictionTileKey>();
        for (int z=3;z<6;z++) for (int x=-1;x<1;x++) grids.add(bare(at(x,z,4)));
        for (int n=0;n<seats-2;n++) assertEquals("QUEUED",offer(grids.get(n)));
        var next=grids.get(seats-2);
        assertEquals("DEFERRED",offer(next));
        for (int x=0;x<2;x++) assertEquals("QUEUED",offer(want(at(x,5,2))),"a base grid has a seat");
        assertEquals("CPU_BUSY",offer(want(at(2,5,2))));
        assertEquals("CPU_BUSY",offer(next));
        drop(grids.getFirst());
        assertEquals("QUEUED",offer(next));
    }

    @Test void fullGridsLeaveTwoSeats() throws Exception { leavesTwoSeats(PredictionCpuBudget.fixed(7),7); }

    @Test void aSmallerBudgetLeavesTwoSeatsToo() throws Exception { leavesTwoSeats(PredictionCpuBudget.fixed(3),3); }

    @Test void localGenerationSeatsAreNotCounted() throws Exception {
        var cpu=new PredictionCpuBudget(()->8,()->0L);
        cpu.observeLocalGeneration(true,1);
        leavesTwoSeats(cpu,7);
    }

    @Test void fullGridsAndRingPreviewsUseTheSmallerOfCpuSeatsAndHeadroom() throws Exception {
        var cpu=new PredictionCpuBudget(()->8,()->0L);
        open(Level.OVERWORLD,cpu);
        want(at(0,2,3));
        assertEquals("DEFERRED",offer(bare(at(0,1,4))));
        var headroom=(PredictionHeadroom)get(manager,"headroom");
        long step=500_000_000L;
        for (int i=0;i<=2;i++) headroom.sample(8,PredictionPerformanceProfile.MEDIUM,i*step,i*step*15,16);
        assertEquals(7,headroom.limit());
        assertAll(() -> assertEquals(5,invoke(manager,"freeFullGridSeats")),
                () -> assertEquals(4,invoke(manager,"secondLimit")));
        cpu.observeLocalGeneration(true,2);
        assertEquals(4,invoke(manager,"freeFullGridSeats"));
        assertEquals(3,invoke(manager,"secondLimit"));
    }

    @Test void repairingAFullGridTakesOneOfTheirSeats() throws Exception {
        open(Level.OVERWORLD,PredictionCpuBudget.fixed(3));
        var repair=want(at(0,3,4));
        residents(manager).put(repair,tile(manager.layout(),repair,64));
        keys(manager,"dirtyTiles").add(repair);
        assertEquals("QUEUED",offer(repair));
        var grid=bare(at(0,4,4));
        assertEquals("DEFERRED",offer(grid));
        drop(repair);
        assertEquals("QUEUED",offer(grid));
    }

    @Test void aMissingBaseGridOfTheRingTakesTheFirstTurn() throws Exception {
        open();
        var base=want(at(0,2,3));
        var fine=bare(at(0,5,2)); // 1272 blocks away
        queue(base,fine);
        set(manager,"nearGenerationAdmissions",3); // The fair turn starts at the tail.
        assertEquals(true,generationTurn());
        take(base);
    }

    @Test void theRingRepairsItsDirtyTilesOneAtATimeAfterItsMissingGrids() throws Exception {
        open();
        // With templates only, a tile on cells of 16 blocks can still take its preview. The lane for coarse repairs
        // leaves it alone.
        set(manager,"nearPreload",new PredictionNearPreload(0,0,16));
        assertEquals(true,invoke(manager,"templatesOnly"));
        var missing=want(at(0,2,3)); // 1016 blocks away
        // 713 and 724 blocks away, still without plants.
        var first=at(1,1,3);
        var second=at(-2,1,3);
        for (var key:List.of(first,second)) {
            residents(manager).put(want(key),tile(manager.layout(),key,32));
            keys(manager,"dirtyTiles").add(key);
        }
        var fine=bare(at(0,5,2)); // 1272 blocks away
        queue(fine);
        for (var key:List.of(missing,first,fine)) {
            assertEquals(true,generationTurn());
            take(key);
        }
        keys(manager,"dirtyTiles").remove(first);
        keys(manager,"pending").remove(first);
        assertEquals(true,generationTurn());
        take(second);
    }

    @Test void heldGridsDoNotUseUpTheScanWindow() throws Exception {
        open();
        covered(8);
        var work=new ArrayList<PredictionTileKey>();
        for (int z=3;z<8;z++) for (int x=-1;x<1;x++) work.add(planted(at(x,z,4)));
        for (var key:work) assertEquals("DEFERRED",offer(key));
        var base=want(at(0,5,2));
        work.add(base);
        queue(work.toArray(PredictionTileKey[]::new));
        assertEquals("QUEUED",rendererLane());
        take(base);
    }

    @Test void theFirstRefusalOfAGridUsesNoPartOfTheScanWindow() throws Exception {
        open();
        covered(8);
        var work=new ArrayList<PredictionTileKey>();
        for (int z=3;z<8;z++) for (int x=-1;x<1;x++) work.add(planted(at(x,z,4)));
        var base=want(at(0,5,2));
        work.add(base);
        queue(work.toArray(PredictionTileKey[]::new));
        assertEquals("QUEUED",rendererLane());
        take(base);
        assertEquals(Set.copyOf(work.subList(0,10)),keys(manager,"outerUpgrades"),"they still get their full grids back");
    }

    @Test void gridsWithoutPlantsHideNoShortWorkWhileAPreviewRuns() throws Exception {
        open(Level.OVERWORLD,PredictionCpuBudget.fixed(8),8);
        covered(8);
        var preview=bare(at(0,2,3));
        hint(preview);
        assertEquals(true,generationTurn());
        var work=new ArrayList<PredictionTileKey>();
        for (int z=3;z<8;z++) for (int x=-1;x<1;x++) work.add(bare(at(x,z,4)));
        var base=want(at(0,5,2));
        work.add(base);
        queue(work.toArray(PredictionTileKey[]::new));
        assertEquals("QUEUED",rendererLane());
        assertEquals(Set.of(preview,base),keys(manager,"pending"));

        drop(base);
        drop(preview);
        set(manager,"nextCanopyTurn",0L);
        assertEquals("QUEUED",rendererLane());
        assertTrue((boolean)get(take(work.getFirst()),"surface"),"the nearest one is still the first to get its plants");
    }

    @Test void gridsWithoutASeatKeepTheirOrderAndHideNoShortWork() throws Exception {
        open(Level.OVERWORLD,PredictionCpuBudget.fixed(3)); // one full grid at a time
        var work=new ArrayList<PredictionTileKey>();
        for (int z=3;z<8;z++) for (int x=-1;x<1;x++) work.add(planted(at(x,z,4)));
        var running=work.getFirst();
        assertEquals("QUEUED",offer(running));
        var base=want(at(0,5,2));
        work.add(base);
        queue(work.toArray(PredictionTileKey[]::new));
        assertEquals("QUEUED",rendererLane());
        drop(base);
        drop(running);
        assertEquals("QUEUED",rendererLane());
        take(work.get(1));
    }

    @SuppressWarnings("unchecked")
    @Test void aPausedGridWhoseTileCameTakesTheNextPlace() throws Exception {
        open(Level.OVERWORLD,PredictionCpuBudget.fixed(3)); // one full grid at a time
        var running=planted(at(-1,5,4));
        assertEquals("QUEUED",offer(running));
        var paused=planted(at(-1,4,4));
        var ticket=pause(paused);
        // These have not started. There is one in each place where a turn looks for work. The paused grid is in none
        // of them: a plan that was made while it ran leaves it out.
        var ring=want(at(0,2,3));
        assertEquals("DEFERRED",offer(planted(at(0,4,4))));
        planted(ring,64);
        var near=planted(at(0,4,3));
        ((Collection<PredictionTileKey>)get(manager,"nearbyRendererGridWork")).add(near);
        queue(planted(at(0,5,4)));
        prepare(planted(at(-1,3,4)));

        assertEquals(false,generationTurn(),"it takes no seat of the short work");
        drop(running);
        assertEquals(true,generationTurn());
        var resumed=take(paused);
        assertEquals(false,generationTurn());
        assertSame(ticket,((LegacyGridWait)get(manager,"gridWait")).take(ticket.stamp));
        resumed.releaseAdmission();
        assertEquals(true,generationTurn());
        take(near);
    }

    @SuppressWarnings("unchecked")
    @Test void aPausedGridInItsBackoffLendsItsPlace() throws Exception {
        open(Level.OVERWORLD,PredictionCpuBudget.fixed(3));
        var paused=bare(at(0,3,4));
        var other=bare(at(0,4,4));
        pause(paused);
        assertEquals("DEFERRED",offer(other));
        ((Map<PredictionTileKey,Long>)get(manager,"deferredUntil")).put(paused,System.nanoTime()+TimeUnit.MINUTES.toNanos(1));
        assertEquals("QUEUED",offer(other));
    }

    @SuppressWarnings("unchecked")
    @Test void aWaitingGridUnderThePlayerDoesNotPutHiddenWorkBeforeVisiblePlants() throws Exception {
        open(Level.OVERWORLD,PredictionCpuBudget.fixed(8),8);
        var ring=want(at(0,2,3));
        assertEquals("QUEUED",offer(ring),"full grids wait until it has terrain and plants");
        var waiting=bare(at(0,0,4));
        var plants=Set.of(at(-1,2,2),at(0,2,2),at(1,2,2));
        for (var key:plants) hint(bare(key));
        var behind=Set.of(want(at(0,-2,2)),want(at(1,-2,2)));
        queue(waiting,at(0,-2,2));
        prepare(waiting,at(1,-2,2));

        var admitted=new LinkedHashSet<PredictionTileKey>();
        for (int n=0;n<5;n++) {
            assertEquals(true,generationTurn());
            for (var task:pool.getQueue()) admitted.add((PredictionTileKey)get(task,"key"));
        }
        admitted.remove(ring);
        var order=List.copyOf(admitted);
        assertEquals(plants,Set.copyOf(order.subList(0,3)));
        assertEquals(behind,Set.copyOf(order.subList(3,5)));
        assertEquals(waiting,((Deque<PredictionTileKey>)get(manager,"voxyDetailWork")).peekFirst());
        assertEquals(waiting,((Deque<PredictionSchedulePreparation.Request>)get(manager,"preparedWork")).peekFirst().key());
    }

    private List<PredictionTileKey> nearest(int count,int lod,int band,int fromBlocks) throws Exception {
        var tiles=new ArrayList<PredictionTileKey>();
        for (var key:PredictionWorkOrder.closeTiles(Level.OVERWORLD,manager.layout(),lod,8,8,8192))
            if (band==(int)invoke(manager,"classifyView",key)
                    && PredictionWorkOrder.distanceSquared(key,manager.layout(),8,8)>=(double)fromBlocks*fromBlocks) tiles.add(key);
        return tiles.subList(0,count);
    }

    private void gapsBehindAHundredWaitingGridsComeFirst(boolean renderer) throws Exception {
        open(Level.OVERWORLD,PredictionCpuBudget.fixed(8),8);
        var ring=want(at(0,2,3));
        assertEquals("QUEUED",offer(ring),"full grids wait until it has terrain and plants");
        var work=new ArrayList<PredictionTileKey>();
        for (var key:nearest(100,3,PredictionWorkView.VISIBLE,1024)) {
            assertEquals("DEFERRED",offer(planted(key)));
            work.add(key);
        }
        var gaps=nearest(8,4,PredictionWorkView.VISIBLE,6144);
        for (var key:gaps) work.add(want(key));
        if (renderer) queue(work.toArray(PredictionTileKey[]::new));
        else prepare(work.toArray(PredictionTileKey[]::new));
        for (var key:nearest(40,2,PredictionWorkView.BUFFER,1024)) hint(bare(key)); // just outside the view

        var admitted=new ArrayList<PredictionTileKey>();
        for (int n=0;n<14;n++) {
            assertEquals(true,generationTurn());
            for (var key:List.copyOf(keys(manager,"pending"))) {
                if (key.equals(ring)) continue;
                drop(key);
                planted(key); // done before the next turn
                admitted.add(key);
            }
        }
        assertEquals(14,admitted.size());
        assertTrue(admitted.containsAll(gaps),()->"admitted "+admitted);
    }

    @Test void gapsBehindWaitingGridsOfTheRendererComeFirst() throws Exception {
        gapsBehindAHundredWaitingGridsComeFirst(true);
    }

    @Test void gapsBehindWaitingGridsOfThePlanComeFirst() throws Exception {
        gapsBehindAHundredWaitingGridsComeFirst(false);
    }

    @Test void aWaitingGridWithAFinishedCopyOnDiskGoesBeforeHiddenPlants(@TempDir Path directory) throws Exception {
        var disk=new PredictionDiskCache(directory,1);
        open(Level.OVERWORLD,disk,PredictionCpuBudget.fixed(8),8);
        var restores=(ThreadPoolExecutor)get(manager,"cacheExecutor");
        block(restores,1);
        assertEquals("QUEUED",offer(want(at(0,2,3))),"full grids wait until it has terrain and plants");
        var rendered=planted(at(-1,3,4));
        var planned=planted(at(0,3,4));
        for (var key:List.of(rendered,planned)) {
            assertEquals("DEFERRED",offer(key));
            invoke(disk,"rememberTerrain",PredictionDiskCache.Key.terrain(key.tileX(),key.tileZ(),key.lod()),
                    new PredictionDiskCache.TerrainHint(64,0));
        }
        queue(rendered);
        prepare(planned);
        for (var key:nearest(2,2,PredictionWorkView.BUFFER,1024)) hint(bare(key));
        set(manager,"nextCanopyTurn",(long)get(manager,"generationEnqueues")+3); // only lane 0 offers the plants

        for (int n=0;n<2;n++) assertEquals(true,generationTurn());
        var restored=new HashSet<PredictionTileKey>();
        for (var task:restores.getQueue()) restored.add((PredictionTileKey)get(task,"key"));
        assertEquals(Set.of(rendered,planned),restored);
    }

    @Test void aHeldNearGridReservesNoDetailSlot() throws Exception {
        open();
        pool.setMaximumPoolSize(4);
        pool.setCorePoolSize(4);
        want(at(0,2,3));
        queue(bare(at(0,1,4)));
        var far=bare(at(100,0,0));
        var slots=new ArrayList<AutoCloseable>();
        try {
            for (int n=0;n<4;n++) {
                var slot=(AutoCloseable)invoke(manager,"tryReserveBuildSlots",far,false,false);
                assertNotNull(slot,"slot "+n);
                slots.add(slot);
            }
        } finally { for (var slot:slots) slot.close(); }
    }

    /** What the planner makes of these renderer targets once they have waited longer than a small turn asks for. */
    private void plan(PredictionTileKey... targets) throws Exception {
        planAt(8,80,8,targets);
    }

    private void planAt(double x, double y, double z, PredictionTileKey... targets) throws Exception {
        var pipeline=new PredictionPlanningPipeline(Runnable::run,(dimension,now)->null);
        set(manager,"planning",pipeline);
        var since=new HashMap<PredictionTileKey,Long>();
        for (var key:targets) since.put(key,System.nanoTime()-TimeUnit.SECONDS.toNanos(3));
        assertTrue(pipeline.details.request(new PredictionVoxyWorkPreparation.Input(manager.layout(),null,
                (PredictionWorkView)get(manager,"workView"),x,y,z,1000,-64,384,768,0,0,Set.of(targets),Set.of(),Set.of(),Set.of(),
                new RenderSnapshot(Level.OVERWORLD,manager.layout(),Map.copyOf(residents(manager)),Map.of()),Map.of(),1024,true,
                Map.of(),Map.of(),Set.of(),(PredictionDecorationRange)get(manager,"decorationRange"),Set.of(),Set.of(),since,
                PredictionNearPreload.OFF)));
        invoke(manager,"publishVoxyWork");
    }

    @Test void flightEndFinishesNearbyGridsBeforeTheLake() throws Exception {
        open();
        double x=-15499.5, y=420, z=-12107, pitch=Math.toRadians(18);
        set(manager,"cameraBlockX",x);
        set(manager,"cameraBlockY",y);
        set(manager,"cameraBlockZ",z);
        set(manager,"workView",PredictionWorkView.of(x,y,z,0,-Math.sin(pitch),-Math.cos(pitch),77,1.6));
        set(manager,"decorationRange",new PredictionDecorationRange(true,8192,(int)Math.floor(x),(int)z));
        var local=List.of(planted(at(-31,-24,3)),planted(at(-31,-25,3)),planted(at(-31,-26,3)));
        var lake=planted(at(-31,-27,3));
        var parent=planted(at(-16,-14,4));
        planAt(x,y,z,local.get(0),local.get(1),local.get(2),lake,parent);
        // The next ordinary turn is the expansion turn. Count one time unit per 128x128 source tile.
        set(manager,"nearGenerationAdmissions",1);
        var finished=new LinkedHashMap<PredictionTileKey,Integer>();
        int elapsed=0;
        while (elapsed<128 && finished.size()<5) {
            nextPass();
            if (!(boolean)invoke(manager,"serviceGenerationTurn",(int)Math.floor(x/16),(int)Math.floor(z/16),Long.MAX_VALUE)) {
                elapsed++;
                continue;
            }
            var task=(PredictionTask)pool.getQueue().element();
            var key=(PredictionTileKey)get(task,"key");
            assertFalse((boolean)get(task,"surface"));
            assertEquals(64,invoke(manager,"terrainCellAxis",key,residents(manager).get(key),invoke(manager,"targetCellAxis",key)));
            drop(key);
            planted(key,64);
            int side=manager.layout().tileBlocks(key.lod())/128;
            elapsed+=side*side;
            assertNull(finished.put(key,elapsed));
        }
        System.out.println("Flight end completion times " + finished);
        assertEquals(5,finished.size());
        assertTrue(elapsed<=128);
        int ring=local.stream().mapToInt(finished::get).max().orElseThrow();
        assertTrue(ring<Math.min(finished.get(lake),finished.get(parent)),finished.toString());
    }

    @SuppressWarnings("unchecked")
    @Test void waitingForNearbyInputLeavesTheWorkerFreeForCoarseCoverage() throws Exception {
        open();
        var waiting=planted(at(0,1,3));
        var active=planted(at(-1,1,3));
        keys(manager,"pending").add(active);
        var far=planted(at(0,2,4));
        var coarse=want(at(0,3,4));
        var retries=(Map<PredictionTileKey,Long>)get(manager,"deferredUntil");
        retries.put(waiting,System.nanoTime()+TimeUnit.MINUTES.toNanos(1));
        queue(far,waiting,coarse);
        assertEquals("QUEUED",rendererLane());
        drop(coarse);
        assertEquals("DEFERRED",offer(far));
        keys(manager,"pending").remove(active);
        planted(active,64);
        assertEquals("DEFERRED",offer(far),"the tile in backoff still needs its grid");
        var since=get(manager,"nearGridProgressNanos");
        retries.remove(waiting);
        assertEquals("DEFERRED",offer(far));
        assertEquals(since,get(manager,"nearGridProgressNanos"),"leaving backoff is not progress");
        fullGridsFollow(List.of(waiting,far));
    }

    @Test void nearbyTicketKeepsItsTurnWhileCoarseCoverageContinues() throws Exception {
        open();
        var near=planted(at(0,1,3));
        var ticket=waitForInput(near);
        var far=planted(at(0,3,4));
        var coarse=want(at(0,4,4));
        assertEquals("DEFERRED",offer(far),"an unready ticket still counts on first sight");
        queue(far,coarse);
        assertEquals("QUEUED",rendererLane());
        assertEquals(Set.of(coarse),keys(manager,"pending"));
        drop(coarse);

        long since=System.nanoTime()-TimeUnit.SECONDS.toNanos(10);
        set(manager,"nearGridProgressNanos",since);
        assertFalse(ticket.ready);
        assertEquals("DEFERRED",offer(far));
        assertTrue(pool.getQueue().isEmpty());
        inputArrived(ticket);
        assertEquals("QUEUED",rendererLane());
        assertEquals(Set.of(near),keys(manager,"pending"));
        assertEquals(since,get(manager,"nearGridProgressNanos"),"notification alone is not completion");
        assertSame(ticket,((LegacyGridWait)get(manager,"gridWait")).take(ticket.stamp));
        assertEquals("DEFERRED",offer(far),"the near grid has not published yet");
        drop(near);
        publishTerrain(PredictionVoxelCacheTest.tile(near,64,true));
        assertEquals("QUEUED",rendererLane());
        drop(far);
    }

    @Test void stalledTicketReleasesTheDistantGridWithoutASecondRequest() throws Exception {
        open();
        var ticket=waitForInput(planted(at(0,1,3)));
        var far=planted(at(0,3,4));
        assertEquals("DEFERRED",offer(far));
        long since=System.nanoTime()-PredictionTileManager.NEAR_GRID_STALL_NANOS;
        set(manager,"nearGridProgressNanos",since);
        assertEquals("QUEUED",rendererLane());
        assertFalse(ticket.ready);
        assertEquals(since,get(manager,"nearGridProgressNanos"));
        drop(far);
        publishTerrain(PredictionVoxelCacheTest.tile(far,64,true));
    }

    @SuppressWarnings("unchecked")
    @Test void missingFirstRingGridKeepsItsLongHoldWhileInputIsUnavailable() throws Exception {
        open();
        var missing=want(at(0,2,3));
        var retries=(Map<PredictionTileKey,Long>)get(manager,"deferredUntil");
        retries.put(missing,System.nanoTime()+TimeUnit.MINUTES.toNanos(3));
        var far=planted(at(0,3,4));
        assertEquals("DEFERRED",offer(far));
        long minute=TimeUnit.MINUTES.toNanos(1);
        quietFor(minute);
        set(manager,"nearGridProgressNanos",System.nanoTime()-minute);
        assertEquals("DEFERRED",offer(far));
        assertFalse((boolean)get(manager,"nearGridPending"));
        assertTrue((boolean)invoke(manager,"ringWaits"));
        assertTrue(pool.getQueue().isEmpty());
        quietFor(PredictionTileManager.COVERAGE_STALL_NANOS);
        assertEquals("QUEUED",offer(far));
        drop(far);
    }

    private void publishTerrain(PredictionTile tile) throws Exception {
        var memory=(PredictionMemoryBudget)get(manager,"memoryBudget");
        long revision=((AtomicLong)get(manager,"meshRevision")).get();
        assertEquals(true,invoke(manager,"publishTileLocked",tile,memory.tryReserveBuild(),revision,0L,
                false,false,false,PredictionRelief.of(tile)));
        assertSame(tile,residents(manager).get(tile.key()));
    }

    @Test void aPermanentlyProvisionalTileReleasesDistantGrids() throws Exception {
        open();
        var waiting=planted(at(0,1,3),64);
        var tile=residents(manager).get(waiting);
        var terrain=(PredictionProvisionalTerrain)get(manager,"provisionalTerrain");
        var build=terrain.new Build((ClientTerrainSampler)get(manager,"sampler"),waiting,tile,
                residents(manager),manager.layout(),64,false,()->true);
        set(build,"columns",1);
        set(build,"nextNanos",System.nanoTime()+TimeUnit.MINUTES.toNanos(1));
        tile.data().provisional=build.look();
        var far=List.of(planted(at(0,3,4)),planted(at(-1,3,4)),planted(at(0,4,4)),planted(at(-1,4,4)));
        var first=offer(far.getFirst());
        // The earlier scheduler could start immediately. Use the same workload to compare completed grids.
        if ("DEFERRED".equals(first)) {
            set(manager,"nearGridProgressNanos",System.nanoTime()-PredictionTileManager.NEAR_GRID_STALL_NANOS);
            assertEquals("QUEUED",offer(far.getFirst()));
        }
        for (var key:far) {
            if (!key.equals(far.getFirst())) assertEquals("QUEUED",offer(key));
            drop(key);
            publishTerrain(PredictionVoxelCacheTest.tile(key,64,true));
        }
        long completed=far.stream().map(residents(manager)::get).filter(t->t.cellAxis()==64).count();
        System.out.println("Provisional neighbour: first="+first+", completed="+completed);
        assertEquals(far.size(),completed);
        assertSame(tile,residents(manager).get(waiting));
        assertNotNull(tile.data().provisional);
        assertEquals("DEFERRED",first);
    }

    @Test void newDemandAndPublishedGridsRenewTheHoldEvenOverEmptySpace() throws Exception {
        var astral=ResourceKey.create(net.minecraft.core.registries.Registries.DIMENSION,
                net.minecraft.resources.ResourceLocation.parse("yetrealm:astral_realm"));
        open(astral,PredictionCpuBudget.fixed(8));
        var last=planted(at(0,2,3));
        var far=planted(at(0,3,4));
        assertEquals("DEFERRED",offer(far));
        set(manager,"nearGridProgressNanos",System.nanoTime()-PredictionTileManager.NEAR_GRID_STALL_NANOS);
        nextPass();
        assertEquals(last,invoke(manager,"firstOuter"),"the stalled near tile still heads the ordinary queue");
        assertEquals(true,invoke(manager,"canStart",last));
        assertEquals("QUEUED",offer(far));
        drop(far);
        var first=planted(at(0,1,3));
        var second=planted(at(-1,1,3));
        assertEquals("DEFERRED",offer(far),"the moving view brought new work");
        for (var key:List.of(first,second,last)) {
            long before=System.nanoTime()-PredictionTileManager.NEAR_GRID_STALL_NANOS+TimeUnit.SECONDS.toNanos(1);
            set(manager,"nearGridProgressNanos",before);
            assertEquals("DEFERRED",offer(far));
            assertEquals(before,get(manager,"nearGridProgressNanos"),"a scheduling pass alone is not progress");
            var finished=PredictionVoxelCacheTest.tile(key,64,true);
            var raw=finished.data().voxyTile;
            Arrays.fill(raw.columns(),new PredictionVoxySource.Column(List.of(),"minecraft:the_void"));
            Arrays.fill(finished.samples(),PredictionVoxelFixtures.sample(-64).withFlags(ClientColumnSample.FLAG_NO_SURFACE));
            finished.data().voxyTile=new PredictionVoxySource.Tile(key,raw.baseX(),raw.baseZ(),raw.span(),64,
                    raw.step(),raw.columns(),List.of(),raw.terrainBytes(),true,0);
            publishTerrain(finished);
            assertTrue((long)get(manager,"nearGridProgressNanos")>before);
            if (!key.equals(last)) assertEquals("DEFERRED",offer(far));
        }
        assertEquals("QUEUED",offer(far),"complete empty columns finish the ring too");
    }

    /** Only the plants of this tile are missing. Its own full grid would be an aged turn too, or go before a distant one. */
    private PredictionTileKey unplanted(PredictionTileKey key) throws Exception {
        int step=manager.layout().tileBlocks(key.lod())/64;
        residents(manager).put(key,new PredictionTile(key,new int[0],new int[0],new ClientColumnSample[0],
                PredictionVoxelFixtures.flat(key,64,step,64),new PredictionDepthBound(64,64),System.nanoTime(),1,64,step));
        return want(key);
    }

    /** Renews the queues when all renderer targets have waited for a while, and returns the tile whose aged turn it is. */
    @SuppressWarnings("unchecked")
    private PredictionTileKey agedTurn() throws Exception {
        nextPass();
        var pipeline=new PredictionPlanningPipeline(Runnable::run,(dimension,now)->null);
        set(manager,"planning",pipeline);
        var targets=Set.copyOf(keys(manager,"voxyDetailTargets"));
        var since=(Map<PredictionTileKey,Long>)get(manager,"parentSince");
        for (var key:targets) since.put(key,System.nanoTime()-TimeUnit.SECONDS.toNanos(3));
        assertTrue(pipeline.details.request(new PredictionVoxyWorkPreparation.Input(manager.layout(),null,
                (PredictionWorkView)get(manager,"workView"),8,80,8,1000,-64,384,768,
                ((AtomicLong)get(manager,"meshRevision")).get(),(long)get(manager,"navigationGeneration"),targets,Set.of(),Set.of(),Set.of(),
                new RenderSnapshot(Level.OVERWORLD,manager.layout(),Map.copyOf(residents(manager)),Map.of()),Map.of(),1024,true,
                (Map<PredictionVoxySource.Detail,Long>)get(manager,"rendererDemand"),Map.copyOf(since),Set.of(),
                (PredictionDecorationRange)get(manager,"decorationRange"),Set.of(),Set.of())));
        invoke(manager,"publishVoxyWork");
        if (!invoke(manager,"serviceAgedRendererWork",0,0,Long.MAX_VALUE).toString().equals("QUEUED")) return null;
        assertEquals(1,pool.getQueue().size());
        var key=(PredictionTileKey)get(pool.getQueue().peek(),"key");
        drop(key);
        return key;
    }

    @Test void onlyCoarseLevelsAgeWhileWideTilesLackTheirFirstPlants() throws Exception {
        open();
        var small=bare(at(0,6,2)); // 1528 blocks away, like the wide tile
        var wide=want(at(-1,3,3));
        assertNull(agedTurn(),"the wide tile has no terrain");
        unplanted(wide);
        assertNull(agedTurn(),"it has no plants");
        var coarse=bare(at(0,3,4));
        assertEquals(coarse,agedTurn());
        keys(manager,"voxyDetailTargets").remove(coarse);
        set(manager,"rendererDemand",Map.of(PredictionVoxyWorkPreparation.detail(small),System.nanoTime()-TimeUnit.SECONDS.toNanos(3)));
        assertEquals(small,agedTurn(),"the renderer asks for it");
    }

    @Test void smallTilesAgeAgainOnceTheWideOnesHaveTheirPlants() throws Exception {
        open();
        var small=bare(at(0,6,2));
        var near=bare(at(0,2,3));
        var wide=bare(at(-1,3,3));
        assertNull(agedTurn());
        planted(near,64);
        assertNull(agedTurn(),"the first ring is not enough");
        planted(wide,64);
        assertEquals(small,agedTurn());
    }

    @Test void aWideTileWithoutProgressDoesNotKeepSmallTilesFromAging() throws Exception {
        open();
        var small=bare(at(0,6,2));
        var wide=unplanted(at(-1,3,3));
        unplanted(at(1,3,3));
        assertNull(agedTurn());
        set(manager,"plantsSinceNanos",System.nanoTime()-PredictionTileManager.COVERAGE_STALL_NANOS+MARGIN_NANOS);
        assertNull(agedTurn());
        set(manager,"plantsSinceNanos",System.nanoTime()-PredictionTileManager.COVERAGE_STALL_NANOS);
        assertEquals(small,agedTurn());
        assertEquals(small,agedTurn(),"the same gaps do not start it again");
        planted(wide,64);
        assertNull(agedTurn(),"one gap less");
    }

    @Test void coverageRenewsTheWaitForPlantsOnce() throws Exception {
        open();
        covered(8);
        var small=bare(at(0,6,2));
        var wide=unplanted(at(-1,3,3));
        assertNull(agedTurn());
        unplanted(at(1,3,3)); // Asked for later, so the first count was too low.
        set(manager,"plantsSinceNanos",System.nanoTime()-PredictionTileManager.COVERAGE_STALL_NANOS);
        assertEquals(small,agedTurn());
        covered(9);
        assertNull(agedTurn(),"all of them are asked for");
        set(manager,"plantsSinceNanos",System.nanoTime()-PredictionTileManager.COVERAGE_STALL_NANOS);
        for (int tenths:new int[]{8,9}) {
            covered(tenths);
            assertEquals(small,agedTurn(),"only once");
        }
        planted(wide,64);
        assertNull(agedTurn(),"one gap less than at that time");
    }

    @Test void aTeleportStartsTheWaitForPlantsAgain() throws Exception {
        open();
        var small=bare(at(0,6,2));
        unplanted(at(-1,3,3));
        assertNull(agedTurn());
        set(manager,"plantsSinceNanos",System.nanoTime()-PredictionTileManager.COVERAGE_STALL_NANOS);
        assertEquals(small,agedTurn());
        invoke(manager,"abandonOldViewWork");
        assertNull(agedTurn());
    }

    // Five full grids and a wide preview run, which is every seat but the one that is kept while near work waits.
    private PredictionTileKey fillAllButTheNearSeat() throws Exception {
        open(Level.OVERWORLD,PredictionCpuBudget.fixed(8),8);
        set(manager,"previewWorkPending",true);
        for (int n=0;n<5;n++) assertEquals("QUEUED",offer(bare(at(n%2,3+n/2,4))));
        var wide=bare(at(-1,3,3)); // 1528 blocks away, in the second ring
        hint(wide);
        assertEquals(true,generationTurn());
        assertEquals(6,((AtomicInteger)get(manager,"activeDetailBuilds")).get());
        return wide;
    }

    @Test void overdueSmallPlantsTakeTheNearSeatOnceTheRingIsDone() throws Exception {
        var wide=fillAllButTheNearSeat();
        var near=bare(at(0,1,2));
        var small=bare(at(0,5,2)); // 1272 blocks away
        plan(near,small);
        assertEquals(true,generationTurn());
        assertEquals(Set.of(wide,small),keys(manager,"surfacePending"));
        assertFalse(keys(manager,"pending").contains(near));
        assertEquals(true,generationTurn());
        assertTrue(keys(manager,"pending").contains(near),"near work follows at once");
    }

    @Test void smallPlantsLeaveTheNearSeatAloneWhileTheRingHasAGap() throws Exception {
        var wide=fillAllButTheNearSeat();
        var ring=want(at(-1,1,3));
        assertEquals("QUEUED",offer(ring));
        assertEquals("DEFERRED",offer(bare(at(-1,3,4))));
        var near=bare(at(0,1,2));
        var small=bare(at(0,5,2));
        plan(near,small);
        for (long quiet:new long[]{0,PredictionTileManager.COVERAGE_STALL_NANOS}) {
            quietFor(quiet);
            assertEquals(true,generationTurn());
            assertEquals(Set.of(wide),keys(manager,"surfacePending"),"quiet for "+quiet);
            drop(near);
        }
        drop(ring);
        planted(ring);
        assertEquals(true,generationTurn());
        assertEquals(Set.of(wide,small),keys(manager,"surfacePending"));
    }

    @Test void nearerSmallPlantsGoBeforeThoseBeyondTheNearRadius() throws Exception {
        var wide=fillAllButTheNearSeat();
        var near=bare(at(0,1,2));
        var first=bare(at(0,3,2)); // 760 blocks away
        var second=bare(at(1,3,2)); // 800 blocks away
        var beyond=bare(at(0,5,2)); // 1272 blocks away
        plan(near,first,second,beyond);
        for (var expected:List.of(first,second,beyond)) {
            set(manager,"nextSmallTurn",0L);
            set(manager,"nearGenerationAdmissions",0);
            assertEquals(true,generationTurn());
            assertEquals(Set.of(wide,expected),keys(manager,"surfacePending"));
            drop(expected);
            planted(expected);
        }
    }

    // Four level 3 tiles of the first ring, 520 to 733 blocks away.
    private Set<PredictionTileKey> previewsAdmitted(int workers) throws Exception {
        open(Level.OVERWORLD,PredictionCpuBudget.fixed(workers),workers);
        set(manager,"cameraBlockZ",-8D);
        set(manager,"workView",PredictionWorkView.of(8,80,-8,0,0,1,70,1.6));
        for (int x=-2;x<2;x++) hint(bare(at(x,1,3)));
        hint(bare(at(0,3,3))); // second ring
        assertEquals("DEFERRED",offer(bare(at(0,1,4))));
        for (int n=0;n<16;n++) generationTurn();
        var admitted=new HashSet<PredictionTileKey>();
        for (var task:pool.getQueue()) {
            assertTrue((boolean)get(task,"surface"));
            admitted.add((PredictionTileKey)get(task,"key"));
        }
        return admitted;
    }

    @Test void previewsOfTheRingUseTheSeatsOfWaitingGrids() throws Exception {
        var admitted=previewsAdmitted(8);
        assertEquals(Set.of(at(-2,1,3),at(-1,1,3),at(0,1,3),at(1,1,3)),admitted);
        for (int x=0;x<2;x++) assertEquals("QUEUED",offer(want(at(x,5,2))),"a base grid has a seat");
    }

    @Test void aSmallBudgetKeepsItsSeatsForShortWork() throws Exception {
        assertEquals(2,previewsAdmitted(4).size());
        for (int x=0;x<2;x++) assertEquals("QUEUED",offer(want(at(x,5,2))),"a base grid has a seat");
    }

    // The next preview is due after three other admissions.
    private void pacePreviews() throws Exception {
        set(manager,"nearGenerationAdmissions",3);
        set(manager,"nextCanopyTurn",(long)get(manager,"generationEnqueues")+3);
    }

    @Test void anIdleTurnEndsThePacingOfThePreviewLane() throws Exception {
        open();
        var ring=bare(at(0,2,3));
        hint(ring);
        pacePreviews();
        assertEquals(false,generationTurn());
        assertEquals(true,generationTurn(),"nothing else is left to pace it by");
        assertTrue((boolean)get(take(ring),"surface"));
    }

    @Test void urgentWorkWithoutASeatKeepsThePacing() throws Exception {
        var cpu=PredictionCpuBudget.fixed(1);
        open(Level.OVERWORLD,cpu);
        hint(bare(at(0,2,3)));
        var base=want(at(0,5,2));
        queue(base);
        pacePreviews();
        try (var busy=cpu.tryAcquire(true)) {
            assertNotNull(busy);
            assertEquals(false,generationTurn());
            assertEquals(3L,get(manager,"nextCanopyTurn"));
            assertEquals(3,get(manager,"nearGenerationAdmissions"));
        }
        assertEquals(true,generationTurn());
        take(base);
    }

    @SuppressWarnings("unchecked")
    @Test void ordinaryWorkWithoutASeatDoesNotHoldBackThePreviews() throws Exception {
        var cpu=new PredictionCpuBudget(()->2,System::nanoTime); // One of the two is for urgent work only.
        open(Level.OVERWORLD,cpu);
        var ring=bare(at(0,2,3));
        hint(ring);
        var ordinary=at(0,5,2);
        residents(manager).put(ordinary,tile(manager.layout(),ordinary,8));
        keys(manager,"desiredKeys").add(ordinary);
        set(manager,"ordinaryTargets",Map.of(ordinary,16));
        set(manager,"terrainTargets",Map.of(ordinary,16));
        ((Collection<PredictionSchedulePreparation.Request>)get(manager,"preparedWork"))
                .add(new PredictionSchedulePreparation.Request(ordinary,false,0,0));
        pacePreviews();
        try (var detail=cpu.tryAcquire(false)) {
            assertNotNull(detail);
            assertEquals(false,generationTurn());
            assertEquals(true,generationTurn());
            take(ring);
        }
    }

    @Test void theFarRotationWaitsWithTheGrids() throws Exception {
        open();
        var ring=bare(at(0,2,3));
        var far=bare(at(0,6,3)); // 3064 blocks away, in the third ring
        assertEquals("DEFERRED",offer(bare(at(0,1,4))));
        hint(far);
        hint(ring);
        set(manager,"generationEnqueues",get(manager,"nextFarTurn"));
        set(manager,"nextFarRing",3);
        assertEquals(true,generationTurn());
        take(ring);
    }
}
