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
    private final PredictionCpuBudget cpu=PredictionCpuBudget.fixed(1);
    private final PredictionMemoryBudget memory=new PredictionMemoryBudget(512L<<20,0,()->Long.MAX_VALUE,System::nanoTime,1);
    private final CountDownLatch release=new CountDownLatch(1);
    private final AtomicInteger weather=new AtomicInteger();
    private PredictionTileManager manager;
    private PredictionTile base;
    private ThreadPoolExecutor executor;
    private VSSClientConfig saved;

    @BeforeAll static void bootstrap() { PredictionCanopyTest.bootstrap(); }

    private static PredictionWorkView view(double x) {
        return PredictionWorkView.of(x,80,8,0,0,1,70,1.6);
    }

    @BeforeEach void setup() throws Exception {
        saved=VSSClientConfig.CONFIG;
        VSSClientConfig.CONFIG=new VSSClientConfig();
        VSSClientConfig.CONFIG.predictionDecorations=true;
        VSSClientConfig.CONFIG.predictionFarDecorations=true;
        VSSClientConfig.CONFIG.predictionExactDistanceBlocks=1024;
        var profile=new DimensionProfile(Level.OVERWORLD.location(),42,-64,384,"noise","minecraft:overworld",1);
        var sampler=new ClientTerrainSampler(42,profile) {
            @Override boolean stagedSurface() {return true;}
            @Override boolean supportsFarDecorations() {return true;}
            @Override List<String> cacheBiomes() {return List.of(FOREST);}
            @Override boolean snowAt(int biome,BlockPos p) {
                if(p.getX()==0 && p.getZ()==1024 && p.getY()==68) weather.incrementAndGet();
                return false;
            }
        };
        manager=new PredictionTileManager(Level.OVERWORLD,sampler,memory,null,cpu);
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
        var started=new CountDownLatch(1);
        executor.execute(new PredictionTask(null,0,0,()->{
            started.countDown();
            try { release.await(30,TimeUnit.SECONDS); }
            catch(InterruptedException interrupted) {Thread.currentThread().interrupt();}
        }));
        assertTrue(started.await(5,TimeUnit.SECONDS));
    }

    @AfterEach void cleanup() {
        try { if(manager!=null)manager.close(); }
        finally { release.countDown(); VSSClientConfig.CONFIG=saved; }
    }

    private void turn() throws Exception {
        var hint=PredictionTileManager.class.getDeclaredMethod("queueSurfaceCompletion",PredictionTileKey.class);
        var admit=PredictionTileManager.class.getDeclaredMethod("admitCanopy",int.class,int.class,long.class);
        hint.setAccessible(true); admit.setAccessible(true);
        synchronized(manager) {
            hint.invoke(manager,KEY);
            assertEquals("QUEUED",admit.invoke(manager,0,0,Long.MAX_VALUE).toString());
        }
        var task=(PredictionTask)executor.getQueue().remove();
        assertEquals(KEY,get(task,"key"));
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
                assertEquals(0,((LongAdder)get(manager,"publishedTileCount")).sum());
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
        assertEquals(1,((LongAdder)get(manager,"publishedTileCount")).sum());
    }

    @Test void viewAndCaptureDiscardOnlyOwnedProgressAndReleaseItsCharge() throws Exception {
        turn();
        var first=get(parked().get(KEY),"state");
        manager.setWorkView(view(8.25));
        assertSame(first,get(parked().get(KEY),"state"));
        manager.setWorkView(view(32));
        assertNull(get(first,"work"));
        assertTrue(parked().isEmpty());
        assertEquals(0,memory.usedBytes());
        turn();
        var second=get(parked().get(KEY),"state");
        manager.capturedTerrainChanged(0,64);
        assertNull(get(second,"work"));
        assertTrue(parked().isEmpty());
        assertEquals(0,memory.usedBytes());
        assertSame(base,manager.readyTiles().iterator().next());
    }
}
