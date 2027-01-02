package dev.xantha.vss.client.prediction;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.*;

/**
 * The compatibility add-on finds these methods by bytecode shape, and drops its hook if the shape is unfamiliar.
 * The lists repeat its PredictionFunnelTargets. Add a name there before using it here.
 */
class PredictionHookShapeTest {
    private static final String PACKAGE = "dev/xantha/vss/client/prediction/";
    private static final String MANAGER = PACKAGE+"PredictionTileManager";
    private static final String KEY = "L"+MANAGER+"$PredictionTileKey;";
    private static final String ADMISSION = MANAGER+"$Admission";
    private static final String WAIT = PACKAGE+"PredictionDispatch$Wait";
    private static final String LEASE = PACKAGE+"PredictionTerrainHints$Gate.LEASE_YIELD";
    private static final Set<String> WAITS = Set.of("RECLAIM","IN_FLIGHT","CAPTURE","VIEW","CACHE","IDLE","PROBE",
            "STARTUP","TERRAIN","SURFACE","MEMORY","RETRY","SCOPE","REFINEMENT","MOTION","BACKGROUND","CPU","DETAIL","QUEUE");
    private static final Set<String> ADMISSION_GATES = Set.of(
            MANAGER+".paused", MANAGER+".decorationAllowed", MANAGER+".generationReady", MANAGER+".dimension",
            MANAGER+".voxyOwnedTiles", PACKAGE+"PredictionBuildMetrics.captureRefreshDeferrals", MANAGER+".previewOnly",
            MANAGER+".terrainBuildNeeded", MANAGER+".firstMedium", MANAGER+".outerFull", MANAGER+".firstOuter",
            PACKAGE+"PredictionDispatch$Waits.blocked", PACKAGE+"PredictionGridWait$Queue.blocked",
            PACKAGE+"LegacyGridWait$Ticket.ready", PACKAGE+"GpuPreviewQueue.yieldToGpu");
    private static final String WORKER = PACKAGE+"PredictionTileBuild";
    private static final String GRID = WORKER+"$TerrainGrid";
    private static final String BUILD = "(L"+MANAGER+";"+KEY+"ZJZZZL"+MANAGER+"$PredictionTile;[BJ)V";
    private static final Set<String> WORKER_GATES = Set.of(
            PACKAGE+"PredictionBuildMetrics.captureRefreshDeferrals", PACKAGE+"PredictionBuildMetrics.viewDeferredAdmissions", MANAGER+".idleTargets",
            MANAGER+".reclaimAdmissionTarget", PACKAGE+"PredictionBuildMetrics.captureEarlyExits", MANAGER+".effectivelyDesired",
            MANAGER+".holdOuter", MANAGER+".waitForStructures", PACKAGE+"PredictionBuildLifecycle$Slots.farPreview", PACKAGE+"PredictionDiskCache.forgetTerrain");
    private static final Set<String> WORKER_COUNTERS = Set.of("ADMIT_NOT_DESIRED","ADMIT_RELEASED","ADMIT_MEDIUM",
            "ADMIT_TERRAIN_NEEDED","ADMIT_SURFACE_READY","ADMIT_NO_PREVIOUS","ADMIT_CPU_BUDGET","ADMIT_NO_RESERVATION");

    private static ClassNode manager() throws Exception { return type("PredictionTileManager"); }

    private static ClassNode type(String name) throws Exception {
        var node=new ClassNode();
        try (var in=PredictionTileManager.class.getResourceAsStream(name+".class")) {
            new ClassReader(in).accept(node,0);
        }
        return node;
    }

    private static MethodNode method(String name,String desc) throws Exception {
        return manager().methods.stream().filter(m->m.name.equals(name) && m.desc.equals(desc)).findFirst().orElseThrow();
    }

    private static boolean call(AbstractInsnNode x,String name) {
        return x instanceof MethodInsnNode call && call.owner.equals(MANAGER) && call.name.equals(name);
    }

    private static long calls(MethodNode method,String name) {
        long count=0;
        for (var x:method.instructions) if (call(x,name)) count++;
        return count;
    }

    /** The called method or the instance field that is read, otherwise null. */
    private static String gate(AbstractInsnNode x) {
        if (x instanceof MethodInsnNode call) return call.owner+"."+call.name;
        return x.getOpcode()==Opcodes.GETFIELD && x instanceof FieldInsnNode field ? field.owner+"."+field.name : null;
    }

    private static AbstractInsnNode next(AbstractInsnNode x) {
        do { x=x.getNext(); } while (x.getOpcode()<0);
        return x;
    }

    @Test void theGenerationTurnReadsCoverageOnce() throws Exception {
        var turn=method("serviceGenerationTurn","(IIJ)Z");
        assertEquals(1,calls(turn,"coverageEstablished"));
        assertEquals(1,calls(turn,"serviceNearTerrainGoals"));
    }

    @Test void everyRefusalFollowsAGateTheAddOnKnows() throws Exception {
        var enqueue=method("enqueue","("+KEY+"IIZZ)L"+ADMISSION+";");
        var rejected=enqueue.tryCatchBlocks.stream()
                .filter(b->"java/util/concurrent/RejectedExecutionException".equals(b.type)).map(b->b.handler).toList();
        assertFalse(rejected.isEmpty());
        var unnamed=new ArrayList<Integer>();
        var strange=new ArrayList<String>();
        boolean known=false;
        int line=0, refusals=0;
        for (var x:enqueue.instructions) {
            if (x instanceof LineNumberNode number) line=number.line;
            if (x.getOpcode()==Opcodes.GETSTATIC && x instanceof FieldInsnNode field) {
                if (field.owner.equals(WAIT)) {
                    if (WAITS.contains(field.name)) known=true;
                    else strange.add(field.name);
                } else known|=LEASE.equals(field.owner+"."+field.name);
            }
            var gate=gate(x);
            known|=rejected.contains(x) || gate!=null && ADMISSION_GATES.contains(gate);
            if (x.getOpcode()!=Opcodes.ARETURN) continue;
            var value=x.getPrevious();
            while (value.getOpcode()<0) value=value.getPrevious();
            boolean admitted=value instanceof FieldInsnNode field && field.owner.equals(ADMISSION) && field.name.equals("QUEUED");
            if (!call(value,"enqueue") && !admitted) {
                refusals++;
                if (!known) unnamed.add(line);
            }
            known=false;
        }
        assertTrue(refusals>30,"refusals found: "+refusals);
        assertEquals(List.of(),strange,"waits the add-on does not know");
        assertEquals(List.of(),unnamed,"source lines of refusals without a known gate");
    }

    // Javac ends a guarded region before every return, so a region stands for one exit of the worker.
    @Test void everyWorkerExitFollowsAGateTheAddOnKnows() throws Exception {
        var node=type("PredictionTileBuild");
        var metrics=type("PredictionBuildMetrics");
        var workers=node.methods.stream().filter(m->m.name.equals("run") && m.desc.equals("()V") && calls(m,"publishTile")!=0
                && (m.access&Opcodes.ACC_STATIC)==0).toList();
        assertEquals(1,workers.size(),"workers with the captured values the add-on expects");
        var worker=workers.getFirst();
        var grid=type("PredictionTileBuild$TerrainGrid").methods.stream()
                .filter(m->m.name.equals("build") && m.desc.equals(BUILD) && calls(m,"publishTile")!=0).findFirst().orElseThrow();
        var unnamed=new ArrayList<Integer>();
        int exits=0, held=0;
        for (var region:worker.tryCatchBlocks) {
            if (!(MANAGER+"$PredictionDemandChanged").equals(region.type)) continue;
            String last=null;
            boolean published=false, heldAgain=false;
            int line=0;
            for (var x=region.start.getNext();x!=region.end;x=x.getNext()) {
                if (x instanceof LineNumberNode number) line=number.line;
                published|=call(x,"publishTile") || x instanceof MethodInsnNode call && call.owner.equals(GRID)
                        && call.name.equals("build") && call.desc.equals(BUILD);
                heldAgain|=call(x,"deferOuter");
                if ((WORKER+".finishedCacheOnly").equals(gate(x))) last="finishedCacheOnly";
                var gate=gate(x);
                if ((PACKAGE+"PredictionBuildMetrics.admissionReasons").equals(gate)) last=counter(metrics,next(x));
                else if (gate!=null && WORKER_GATES.contains(gate)) last=gate;
            }
            if (published) continue;
            exits++;
            if (last==null) unnamed.add(line);
            if (heldAgain) {
                held++;
                assertEquals(MANAGER+".holdOuter",last,"a grid held again is deferred, not cancelled");
            }
        }
        String last=null;
        boolean published=false;
        int line=0;
        for (var x:grid.instructions) {
            if (x instanceof LineNumberNode number) line=number.line;
            published|=call(x,"publishTile");
            var gate=gate(x);
            if ((PACKAGE+"PredictionBuildMetrics.admissionReasons").equals(gate)) last=counter(metrics,next(x));
            else if (gate!=null && WORKER_GATES.contains(gate)) last=gate;
            if (x.getOpcode()!=Opcodes.RETURN) continue;
            if (!published) {
                exits++;
                if (last==null) unnamed.add(line);
            }
            last=null;
            published=false;
        }
        assertTrue(exits>10,"exits found: "+exits);
        assertEquals(1,held);
        assertEquals(List.of(),unnamed,"source lines of worker exits without a known gate");
    }

    private static String counter(ClassNode node,AbstractInsnNode index) {
        int value=index instanceof IntInsnNode push ? push.operand : index.getOpcode()-Opcodes.ICONST_0;
        var name=node.fields.stream().filter(f->f.name.startsWith("ADMIT_") && Integer.valueOf(value).equals(f.value))
                .findFirst().orElseThrow().name;
        assertTrue(WORKER_COUNTERS.contains(name),"worker counter "+name);
        return name;
    }
}
