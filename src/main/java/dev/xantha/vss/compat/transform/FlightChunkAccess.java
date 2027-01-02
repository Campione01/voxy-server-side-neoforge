package dev.xantha.vss.compat.transform;

import static org.objectweb.asm.Opcodes.*;
import org.objectweb.asm.tree.*;

/** Installs both server-thread exits on the merged cache miss or leaves the whole cache alone. */
public final class FlightChunkAccess {
    private FlightChunkAccess() {}

    private static final String FLIGHT = "dev/xantha/vss/networking/server/hints/PlayerFlight";
    private static final String STATUS = "net/minecraft/world/level/chunk/status/ChunkStatus";
    private static final String ARGS = "(IIL" + STATUS + ";Z)";
    private static final String GET = ARGS + "Lnet/minecraft/world/level/chunk/ChunkAccess;";
    private static final String LEVEL = "Lnet/minecraft/server/level/ServerLevel;";
    private static final String HOLDER = "Lnet/minecraft/server/level/ChunkHolder;";
    private static final String VISIBLE = "getVisibleChunkIfPresent";
    private static final String LOOKUP = "(J)" + HOLDER;

    private record Miss(MethodNode method, AbstractInsnNode start) {}

    /** Only mark calls that survived weaving. Optional injectors may merge an unused handler. */
    public static void markLithium(ClassNode node, boolean sweep) {
        // Redirect runs before postApply. MixinExtras wrappers are still pending at this point.
        boolean constructor = !sweep;
        boolean read = false;
        for (var method : node.methods) {
            for (var op : method.instructions) {
                if (!(op instanceof MethodInsnNode call) || !call.owner.equals(node.name)) continue;
                if (sweep && method.name.equals("<init>") && call.name.endsWith("$vss$rememberFlyer"))
                    constructor = true;
                if (call.name.endsWith(sweep ? "$vss$flightChunk" : "$vss$flightSupport"))
                    read = true;
            }
        }
        if (constructor && read) node.interfaces.add(FLIGHT + "$WaitHook");
    }

    public static void apply(ClassNode node) {
        Miss miss = find(node);
        if (miss == null) {
            org.slf4j.LoggerFactory.getLogger("vss").warn(
                    "[vss] hook unavailable: player-flight-wait -> {}#getChunk{} (unknown cache miss; flight skipping disabled)",
                    node.name.replace('/', '.'), GET);
            return;
        }
        // Keep the original invocation and its operands intact for other mods. Neither early
        // return can reach the cache write, including Lithium's addToCache after getChunkBlocking.
        var code = new InsnList();
        var biome = new LabelNode();
        var resume = new LabelNode();
        var absent = new LabelNode();
        code.add(new VarInsnNode(ILOAD, 4));
        code.add(new JumpInsnNode(IFEQ, biome));
        arguments(code, node.name, "FULL", resume);
        code.add(new MethodInsnNode(INVOKESTATIC, FLIGHT, "coldRead",
                "(" + LEVEL + "II)Lnet/minecraft/world/level/chunk/LevelChunk;", false));
        code.add(new InsnNode(DUP));
        code.add(new JumpInsnNode(IFNULL, absent));
        code.add(new InsnNode(ARETURN));
        code.add(absent);
        code.add(new InsnNode(POP));
        code.add(new JumpInsnNode(GOTO, resume));
        code.add(biome);
        arguments(code, node.name, "BIOMES", resume);
        // Lithium looks up the holder inside the blocking helper. No local slot is shared.
        code.add(new VarInsnNode(ALOAD, 0));
        code.add(new VarInsnNode(ILOAD, 1));
        code.add(new VarInsnNode(ILOAD, 2));
        code.add(new MethodInsnNode(INVOKESTATIC, "net/minecraft/world/level/ChunkPos", "asLong", "(II)J", false));
        code.add(new MethodInsnNode(INVOKEVIRTUAL, node.name, VISIBLE, LOOKUP, false));
        code.add(new MethodInsnNode(INVOKESTATIC, FLIGHT, "coldBiome", "(" + LEVEL + "II" + HOLDER + ")Z", false));
        code.add(new JumpInsnNode(IFEQ, resume));
        code.add(new InsnNode(ACONST_NULL));
        code.add(new InsnNode(ARETURN));
        code.add(resume);
        miss.method.instructions.insertBefore(miss.start, code);
        miss.method.maxStack += 1;
        node.interfaces.add(FLIGHT + "$WaitHook");
    }

    private static void arguments(InsnList code, String owner, String status, LabelNode resume) {
        code.add(new VarInsnNode(ALOAD, 3));
        code.add(new FieldInsnNode(GETSTATIC, STATUS, status, "L" + STATUS + ";"));
        code.add(new JumpInsnNode(IF_ACMPNE, resume));
        code.add(new VarInsnNode(ALOAD, 0));
        code.add(new FieldInsnNode(GETFIELD, owner, "level", LEVEL));
        code.add(new VarInsnNode(ILOAD, 1));
        code.add(new VarInsnNode(ILOAD, 2));
    }

    private static Miss find(ClassNode node) {
        if (node.fields.stream().noneMatch(f -> f.name.equals("level") && f.desc.equals(LEVEL) && (f.access & ACC_STATIC) == 0)
                || node.methods.stream().noneMatch(m -> m.name.equals(VISIBLE) && m.desc.equals(LOOKUP)
                && (m.access & ACC_STATIC) == 0)) return null;
        Miss found = null;
        for (var method : node.methods) {
            if ((method.access & ACC_STATIC) != 0 || !GET.equals(method.desc)
                    || !(method.name.equals("getChunk") || method.name.startsWith("getChunk$mixinextras$wrapped$"))) continue;
            boolean mainThread = false, hit = false;
            for (var insn : method.instructions) {
                if (insn instanceof FieldInsnNode f && f.getOpcode() == GETFIELD && f.owner.equals(node.name)
                        && f.name.equals("mainThread") && f.desc.equals("Ljava/lang/Thread;")) mainThread = true;
                if (mainThread && insn.getOpcode() == ARETURN && insn.getPrevious() instanceof VarInsnNode load
                        && load.getOpcode() == ALOAD) hit = true;
                if (!(insn instanceof MethodInsnNode call) || !call.owner.equals(node.name)
                        || call.getOpcode() != INVOKEVIRTUAL) continue;
                if (!(call.name.equals("getChunkFutureMainThread") && call.desc.equals(ARGS + "Ljava/util/concurrent/CompletableFuture;")
                        || call.name.equals("getChunkBlocking") && call.desc.equals(GET))) continue;
                if (!hit || found != null) return null;
                AbstractInsnNode start = call;
                for (int i = 4; i >= 0; i--) {
                    start = start.getPrevious();
                    if (!(start instanceof VarInsnNode var) || var.var != i
                            || var.getOpcode() != (i == 0 || i == 3 ? ALOAD : ILOAD)) return null;
                }
                found = new Miss(method, start);
            }
        }
        return found;
    }
}
