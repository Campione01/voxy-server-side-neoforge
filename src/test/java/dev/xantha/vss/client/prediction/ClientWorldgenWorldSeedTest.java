package dev.xantha.vss.client.prediction;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.zip.ZipFile;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Handle;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InvokeDynamicInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

/**
 * Lithostitched binds every FastNoise config to the server world seed at server start. A client snapshot decoded
 * without that step samples FNL's default seed 1337: /vssclient prediction capture did so and chose the wrong
 * Lithostitched region in all 100 measured columns (taiga for boreal_taiga, woody_highlands for taiga).
 * WorldgenRegistryDependenciesTest checks the seeded values against the installed mod.
 */
class ClientWorldgenWorldSeedTest {
    private static final String PACKAGE = "dev/xantha/vss/client/prediction/";
    private static final String REGISTRIES = PACKAGE + "ClientWorldgenRegistries";
    private static final String FACTORY = ")L" + REGISTRIES + ";";

    /** Every production factory of ClientWorldgenRegistries other than decodeForWorld leaves the snapshot unseeded. */
    @Test
    void productionDecodesWorldgenSnapshotsOnlyWithTheWorldSeed() throws Exception {
        var unseeded = new TreeSet<String>();
        var seeded = new TreeSet<String>();
        var scanned = new TreeSet<String>();
        Path root = Path.of(ClientWorldgenRegistries.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        for (byte[] bytes : classFiles(root)) {
            var node = new ClassNode();
            new ClassReader(bytes).accept(node, ClassReader.SKIP_FRAMES);
            scanned.add(node.name);
            if (node.name.equals(REGISTRIES)) continue;
            for (MethodNode method : node.methods) {
                for (AbstractInsnNode instruction : method.instructions) {
                    String called = called(instruction);
                    if (called == null) continue;
                    if (called.equals("decodeForWorld")) seeded.add(node.name);
                    else unseeded.add(node.name + '.' + method.name + " -> " + called);
                }
            }
        }
        // The compat adapters compile into the same output; LithostitchedWorldSeed is one of them.
        assertTrue(scanned.containsAll(Set.of(REGISTRIES, PACKAGE + "ClientWorldgenProfileDecoder",
                PACKAGE + "RustReferenceExport", PACKAGE + "LithostitchedWorldSeed")), "scanned " + root);
        assertEquals(Set.of(), unseeded, "a snapshot decoded without the world seed leaves Lithostitched FastNoise at seed 1337");
        assertTrue(seeded.containsAll(Set.of(PACKAGE + "ClientWorldgenProfileDecoder", PACKAGE + "RustReferenceExport")),
                seeded.toString());
    }

    private static String called(AbstractInsnNode instruction) {
        if (instruction instanceof MethodInsnNode call)
            return call.owner.equals(REGISTRIES) && call.desc.endsWith(FACTORY) ? call.name : null;
        if (instruction instanceof InvokeDynamicInsnNode dynamic) {
            for (Object argument : dynamic.bsmArgs)
                if (argument instanceof Handle handle && handle.getOwner().equals(REGISTRIES) && handle.getDesc().endsWith(FACTORY))
                    return handle.getName();
        }
        return null;
    }

    private static List<byte[]> classFiles(Path root) throws Exception {
        var result = new ArrayList<byte[]>();
        if (Files.isDirectory(root)) {
            try (var files = Files.walk(root.resolve("dev/xantha/vss"))) {
                for (Path file : files.filter(f -> f.toString().endsWith(".class")).toList()) result.add(Files.readAllBytes(file));
            }
        } else try (var zip = new ZipFile(root.toFile())) {
            for (var entry : zip.stream().filter(e -> e.getName().startsWith("dev/xantha/vss/") && e.getName().endsWith(".class")).toList())
                try (var input = zip.getInputStream(entry)) { result.add(input.readAllBytes()); }
        }
        return result;
    }
}
