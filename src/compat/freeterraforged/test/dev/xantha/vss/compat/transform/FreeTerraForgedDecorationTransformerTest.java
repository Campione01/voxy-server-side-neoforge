package dev.xantha.vss.compat.transform;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.*;
import java.nio.file.Path;
import java.util.List;
import java.util.jar.JarFile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.tree.*;
import org.objectweb.asm.tree.analysis.Analyzer;
import org.objectweb.asm.tree.analysis.BasicVerifier;
import org.spongepowered.asm.logging.ILogger;
import org.spongepowered.asm.service.IMixinService;
import org.spongepowered.asm.service.MixinService;

class FreeTerraForgedDecorationTransformerTest {
    @Test
    @EnabledIfSystemProperty(named="vss.freeTerraForgedJar", matches=".+")
    void releasedPlacementKeepsAlgorithmsAndGetsOnlyReadOnlyContextBridges() throws Exception {
        int classes = 0, changes = 0, riverReads = 0;
        var bridges = new java.util.TreeMap<String, String>();
        var unadapted = new java.util.TreeSet<String>();
        boolean reTerraForged;
        try (var jar = new JarFile(Path.of(System.getProperty("vss.freeTerraForgedJar")).toFile())) {
            reTerraForged = jar.getEntry("raccoonman/reterraforged/world/worldgen/feature/ErodeFeature.class") != null;
            for (var entry : jar.stream().filter(e -> e.getName().endsWith(".class")).toList()) {
                var node = new ClassNode();
                try (var in = jar.getInputStream(entry)) { new ClassReader(in).accept(node, 0); }
                int replaced = FreeTerraForgedDecorationTransformer.instrument(node);
                if (replaced == 0) {
                    unadapted.add(node.name.replace('/', '.'));
                    continue;
                }
                classes++; changes += replaced;
                var river = node.methods.stream().filter(m -> node.name.endsWith("/feature/template/TemplateFeature")
                        && m.name.equals("standsInRiver") && m.desc.equals("(Lnet/minecraft/world/level/WorldGenLevel;Lnet/minecraft/core/BlockPos;[J)Z"))
                        .findFirst();
                if (river.isPresent()) {
                    riverReads++;
                    assertEquals(1, java.util.stream.StreamSupport.stream(river.get().instructions.spliterator(), false)
                            .filter(i -> i instanceof MethodInsnNode c && c.owner.endsWith("/FreeTerraForgedDecorationContext")
                                    && c.name.equals("positionState")).count());
                }
                assertEquals(river.isPresent() ? 2 : 1, replaced, node.name);
                assertEquals(0, FreeTerraForgedDecorationTransformer.instrument(node), "adaptation is idempotent");
                for (var method : node.methods) {
                    var bridge = java.util.stream.StreamSupport.stream(method.instructions.spliterator(), false)
                            .filter(i -> i instanceof MethodInsnNode c && c.owner.endsWith("/FreeTerraForgedDecorationContext"))
                            .map(i -> ((MethodInsnNode) i).name).findFirst();
                    bridge.ifPresent(name -> bridges.put(node.name.substring(node.name.lastIndexOf('/') + 1), name));
                    if (bridge.isPresent()) new Analyzer<>(new BasicVerifier()).analyze(node.name, method);
                }
            }
        }
        assertTrue(classes >= 1, "released template/poisson classes must expose the verified context contract");
        assertEquals(classes + riverReads, changes);
        if (reTerraForged) {
            unadapted.retainAll(mixinTargets());
            assertEquals(java.util.Set.of(), unadapted, "classes the mixin names without a known lookup");
            assertEquals("randomState", bridges.get("ErodeFeature"));
            // A chance asks about its own place, which a template's origin is not.
            assertEquals("positionState", bridges.get("BiomeEdgeChanceModifier"));
            assertEquals("positionState", bridges.get("ElevationChanceModifier"));
        }
    }

    @SuppressWarnings("unchecked")
    private static List<String> mixinTargets() throws Exception {
        var mixin = new ClassNode();
        new ClassReader("dev.xantha.vss.mixin.client.FreeTerraForgedPredictionDecorationMixin").accept(mixin, 0);
        var values = mixin.invisibleAnnotations.stream().filter(a -> a.desc.equals("Lorg/spongepowered/asm/mixin/Mixin;")).findFirst().orElseThrow().values;
        return (List<String>) values.get(values.indexOf("targets") + 1);
    }

    @Test void aNamedClassWithoutAKnownLookupIsReported() {
        var node = new ClassNode();
        node.name = "raccoonman/reterraforged/world/worldgen/feature/ErodeFeature";
        var log = mock(ILogger.class);
        var service = mock(IMixinService.class);
        when(service.getLogger("VSS")).thenReturn(log);
        try (var mixin = mockStatic(MixinService.class)) {
            mixin.when(MixinService::getService).thenReturn(service);
            FreeTerraForgedDecorationTransformer.adapt(node);
        }
        verify(log).warn(startsWith("[vss] hook unavailable: freeterraforged-features -> " + node.name + " "));
        verifyNoMoreInteractions(log);
    }

    @Test void unknownClassesAndLookalikeCallsAreUntouched() {
        var node = new ClassNode();node.name = "example/mod/world/worldgen/feature/RiverGasketFeature";
        assertEquals(0, FreeTerraForgedDecorationTransformer.instrument(node));
        node.name = "etcodehome/freeterraforged/world/worldgen/feature/RiverGasketFeature";
        var method = new MethodNode(1,"place","(Ljava/lang/Object;)Z",null,null);
        node.methods.add(method);
        assertEquals(0, FreeTerraForgedDecorationTransformer.instrument(node));
    }

    @Test void onlyAHookThatAsksForTheServerWorldIsReportedWhenItsLookupIsUnknown() {
        var asks = new MethodNode(1, "hook", "(Lnet/minecraft/world/level/WorldGenLevel;)V", null, null);
        asks.instructions.add(new MethodInsnNode(org.objectweb.asm.Opcodes.INVOKEINTERFACE, "net/minecraft/world/level/WorldGenLevel",
                "getLevel", "()Lnet/minecraft/server/level/ServerLevel;", true));
        var other = new MethodNode(1, "hook", "(Lnet/minecraft/world/level/WorldGenLevel;)V", null, null);
        other.instructions.add(new MethodInsnNode(org.objectweb.asm.Opcodes.INVOKEINTERFACE, "net/minecraft/world/level/WorldGenLevel",
                "getSeed", "()J", true));
        assertEquals(0, FreeTerraForgedDecorationTransformer.instrumentHooks(java.util.List.of(asks, other)));
        assertTrue(FreeTerraForgedDecorationTransformer.askServerWorld(java.util.List.of(other, asks)));
        assertFalse(FreeTerraForgedDecorationTransformer.askServerWorld(java.util.List.of(other)));
    }

    private static final String REGION = "net/minecraft/server/level/WorldGenRegion", SERVER = "net/minecraft/server/level/ServerLevel";

    /** A hook that looks up the state of a level, but only where the level is one of the tested classes, if there are any. */
    private static MethodNode hook(String... tested) {
        String level = "net/minecraft/world/level/WorldGenLevel", chunks = "net/minecraft/server/level/ServerChunkCache";
        var hook = new MethodNode(org.objectweb.asm.Opcodes.ACC_STATIC, "hook", "(L" + level + ";)Ljava/lang/Object;", null, null);
        var ask = new LabelNode();
        for (String type : tested) {
            hook.instructions.add(new VarInsnNode(org.objectweb.asm.Opcodes.ALOAD, 0));
            hook.instructions.add(new TypeInsnNode(org.objectweb.asm.Opcodes.INSTANCEOF, type));
            hook.instructions.add(new JumpInsnNode(org.objectweb.asm.Opcodes.IFNE, ask));
        }
        if (tested.length > 0) {
            hook.instructions.add(new InsnNode(org.objectweb.asm.Opcodes.ACONST_NULL));
            hook.instructions.add(new InsnNode(org.objectweb.asm.Opcodes.ARETURN));
        }
        for (var instruction : List.of(ask, new VarInsnNode(org.objectweb.asm.Opcodes.ALOAD, 0),
                new MethodInsnNode(org.objectweb.asm.Opcodes.INVOKEINTERFACE, level, "getLevel", "()L" + SERVER + ";", true),
                new MethodInsnNode(org.objectweb.asm.Opcodes.INVOKEVIRTUAL, SERVER, "getChunkSource", "()L" + chunks + ";", false),
                new MethodInsnNode(org.objectweb.asm.Opcodes.INVOKEVIRTUAL, chunks, "randomState", "()Lnet/minecraft/world/level/levelgen/RandomState;", false),
                new InsnNode(org.objectweb.asm.Opcodes.ARETURN))) hook.instructions.add(instruction);
        hook.maxLocals = hook.maxStack = 1;
        return hook;
    }

    @Test void theLogSaysWhetherPredictionLevelsReachTheRiverTest() {
        String target = "net.minecraft.world.level.levelgen.feature.ConfiguredFeature";
        var log = mock(ILogger.class);
        var service = mock(IMixinService.class);
        when(service.getLogger("VSS")).thenReturn(log);
        try (var mixin = mockStatic(MixinService.class)) {
            mixin.when(MixinService::getService).thenReturn(service);
            ReTerraForgedFeatureHooks.adapt(target, List.of(hook()));
            ReTerraForgedFeatureHooks.adapt(target, List.of(hook(REGION, SERVER)));
            verify(log, times(2)).info("[vss] ReTerraForged's river test in " + target + " now answers prediction levels too");
            verifyNoMoreInteractions(log);
            ReTerraForgedFeatureHooks.adapt(target, List.of(hook(REGION, SERVER), hook(SERVER)));
        }
        verify(log).warn(startsWith("[vss] hook unavailable: reterraforged-features -> " + target + ".place (it passes over prediction levels"));
        verifyNoMoreInteractions(log);
    }

    // The shape of ReTerraForged 0.0.11's hooks.
    @Test void aHookThatPassesOverUnknownLevelsStillAnswersPredictionLevels() throws Exception {
        var hook = hook(REGION, SERVER);
        assertEquals(1, FreeTerraForgedDecorationTransformer.instrumentHooks(List.of(hook)));
        var calls = new java.util.ArrayList<String>();
        var tests = new java.util.ArrayList<String>();
        for (var instruction : hook.instructions) {
            if (instruction instanceof MethodInsnNode call) calls.add(call.name);
            if (instruction instanceof TypeInsnNode test && test.getOpcode() == org.objectweb.asm.Opcodes.INSTANCEOF) tests.add(test.desc);
        }
        assertEquals(List.of("generates", "positionState"), calls);
        assertEquals(List.of(SERVER), tests);
        new Analyzer<>(new BasicVerifier()).analyze("example/Hook", hook);
    }
}
