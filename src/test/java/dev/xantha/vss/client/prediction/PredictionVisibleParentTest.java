package dev.xantha.vss.client.prediction;

import static dev.xantha.vss.client.prediction.PredictionTeleportSchedulingTest.*;
import static org.junit.jupiter.api.Assertions.*;

import dev.xantha.vss.client.prediction.PredictionTileManager.*;
import dev.xantha.vss.config.VSSClientConfig;
import dev.xantha.vss.networking.payloads.WorldgenProfileS2CPayload.DimensionProfile;
import java.util.*;
import java.util.concurrent.*;
import net.minecraft.world.level.Level;
import org.junit.jupiter.api.*;

class PredictionVisibleParentTest {
    private final CountDownLatch release = new CountDownLatch(1);
    private final VSSClientConfig saved = VSSClientConfig.CONFIG;
    private PredictionTileManager manager;
    private ThreadPoolExecutor pool;
    private PredictionWorkView view;
    private final PredictionDecorationRange range = new PredictionDecorationRange(true,8192,8,8);

    @BeforeAll static void bootstrap() { ClientTerrainSamplerTest.bootstrapMinecraft(); }

    @BeforeEach void prepare() throws Exception {
        var cfg = new VSSClientConfig();
        VSSClientConfig.CONFIG = cfg;
        cfg.predictionFarDecorations = true;
        cfg.predictionExactDistanceBlocks = 1024;
        cfg.predictionDecorations = true;
        var profile = new DimensionProfile(Level.OVERWORLD.location(),42,-64,384,"noise","minecraft:overworld",123);
        var sampler = new ClientTerrainSampler(42,profile) {
            @Override int initialTerrainCellAxis(int lod) { return PredictionWorkOrder.initialCellAxis(lod); }
            @Override boolean supportsFarDecorations() { return true; }
            @Override boolean stagedSurface() { return true; }
        };
        manager = new PredictionTileManager(Level.OVERWORLD,sampler,new PredictionMemoryBudget(
                512L*PredictionMemoryBudget.MIB,0,()->Long.MAX_VALUE,System::nanoTime,1),null,PredictionCpuBudget.fixed(4));
        set(manager,"layout",VssLodLayout.of(8192,6,true,false));
        view = PredictionWorkView.of(8,80,8,0,0,1,70,1.6);
        set(manager,"workView",view);
        set(manager,"cameraBlockX",8D);
        set(manager,"cameraBlockZ",8D);
        set(manager,"decorationRange",range);
        set(manager,"unifiedVoxy",true);
        set(manager,"admissionBatch",true);
        set(manager,"loadingDisplayProgress",new PredictionLoadingProgress(10,9,0,0));
        pool=(ThreadPoolExecutor)get(manager,"executor");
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

    @AfterEach void cleanup() throws Exception {
        try { if (manager!=null) manager.close(); }
        finally { release.countDown(); VSSClientConfig.CONFIG=saved; PredictionCacheTestFiles.awaitBackgroundClose(); }
    }

    private static PredictionTileKey at(int x,int z,int lod) {
        return new PredictionTileKey(Level.OVERWORLD,x,z,lod);
    }
    private void put(PredictionTileKey k) throws Exception {
        residents(manager).put(k,tile(manager.layout(),k,8));
    }
    private PredictionVoxyWorkPreparation.Input input(Set<PredictionTileKey> targets,Set<PredictionTileKey> ordinary) throws Exception {
        return new PredictionVoxyWorkPreparation.Input(manager.layout(),null,view,8,80,8,1000,-64,384,768,0,0,
                targets,Set.of(),Set.of(),Set.of(),new RenderSnapshot(Level.OVERWORLD,manager.layout(),
                Map.copyOf(residents(manager)),Map.of()),Map.of(),1024,true,Map.of(),Map.of(),Set.of(),range,Set.of(),ordinary);
    }
    private void plan(Set<PredictionTileKey> targets) throws Exception {
        var pipeline = new PredictionPlanningPipeline(Runnable::run,(dimension,now)->null);
        set(manager,"planning",pipeline);
        keys(manager,"voxyDetailTargets").addAll(targets);
        keys(manager,"desiredKeys").addAll(targets);
        assertTrue(pipeline.details.request(input(targets,Set.of())));
        invoke(manager,"publishVoxyWork");
    }
    private void take(PredictionTileKey expected) throws Exception {
        var task=(PredictionTask)pool.getQueue().remove();
        var actual=(PredictionTileKey)get(task,"key");
        task.releaseAdmission();
        keys(manager,"pending").remove(actual);
        keys(manager,"surfacePending").remove(actual);
        assertEquals(expected,actual);
    }

    @Test void outerFullWaitsForNinetyPercentAndRepaysInAdmissionOrder() throws Exception {
        var first=at(0,3,4);
        var second=at(0,4,4);
        var local=at(0,2,4); // 2040 from the near edge
        var hole=at(1,5,4);
        set(manager,"loadingDisplayProgress",new PredictionLoadingProgress(234,210,0,0));
        for (var key:List.of(first,second,local,hole)) {
            keys(manager,"desiredKeys").add(key);
            keys(manager,"voxyDetailTargets").add(key);
            if (!key.equals(hole)) put(key);
        }
        VSSClientConfig.CONFIG.farDiagnostics=true;
        PredictionSeatTrace.flush();
        for (var key:List.of(first,second,first))
            assertEquals("DEFERRED",invoke(manager,"enqueue",key,0,0,false,false).toString());
        assertEquals(0,manager.pendingCount());
        assertEquals(0L,get(manager,"generationEnqueues"));
        assertTrue(PredictionSeatTrace.drain(1,true).contains("L4=3/0/0/0"));
        for (var key:List.of(hole,local)) {
            assertEquals("QUEUED",invoke(manager,"enqueue",key,0,0,false,false).toString());
            take(key);
        }
        set(manager,"loadingDisplayProgress",new PredictionLoadingProgress(234,211,0,0));
        assertEquals("DEFERRED",invoke(manager,"enqueue",second,0,0,false,false).toString());
        for (var key:List.of(first,second)) {
            assertEquals("QUEUED",invoke(manager,"serviceVoxyDetails",0,0,Long.MAX_VALUE).toString());
            take(key);
        }
        assertTrue(((Set<?>)get(manager,"outerUpgrades")).isEmpty());
    }

    @Test void queuedOuterUpgradeRechecksCoverageBeforeTakingItsFirstLease() throws Exception {
        VSSClientConfig.CONFIG.farDiagnostics=true;
        PredictionSeatTrace.flush();
        ((PredictionDispatch<?>)get(manager,"dispatch")).close();
        var key=at(0,3,4);
        put(key);
        keys(manager,"desiredKeys").add(key);
        keys(manager,"voxyDetailTargets").add(key);
        assertEquals("QUEUED",invoke(manager,"enqueue",key,0,0,false,false).toString());
        set(manager,"loadingDisplayProgress",new PredictionLoadingProgress(234,210,0,0));
        var task=(PredictionTask)pool.getQueue().remove();
        task.run();
        assertEquals(0,manager.pendingCount());
        assertTrue(((Set<?>)get(manager,"outerUpgrades")).contains(key));
        var batch=PredictionSeatTrace.drain(1,true);
        assertTrue(batch.contains("L4=1/0/0/0"),batch);
        assertFalse(batch.contains("leaseStart("),batch);
    }

    @Test void partialOuterGridAndDirtySameAxisDoNotBecomeFullUpgrades() throws Exception {
        var partial=at(0,4,4);
        var repair=at(0,3,4);
        set(manager,"loadingDisplayProgress",new PredictionLoadingProgress(10,8,0,0));
        set(manager,"terrainTargets",Map.of(partial,64));
        put(partial);
        residents(manager).put(repair,tile(manager.layout(),repair,64));
        keys(manager,"dirtyTiles").add(repair);
        for (var key:List.of(partial,repair)) {
            keys(manager,"desiredKeys").add(key);
            assertEquals(false,invoke(manager,"holdOuter",key));
        }
    }

    @Test void visibleGapBorrowsOnlyMatchingCoveredTurnsAndAlternates() throws Exception {
        var preferred=at(0,2,3);
        var second=at(-1,3,3);
        var ordinary=at(1,4,3);
        var hole=at(1,6,3);
        for (var cover : List.of(at(0,1,4),at(-1,1,4),at(0,2,4))) put(cover);
        keys(manager,"desiredKeys").add(ordinary);
        plan(Set.of(at(0,4,2),at(-2,6,2),hole));
        invoke(manager,"enqueue",hole,0,0,false);
        take(hole);
        invoke(manager,"enqueue",ordinary,0,0,false);
        take(preferred);
        put(preferred);
        invoke(manager,"enqueue",ordinary,0,0,false);
        take(ordinary);
        invoke(manager,"enqueue",ordinary,0,0,false);
        take(second);
        put(second);
        put(ordinary);
        keys(manager,"voxyDetailTargets").add(ordinary);
        invoke(manager,"enqueue",ordinary,0,0,true);
        take(preferred);
        set(manager,"generationEnqueues",get(manager,"nextCanopyTurn"));
        invoke(manager,"enqueue",ordinary,0,0,true);
        take(ordinary);
    }

    @Test void nearSideParentEntersFirstRingOnlyWithVisibleFarGap() throws Exception {
        var k=at(0,1,3); // nearest edge 504; far edge 1016
        put(k);
        var chosen=PredictionVoxyWorkPreparation.build(input(Set.of(),Set.of(k)));
        assertEquals(k,chosen.previews().firstInRing(1));
        for(int x=0;x<2;x++) for(int z=2;z<4;z++) {
            var part=at(x,z,2);
            residents(manager).put(part,PredictionVoxelCacheTest.tile(part,8,true));
        }
        assertNull(PredictionVoxyWorkPreparation.build(input(Set.of(),Set.of(k))).previews().firstInRing(1));
        var raw=residents(manager).get(k).data().voxyTile;
        assertFalse(PredictionFarPolicy.preview(raw,8,128,1024,false),"384 remains direct");
    }

    @Test void onlyThreeParentsAndTheirMissingPathsSurviveUntilViewChanges() throws Exception {
        var children=Set.of(at(0,4,2),at(0,6,2),at(-2,4,2),at(-2,6,2));
        plan(children);
        int active=0;
        for(var child: children) {
            var parent=at(child.tileX()>>1,child.tileZ()>>1,3);
            if ((boolean)invoke(manager,"effectivelyDesired",parent)) {
                active++;
                assertTrue(((PredictionTileKey)invoke(manager,"missingParent",parent)).lod()>=4);
            }
        }
        assertEquals(3,active);
        manager.setWorkView(PredictionWorkView.of(8,80,8,0,0,-1,70,1.6));
        for(var child: children)
            assertFalse((boolean)invoke(manager,"effectivelyDesired",at(child.tileX()>>1,child.tileZ()>>1,3)));
    }

    @Test void seamFirstPreviewLeadsBorrowedWideWork() throws Exception {
        var edge=at(0,2,0);
        var wide=at(0,2,3);
        put(wide);
        plan(Set.of(at(0,4,2)));
        put(edge);
        residents(manager).get(edge).data().surfacePending=true;
        for (var name : List.of("desiredKeys","surfaceDesired","voxyDetailTargets")) keys(manager,name).add(edge);
        set(manager,"seamPosition",new SeamPosition(0,0,128));
        set(manager,"seamCandidates",List.of(edge));
        set(manager,"generationEnqueues",32L);
        assertEquals(true,invoke(manager,"serviceGenerationTurn",0,0,Long.MAX_VALUE));
        take(edge);
        assertTrue((boolean)invoke(manager,"surfaceBuildReady",wide));
    }

    @Test void bareGridNeedsNoDonorAndSharesOrdinaryTurns() throws Exception {
        var large=at(0,2,3);
        var small=at(-2,4,2);
        put(at(0,1,4));
        put(at(-1,2,3));
        plan(Set.of(large,small));
        var memory=(PredictionMemoryBudget)get(manager,"memoryBudget");
        var grids=(Map<?,?>)get(manager,"bareGrids");
        var age=get(grids.get(large),"since");
        try(var hold=memory.tryReserve(400L*PredictionMemoryBudget.MIB)) {
            assertNotNull(hold);
            for(int i=0;i<2;i++) {
                assertEquals("DEFERRED",invoke(manager,"admitBareGrid",0,0,Long.MAX_VALUE).toString());
                invoke(get(manager,"waits"),"nextTurn");
                plan(Set.of(large,small));
                assertEquals(age,get(grids.get(large),"since"));
            }
        }
        // The other resident L3 has a reserved canopy turn. Compare the
        // two missing grids only on the ordinary turn that follows it.
        assertEquals("QUEUED",invoke(manager,"admitBareGrid",0,0,Long.MAX_VALUE).toString());
        take(large);
        assertEquals(1L,get(manager,"ordinaryTurns"));
        put(large);
        set(manager,"ordinaryTurns",3L);
        assertEquals("DEFERRED",invoke(manager,"admitBareGrid",0,0,Long.MAX_VALUE).toString());
        set(manager,"ordinaryTurns",4L);
        assertEquals("QUEUED",invoke(manager,"admitBareGrid",0,0,Long.MAX_VALUE).toString());
        take(small);
    }

    private void approximate(PredictionTileKey key) throws Exception {
        var parent=PredictionVoxelCacheTest.tile(key,8,true);
        var raw=parent.data().voxyTile;
        parent.data().voxyTile=new PredictionVoxySource.Tile(key,raw.baseX(),raw.baseZ(),raw.span(),8,raw.step(),
                raw.columns(),raw.features(),raw.terrainBytes(),true,1,null,true,raw.step(),1);
        residents(manager).put(key,parent);
    }

    private PredictionTileKey gridTurn() throws Exception {
        set(manager,"ordinaryTurns",get(manager,"nextGridTurn"));
        var result=invoke(manager,"admitBareGrid",0,0,Long.MAX_VALUE);
        if (!"QUEUED".equals(result.toString())) return null;
        var key=(PredictionTileKey)get(pool.getQueue().element(),"key");
        take(key);
        put(key);
        return key;
    }

    @Test void visibleOrderWithBareAndTemplateParents() throws Exception {
        var bare=at(-1,2,3);
        var child=at(0,4,2);
        var coarse=at(0,2,3);
        put(at(-1,1,4));
        approximate(coarse);
        plan(Set.of(bare,child));
        var first=gridTurn();
        var second=gridTurn();
        System.out.println("GRID-ORDER "+first+" then "+second);
        assertEquals(bare,first);
        assertEquals(child,second,"complete approximation is not formal cover");
        assertEquals(8L,get(manager,"nextGridTurn"));
    }

    @Test void uniqueCoverageBeatsBorrowedGridEvenBeyondQueuePrefix() throws Exception {
        var hole=at(-1,3,3);
        put(at(0,1,4));
        approximate(at(0,2,3));
        var child=at(0,4,2);
        plan(Set.of(child,hole));
        // The admission queue is moving independently of the snapshot.
        ((Deque<?>)get(manager,"voxyDetailWork")).clear();
        assertEquals(hole,gridTurn());
        assertEquals(child,gridTurn());
    }

    @Test void movingDemandCannotStarveAnOlderPartlyCoveredChild() throws Exception {
        var old=at(0,4,2);
        approximate(at(0,2,3));
        approximate(at(-1,2,3));
        residents(manager).put(at(0,8,1),PredictionVoxelCacheTest.tile(at(0,8,1),8,true));
        plan(Set.of(old));
        var previous=get(((Map<?,?>)get(manager,"bareGrids")).get(old),"since");
        var fresh=at(-1,4,2);
        view=PredictionWorkView.of(16,80,8,0,0,1,70,1.6);
        manager.setWorkView(view);
        plan(Set.of(old,fresh));
        assertEquals(fresh,gridTurn(),"area turn goes to the larger gap");
        view=PredictionWorkView.of(24,80,8,0,0,1,70,1.6);
        manager.setWorkView(view);
        plan(Set.of(old,at(-2,4,2)));
        assertEquals(previous,get(((Map<?,?>)get(manager,"bareGrids")).get(old),"since"));
        assertEquals(old,gridTurn(),"age turn survives a moving queue");
    }

    @Test void missingGridUnderDirtyTerrainNeedsItsOwnDemand() throws Exception {
        var parent=at(0,2,3);
        var wanted=at(0,4,2);
        put(parent);
        keys(manager,"dirtyTiles").add(parent);
        var pipeline=new PredictionPlanningPipeline(Runnable::run,(dimension,now)->null);
        set(manager,"planning",pipeline);
        keys(manager,"voxyDetailTargets").add(wanted);
        var in=input(Set.of(wanted),Set.of());
        assertTrue(pipeline.details.request(new PredictionVoxyWorkPreparation.Input(in.layout(),null,view,
                8,80,8,1000,-64,384,768,0,0,in.targets(),Set.of(),Set.of(),Set.of(parent),in.residents(),
                Map.of(),1024,true,Map.of(),Map.of(),Set.of(),range,Set.of(),Set.of())));
        invoke(manager,"publishVoxyWork");
        assertEquals(Set.of(wanted),((Map<?,?>)get(manager,"bareGrids")).keySet());
        assertEquals(wanted,gridTurn());
        assertTrue(keys(manager,"dirtyTiles").contains(parent));
    }

    @Test void bareGridEndsOnFormalCoverOrViewWithdrawal() throws Exception {
        var parent=at(0,1,4);
        var key=at(0,2,3);
        put(parent);
        plan(Set.of(key));
        assertFalse(((Map<?,?>)get(manager,"bareGrids")).isEmpty());
        residents(manager).put(parent,PredictionVoxelCacheTest.tile(parent,8,true));
        assertEquals("DEFERRED",invoke(manager,"admitBareGrid",0,0,Long.MAX_VALUE).toString());
        assertTrue(((Map<?,?>)get(manager,"bareGrids")).isEmpty());
        put(parent);
        plan(Set.of(key));
        manager.setWorkView(PredictionWorkView.of(8,80,8,0,0,-1,70,1.6));
        assertEquals("DEFERRED",invoke(manager,"admitBareGrid",0,0,Long.MAX_VALUE).toString());
        assertTrue(((Map<?,?>)get(manager,"bareGrids")).isEmpty());
    }

    @Test void ordinaryAdmissionCanBuildTheBareParentWithoutAnL3Donor() throws Exception {
        var parent=at(0,2,3);
        put(at(0,1,4));
        plan(Set.of(at(0,4,2)));
        assertEquals(true,invoke(manager,"serviceGenerationTurn",0,0,Long.MAX_VALUE));
        take(parent);
    }

    @Test void farChildBehindDirectEdgeUsesGridTurnWithoutChangingTemplateRange() throws Exception {
        var parent=at(0,1,3);
        var child=at(0,3,2);
        view=PredictionWorkView.of(8,80,192,0,0,1,70,1.6);
        manager.setWorkView(view);
        set(manager,"cameraBlockZ",192D);
        residents(manager).put(parent,tile(manager.layout(),parent,32));
        var source=new PredictionVoxyWorkPreparation.Input(manager.layout(),null,view,8,80,192,1000,-64,384,768,0,0,
                Set.of(child),Set.of(),Set.of(),Set.of(),new RenderSnapshot(Level.OVERWORLD,manager.layout(),
                Map.copyOf(residents(manager)),Map.of()),Map.of(),1024,true,Map.of(),Map.of(),Set.of(),range,Set.of(),Set.of());
        var result=PredictionVoxyWorkPreparation.build(source);
        assertFalse(result.previews().parents().contains(parent));
        keys(manager,"voxyDetailTargets").add(child);
        invoke(manager,"acceptParentDemand",result);
        assertEquals(true,invoke(manager,"serviceGenerationTurn",0,12,Long.MAX_VALUE));
        take(child);
    }
}
