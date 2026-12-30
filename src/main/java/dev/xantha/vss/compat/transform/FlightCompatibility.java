package dev.xantha.vss.compat.transform;

import static org.objectweb.asm.Opcodes.*;
import org.objectweb.asm.tree.*;
import org.spongepowered.asm.service.MixinService;

/** Decide before transforming Entity or ChunkMap. Do not initialize any game or optional mod classes here. */
public final class FlightCompatibility {
    private FlightCompatibility() {}

    private static final String LEVEL = "net/minecraft/world/level/Level";
    private static final String POS = "Lnet/minecraft/core/BlockPos;";
    private static final String BLOCK = "Lnet/minecraft/world/level/block/state/BlockState;";
    private static final String CHUNK = "Lnet/minecraft/world/level/chunk/LevelChunk;";
    private static final String ENTITY = "Lnet/minecraft/world/entity/Entity;";
    private static final String REGIONS = "dev/xantha/vss/networking/server/hints/FlightRegions";
    private static final String TICK = REGIONS + "$Tick";
    private static final java.util.Set<String> warned = java.util.concurrent.ConcurrentHashMap.newKeySet();

    private record Site(MethodNode method, MethodInsnNode call) {}

    // A redirect owns its call. Later MixinExtras injectors still need the original node identity.
    private static Site site(ClassNode node, String name, String desc, String owner, String call, String signature,
                             String helper, String helperDesc) {
        boolean lambda = name.startsWith("lambda$");
        boolean ready = helper == null;
        Site site = null;
        int matches = 0;
        for (MethodNode m : node.methods) {
            if ((m.access & ACC_STATIC) != 0) {
                if (m.name.equals(helper) && m.desc.equals(helperDesc)) ready = true;
                continue;
            }
            if (!m.desc.equals(desc)) continue;
            if (lambda ? (m.access & ACC_SYNTHETIC) == 0 || !m.name.startsWith(name)
                    || !m.name.substring(name.length()).matches("[0-9]+")
                    : !m.name.equals(name) && !m.name.startsWith(name + "$mixinextras$wrapped$")) continue;
            for (var op : m.instructions) {
                if (op instanceof MethodInsnNode c && c.getOpcode() == INVOKEVIRTUAL
                        && c.owner.equals(owner) && c.name.equals(call) && c.desc.equals(signature)) {
                    site = new Site(m, c);
                    matches++;
                }
            }
        }
        if (ready && matches == 1) return site;
        if (warned.add(name)) org.slf4j.LoggerFactory.getLogger("vss").warn(
                "[vss] hook unavailable: player-flight-{} -> {}#{}{} ({})",
                name, node.name.replace('/', '.'), name, desc, ready ? call + " sites=" + matches : "missing " + helper);
        return null;
    }

    public static void guardReads(ClassNode node) {
        scopeY(site(node, "getBlockState", "(" + POS + ")" + BLOCK, LEVEL, "getChunk", "(II)" + CHUNK, null, null));
        scopeY(site(node, "getFluidState", "(" + POS + ")Lnet/minecraft/world/level/material/FluidState;",
                LEVEL, "getChunkAt", "(" + POS + ")" + CHUNK, null, null));
    }

    // Leave the receiver and primitive arguments in place. Restore the same tick even on nested throws.
    private static void scopeY(Site site) {
        if (site == null) return;
        MethodNode m = site.method;
        int tick = m.maxLocals++, previous = m.maxLocals++;
        var start = new LabelNode();
        var end = new LabelNode();
        var failed = new LabelNode();
        var done = new LabelNode();
        var before = new InsnList();
        before.add(new VarInsnNode(ALOAD, 0));
        before.add(new MethodInsnNode(INVOKEINTERFACE, REGIONS + "$Owner", "vss$flightRegions", "()L" + REGIONS + ";", true));
        before.add(new MethodInsnNode(INVOKEVIRTUAL, REGIONS, "current", "()L" + TICK + ";", false));
        before.add(new InsnNode(DUP));
        before.add(new VarInsnNode(ASTORE, tick));
        before.add(new VarInsnNode(ALOAD, 1));
        before.add(new MethodInsnNode(INVOKESTATIC, TICK, "enterY", "(L" + TICK + ";" + POS + ")I", false));
        before.add(new VarInsnNode(ISTORE, previous));
        before.add(start);
        m.instructions.insertBefore(site.call, before);
        var after = new InsnList();
        after.add(end);
        leaveY(after, tick, previous);
        after.add(new JumpInsnNode(GOTO, done));
        after.add(failed);
        leaveY(after, tick, previous);
        after.add(new InsnNode(ATHROW));
        after.add(done);
        m.instructions.insert(site.call, after);
        m.tryCatchBlocks.add(0, new TryCatchBlockNode(start, end, failed, null));
        m.maxStack += 2;
    }

    private static void leaveY(InsnList code, int tick, int previous) {
        code.add(new VarInsnNode(ALOAD, tick));
        code.add(new VarInsnNode(ILOAD, previous));
        code.add(new MethodInsnNode(INVOKESTATIC, TICK, "leaveY", "(L" + TICK + ";I)V", false));
    }

    public static void guardTick(ClassNode node) {
        String helper = "(Z" + ENTITY + ")Z";
        Site tick = site(node, "lambda$tick$", "(Lnet/minecraft/world/TickRateManager;"
                + "Lnet/minecraft/util/profiling/ProfilerFiller;" + ENTITY + ")V",
                "net/minecraft/server/level/DistanceManager", "inEntityTickingRange", "(J)Z", "vss$flightRange", helper);
        if (tick == null) return;
        var filter = new InsnList();
        filter.add(new VarInsnNode(ALOAD, 3));
        filter.add(new MethodInsnNode(INVOKESTATIC, node.name, "vss$flightRange", helper, false));
        tick.method.instructions.insert(tick.call, filter);
        tick.method.maxStack++;
    }

    public static void guardWall(ClassNode node) {
        Site eye = site(node, "lambda$isInWall$", "(Lnet/minecraft/world/phys/AABB;" + POS + ")Z",
                LEVEL, "getBlockState", "(" + POS + ")" + BLOCK, null, null);
        if (eye == null) return;
        int pos = eye.method.maxLocals++, level = eye.method.maxLocals++;
        var done = new LabelNode();
        var before = new InsnList();
        before.add(new VarInsnNode(ASTORE, pos));
        before.add(new VarInsnNode(ASTORE, level));
        before.add(new VarInsnNode(ALOAD, 0));
        before.add(new VarInsnNode(ALOAD, level));
        before.add(new VarInsnNode(ALOAD, pos));
        before.add(new MethodInsnNode(INVOKESTATIC,
                "dev/xantha/vss/networking/server/hints/PlayerFlight", "movementAir",
                "(" + ENTITY + "L" + LEVEL + ";" + POS + ")" + BLOCK, false));
        before.add(new InsnNode(DUP));
        before.add(new JumpInsnNode(IFNONNULL, done));
        before.add(new InsnNode(POP));
        before.add(new VarInsnNode(ALOAD, level));
        before.add(new VarInsnNode(ALOAD, pos));
        eye.method.instructions.insertBefore(eye.call, before);
        eye.method.instructions.insert(eye.call, done);
        eye.method.maxStack++;
    }

    // Lionfish merges its own helper into Entity. A wrapper on move's vanilla calls cannot see it.
    public static void guardLionfish(ClassNode entity) {
        var methods = dev.xantha.vss.compat.thebeyond.BeyondHandlerPatch.mergedFrom(entity,
                "com.github.L_Ender.lionfishapi.mixin.EntityMixin");
        if (methods.isEmpty()) {
            var mods = net.neoforged.fml.loading.LoadingModList.get();
            if (mods == null || mods.getModFileById("lionfishapi") != null)
                MixinService.getService().getLogger("vss").warn("Lionfish flight read skipped: no EntityMixin methods merged");
            return;
        }
        String vec = "Lnet/minecraft/world/phys/Vec3;";
        String level = "net/minecraft/world/level/Level";
        String fluid = "Lnet/minecraft/world/level/material/FluidState;";
        String pos = "Lnet/minecraft/core/BlockPos;";
        for (var method : methods) {
            if ((method.access & ACC_STATIC) != 0 || !method.name.endsWith("$fluidCollision")
                    || !method.desc.equals("(" + vec + ")" + vec)) continue;
            MethodInsnNode read = null;
            for (var insn : method.instructions) {
                if (insn instanceof MethodInsnNode call && call.getOpcode() == INVOKEVIRTUAL
                        && call.owner.equals(level) && call.name.equals("getFluidState")
                        && call.desc.equals("(" + pos + ")" + fluid)) {
                    if (read != null) { read = null; break; }
                    read = call;
                }
            }
            if (read == null) break;
            method.instructions.insertBefore(read, new VarInsnNode(ALOAD, 0));
            method.instructions.set(read, new MethodInsnNode(INVOKESTATIC,
                    "dev/xantha/vss/networking/server/hints/PlayerFlight", "collisionFluid",
                    "(L" + level + ";" + pos + "Lnet/minecraft/world/entity/Entity;)" + fluid, false));
            method.maxStack++;
            return;
        }
        MixinService.getService().getLogger("vss").warn("Lionfish flight read skipped: unexpected fluidCollision site");
    }

    public static void guardRelics(ClassNode entity) {
        var methods = dev.xantha.vss.compat.thebeyond.BeyondHandlerPatch.mergedFrom(entity,
                "it.hurts.sskirillss.relics.mixin.LivingEntityMixin");
        var mods = net.neoforged.fml.loading.LoadingModList.get();
        if (methods.isEmpty() && mods != null && mods.getModFileById("relics") == null) return;
        String level = "net/minecraft/world/level/Level";
        String pos = "Lnet/minecraft/core/BlockPos;";
        String block = "Lnet/minecraft/world/level/block/state/BlockState;";
        MethodNode target = null;
        MethodInsnNode read = null;
        int hits = 0;
        for (var method : methods) {
            if ((method.access & ACC_STATIC) != 0 || !method.name.endsWith("$setBlockFriction")
                    || !method.desc.equals("(F)F")) continue;
            for (var insn : method.instructions) {
                if (insn instanceof MethodInsnNode call && call.getOpcode() == INVOKEVIRTUAL
                        && call.owner.equals(level) && call.name.equals("getBlockState")
                        && call.desc.equals("(" + pos + ")" + block)) {
                    target = method;
                    read = call;
                    hits++;
                }
            }
        }
        if (hits != 1) {
            MixinService.getService().getLogger("vss").warn("Relics flight read skipped: expected one setBlockFriction read, found {}", hits);
            return;
        }
        target.instructions.insertBefore(read, new VarInsnNode(ALOAD, 0));
        target.instructions.set(read, new MethodInsnNode(INVOKESTATIC,
                "dev/xantha/vss/networking/server/hints/PlayerFlight", "frictionBlock",
                "(L" + level + ";" + pos + "Lnet/minecraft/world/entity/Entity;)" + block, false));
        target.maxStack++;
    }

    public static boolean allowHooks() {
        var service = MixinService.getService();
        String reason = null;
        if (Boolean.getBoolean("vss.disableFlightHooks")) reason = "vss.disableFlightHooks";
        else {
            try (var descriptor = service.getResourceAsStream("projectmach.mixins.json")) {
                if (descriptor != null || net.neoforged.fml.loading.LoadingModList.get().getModFileById("projectmach") != null)
                    reason = "ProjecT MACH";
            } catch (Exception | LinkageError unavailable) {
                reason = "mod lookup failed (" + unavailable + ")";
            }
        }
        if (reason != null) service.getLogger("vss").info("VSS flight hooks disabled: {}", reason);
        return reason == null;
    }
}
