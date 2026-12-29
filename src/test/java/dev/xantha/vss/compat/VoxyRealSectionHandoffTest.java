package dev.xantha.vss.compat;

import static org.junit.jupiter.api.Assertions.*;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

class VoxyRealSectionHandoffTest {
    private static final long PREDICTED=1L<<27, AIR=15L<<56, REAL=2L<<27;
    private final Object engine=new Object();
    public static final class Voxels {
        public int x,y,z;
        Voxels(int x,int y,int z) { this.x=x;this.y=y;this.z=z; }
    }
    @BeforeEach void reset() { VoxyIngestTracker.resetWorld(); }

    @Test void boundEngineAndCurrentDimensionDoNotQueueBehindWriters(@TempDir Path directory) throws Exception {
        Object storage = new Object();
        var dimension = ResourceKey.create(Registries.DIMENSION, ResourceLocation.withDefaultNamespace("overworld"));
        VoxyIngestTracker.enterDimension(dimension);
        VoxyRealCoveragePersistence.register(storage, directory, "first");
        assertTrue(VoxyRealCoveragePersistence.bind(engine, storage));
        var binding = VoxyRealCoveragePersistence.binding(engine);
        assertNotNull(binding);
        var lock = VoxyIngestTracker.class.getDeclaredField("LOCK");
        var storages = VoxyRealCoveragePersistence.class.getDeclaredField("STORAGES");
        lock.setAccessible(true);
        storages.setAccessible(true);
        try (var render = Executors.newSingleThreadExecutor()) {
            synchronized (lock.get(null)) {
                synchronized (storages.get(null)) {
                    render.submit(() -> {
                        assertTrue(VoxyRealCoveragePersistence.bind(engine, storage));
                        assertSame(binding, VoxyRealCoveragePersistence.binding(engine));
                        VoxyIngestTracker.enterDimension(dimension);
                    }).get(5, TimeUnit.SECONDS);
                }
            }
        }
        VoxyStorageRun.flushed(storage);
        assertSame(binding, VoxyRealCoveragePersistence.binding(engine));
        Object replacement = new Object();
        VoxyRealCoveragePersistence.register(replacement, directory, "second");
        assertTrue(VoxyRealCoveragePersistence.bind(engine, replacement));
        assertNotNull(VoxyRealCoveragePersistence.binding(engine));
        assertNotSame(binding, VoxyRealCoveragePersistence.binding(engine));
    }

    @Test void resettingDuringIngestSettlesOnlyTheOldTicket(@TempDir Path directory) throws Throwable {
        Object storage = new Object(), section = new Object(), old = new Object(), next = new Object();
        var completed = new ArrayList<Boolean>();
        VoxyRealCoveragePersistence.register(storage, directory, "world");
        assertTrue(VoxyRealCoveragePersistence.bind(engine, storage));
        var previous = VoxyRealCoveragePersistence.binding(engine);
        assertTrue(VoxyIngestTracker.runRawIngest(engine, section, 1, 3, completed::add, () -> {
            VoxyIngestTracker.submitted(old, section);
            return true;
        }));
        Object worker = VoxyIngestTracker.enterWorker();
        VoxyIngestTracker.workerTask(old);
        try {
            VoxyIngestTracker.resetWorld();
            assertNull(VoxyRealCoveragePersistence.binding(engine));
            assertTrue(VoxyRealCoveragePersistence.bind(engine, storage));
            assertNotNull(VoxyRealCoveragePersistence.binding(engine));
            assertNotSame(previous, VoxyRealCoveragePersistence.binding(engine));
            assertTrue(VoxyIngestTracker.runRawIngest(engine, section, 1, 3, completed::add, () -> {
                VoxyIngestTracker.submitted(next, section);
                return true;
            }));
            VoxyIngestTracker.committed(engine, new Voxels(1, 2, 3));
        } finally {
            VoxyIngestTracker.finishWorker(worker);
        }
        assertEquals(List.of(false), completed);
        assertFalse(VoxyRealCoverage.of(engine).containsSection(1, 2, 3));
        assertEquals(1, VoxyIngestTracker.pendingSection(section));
        commitPublished(engine, next, new Voxels(1, 2, 3));
        assertTrue(VoxyRealCoverage.of(engine).containsSection(1, 2, 3));
        assertEquals(List.of(false, true), completed);
        assertEquals(0, VoxyIngestTracker.pendingTasks());
        assertFalse(VoxyIngestTracker.pendingColumn(engine, 1, 3));
    }

    @Test void nativePublicationCompletesWhileAnotherThreadHoldsTheCommitLock() throws Exception {
        var lock=VoxyIngestTracker.class.getDeclaredField("LOCK");
        lock.setAccessible(true);
        Object task=new Object();
        try(var publisher=Executors.newSingleThreadExecutor()) {
            synchronized(lock.get(null)) {
                publisher.submit(()->VoxyIngestTracker.published(task)).get(5,TimeUnit.SECONDS);
            }
        }
        commitPublished(engine,task,new Voxels(1,2,3));
        assertTrue(VoxyRealCoverage.of(engine).containsSection(1,2,3));
    }

    @Test void nativeRemovalsCompleteWhileAnotherThreadHoldsTheCommitLock() throws Exception {
        var lock=VoxyIngestTracker.class.getDeclaredField("LOCK");
        lock.setAccessible(true);
        Object replaced=new Object(),discarded=new Object();
        VoxyIngestTracker.published(replaced);
        VoxyIngestTracker.published(discarded);
        try(var publisher=Executors.newSingleThreadExecutor()) {
            synchronized(lock.get(null)) {
                publisher.submit(()->{
                    VoxyIngestTracker.replaced(replaced);
                    VoxyIngestTracker.discarded(discarded);
                }).get(5,TimeUnit.SECONDS);
            }
        }
        commitPublished(engine,replaced,new Voxels(1,2,3));
        commitPublished(engine,discarded,new Voxels(4,5,6));
        assertFalse(VoxyRealCoverage.of(engine).containsSection(1,2,3));
        assertFalse(VoxyRealCoverage.of(engine).containsSection(4,5,6));
    }

    @Test void replacingABoundTaskSettlesItsColumnOnceEvenIfTheWorkerRunsLater() throws Throwable {
        Object section=new Object(),task=new Object();
        var completions=new ArrayList<Boolean>();
        assertTrue(VoxyIngestTracker.runRawIngest(engine,section,1,3,completions::add,()->{
            VoxyIngestTracker.submitted(task,section);
            return true;
        }));
        assertEquals(1,VoxyIngestTracker.taskCount());
        assertTrue(VoxyIngestTracker.pendingColumn(engine,1,3));
        assertTrue(VoxyIngestTracker.pendingColumn(1,3));
        VoxyIngestTracker.replaced(task);
        assertEquals(List.of(false),completions);
        assertEquals(0,VoxyIngestTracker.taskCount());
        assertEquals(0,VoxyIngestTracker.pendingTasks());
        assertEquals(0,VoxyIngestTracker.pendingSection(section));
        assertFalse(VoxyIngestTracker.pendingColumn(engine,1,3));
        assertFalse(VoxyIngestTracker.pendingColumn(1,3));
        assertFalse(VoxyIngestTracker.hasEvictedColumns());
        commitPublished(engine,task,new Voxels(1,2,3));
        assertFalse(VoxyRealCoverage.of(engine).containsSection(1,2,3));
        assertEquals(List.of(false),completions);
    }

    @Test void onlyTheNewPublicationCanClaimCoverageWhenBothWorkersStartAfterWorldReset() {
        Object oldTask=new Object(),newTask=new Object();
        Voxels section=new Voxels(-1,2,-3);
        VoxyIngestTracker.published(oldTask);
        VoxyIngestTracker.resetWorld();
        VoxyIngestTracker.published(newTask);
        commitPublished(engine,oldTask,section);
        assertFalse(VoxyRealCoverage.of(engine).containsSection(-1,2,-3));
        commitPublished(engine,newTask,section);
        assertTrue(VoxyRealCoverage.of(engine).containsSection(-1,2,-3));
    }

    @Test void localRealAirReplacesPredictionAtEveryLodWithoutClaimingOtherHeightsOrNeighbors() {
        for(int lod=0;lod<=4;lod++) {
            VoxyRealCoverage.reset();
            int cx=-(2<<lod),cy=-(2<<lod),cz=-(2<<lod),group=16>>lod;
            commit(engine,new Voxels(cx,cy,cz));
            for(int kind=0;kind<3;kind++) {
                long[] prediction=new long[32768];Arrays.fill(prediction,PREDICTED);
                long[] data=new long[32768];Arrays.fill(data,AIR);
                VoxyRenderAccess.Voxels real=kind==0?null:kind==1?new VoxyRenderAccess.Voxels(null,AIR):new VoxyRenderAccess.Voxels(data,0);
                VoxyPredictionBridge.mergeRealVoxels(prediction,real,lod,-1,-1,-1,VoxyRealCoverage.of(engine));
                assertEquals(AIR,prediction[0],"real air LOD "+lod+" storage "+kind);
                assertEquals(PREDICTED,prediction[group],"unknown adjacent column");
                assertEquals(PREDICTED,prediction[group<<10],"unknown adjacent height");
            }
        }
    }

    @Test void allSixFacesFollowExactlyTheSameOwnershipAsTheCenterAtNegativeCoordinates() {
        for(int lod=0;lod<=4;lod++) {
            VoxyRealCoverage.reset();
            int step=1<<lod,bx=-3*(32<<lod),by=-2*(32<<lod),bz=-(32<<lod);
            VoxyRealCoverage coverage=VoxyRealCoverage.of(engine);
            for(int face=0;face<6;face++)for(int i=0;i<1024;i++)if(i%7==0) {
                int at=VoxyFaceData.index(face,i);
                coverage.mark(Math.floorDiv(bx+(at&31)*step,16),Math.floorDiv(by+(at>>10)*step,16),Math.floorDiv(bz+(at>>5&31)*step,16));
            }
            long[] center=new long[32768];Arrays.fill(center,PREDICTED);
            VoxyPredictionBridge.mergeRealVoxels(center,null,lod,-3,-2,-1,coverage);
            for(int face=0;face<6;face++) {
                long[] border=new long[1024];Arrays.fill(border,PREDICTED);
                VoxyPredictionBridge.mergeRealFace(border,null,face,lod,-3,-2,-1,coverage,AIR);
                for(int i=0;i<1024;i++)assertEquals(center[VoxyFaceData.index(face,i)],border[i],"LOD "+lod+" face "+face+" sample "+i);
            }
        }
    }

    @Test void failedDroppedAndNormalReturnWithoutWriteNeverClaimAir() throws Throwable {
        Voxels v=new Voxels(0,0,0);
        Object failed=new Object(),dropped=new Object(),empty=new Object();
        VoxyIngestTracker.runRawIngest(new Object(),0,0,()->true);
        VoxyIngestTracker.published(dropped);VoxyIngestTracker.discarded(dropped);
        Object worker=VoxyIngestTracker.enterWorker();VoxyIngestTracker.workerTask(failed);
        VoxyIngestTracker.workerFailed(worker,new RuntimeException("before write"));
        worker=VoxyIngestTracker.enterWorker();VoxyIngestTracker.published(empty);VoxyIngestTracker.workerTask(empty);
        VoxyIngestTracker.finishWorker(worker);
        VoxyIngestTracker.committed(engine,v); // no worker scope
        assertFalse(VoxyRealCoverage.of(engine).containsSection(0,0,0));
    }

    @Test void oldWorldCallbackCannotClaimNewWorldEvenWhenCoordinatesAndEngineAreReused() {
        Object task=new Object();VoxyIngestTracker.published(task);
        Object token=VoxyIngestTracker.enterWorker();VoxyIngestTracker.workerTask(task);
        VoxyIngestTracker.resetWorld();
        VoxyIngestTracker.committed(engine,new Voxels(-1,2,-3));
        VoxyIngestTracker.finishWorker(token);
        assertFalse(VoxyRealCoverage.of(engine).containsSection(-1,2,-3));
        commit(engine,new Voxels(-1,2,-3));
        assertTrue(VoxyRealCoverage.of(engine).containsSection(-1,2,-3));
        assertFalse(VoxyRealCoverage.of(new Object()).containsSection(-1,2,-3));
        var old=VoxyRealCoverage.of(engine);VoxyRealCoverage.reset();
        assertFalse(old.containsSection(-1,2,-3));
    }

    @Test void rendererResetDoesNotRetireActualNativeWorkOrPreviouslyCommittedCoverage() {
        Object task=new Object();VoxyIngestTracker.published(task);
        Object token=VoxyIngestTracker.enterWorker();VoxyIngestTracker.workerTask(task);
        VoxyIngestTracker.reset();
        VoxyIngestTracker.committed(engine,new Voxels(4,5,6));
        VoxyIngestTracker.finishWorker(token);
        assertTrue(VoxyRealCoverage.of(engine).containsSection(4,5,6));
    }

    @Test void actualBlocksStillWinOutsideCoverageAndRepeatedWritesKeepOwnership() {
        commit(engine,new Voxels(0,0,0));commit(engine,new Voxels(0,0,0));
        long[] prediction=new long[32768],real=new long[32768];Arrays.fill(prediction,PREDICTED);
        real[31<<10|31<<5|31]=REAL;
        VoxyPredictionBridge.mergeReal(prediction,real,4,0,0,0,VoxyRealCoverage.of(engine));
        assertEquals(0,prediction[0]);assertEquals(REAL,prediction[32767]);assertEquals(PREDICTED,prediction[1]);
    }

    static void commit(Object engine,Voxels v) {
        Object task=new Object();VoxyIngestTracker.published(task);
        commitPublished(engine,task,v);
    }

    private static void commitPublished(Object engine,Object task,Voxels v) {
        Object worker=VoxyIngestTracker.enterWorker();VoxyIngestTracker.workerTask(task);
        try { VoxyIngestTracker.committed(engine,v); }
        finally { VoxyIngestTracker.finishWorker(worker); }
    }
}
