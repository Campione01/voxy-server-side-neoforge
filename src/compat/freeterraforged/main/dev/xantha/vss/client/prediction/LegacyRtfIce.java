package dev.xantha.vss.client.prediction;

import dev.xantha.vss.common.VSSLogger;
import dev.xantha.vss.common.worldgen.FreeTerraForgedVariant;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.biome.Biome;

/**
 * Which of RTF 0.0.9's own rivers, lakes and rills freeze. RTF decides it while it places their water, by more than the
 * temperature, and keeps the game's later freeze step off the water it leaves liquid.
 */
final class LegacyRtfIce {
    private final FreeTerraForgedWater water;
    private final Method canFreeze, role;
    private final Field landform, lakeLand, rill;
    private final byte rillLandform;
    private final Object creek;

    /** Null where RTF decides no ice: an earlier release, another variant, or a level without REALISTIC hydrology. */
    static LegacyRtfIce of(Object context, FreeTerraForgedWater water) {
        if (!water.hydrology()) return null;
        try {
            if (context.getClass().getMethod("fluvialOverlay").invoke(context) == null) return null;
            return new LegacyRtfIce(context.getClass().getClassLoader(), water);
        } catch (ReflectiveOperationException changed) {
            VSSLogger.warn("Ice on predicted rivers and lakes of RTF's REALISTIC hydrology follows the temperature alone: " + changed);
            return null;
        }
    }

    private LegacyRtfIce(ClassLoader loader, FreeTerraForgedWater water) throws ReflectiveOperationException {
        this.water = water;
        var variant = FreeTerraForgedVariant.LEGACY;
        Class<?> cell = loader.loadClass(variant.worldgenClass("cell.Cell"));
        landform = cell.getField("fluvialLandform");
        lakeLand = cell.getField("fluvialLakeLandBiome");
        rill = cell.getField("fluvialRill");
        role = rill.getType().getMethod("role");
        creek = role.getReturnType().getField("CREEK").get(null);
        rillLandform = loader.loadClass(variant.worldgenClass("cell.fluvial.FluvialLandform")).getField("RILL").getByte(null);
        canFreeze = loader.loadClass(variant.worldgenClass("surface.fluvial.FluvialFreezePolicy"))
                .getMethod("canFreeze", byte.class, Biome.class, Biome.class, BlockPos.class);
        if (!Modifier.isStatic(canFreeze.getModifiers()) || canFreeze.getReturnType() != boolean.class)
            throw new NoSuchMethodException("static boolean " + canFreeze);
    }

    /** Whether the water of the cell's column is RTF's own. */
    boolean decides(Object cell) {
        try { return water.surfaceY(cell) != Integer.MIN_VALUE; }
        catch (ReflectiveOperationException failure) { throw new IllegalStateException("RTF water query failed", failure); }
    }

    /**
     * Whether RTF keeps the column's water liquid although it is cold enough to freeze. top is the top water block, exposed the
     * biome of the block above it. Also false where that is not the top of RTF's own water.
     */
    boolean keepsLiquid(Object cell, Biome exposed, BlockPos top) {
        try {
            if (water.surfaceY(cell) != top.getY() + 1) return false;
            byte kind = landform.getByte(cell);
            // A flowing top never freezes either. Only the settled water around a column can tell; the surface stage has it.
            if (kind != rillLandform) return !(boolean) canFreeze.invoke(null, kind, exposed, lakeLand.get(cell), top);
            Object column = rill.get(cell);
            return column == null || role.invoke(column) == creek;
        } catch (ReflectiveOperationException failure) {
            throw new IllegalStateException("RTF ice query failed", failure);
        }
    }
}
