package dev.xantha.vss.client.prediction;

import static dev.xantha.vss.client.prediction.PredictionTeleportSchedulingTest.*;
import static org.junit.jupiter.api.Assertions.*;

import dev.xantha.vss.client.prediction.PredictionTileManager.*;
import dev.xantha.vss.config.VSSClientConfig;
import java.util.*;
import java.util.concurrent.TimeUnit;
import net.minecraft.world.level.Level;
import org.junit.jupiter.api.*;

class PredictionDirtyHorizonTest {
    private final VSSClientConfig saved = VSSClientConfig.CONFIG;
    private final PredictionTileKey parent = at(0,1,3);
    private final PredictionWorkView view = PredictionWorkView.of(8,80,43,0,0,1,70,1.6);
    private final PredictionDecorationRange range = new PredictionDecorationRange(true,8192,8,43);
    private PredictionTileManager manager;

    @BeforeAll static void bootstrap() { ClientTerrainSamplerTest.bootstrapMinecraft(); }

    @BeforeEach void prepare() throws Exception {
        var cfg = new VSSClientConfig();
        VSSClientConfig.CONFIG = cfg;
        cfg.predictionDecorations = cfg.predictionFarDecorations = true;
        cfg.predictionExactDistanceBlocks = 1024;
        var profile = PredictionTeleportLoadingTest.PROFILE;
        var sampler = new ClientTerrainSampler(profile.seed(),profile) {
            @Override boolean supportsFarDecorations() { return true; }
            @Override int initialTerrainCellAxis(int lod) { return PredictionWorkOrder.initialCellAxis(lod); }
            @Override public ClientColumnSample sampleForLod(int x,int z,int step) { return PredictionVoxelFixtures.sample(64); }
            @Override public ClientColumnSample samplePreview(int x,int z,int step) { return sampleForLod(x,z,step); }
            @Override public ClientColumnSample sampleSurface(int x,int z) { return sampleForLod(x,z,1); }
        };
        manager = new PredictionTileManager(Level.OVERWORLD,sampler,new PredictionMemoryBudget(
                512L*PredictionMemoryBudget.MIB,0,()->Long.MAX_VALUE,System::nanoTime,1),null,PredictionCpuBudget.fixed(1));
        set(manager,"layout",VssLodLayout.of(8192,6,true,false));
        set(manager,"workView",view);
        set(manager,"cameraBlockX",8D);
        set(manager,"cameraBlockZ",43D);
        set(manager,"decorationRange",range);
        set(manager,"unifiedVoxy",true);
        set(manager,"loadingDisplayProgress",new PredictionLoadingProgress(10,9,0,0));
        set(manager,"admissionBatch",true);
    }

    @AfterEach void cleanup() throws Exception {
        try { if (manager != null) manager.close(); }
        finally { VSSClientConfig.CONFIG=saved; PredictionCacheTestFiles.awaitBackgroundClose(); }
    }

    private static PredictionTileKey at(int x,int z,int lod) {
        return new PredictionTileKey(Level.OVERWORLD,x,z,lod);
    }

    private PredictionTile put(PredictionTileKey key,int axis) throws Exception {
        var tile = PredictionVoxelCacheTest.tile(key,axis,false);
        tile.data().voxyTile = PredictionVoxelFixtures.flat(key,axis,tile.spacingBlocks(),64).voxyTile;
        residents(manager).put(key,tile);
        return tile;
    }

    private void plan(Set<PredictionTileKey> targets) throws Exception {
        var pipeline = new PredictionPlanningPipeline(Runnable::run,(dimension,now)->null);
        set(manager,"planning",pipeline);
        keys(manager,"voxyDetailTargets").clear();
        keys(manager,"voxyDetailTargets").addAll(targets);
        assertTrue(pipeline.details.request(new PredictionVoxyWorkPreparation.Input(manager.layout(),null,view,
                8,80,43,1000,-64,384,768,0,0,targets,Set.of(),Set.of(),Set.copyOf(keys(manager,"dirtyTiles")),
                new RenderSnapshot(Level.OVERWORLD,manager.layout(),Map.copyOf(residents(manager)),Map.of()),
                Map.of(),1024,true,Map.of(),Map.of(),Set.of(),range,Set.of(),Set.of())));
        invoke(manager,"publishVoxyWork");
    }

    @SuppressWarnings("unchecked")
    private PredictionDispatch.Done<PredictionTileKey> repair(PredictionTileKey expected) throws Exception {
        assertEquals("QUEUED",invoke(manager,"repairHorizon",0,2).toString());
        var dispatch = (PredictionDispatch<PredictionTileKey>)get(manager,"dispatch");
        long until = System.nanoTime()+TimeUnit.SECONDS.toNanos(10);
        while (!dispatch.pending() && System.nanoTime()<until) Thread.sleep(2);
        var done = new ArrayList<PredictionDispatch.Done<PredictionTileKey>>();
        assertEquals(1,dispatch.drain(0,0,Long.MAX_VALUE,done::add));
        assertEquals(expected,done.getFirst().key());
        assertTrue(done.getFirst().generated());
        assertFalse(keys(manager,"dirtyTiles").contains(expected));
        return done.getFirst();
    }

    private PredictionVoxyWorkPreparation.Previews previews() throws Exception {
        return (PredictionVoxyWorkPreparation.Previews)get(manager,"canopyWork");
    }

    @Test void borrowedCoverRepairsThenReentersFirstRing() throws Exception {
        var original = put(parent,8);
        var targets = Set.of(at(0,3,2)); // The L3 edge is 469 blocks away. Only the visible gap lends a first turn.
        plan(targets);
        assertEquals(parent,previews().firstInRing(1));
        manager.capturedTerrainChanged(0,33);
        manager.capturedTerrainChanged(0,34);
        plan(targets);
        assertTrue(keys(manager,"dirtyTiles").contains(parent));
        assertFalse(previews().contains(parent));
        assertEquals(true,invoke(manager,"effectivelyDesired",parent));
        TimeUnit.NANOSECONDS.sleep(PredictionCaptureRefresh.QUIET_NANOS);
        var done = repair(parent);
        assertEquals(2L,done.capture());
        assertNotSame(original,residents(manager).get(parent));
        assertTrue(residents(manager).get(parent).spacingBlocks()>16);
        invoke(manager,"acceptCompletion",done);
        assertEquals(parent,previews().firstInRing(1));
        assertEquals(1L,get(manager,"generationEnqueues"));

        var ridge = put(at(-1,3,2),32);
        invoke(manager,"restoredViewTile",ridge);
        manager.capturedTerrainChanged(0,33);
        assertEquals("DEFERRED",invoke(manager,"repairHorizon",0,2).toString());
        set(manager,"generationEnqueues",4L);
        repair(ridge.key());
        assertTrue(keys(manager,"dirtyTiles").contains(parent));
        plan(Set.of());
        set(manager,"generationEnqueues",8L);
        assertEquals("DEFERRED",invoke(manager,"repairHorizon",0,2).toString());
    }

    @Test void refinedCoverHandsOnlyLiveGapsToChildren() throws Exception {
        put(parent,16);
        keys(manager,"voxyDetailTargets").add(parent);
        manager.capturedTerrainChanged(0,33);
        var done = repair(parent);
        assertEquals(16,residents(manager).get(parent).spacingBlocks());
        var live = put(at(0,3,2),8);
        var empty = put(at(1,3,2),8);
        var raw = empty.data().voxyTile;
        empty.data().voxyTile = new PredictionVoxySource.Tile(empty.key(),raw.baseX(),raw.baseZ(),raw.span(),
                raw.axis(),raw.step(),raw.columns(),List.of(),raw.terrainBytes(),true,0);
        var dirty = put(at(0,2,2),8);
        put(at(1,2,2),8);
        keys(manager,"voxyDetailTargets").addAll(Set.of(live.key(),empty.key(),dirty.key()));
        keys(manager,"dirtyTiles").add(dirty.key());
        invoke(manager,"acceptCompletion",new PredictionDispatch.Done<>(parent,0,0,done.capture()-1,
                true,false,false,true,System.nanoTime()));
        assertTrue(previews().isEmpty());
        invoke(manager,"acceptCompletion",done);
        assertEquals(1,previews().size());
        assertEquals(live.key(),previews().firstInRing(1));
    }
}
