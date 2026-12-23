package dev.xantha.vss.client.prediction;

import dev.xantha.vss.common.VSSLogger;
import dev.xantha.vss.common.worldgen.FreeTerraForgedVariant;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.invoke.WrongMethodTypeException;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.levelgen.feature.ConfiguredFeature;
import net.minecraft.world.level.levelgen.feature.Feature;
import net.minecraft.world.level.levelgen.feature.configurations.FeatureConfiguration;

/** RTF 0.0.9's own answer to whether a feature may stand somewhere: its REALISTIC rivers and lakes refuse trunks and rocks. */
final class LegacyRtfFeatureGuard {
    private final MethodHandle refuses;

    private LegacyRtfFeatureGuard(MethodHandle refuses) { this.refuses = refuses; }

    /** Null where RTF refuses nothing: an earlier release or another variant. */
    static LegacyRtfFeatureGuard of(Object context) throws ReflectiveOperationException {
        var variant = FreeTerraForgedVariant.fromClass(context.getClass());
        if (variant != FreeTerraForgedVariant.LEGACY) return null;
        ClassLoader loader = context.getClass().getClassLoader();
        String name = variant.worldgenClass("surface.fluvial.FluvialFeatureGuard");
        try {
            var method = loader.loadClass(name).getMethod("refuses", context.getClass(), Feature.class, FeatureConfiguration.class, BlockPos.class);
            return new LegacyRtfFeatureGuard(MethodHandles.publicLookup().unreflect(method).bindTo(context)
                    .asType(MethodType.methodType(boolean.class, Feature.class, FeatureConfiguration.class, BlockPos.class)));
        } catch (ClassNotFoundException absent) {
            if (hydrology(loader, variant)) warn("the class " + name + " is missing");
        } catch (ReflectiveOperationException | WrongMethodTypeException | ClassCastException | IllegalArgumentException changed) {
            warn(changed.toString());
        }
        return null;
    }

    private static boolean hydrology(ClassLoader loader, FreeTerraForgedVariant variant) {
        try { return FreeTerraForgedWater.hydrologyCell(loader.loadClass(variant.worldgenClass("cell.Cell"))); }
        catch (ClassNotFoundException absent) { return false; }
    }

    private static void warn(String reason) {
        VSSLogger.warn("Predicted trees may stand in the edge of RTF's REALISTIC rivers and lakes: " + reason);
    }

    boolean refuses(ConfiguredFeature<?, ?> feature, BlockPos origin) {
        try { return (boolean) refuses.invokeExact((Feature<?>) feature.feature(), (FeatureConfiguration) feature.config(), origin); }
        catch (RuntimeException | Error failure) { throw failure; }
        catch (Throwable failure) { throw new IllegalStateException("RTF feature guard failed", failure); }
    }
}
