package dev.xantha.vss.client.prediction;

import static org.junit.jupiter.api.Assertions.*;

import dev.xantha.vss.common.worldgen.LegacyRtfClimate;
import java.lang.reflect.InvocationTargetException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.world.level.biome.BiomeSource;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.biome.FixedBiomeSource;
import net.minecraft.world.level.levelgen.DensityFunctions;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Property;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;

class LegacyRtfClimateTest {
    private static final String TERRITORY = "raccoonman.reterraforged.world.worldgen.biome.territory.";

    /** Keep the game and logger shared, but give the cache its own bridge and a partial RTF installation. */
    private static final class PartialHost extends URLClassLoader {
        PartialHost(URL vss) {
            super(new URL[]{vss}, LegacyRtfClimateTest.class.getClassLoader());
        }

        @Override protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            if (name.equals(TERRITORY + "SurfaceBiomes")) throw new ClassNotFoundException(name);
            Class<?> loaded = findLoadedClass(name);
            if (loaded != null) return loaded;
            if (name.equals(TERRITORY + "ManagedClimate")) {
                var writer = new ClassWriter(0);
                writer.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, name.replace('.', '/'), null, "java/lang/Object", null);
                writer.visitEnd();
                byte[] bytes = writer.toByteArray();
                return defineClass(name, bytes, 0, bytes.length);
            }
            if (name.startsWith(LegacyRtfClimate.class.getName()) || name.startsWith(PredictionBiomeCache.class.getName()))
                return findClass(name);
            return super.loadClass(name, resolve);
        }

        Object sample(BiomeSource source, Climate.Sampler sampler) throws ReflectiveOperationException {
            var method = loadClass(PredictionBiomeCache.class.getName()).getDeclaredMethod("sample",
                    BiomeSource.class, Climate.Sampler.class, int.class, int.class, int.class);
            method.setAccessible(true);
            return method.invoke(null, source, sampler, 3, 7, -2);
        }
    }

    @Test void incompleteClimateLeavesOtherDimensionsUsableAndWarnsOnce() throws Exception {
        ClientTerrainSamplerTest.bootstrapMinecraft();
        var biomes = VanillaRegistries.createLookup().lookupOrThrow(Registries.BIOME);
        var a = biomes.getOrThrow(Biomes.PLAINS);
        var b = biomes.getOrThrow(Biomes.END_HIGHLANDS);
        var first = new FixedBiomeSource(a);
        var second = new FixedBiomeSource(b);
        var zero = DensityFunctions.zero();
        var sampler = new Climate.Sampler(zero, zero, zero, zero, zero, zero, List.of());

        // When supplied, run the identical queries through the unpatched release.
        String previous = System.getProperty("vss.previousClimateJar");
        if (previous != null) {
            try (var old = new PartialHost(Path.of(previous).toUri().toURL())) {
                assertInstanceOf(ExceptionInInitializerError.class,
                        assertThrows(InvocationTargetException.class, () -> old.sample(first, sampler)).getCause());
                assertInstanceOf(NoClassDefFoundError.class,
                        assertThrows(InvocationTargetException.class, () -> old.sample(second, sampler)).getCause());
                System.out.println("NEGATIVE previous climate bridge failed first and subsequent queries");
            }
        }

        var warnings = new ArrayList<String>();
        var logger = (Logger) LogManager.getLogger("VSS");
        var log = new AbstractAppender("partial-climate", null, null, false, Property.EMPTY_ARRAY) {
            @Override public void append(LogEvent event) {
                if (event.getLevel() == Level.WARN) warnings.add(event.getMessage().getFormattedMessage());
            }
        };
        log.start();
        logger.addAppender(log);
        try (var host = new PartialHost(LegacyRtfClimate.class.getProtectionDomain().getCodeSource().getLocation())) {
            assertSame(a, host.sample(first, sampler));
            assertSame(b, host.sample(second, sampler));
            assertEquals(1, warnings.size(), warnings.toString());
            assertTrue(warnings.getFirst().startsWith("[vss] hook unavailable: rtf-managed-climate -> "
                    + TERRITORY.replace('.', '/') + "SurfaceBiomes ("), warnings.toString());
        } finally {
            logger.removeAppender(log);
            log.stop();
        }
    }
}
