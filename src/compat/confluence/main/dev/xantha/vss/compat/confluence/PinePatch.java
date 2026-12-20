package dev.xantha.vss.compat.confluence;

import java.io.InputStream;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.tree.*;
import org.spongepowered.asm.service.MixinService;

import static org.objectweb.asm.Opcodes.*;

/** Check the original resource at admission and the actual instruction list immediately before weaving. */
public final class PinePatch {
    private static final String TARGET = "org/confluence/mod/common/worldgen/feature/PineTreeFeature";
    private static final String BRIDGE = "dev/xantha/vss/compat/confluence/PinePrediction";
    private static final String CONTEXT = "net/minecraft/world/level/levelgen/feature/FeaturePlaceContext";
    private static final String LEVEL = "net/minecraft/world/level/WorldGenLevel";
    private static final String SERVER = "net/minecraft/server/level/ServerLevel";
    private static final String KEY = "Lnet/minecraft/resources/ResourceKey;";
    private record Gate(InsnList code, MethodInsnNode get, MethodInsnNode dimension, TypeInsnNode region) {}

    private PinePatch() {}

    public static boolean available(String target) {
        if (!TARGET.equals(target.replace('.', '/'))) return false;
        try (InputStream in = MixinService.getService().getResourceAsStream(TARGET + ".class")) {
            if (in == null) return false;
            var node = new ClassNode();
            new ClassReader(in).accept(node, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
            if (find(node) != null) return true;
            warn("unexpected place gate");
        } catch (Exception | LinkageError error) {
            warn("cannot inspect class: " + error);
        }
        return false;
    }

    private static void warn(String reason) {
        MixinService.getService().getLogger("VSS").warn("[vss] hook unavailable: confluence-pine -> "
                + TARGET + "#place(L" + CONTEXT + ";)Z (" + reason + ")");
    }

    private static AbstractInsnNode next(AbstractInsnNode node) {
        if (node == null) return null;
        do { node = node.getNext(); } while (node != null && node.getOpcode() < 0);
        return node;
    }

    private static AbstractInsnNode previous(AbstractInsnNode node) {
        do { node = node.getPrevious(); } while (node != null && node.getOpcode() < 0);
        return node;
    }

    private static boolean calls(AbstractInsnNode node, int opcode, String owner, String name, String desc) {
        return node instanceof MethodInsnNode call && call.getOpcode() == opcode && call.owner.equals(owner)
                && call.name.equals(name) && call.desc.equals(desc);
    }

    private static Gate find(ClassNode node) {
        if (!TARGET.equals(node.name)) return null;
        Gate gate = null;
        for (var method : node.methods) {
            if (!method.name.equals("place") || !method.desc.equals("(L" + CONTEXT + ";)Z")) continue;
            for (var insn : method.instructions) {
                if (!calls(insn, INVOKEINTERFACE, LEVEL, "getLevel", "()L" + SERVER + ";")) continue;
                if (gate != null) return null;
                var dim = next(insn);
                var overworld = next(dim);
                if (!calls(dim, INVOKEVIRTUAL, SERVER, "dimension", "()" + KEY)
                        || !calls(overworld, INVOKESTATIC, "org/confluence/mod/util/OverworldUtils", "dimension", "()" + KEY)
                        || !(next(overworld) instanceof JumpInsnNode other) || other.getOpcode() != IF_ACMPNE
                        || !(next(other) instanceof VarInsnNode load) || load.getOpcode() != ALOAD
                        || !(previous(insn) instanceof VarInsnNode contextLevel) || contextLevel.getOpcode() != ALOAD
                        || load.var != contextLevel.var
                        || !(next(load) instanceof TypeInsnNode region) || region.getOpcode() != INSTANCEOF
                        || !region.desc.equals("net/minecraft/server/level/WorldGenRegion")
                        || !(next(region) instanceof JumpInsnNode outside) || outside.getOpcode() != IFEQ
                        || other.label != outside.label) return null;
                var random = next(next(outside));
                var bound = next(random);
                var draw = next(bound);
                if (!calls(random, INVOKEVIRTUAL, CONTEXT, "random", "()Lnet/minecraft/util/RandomSource;")
                        || bound == null || bound.getOpcode() != ICONST_4
                        || !calls(draw, INVOKEINTERFACE, "net/minecraft/util/RandomSource", "nextInt", "(I)I")
                        || !(next(draw) instanceof JumpInsnNode special) || special.getOpcode() != IFEQ
                        || special.label == outside.label
                        || !(next(special) instanceof FieldInsnNode original) || original.getOpcode() != GETSTATIC
                        || !original.owner.equals(TARGET) || !original.name.equals("original")
                        || !original.desc.equals("Lnet/minecraft/world/level/levelgen/feature/ConfiguredFeature;")
                        || next(outside.label) != original) return null;
                gate = new Gate(method.instructions, (MethodInsnNode)insn, (MethodInsnNode)dim, region);
            }
        }
        return gate;
    }

    public static void apply(ClassNode node) {
        var gate = find(node);
        if (gate == null) {
            warn("gate changed before application");
            return;
        }
        // Both replacements preserve stack height and branch targets. All writes
        // still go through the feature's original WorldGenLevel argument.
        gate.code.set(gate.get, new MethodInsnNode(INVOKESTATIC, BRIDGE, "dimension", "(L" + LEVEL + ";)" + KEY, false));
        gate.code.remove(gate.dimension);
        gate.code.set(gate.region, new MethodInsnNode(INVOKESTATIC, BRIDGE, "generationRegion", "(L" + LEVEL + ";)Z", false));
    }
}
