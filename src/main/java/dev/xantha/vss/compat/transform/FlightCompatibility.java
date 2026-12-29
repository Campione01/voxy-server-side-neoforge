package dev.xantha.vss.compat.transform;

import static org.objectweb.asm.Opcodes.*;
import org.objectweb.asm.tree.*;
import org.spongepowered.asm.service.MixinService;

/** Decide before transforming Entity or ChunkMap. Do not initialize any game or optional mod classes here. */
public final class FlightCompatibility {
    private FlightCompatibility() {}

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
