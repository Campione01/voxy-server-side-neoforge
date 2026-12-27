package dev.xantha.vss.client.prediction;

import static dev.xantha.vss.client.prediction.PredictionPlanningTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

import dev.xantha.vss.client.prediction.PredictionTileManager.*;
import dev.xantha.vss.client.prediction.PredictionVoxySource.Column;
import dev.xantha.vss.client.prediction.PredictionVoxySource.Run;
import dev.xantha.vss.config.VSSClientConfig;
import dev.xantha.vss.networking.payloads.WorldgenProfileS2CPayload.DimensionProfile;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.*;

@SuppressWarnings("unchecked")
class PredictionSchedulerRegionTest {
    private static final PredictionTileKey KEY=new PredictionTileKey(Level.OVERWORLD,0,2,3);
    private static final String FOREST="biomeswevegone:skyris_vale";
    private PredictionCpuBudget cpu;
    private PredictionMemoryBudget memory;
    private final CountDownLatch release=new CountDownLatch(1);
    private final AtomicInteger weather=new AtomicInteger();
    private PredictionTileManager manager;
    private PredictionTile base;
    @org.junit.jupiter.api.io.TempDir java.nio.file.Path directory;
    private PredictionDiskCache disk;
    private ClientTerrainSampler sampler;
    private ThreadPoolExecutor executor;
    private VSSClientConfig saved;

    @BeforeAll static void bootstrap() { PredictionCanopyTest.bootstrap(); }

    private static PredictionWorkView view(double x) {
        return PredictionWorkView.of(x,80,8,0,0,1,70,1.6);
    }

    @BeforeEach void setup(TestInfo test) throws Exception {
        int workers=test.getTags().contains("paired") ? 4 : test.getTags().contains("waiting") ? 5 : 1;
        cpu=PredictionCpuBudget.fixed(workers);
        memory=new PredictionMemoryBudget(512L<<20,0,()->Long.MAX_VALUE,System::nanoTime,workers);
        saved=VSSClientConfig.CONFIG;
        VSSClientConfig.CONFIG=new VSSClientConfig();
        if (workers>1) VSSClientConfig.CONFIG.predictionRefinementWorkers=workers;
        VSSClientConfig.CONFIG.predictionDecorations=true;
        VSSClientConfig.CONFIG.predictionFarDecorations=true;
        VSSClientConfig.CONFIG.predictionExactDistanceBlocks=1024;
        VSSClientConfig.CONFIG.predictionDistanceBlocks=8192;
        VSSClientConfig.CONFIG.predictionDecorationDistanceChunks=0;
        var profile=new DimensionProfile(Level.OVERWORLD.location(),42,-64,384,"noise","minecraft:overworld",1);
        sampler=new ClientTerrainSampler(42,profile) {
            @Override boolean stagedSurface() {return true;}
            @Override boolean supportsFarDecorations() {return true;}
            @Override List<String> cacheBiomes() {return List.of(FOREST);}
            @Override boolean snowAt(int biome,BlockPos p) {
                if(p.getX()==0 && p.getZ()==1024 && p.getY()==68) weather.incrementAndGet();
                return false;
            }
        };
        disk=new PredictionDiskCache(directory,1);
        manager=new PredictionTileManager(Level.OVERWORLD,sampler,memory,disk,cpu);
        var tree=new PredictionFarDecoration.Template(List.of(
                new PredictionFarDecoration.Span(0,0,7,11,Blocks.CHERRY_LEAVES.defaultBlockState())),11,true,Set.of());
        set(manager,"farDecorations",PredictionFirstPreviewTest.service(sampler,tree,1.5));
        set(manager,"unifiedVoxy",true);
        set(manager,"layout",VssLodLayout.of(8192,6,true,false));
        set(manager,"decorationRange",new PredictionDecorationRange(true,8192,8,8));
        set(manager,"cameraBlockX",8D);
        set(manager,"cameraBlockZ",8D);
        manager.setWorkView(view(8));
        set(manager,"loadingDisplayProgress",new PredictionLoadingProgress(10,9,0,0));
        var columns=new Column[64];
        Arrays.fill(columns,new Column(List.of(new Run(0,68,Blocks.GRASS_BLOCK.defaultBlockState())),FOREST));
        var raw=new PredictionVoxySource.Tile(KEY,0,1024,512,8,64,columns,List.of(),1024);
        var samples=new ClientColumnSample[81];
        Arrays.fill(samples,PredictionVoxelFixtures.sample(68));
        var heights=new int[81]; Arrays.fill(heights,68);
        base=new PredictionTile(KEY,heights,heights,samples,PredictionVoxelData.forVoxy(raw),
                new PredictionDepthBound(0,80),0,11,8,64);
        ((Map<PredictionTileKey,PredictionTile>)get(manager,"ready")).put(KEY,base);
        ((Set<PredictionTileKey>)get(manager,"desiredKeys")).add(KEY);
        ((Set<PredictionTileKey>)get(manager,"voxyDetailTargets")).add(KEY);
        // Supply the next turn explicitly. Let the real worker finally run, but
        // keep its asynchronous wake from admitting the next job before assertions.
        ((PredictionDispatch<?>)get(manager,"dispatch")).close();
        executor=(ThreadPoolExecutor)get(manager,"executor");
        var started=new CountDownLatch(workers);
        for(int i=0;i<workers;i++) executor.execute(new PredictionTask(null,0,0,()->{
            started.countDown();
            try { release.await(30,TimeUnit.SECONDS); }
            catch(InterruptedException interrupted) {Thread.currentThread().interrupt();}
        }));
        assertTrue(started.await(5,TimeUnit.SECONDS));
    }

    @AfterEach void cleanup() throws Exception {
        try { if(manager!=null)manager.close(); }
        finally { release.countDown(); VSSClientConfig.CONFIG=saved; PredictionCacheTestFiles.awaitBackgroundClose(); }
    }

    private void turn() throws Exception {
        // As in production, a preview turn follows the intervening admissions.
        set(manager,"generationEnqueues",get(manager,"nextCanopyTurn"));
        turn(KEY,true);
    }

    private void turn(PredictionTileKey key,boolean supplyHint) throws Exception {
        var hint=PredictionTileManager.class.getDeclaredMethod("queueSurfaceCompletion",PredictionTileKey.class);
        var admit=PredictionTileManager.class.getDeclaredMethod("admitCanopy",int.class,int.class,long.class);
        hint.setAccessible(true); admit.setAccessible(true);
        synchronized(manager) {
            if (supplyHint) hint.invoke(manager,key);
            assertEquals("QUEUED",admit.invoke(manager,0,0,Long.MAX_VALUE).toString());
        }
        var task=(PredictionTask)executor.getQueue().remove();
        assertEquals(key,get(task,"key"));
        task.run();
        assertEquals(0,manager.pendingCount());
        assertEquals(0,memory.activeBuildCount());
        for (var field:List.of("activeFarPreviews","activeSurfaceBuilds","activeDetailBuilds"))
            assertEquals(0,((AtomicInteger)get(manager,field)).get(),field);
        try(var lease=cpu.tryAcquire(true)) {assertNotNull(lease);}
    }

    private Map<?,?> parked() throws Exception {return (Map<?,?>)get(manager,"parkedPreviews");}

    @Test void fourTurnsChargeOneRegionEachAndPublishSnowOnce() throws Exception {
        var work=get(manager,"canopyWork");
        for (int n=1;n<=4;n++) {
            turn();
            if(n<4) {
                assertSame(base,manager.readyTiles().iterator().next());
                assertEquals(0,weather.get());
                assertEquals(1,parked().size());
                assertEquals(memory.usedBytes(),get(manager,"parkedPreviewBytes"));
                assertTrue(memory.usedBytes()>0);
                assertEquals(0,((LongAdder)manager.metrics.publishedTileCount).sum());
                manager.setWorkView(view(8));
            }
            assertEquals(65536L*n,((long[])get(get(work,"rotation"),"charged"))[1]);
        }
        assertTrue(parked().isEmpty());
        assertEquals(0L,get(manager,"parkedPreviewBytes"));
        assertEquals(1,weather.get());
        var result=manager.readyTiles().iterator().next().data().voxyTile;
        assertTrue(result.approximateDecorations());
        assertTrue(result.hasVegetation());
        assertFalse(result.surfaceComplete());
        assertEquals(1,((LongAdder)manager.metrics.publishedTileCount).sum());
    }

    private enum Structures { READY, DELAYED, CANCELLED, REPLACED }
    @Test void readyStructuresPublishWithWideCrownsOnce() throws Exception { wideCrowns(Structures.READY); }
    @Test void delayedStructuresReusePublishedWideCrowns() throws Exception { wideCrowns(Structures.DELAYED); }
    @Test void cancelledCrownsReleaseUnpublishedWait() throws Exception { wideCrowns(Structures.CANCELLED); }
    @Test void replacementWaitRejectsStaleStructures() throws Exception { wideCrowns(Structures.REPLACED); }

    private void wideCrowns(Structures timing) throws Exception {
        boolean defer = timing != Structures.READY;
        manager.setNearPreload(0,0,16);
        var columns = new Column[64*64];
        Arrays.fill(columns,base.data().voxyTile.columns()[0]);
        var raw = new PredictionVoxySource.Tile(KEY,0,1024,512,64,8,columns,List.of(),1024);
        var samples = new ClientColumnSample[65*65];
        Arrays.fill(samples,PredictionVoxelFixtures.sample(68));
        int[] heights = new int[samples.length];
        Arrays.fill(heights,68);
        var terrain = new PredictionTile(KEY,heights,heights,samples,PredictionVoxelData.forVoxy(raw),
                base.depthBound(),0,12,64,8);
        manager.ready.put(KEY,terrain);
        var structures = org.mockito.Mockito.mock(PredictionTemplateStructures.class);
        var input = org.mockito.Mockito.mock(PredictionInputWait.class);
        var roof = PredictionVegetation.Tile.of(Map.of(new BlockPos(4,90,1028),Blocks.BRICKS.defaultBlockState()),
                0,1024,512,1,1);
        var calls = org.mockito.Mockito.when(structures.tile(org.mockito.Mockito.any(),org.mockito.Mockito.any(),org.mockito.Mockito.any()));
        if (defer) calls = calls.thenAnswer(call -> {
            if (timing == Structures.CANCELLED) manager.runningPreviews.get(KEY).cancelled = true;
            throw PredictionWorkDeferred.awaiting(TimeUnit.SECONDS.toNanos(10),input);
        });
        var replacement = PredictionWorkDeferred.awaiting(0);
        calls.thenAnswer(call -> {
            if (timing == Structures.REPLACED) manager.waitForStructures(manager.ready.get(KEY),replacement);
            return roof;
        });
        set(manager.farDecorations(),"structures",structures);

        for (int i=0;i<3;i++) turn();
        var progress = (PredictionFarProjection.Regions)get(get(parked().get(KEY),"state"),"work");
        assertEquals(3,progress.cursor);
        turn();
        if (timing == Structures.CANCELLED) {
            assertSame(terrain,manager.ready.get(KEY));
            assertEquals(0,manager.metrics.publishedTileCount.sum());
            org.mockito.Mockito.verify(input).close();
            return;
        }
        assertEquals(4,progress.cursor);
        assertTrue(parked().isEmpty());
        var first = manager.ready.get(KEY);
        var crowns = first.data().voxyTile;
        assertEquals(1,manager.metrics.publishedTileCount.sum());
        assertTrue(crowns.templateFeatures()>0);
        assertEquals(!defer,first.data().completedTemplates);
        if (defer) {
            org.mockito.Mockito.verify(input,org.mockito.Mockito.never()).close();
            assertFalse(crowns.surfaceComplete());
            assertFalse(manager.surfaceBuildReady(KEY));
            disk.flush();
            assertFalse(disk.voxelCommitted(PredictionDiskCache.Key.voxels(0,2,3)));
            var counter = (LongAdder)get(manager.farDecorations(),"woodyAnchors");
            long anchors = counter.sum();
            assertTrue(anchors > 0);
            org.mockito.Mockito.when(input.arrived()).thenReturn(true);
            assertTrue(manager.surfaceBuildReady(KEY));
            var ranked = PredictionVoxyWorkPreparation.build(new PredictionVoxyWorkPreparation.Input(
                    manager.layout(),null,view(8),8,80,8,1000,-64,320,768,0,0,
                    Set.of(KEY),Set.of(),Set.of(),Set.of(),manager.renderSnapshot(),Map.of(),PredictionFarPolicy.TEMPLATES_ONLY));
            assertTrue(ranked.plants().contains(KEY));
            var queue = (PredictionSurfaceQueue<PredictionTileKey>)get(manager,"visibleSurfaceWork");
            set(manager,"visibleSurfaceWork",queue.replaceWith(ranked.plants()));
            assertEquals("QUEUED",PredictionTeleportSchedulingTest.invoke(manager,"admitVisibleSurfaces",0,0,Long.MAX_VALUE).toString());
            executor.getQueue().remove().run();
            org.mockito.Mockito.verify(input).close();
            assertEquals(anchors,counter.sum());
            if (timing == Structures.REPLACED) {
                assertSame(first,manager.ready.get(KEY));
                assertSame(replacement,first.data().structures.input());
                assertEquals(1,manager.metrics.publishedTileCount.sum());
                return;
            }
            assertSame(crowns.levels(),manager.ready.get(KEY).data().voxyTile.levels());
        }
        var finished = manager.ready.get(KEY).data();
        assertEquals(defer ? 2 : 1,manager.metrics.publishedTileCount.sum());
        assertTrue(finished.completedTemplates);
        assertTrue(finished.voxyTile.features().getLast().state().is(Blocks.BRICKS));
        assertFalse(manager.surfaceBuildReady(KEY));
        org.mockito.Mockito.verify(structures,org.mockito.Mockito.times(defer ? 2 : 1))
                .tile(org.mockito.Mockito.any(),org.mockito.Mockito.any(),org.mockito.Mockito.any());
    }

    @Test void viewKeepsProgressButCaptureReleasesIt() throws Exception {
        turn();
        var first=get(parked().get(KEY),"state");
        manager.setWorkView(view(32));
        assertTrue(parked().containsKey(KEY),"view motion must not discard a valid region");
        assertSame(first,get(parked().get(KEY),"state"));
        var move=PredictionTileManager.class.getDeclaredMethod("refreshDecorations",double.class,double.class);
        move.setAccessible(true);
        move.invoke(manager,40.,8.);
        assertSame(first,get(parked().get(KEY),"state"));
        turn();
        assertNull(get(first,"work"));
        var second=get(parked().get(KEY),"state");
        manager.capturedTerrainChanged(0,64);
        assertNull(get(second,"work"));
        assertTrue(parked().isEmpty());
        assertEquals(0,memory.usedBytes());
        assertSame(base,manager.readyTiles().iterator().next());
    }

    @Test void plantsPublishOnReducedGroundWhileAChildIsDirty() throws Exception {
        var ready=(Map<PredictionTileKey,PredictionTile>)get(manager,"ready");
        var dirty=(Set<PredictionTileKey>)get(manager,"dirtyTiles");
        ready.putAll(PredictionParentLodTest.children(KEY));
        var input=PredictionParentLod.capture(KEY,base.cellAxis(),(VssLodLayout)get(manager,"layout"),ready,dirty,Map.of());
        base.data().parentLod=PredictionParentLod.reduce(input).proof();
        var child=input.sources()[0].key();
        dirty.add(child);
        for(int i=0;i<4;i++)turn();
        var planted=ready.get(KEY);
        assertNotSame(base,planted,"plants of dated ground must not be thrown away and built again");
        assertTrue(planted.data().voxyTile.hasVegetation());
        assertEquals(base.terrainRevision(),planted.terrainRevision());
        assertEquals(1,((LongAdder)manager.metrics.publishedTileCount).sum());
        assertTrue(parked().isEmpty());
        // The ground still follows its child once that has published.
        dirty.remove(child);
        ready.put(child,PredictionParentLodTest.tile(child,99,70));
        var refresh=PredictionTileManager.class.getDeclaredMethod("refreshDerivedParent",PredictionTileKey.class);
        refresh.setAccessible(true);
        synchronized(manager) {refresh.invoke(manager,child);}
        assertTrue(dirty.contains(KEY));
    }

    @Test void onlyPublicationServesTheRing() throws Exception {
        var rotation=get(get(manager,"canopyWork"),"rotation");
        turn();
        assertEquals(0,get(rotation,"servedRings"),"a yield is not coverage");
        for(int i=0;i<3;i++)turn();
        assertEquals(2,get(rotation,"servedRings"));
    }

    @Test void aRequeueKeepsTheOriginalTimeline() throws Exception {
        var timeline=new PredictionTileManager.PreviewTimeline();
        timeline.candidate(KEY,1,1);
        timeline.admit(KEY,10);
        timeline.built(KEY,5,20);
        timeline.admit(KEY,30);
        var trace=((Map<?,?>)get(timeline,"active")).get(KEY);
        assertEquals(10L,get(trace,"admission"));
        assertEquals(20L,get(trace,"built"));
    }

    @Test void aWideTurnDoesNotBlockAnEligibleSeamPermit() throws Exception {
        var reserve=PredictionTileManager.class.getDeclaredMethod("tryReserveBuildSlots",PredictionTileKey.class,
                boolean.class,boolean.class);
        reserve.setAccessible(true);
        var prefer=PredictionTileManager.class.getDeclaredMethod("preferFirstSeamPreview");
        prefer.setAccessible(true);
        set(manager,"seamCandidates",List.of(new PredictionTileKey(Level.OVERWORLD,0,2,0)));
        try(var held=(AutoCloseable)reserve.invoke(manager,KEY,true,false)) {
            assertNotNull(held);
            assertTrue((boolean)prefer.invoke(manager),"seam may compete for free CPU and surface capacity");
        }
    }

    @Test void twoPaidSlicesLetAFreshPeerStartThenRepayTheParkedOwner() throws Exception {
        turn();
        var peer=new PredictionTileKey(Level.OVERWORLD,-1,2,3);
        var raw=new PredictionVoxySource.Tile(peer,-512,1024,512,8,64,base.data().voxyTile.columns(),List.of(),1024);
        var tile=new PredictionTile(peer,base.heights(),base.groundHeights(),base.samples(),
                PredictionVoxelData.forVoxy(raw),base.depthBound(),0,12,8,64);
        var ready=(Map<PredictionTileKey,PredictionTile>)get(manager,"ready");
        ready.put(peer,tile);
        ((Set<PredictionTileKey>)get(manager,"desiredKeys")).add(peer);
        ((Set<PredictionTileKey>)get(manager,"voxyDetailTargets")).add(peer);
        var hint=PredictionTileManager.class.getDeclaredMethod("queueSurfaceCompletion",PredictionTileKey.class);
        hint.setAccessible(true);
        hint.invoke(manager,peer);
        turn();
        var original=parked().get(KEY);
        assertNotNull(original);
        set(manager,"generationEnqueues",get(manager,"nextCanopyTurn"));
        turn(peer,false);
        assertSame(original,parked().get(KEY));
        var second=parked().get(peer);
        assertNotNull(second);
        turn();
        assertSame(second,parked().get(peer));
        turn();
        assertTrue(ready.get(KEY).data().voxyTile.hasVegetation());
        for (int i=0;i<3;i++) {
            set(manager,"generationEnqueues",get(manager,"nextCanopyTurn"));
            turn(peer,false);
        }
        assertTrue(ready.get(peer).data().voxyTile.hasVegetation());
        assertTrue(parked().isEmpty());
        assertEquals(8L,get(manager,"canopyAdmissions"));
        assertEquals(0L,get(manager,"parkedPreviewBytes"));
    }

    private PredictionTileKey demandRegion(int x,int lod) throws Exception {
        var key=new PredictionTileKey(Level.OVERWORLD,x,2,lod);
        int span=64<<lod;
        var raw=new PredictionVoxySource.Tile(key,x*span,2*span,span,8,span/8,
                base.data().voxyTile.columns(),List.of(),1024);
        var tile=new PredictionTile(key,base.heights(),base.groundHeights(),base.samples(),
                PredictionVoxelData.forVoxy(raw),base.depthBound(),0,12,8,span/8);
        ((Map<PredictionTileKey,PredictionTile>)get(manager,"ready")).put(key,tile);
        ((Set<PredictionTileKey>)get(manager,"desiredKeys")).add(key);
        ((Set<PredictionTileKey>)get(manager,"voxyDetailTargets")).add(key);
        var hint=PredictionTileManager.class.getDeclaredMethod("queueSurfaceCompletion",PredictionTileKey.class);
        hint.setAccessible(true);
        hint.invoke(manager,key);
        return key;
    }

    @Test void aThirdFreshMediumCannotChainLoansAheadOfTheParkedLarge() throws Exception {
        set(manager,"cameraBlockZ",256D);
        manager.setWorkView(PredictionWorkView.of(8,80,256,0,0,1,70,1.6));
        var large=demandRegion(0,4);
        turn(large,false);
        set(manager,"generationEnqueues",get(manager,"nextCanopyTurn"));
        turn(large,false);
        turn();
        var peer=demandRegion(-1,3);
        turn();
        set(manager,"generationEnqueues",get(manager,"nextCanopyTurn"));
        turn(peer,false);
        // A third tile in the same ring arrives while both are parked.
        var third=demandRegion(1,3);
        for (var next:List.of(KEY,KEY,peer,peer,peer,large)) {
            set(manager,"generationEnqueues",get(manager,"nextCanopyTurn"));
            turn(next,false);
        }
        assertTrue(parked().containsKey(large));
        assertFalse(parked().containsKey(third));
    }

    @Test @Tag("paired") void secondSeatHonorsCoverageAndExistingBudget() throws Exception {
        VSSClientConfig.CONFIG.farDiagnostics=true;
        PredictionSeatTrace.flush();
        demandRegion(0,4);
        assertEquals("QUEUED",PredictionTeleportSchedulingTest.invoke(manager,"admitCanopy",0,0,Long.MAX_VALUE).toString());
        var held=(PredictionTask)executor.getQueue().remove();
        try {
            var peer=demandRegion(-1,3);
            set(manager,"loadingDisplayProgress",new PredictionLoadingProgress(10,8,0,0));
            assertEquals("DEFERRED",PredictionTeleportSchedulingTest.invoke(manager,"admitSecond",0,0,Long.MAX_VALUE).toString());
            set(manager,"loadingDisplayProgress",new PredictionLoadingProgress(10,9,0,0));
            try(var bytes=memory.tryReserve(400L<<20)) {
                assertNotNull(bytes);
                assertEquals("DEFERRED",PredictionTeleportSchedulingTest.invoke(manager,"admitSecond",0,0,Long.MAX_VALUE).toString());
            }
            assertTrue(executor.getQueue().isEmpty());
            assertFalse(((Set<?>)get(manager,"pending")).contains(peer));
            assertEquals(Set.of(),get(manager,"secondOwners"));
            assertEquals(0,((AtomicInteger)get(manager,"activeSecond")).get());
            assertTrue(PredictionSeatTrace.drain(1,true).contains("L3=0/0/0/1"));
        } finally { held.releaseAdmission(); }
    }

    @Test @Tag("paired") void secondSeatParksAndPublishesWithoutStealingPrimaryTurns() throws Exception {
        VSSClientConfig.CONFIG.farDiagnostics=true;
        PredictionSeatTrace.flush();
        var main=demandRegion(0,4);
        assertEquals("QUEUED",PredictionTeleportSchedulingTest.invoke(manager,"admitCanopy",0,0,Long.MAX_VALUE).toString());
        var held=(PredictionTask)executor.getQueue().remove();
        assertEquals(main,get(held,"key"));
        try {
            var other=demandRegion(-1,3);
            var third=demandRegion(1,3);
            long due=(long)get(manager,"nextCanopyTurn");
            for(int n=0;n<4;n++) {
                if (n>0) set(manager,"generationEnqueues",get(manager,"nextSecondTurn"));
                if (n==0)
                    assertEquals(true,PredictionTeleportSchedulingTest.invoke(manager,"serviceGenerationTurn",0,0,Long.MAX_VALUE));
                else
                    assertEquals("QUEUED",PredictionTeleportSchedulingTest.invoke(manager,"admitSecond",0,0,Long.MAX_VALUE).toString());
                var task=(PredictionTask)executor.getQueue().remove();
                assertEquals(other,get(task,"key"));
                assertEquals(2,((AtomicInteger)get(manager,"activeSurfaceBuilds")).get());
                assertEquals("DEFERRED",PredictionTeleportSchedulingTest.invoke(manager,"admitSecond",0,0,Long.MAX_VALUE).toString());
                task.run();
                assertEquals(0,((AtomicInteger)get(manager,"activeSecond")).get());
                assertNull(get(manager,"mediumOwner"));
                assertEquals(due,get(manager,"nextCanopyTurn"));
                if (n<3) {
                    assertEquals(Set.of(other),get(manager,"secondOwners"));
                    assertTrue(parked().containsKey(other));
                    assertEquals("DEFERRED",PredictionTeleportSchedulingTest.invoke(manager,"admitSecond",0,0,Long.MAX_VALUE).toString());
                }
            }
            assertEquals(Set.of(),get(manager,"secondOwners"));
            assertTrue(parked().isEmpty());
            assertEquals(1,manager.pendingCount());
            var ready=(Map<PredictionTileKey,PredictionTile>)get(manager,"ready");
            assertTrue(ready.get(other).data().voxyTile.hasVegetation());
            assertFalse(ready.get(third).data().voxyTile.hasVegetation());
            var batch=PredictionSeatTrace.drain(1,true);
            assertEquals(4,batch.split(" wideStart[(]").length-1,batch);
            assertEquals(4,batch.split(" wideEnd[(]").length-1,batch);
            assertEquals(1,batch.split(" first[(]").length-1,batch);
            assertTrue(batch.contains("wide2,minecraft:overworld/-1/2/3"),batch);
        } finally { held.releaseAdmission(); }
    }

    // Runs once inside the next region, on the thread that builds it.
    private Runnable interruption;

    private PredictionTask primary() throws Exception {
        var soil=new PredictionFarDecoration.GroundCondition(state->{
            var action=interruption;
            interruption=null;
            if (action!=null) action.run();
            return true;
        },true);
        set(manager,"farDecorations",PredictionFirstPreviewTest.service(sampler,new PredictionFarDecoration.Template(List.of(
                new PredictionFarDecoration.Span(0,0,7,11,Blocks.CHERRY_LEAVES.defaultBlockState())),11,true,Set.of(soil)),1.5));
        demandRegion(0,4);
        assertEquals("QUEUED",PredictionTeleportSchedulingTest.invoke(manager,"admitCanopy",0,0,Long.MAX_VALUE).toString());
        return (PredictionTask)executor.getQueue().remove();
    }

    private PredictionTask second(PredictionTileKey expected) throws Exception {
        set(manager,"generationEnqueues",Math.max((long)get(manager,"generationEnqueues"),(long)get(manager,"nextSecondTurn")));
        assertEquals("QUEUED",PredictionTeleportSchedulingTest.invoke(manager,"admitSecond",0,0,Long.MAX_VALUE).toString());
        assertEquals(1,((AtomicInteger)get(manager,"activeSecond")).get());
        var task=(PredictionTask)executor.getQueue().remove();
        assertEquals(expected,get(task,"key"));
        return task;
    }

    private void onlyThePrimaryHoldsASeat() throws Exception {
        assertEquals(0,((AtomicInteger)get(manager,"activeSecond")).get());
        for (var field:List.of("activeWidePreviews","activeFarPreviews","activeSurfaceBuilds","activeDetailBuilds"))
            assertEquals(1,((AtomicInteger)get(manager,field)).get(),field);
        assertEquals(1,manager.pendingCount());
        assertEquals(0,memory.activeBuildCount());
        assertTrue(((Map<?,?>)get(manager,"runningPreviews")).isEmpty());
    }

    @Test @Tag("paired") void cancelledSecondSeatGoesToTheNextParent() throws Exception {
        var held=primary();
        try {
            var other=demandRegion(-1,3);
            var third=demandRegion(1,3);
            var ready=(Map<PredictionTileKey,PredictionTile>)get(manager,"ready");
            var before=ready.get(other);
            interruption=()->manager.capturedTerrainChanged(-16,70);
            second(other).run();
            assertNull(interruption,"the capture arrived inside the region");
            onlyThePrimaryHoldsASeat();
            assertTrue(parked().isEmpty());
            assertEquals(0,memory.usedBytes());
            assertSame(before,ready.get(other));

            second(third).run();
            onlyThePrimaryHoldsASeat();
            assertEquals(Set.of(third),get(manager,"secondOwners"));
            assertTrue(parked().containsKey(third));
            manager.capturedTerrainChanged(48,70);
            assertEquals(Set.of(),get(manager,"secondOwners"));
            assertTrue(parked().isEmpty());
            assertEquals(0,memory.usedBytes());
        } finally { held.releaseAdmission(); }
    }

    @Test @Tag("paired") void leavingTheViewDropsAQueuedSecondSeat() throws Exception {
        var held=primary();
        try {
            var other=demandRegion(-1,3);
            assertEquals("QUEUED",PredictionTeleportSchedulingTest.invoke(manager,"admitSecond",0,0,Long.MAX_VALUE).toString());
            PredictionTeleportSchedulingTest.invoke(manager,"abandonOldViewWork");
            assertTrue(executor.getQueue().isEmpty());
            onlyThePrimaryHoldsASeat();
            assertFalse(((Set<?>)get(manager,"pending")).contains(other));
            assertEquals(Set.of(),get(manager,"secondOwners"));
            assertEquals(get(manager,"generationEnqueues"),get(manager,"nextSecondTurn"),"the new view owes no turns");
        } finally { held.releaseAdmission(); }
    }

    @Test @Tag("paired") void lowCoverageReturnsTheSecondOwnerToRotation() throws Exception {
        theOwnerReturnsToRotation("loadingDisplayProgress",new PredictionLoadingProgress(10,8,0,0));
    }

    @Test @Tag("paired") void aTelescopeReturnsTheSecondOwnerToRotation() throws Exception {
        theOwnerReturnsToRotation("buildFocus",new VssLodFocus(8,6000,64,1000));
    }

    private void theOwnerReturnsToRotation(String field,Object value) throws Exception {
        var held=primary();
        try {
            var other=demandRegion(-1,3);
            second(other).run();
            assertEquals(Set.of(other),get(manager,"secondOwners"));
            held.releaseAdmission();
            set(manager,field,value);
            // The finished segment offers the tile again. The primary seat then pays the remaining three.
            PredictionTeleportSchedulingTest.invoke(manager,"queueSurfaceCompletion",other);
            for (int n=1;n<4;n++) {
                set(manager,"generationEnqueues",get(manager,"nextCanopyTurn"));
                assertEquals(true,PredictionTeleportSchedulingTest.invoke(manager,"serviceGenerationTurn",0,0,Long.MAX_VALUE));
                var task=(PredictionTask)executor.getQueue().remove();
                assertEquals(other,get(task,"key"));
                assertEquals(Set.of(),get(manager,"secondOwners"));
                assertEquals(0,((AtomicInteger)get(manager,"activeSecond")).get());
                task.run();
            }
            assertTrue(parked().isEmpty());
            assertTrue(((Map<PredictionTileKey,PredictionTile>)get(manager,"ready")).get(other).data().voxyTile.hasVegetation());
        } finally { held.releaseAdmission(); }
    }

    @Test @Tag("paired") void failedSecondSeatDoesNotKeepItsReservation() throws Exception {
        var held=primary();
        try {
            var other=demandRegion(-1,3);
            var third=demandRegion(1,3);
            var ready=(Map<PredictionTileKey,PredictionTile>)get(manager,"ready");
            var before=ready.get(other);
            second(other).run();
            assertEquals(Set.of(other),get(manager,"secondOwners"));
            interruption=()->{ throw new IllegalStateException("fixture"); };
            second(other).run();
            onlyThePrimaryHoldsASeat();
            assertEquals(1,manager.failedTileCount());
            assertTrue(parked().isEmpty());
            assertEquals(0,memory.usedBytes());
            assertSame(before,ready.get(other));

            // The next parent takes the turn. Its region completes, but there is no room to park it.
            var full=memory.tryReserve(1);
            assertTrue(full.retain(1));
            interruption=()->full.accountResident(memory.limitBytes()+(64L<<20));
            second(third).run();
            full.close();
            onlyThePrimaryHoldsASeat();
            assertEquals(Set.of(),get(manager,"secondOwners"));
            assertTrue(parked().isEmpty());
            assertEquals(0,memory.usedBytes());
            assertFalse(ready.get(third).data().voxyTile.hasVegetation());
        } finally { held.releaseAdmission(); }
    }

    @Test @Tag("waiting") void previewsOnTheSeatsOfWaitingGridsParkAndPublishEachOnItsOwn() throws Exception {
        var held=primary();
        try {
            var other=demandRegion(-1,3);
            demandRegion(1,3); // second ring
            PredictionTeleportSchedulingTest.invoke(manager,"queueSurfaceCompletion",KEY);
            assertEquals("DEFERRED",PredictionTeleportSchedulingTest.invoke(manager,"enqueue",
                    demandRegion(1,4),0,0,false,false).toString());
            var both=Set.of(KEY,other);
            for (int n=0;n<4;n++) {
                PredictionTeleportSchedulingTest.invoke(get(manager,"waits"),"nextTurn");
                var keys=new HashSet<PredictionTileKey>();
                var tasks=new ArrayList<PredictionTask>();
                for (int seat=0;seat<2;seat++) {
                    set(manager,"generationEnqueues",Math.max((long)get(manager,"generationEnqueues"),(long)get(manager,"nextSecondTurn")));
                    assertEquals("QUEUED",PredictionTeleportSchedulingTest.invoke(manager,"admitSecond",0,0,Long.MAX_VALUE).toString());
                    tasks.add((PredictionTask)executor.getQueue().remove());
                    keys.add((PredictionTileKey)get(tasks.getLast(),"key"));
                }
                assertEquals(both,keys);
                assertEquals("DEFERRED",PredictionTeleportSchedulingTest.invoke(manager,"admitSecond",0,0,Long.MAX_VALUE).toString());
                for (var task:tasks) task.run();
                assertEquals(n<3 ? both : Set.of(),get(manager,"secondOwners"));
                assertEquals(n<3 ? both : Set.of(),parked().keySet());
                onlyThePrimaryHoldsASeat();
            }
            var ready=(Map<PredictionTileKey,PredictionTile>)get(manager,"ready");
            for (var key:both) assertTrue(ready.get(key).data().voxyTile.hasVegetation());
        } finally { held.releaseAdmission(); }
    }

    @Test void wideResumeSurvivesHintReplacementAndReopensFromV13() throws Exception {
        var key=new PredictionTileKey(Level.OVERWORLD,0,2,4);
        var raw=new PredictionVoxySource.Tile(key,0,2048,1024,8,128,base.data().voxyTile.columns(),List.of(),1024);
        var initial=new PredictionTile(key,base.heights(),base.groundHeights(),base.samples(),
                PredictionVoxelData.forVoxy(raw),base.depthBound(),0,12,8,128);
        var ready=(Map<PredictionTileKey,PredictionTile>)get(manager,"ready");
        ready.put(key,initial);
        ((Set<PredictionTileKey>)get(manager,"desiredKeys")).add(key);
        ((Set<PredictionTileKey>)get(manager,"voxyDetailTargets")).add(key);
        var hint=PredictionTileManager.class.getDeclaredMethod("queueSurfaceCompletion",PredictionTileKey.class);
        hint.setAccessible(true);
        for (int n=0;n<16;n++) {
            set(manager,"generationEnqueues",16L*(n+1));
            if (n==1) hint.invoke(manager,KEY);
            if (n==2) {
                // Keep the exact paid state and charge while all four L3 regions run.
                var held=parked().get(key);
                assertNotNull(held);
                for (int j=0;j<4;j++) {
                    set(manager,"generationEnqueues",16L*(n+1)+4L*j);
                    turn(KEY,false);
                    assertSame(held,parked().get(key));
                    assertSame(initial,ready.get(key));
                    if (j<3) assertSame(base,ready.get(KEY));
                }
                assertTrue(ready.get(KEY).data().voxyTile.hasVegetation());
                assertEquals(1,weather.get());
            }
            set(manager,"generationEnqueues",16L*(n+1)+(n>=2 ? 16 : 0));
            turn(key,n==0);
            if(n<15) assertSame(initial,ready.get(key));
        }
        var published=ready.get(key).data().voxyTile;
        assertEquals(1,PredictionVoxelCache.stage(published));
        assertTrue(published.hasVegetation());
        assertNotNull(published.levels());
        assertEquals(2L,((LongAdder)manager.metrics.publishedTileCount).sum());
        assertTrue(parked().isEmpty());
        assertEquals(0L,get(manager,"parkedPreviewBytes"));
        int settings=(int)get(manager,"surfaceSettings");
        byte[] identity=PredictionVoxelCache.identity(sampler);
        disk.flush();
        manager.close();
        manager=null;
        try(var reopened=new PredictionDiskCache(directory,1);
            var lease=reopened.lease(PredictionDiskCache.Key.voxels(0,2,4))) {
            var saved=reopened.readVoxels(lease,key,settings,identity);
            assertNotNull(saved);
            var stored=saved.voxels();
            assertEquals(1,PredictionVoxelCache.stage(stored));
            assertEquals(published.boxes(),stored.boxes());
            assertEquals(published.levels(),stored.levels());
            System.out.println("WIDE V13 stage=1 boxes="+stored.boxCount()+" features="+stored.templateFeatures());
        }
    }
}
