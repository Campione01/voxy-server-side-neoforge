package dev.xantha.vss.client.prediction;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.*;

/** The compatibility add-on finds these methods by bytecode shape, and drops its hook if the shape is unfamiliar. */
class PredictionHookShapeTest {
    private static final String PACKAGE = "dev/xantha/vss/client/prediction/";
    private static final String MANAGER = PACKAGE+"PredictionTileManager";
    private static final String ADMISSION = MANAGER+"$Admission";
    // What the add-on accepts as the reason of a refusal, besides a Wait. Same list as the
    // admission gates in its PredictionFunnelTargets; add a name there before using it here.
    private static final Set<String> GATES = Set.of(
            MANAGER+".paused", MANAGER+".decorationAllowed", MANAGER+".generationReady", MANAGER+".dimension",
            MANAGER+".voxyOwnedTiles", MANAGER+".captureRefreshDeferrals", MANAGER+".previewOnly",
            MANAGER+".terrainBuildNeeded", MANAGER+".firstMedium", MANAGER+".outerFull", MANAGER+".firstOuter",
            PACKAGE+"PredictionDispatch$Waits.blocked", PACKAGE+"PredictionGridWait$Queue.blocked",
            PACKAGE+"LegacyGridWait$Ticket.ready", PACKAGE+"PredictionTerrainHints$Gate.LEASE_YIELD");

    private static MethodNode method(String name,String desc) throws Exception {
        var node=new ClassNode();
        try (var in=PredictionTileManager.class.getResourceAsStream("PredictionTileManager.class")) {
            new ClassReader(in).accept(node,0);
        }
        return node.methods.stream().filter(m->m.name.equals(name) && m.desc.equals(desc)).findFirst().orElseThrow();
    }

    private static long calls(MethodNode method,String name) {
        long count=0;
        for (var x:method.instructions)
            if (x instanceof MethodInsnNode call && call.owner.equals(MANAGER) && call.name.equals(name)) count++;
        return count;
    }

    @Test void theGenerationTurnReadsCoverageOnce() throws Exception {
        var turn=method("serviceGenerationTurn","(IIJ)Z");
        assertEquals(1,calls(turn,"coverageEstablished"));
        assertEquals(1,calls(turn,"serviceNearTerrainGoals"));
    }

    private static boolean names(AbstractInsnNode x) {
        if (x instanceof MethodInsnNode call) return GATES.contains(call.owner+"."+call.name);
        return (x.getOpcode()==Opcodes.GETFIELD || x.getOpcode()==Opcodes.GETSTATIC)
                && x instanceof FieldInsnNode field && (GATES.contains(field.owner+"."+field.name)
                || field.owner.equals(PACKAGE+"PredictionDispatch$Wait"));
    }

    @Test void everyRefusalFollowsAGateTheAddOnKnows() throws Exception {
        var enqueue=method("enqueue","(L"+MANAGER+"$PredictionTileKey;IIZZ)L"+ADMISSION+";");
        var rejected=enqueue.tryCatchBlocks.stream()
                .filter(b->"java/util/concurrent/RejectedExecutionException".equals(b.type)).map(b->b.handler).toList();
        assertFalse(rejected.isEmpty());
        var unnamed=new ArrayList<Integer>();
        boolean known=false;
        int line=0, refusals=0;
        for (var x:enqueue.instructions) {
            if (x instanceof LineNumberNode number) line=number.line;
            known|=rejected.contains(x) || names(x);
            if (x.getOpcode()!=Opcodes.ARETURN) continue;
            var value=x.getPrevious();
            while (value.getOpcode()<0) value=value.getPrevious();
            boolean handedOn=value instanceof MethodInsnNode call && call.owner.equals(MANAGER) && call.name.equals("enqueue");
            boolean admitted=value instanceof FieldInsnNode field && field.owner.equals(ADMISSION) && field.name.equals("QUEUED");
            if (!handedOn && !admitted) {
                refusals++;
                if (!known) unnamed.add(line);
            }
            known=false;
        }
        assertTrue(refusals>30,"refusals found: "+refusals);
        assertEquals(List.of(),unnamed,"source lines of refusals without a known gate");
    }
}
