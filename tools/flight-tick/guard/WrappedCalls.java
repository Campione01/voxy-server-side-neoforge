import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import org.objectweb.asm.*;
import org.objectweb.asm.tree.*;
import static org.objectweb.asm.Opcodes.*;

// Run the woven 268 lookup bodies on real receivers without replacing the GameTest server's own Level.
// Give the instance methods an explicit receiver in slot zero and relocate only their generated helpers.
final class WrappedCalls {
    static void export(ClassNode host, Path dir, String probe, String... roots) throws Exception {
        String owner = "flightcheck/" + probe;
        var out = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        out.visit(V21, ACC_PUBLIC, owner, null, "java/lang/Object", null);
        for (String field : List.of("vss", "wrap"))
            out.visitField(ACC_PUBLIC | ACC_STATIC, field, "I", null, null).visitEnd();
        var included = new LinkedHashSet<MethodNode>();
        var pending = new ArrayDeque<MethodNode>();
        for (var m : host.methods) if (List.of(roots).contains(m.name)) pending.add(m);
        while (!pending.isEmpty()) {
            var m = pending.remove();
            if (!included.add(m)) continue;
            for (var insn : m.instructions.toArray()) {
                if (insn instanceof MethodInsnNode c) {
                    if (c.name.equals("enterY") || c.name.equals("movementAir")) hit(m, c, owner, "vss");
                    if (!c.owner.equals(host.name) || !c.name.endsWith("competitor$wrap")) continue;
                    pending.add(find(host, c.name, c.desc));
                    c.desc = staticDesc(host, c.desc, c.getOpcode() == INVOKESTATIC);
                    c.owner = owner;
                    c.setOpcode(INVOKESTATIC);
                } else if (insn instanceof InvokeDynamicInsnNode indy) {
                    for (int i=0; i<indy.bsmArgs.length; i++) {
                        if (!(indy.bsmArgs[i] instanceof Handle h) || !h.getOwner().equals(host.name)) continue;
                        var bridge = find(host, h.getName(), h.getDesc());
                        if ((bridge.access & (ACC_PRIVATE | ACC_SYNTHETIC)) == 0) continue;
                        pending.add(bridge);
                        indy.bsmArgs[i] = new Handle(H_INVOKESTATIC, owner, h.getName(),
                                staticDesc(host, h.getDesc(), h.getTag() == H_INVOKESTATIC), false);
                    }
                }
            }
            if (m.name.endsWith("competitor$wrap")) hit(m, m.instructions.getFirst(), owner, "wrap");
        }
        for (var m : included) {
            m.desc = staticDesc(host, m.desc, (m.access & ACC_STATIC) != 0);
            m.access = ACC_PUBLIC | ACC_STATIC;
            m.signature = null;
            m.accept(out);
        }
        out.visitEnd();
        Files.write(dir.resolve(probe + ".class"), out.toByteArray());
    }

    private static MethodNode find(ClassNode host, String name, String desc) {
        return host.methods.stream().filter(m -> m.name.equals(name) && m.desc.equals(desc)).findFirst().orElseThrow();
    }

    private static String staticDesc(ClassNode host, String desc, boolean alreadyStatic) {
        return alreadyStatic ? desc : "(L" + host.name + ";" + desc.substring(1);
    }

    private static void hit(MethodNode m, AbstractInsnNode op, String owner, String field) {
        var code = new InsnList();
        code.add(new FieldInsnNode(GETSTATIC, owner, field, "I"));
        code.add(new InsnNode(ICONST_1));
        code.add(new InsnNode(IADD));
        code.add(new FieldInsnNode(PUTSTATIC, owner, field, "I"));
        m.instructions.insertBefore(op, code);
    }
}
