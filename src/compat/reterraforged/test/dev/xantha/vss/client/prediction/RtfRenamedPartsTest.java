package dev.xantha.vss.client.prediction;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.times;

import dev.xantha.vss.common.VSSLogger;
import dev.xantha.vss.common.worldgen.LegacyRtfHydrology;
import java.lang.reflect.Proxy;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

/**
 * Parts of ReTerraForged that VSS looks up by name and can do without, with -PvssReTerraForgedJar. When a release since 0.0.9 has
 * one under another name, the log says once what the prediction loses. An earlier release never had them, and nothing is said.
 */
@EnabledIfSystemProperty(named = "vss.reTerraForgedJar", matches = ".+")
class RtfRenamedPartsTest {
    private static final String RTF = "raccoonman.reterraforged.", WORLD = RTF + "world.worldgen.";
    private static final String CONTEXT = WORLD + "GeneratorContext", STATE = WORLD + "RTFRandomState", OVERLAY = WORLD + "cell.fluvial.FluvialOverlay";

    @BeforeAll static void bootstrap() { ClientTerrainSamplerTest.bootstrapMinecraft(); }

    /** The classes of the jar. One of them, or one method of it, has another name. */
    private static final class Renamed extends URLClassLoader {
        private final String type, method;

        Renamed(String type, String method) throws Exception {
            super(new URL[]{Path.of(System.getProperty("vss.reTerraForgedJar")).toUri().toURL()}, RtfRenamedPartsTest.class.getClassLoader());
            this.type = type;
            this.method = method;
        }

        @Override protected Class<?> findClass(String name) throws ClassNotFoundException {
            if (!name.equals(type)) return super.findClass(name);
            if (method == null) throw new ClassNotFoundException(name);
            var renamed = new ClassWriter(0);
            try (var input = getResourceAsStream(name.replace('.', '/') + ".class")) {
                new ClassReader(input).accept(new ClassVisitor(Opcodes.ASM9, renamed) {
                    @Override public MethodVisitor visitMethod(int access, String own, String descriptor, String signature, String[] exceptions) {
                        return super.visitMethod(access, own.equals(method) ? own + "Renamed" : own, descriptor, signature, exceptions);
                    }
                }, 0);
            } catch (java.io.IOException unreadable) { throw new ClassNotFoundException(name, unreadable); }
            return defineClass(name, renamed.toByteArray(), 0, renamed.toByteArray().length);
        }
    }

    private interface Use { void of(ClassLoader rtf) throws Exception; }

    /** Uses such an RTF twice. Without a type it is the release as it is. */
    private static void assertNamedOnce(String part, String type, String method, Use use) throws Exception {
        try (var rtf = new Renamed(type, method); var log = mockStatic(VSSLogger.class, CALLS_REAL_METHODS)) {
            use.of(rtf);
            use.of(rtf);
            int lines = type != null && rtf.getResource(OVERLAY.replace('.', '/') + ".class") != null ? 1 : 0;
            log.verify(() -> VSSLogger.warn(contains(part)), times(lines));
            log.verify(() -> VSSLogger.warn(anyString()), times(lines));
        }
    }

    /** RTF's context with a generator that has only this overlay. A whole one needs RTF's registries, which NeoForge creates once per JVM. */
    private static Object context(ClassLoader rtf, Object overlay) throws Exception {
        var unsafe = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
        unsafe.setAccessible(true);
        var instances = (sun.misc.Unsafe) unsafe.get(null);
        Object context = instances.allocateInstance(rtf.loadClass(CONTEXT));
        var generator = context.getClass().getField("generator");
        Object tiles = instances.allocateInstance(generator.getType());
        if (overlay != null) {
            var kept = generator.getType().getDeclaredField("overlay");
            kept.setAccessible(true);
            kept.set(tiles, overlay);
        }
        generator.set(context, tiles);
        return context;
    }

    private static Object instance(Class<?> type) {
        return Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, (proxy, method, arguments) -> null);
    }

    private static final Use UNDECIDED_LAND = rtf -> {
        boolean hydrology = rtf.getResource(OVERLAY.replace('.', '/') + ".class") != null;
        assertFalse(LegacyRtfRuntime.decidesLater(context(rtf, hydrology ? LegacyRtfDryOverlay.create(rtf.loadClass(OVERLAY)) : null)));
    };
    private static final Use LEVELS = rtf -> {
        Class<?> state = rtf.loadClass(STATE);
        assertFalse(LegacyRtfHydrology.keptOut(instance(state), instance(state)));
    };

    @Test
    void theReleaseAsItIs() throws Exception {
        assertNamedOnce("", null, null, UNDECIDED_LAND);
        assertNamedOnce("", null, null, LEVELS);
    }

    @Test
    void whetherLandIsUndecided() throws Exception {
        assertNamedOnce("FluvialOverlay.Lazy", OVERLAY + "$Lazy", null, UNDECIDED_LAND);
    }

    @Test
    void whichLevelsAreKeptOutOfTheOverworldsRivers() throws Exception {
        assertNamedOnce(STATE + ".fluvialOverlay()", STATE, "fluvialOverlay", LEVELS);
        assertNamedOnce(STATE + " any more", STATE, null, rtf -> {
            Class<?> other = rtf.loadClass(WORLD + "densityfunction.tile.TileFactory");
            assertFalse(LegacyRtfHydrology.keptOut(instance(other), instance(other)));
        });
    }

    /** What RTF's mixin adds to RandomState, without the biomes. */
    private static final class State { boolean ownsRouter; long seed; Object generatorContext; }

    @Test
    void theBiomesAroundAChunk() throws Exception {
        assertNamedOnce("biomeSource", STATE, "biomeSource", rtf -> LegacyRtfRuntime.biomeSource(rtf.loadClass(STATE), new State(), null));
    }

    @Test
    void theEndOfAContext() throws Exception {
        assertNamedOnce("GeneratorContext.close()", CONTEXT, "close", rtf -> {
            Object context = context(rtf, null);
            var cache = context.getClass().getField("cache");
            var generator = context.getClass().getField("generator");
            cache.set(context, cache.getType().getConstructor(int.class, boolean.class, generator.getType()).newInstance(3, false, generator.get(context)));
            var all = rtf.loadClass(RTF + "concurrent.cache.CacheManager").getDeclaredField("CACHES");
            all.setAccessible(true);
            var caches = (List<?>) all.get(null);
            assertEquals(1, caches.size());
            new FreeTerraForgedCells(context).close();
            assertTrue(caches.isEmpty(), "the tiles are released as those of an earlier release");
        });
    }
}
