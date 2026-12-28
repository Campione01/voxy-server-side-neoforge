package dev.xantha.vss.client.prediction;

import dev.xantha.vss.common.VSSLogger;
import dev.xantha.vss.common.worldgen.FreeTerraForgedVariant;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.biome.Biome;

/**
 * Which of RTF's own rivers, lakes and rills freeze. RTF decides it while it places their water, by more than the
 * temperature, and keeps the game's later freeze step off the water it leaves liquid.
 */
final class LegacyRtfIce {
    private final FreeTerraForgedWater water;
    private final Method canFreeze, role;
    private final Field landform, lakeLand, rill;
    private final byte rillLandform;
    private final Object creek;
    private final Rivers rivers;

    /** Null where RTF decides no ice: an earlier release, another variant, or a level without REALISTIC hydrology. */
    static LegacyRtfIce of(Object context, FreeTerraForgedWater water, LegacyRtfDecidedCells cells) {
        if (!water.hydrology()) return null;
        try {
            if (context.getClass().getMethod("fluvialOverlay").invoke(context) == null) return null;
            return new LegacyRtfIce(context, water, cells);
        } catch (ReflectiveOperationException changed) {
            VSSLogger.warn("Ice on predicted rivers and lakes of RTF's REALISTIC hydrology follows the temperature alone: " + changed);
            return null;
        }
    }

    private LegacyRtfIce(Object context, FreeTerraForgedWater water, LegacyRtfDecidedCells cells) throws ReflectiveOperationException {
        this.water = water;
        ClassLoader loader = context.getClass().getClassLoader();
        var variant = FreeTerraForgedVariant.LEGACY;
        Class<?> cell = loader.loadClass(variant.worldgenClass("cell.Cell"));
        landform = cell.getField("fluvialLandform");
        lakeLand = cell.getField("fluvialLakeLandBiome");
        rill = cell.getField("fluvialRill");
        role = rill.getType().getMethod("role");
        creek = role.getReturnType().getField("CREEK").get(null);
        Class<?> forms = loader.loadClass(variant.worldgenClass("cell.fluvial.FluvialLandform"));
        rillLandform = forms.getField("RILL").getByte(null);
        canFreeze = loader.loadClass(variant.worldgenClass("surface.fluvial.FluvialFreezePolicy"))
                .getMethod("canFreeze", byte.class, Biome.class, Biome.class, BlockPos.class);
        if (!Modifier.isStatic(canFreeze.getModifiers()) || canFreeze.getReturnType() != boolean.class)
            throw new NoSuchMethodException("static boolean " + canFreeze);
        Method mouth;
        try { mouth = cell.getMethod("fluvialMouthWater"); }
        catch (NoSuchMethodException older) { mouth = null; }
        rivers = mouth == null ? null : new Rivers(context, cell, forms, mouth, cells);
    }

    /** Whether the water of the cell's column is RTF's own. */
    boolean decides(Object cell) {
        try {
            return water.surfaceY(cell) != Integer.MIN_VALUE
                    || rivers != null && rivers.seaMouth(cell, landform.getByte(cell));
        }
        catch (ReflectiveOperationException failure) { throw new IllegalStateException("RTF water query failed", failure); }
    }

    /**
     * Whether RTF keeps the column's water liquid although it is cold enough to freeze. top is the top water block, exposed the
     * biome of the block above it. Also false where that is not the top of RTF's own water.
     */
    boolean keepsLiquid(Object cell, Biome exposed, BlockPos top) {
        try {
            byte kind = landform.getByte(cell);
            if (rivers != null && top.getY() == rivers.seaTop && rivers.seaMouth(cell, kind)) return true;
            int surface = water.surfaceY(cell);
            if (surface == Integer.MIN_VALUE || surface != top.getY() + 1) return false;
            if (kind == rillLandform || rivers != null && kind == rivers.steppedCreek) {
                Object column = rill.get(cell);
                return column == null || role.invoke(column) == creek;
            }
            if (rivers != null && (boolean) rivers.mouth.invoke(cell)) return true;
            if (!(boolean) canFreeze.invoke(null, kind, exposed, lakeLand.get(cell), top)) return true;
            return rivers != null && kind == rivers.channel && (boolean) rivers.surface.invoke(cell)
                    && !rivers.keepsChannelIce(rivers.smallPool(cell), top.getX(), top.getZ(), surface);
        } catch (ReflectiveOperationException failure) {
            throw new IllegalStateException("RTF ice query failed", failure);
        }
    }

    /** FluvialFreezePolicy's river rules, bound only on hosts with river-surface marks. Heights here are top faces. */
    private final class Rivers {
        private final LegacyRtfDecidedCells cells;
        private final Method mouth, surface, place;
        private final Field columnClass, reach;
        private final byte channel, sea, steppedCreek;
        private final int seaTop, pool, broad;

        Rivers(Object context, Class<?> cell, Class<?> forms, Method mouth, LegacyRtfDecidedCells cells)
                throws ReflectiveOperationException {
            this.cells = cells;
            this.mouth = mouth;
            surface = cell.getMethod("fluvialSurface");
            columnClass = cell.getField("fluvialClass");
            reach = cell.getField("fluvialReach");
            channel = forms.getField("CHANNEL").getByte(null);
            sea = forms.getField("SEA").getByte(null);
            steppedCreek = forms.getField("CREEK").getByte(null);
            Object levels = context.getClass().getField("levels").get(context);
            seaTop = levels.getClass().getField("waterY").getInt(levels);
            ClassLoader loader = cell.getClassLoader();
            String hydrology = FreeTerraForgedVariant.LEGACY.worldgenClass("hydrology.v2.");
            Class<?> classification = loader.loadClass(hydrology + "ColumnClass");
            Class<?> deposit = loader.loadClass(hydrology + "RiverDeposit");
            place = classification.getMethod("place", short.class);
            pool = classification.getField("PLACE_POOL").getInt(null);
            broad = deposit.getField("MEDIUM").getInt(null) | deposit.getField("LARGE").getInt(null);
        }

        boolean seaMouth(Object cell, byte kind) throws ReflectiveOperationException {
            // This water came from noise. BedFacts protects it even when the planner found no channel.
            return kind == sea && (boolean) surface.invoke(cell) && (boolean) mouth.invoke(cell);
        }

        boolean smallPool(Object cell) throws ReflectiveOperationException {
            return (reach.getShort(cell) & broad) == 0 && (int) place.invoke(null, columnClass.getShort(cell)) == pool;
        }

        private int top(int x, int z) throws ReflectiveOperationException {
            Object cell = cells.cellAt(x, z);
            return cell == null ? Integer.MIN_VALUE : water.surfaceY(cell);
        }

        private boolean step(int neighbour, int top) {
            return neighbour != Integer.MIN_VALUE && neighbour != top;
        }

        // The centre cell can be recycled on the next lookup. Read all of its marks before asking for neighbours.
        boolean keepsChannelIce(boolean smallPool, int x, int z, int top) throws ReflectiveOperationException {
            if (cells == null) return true;
            int west = top(x - 1, z), east = top(x + 1, z), north = top(x, z - 1), south = top(x, z + 1);
            if (step(west, top) || step(east, top) || step(north, top) || step(south, top)) return false;
            if (smallPool) return true;
            // The bank must face a full interior column. Two opposite banks cannot freeze a narrow reach shut.
            return west == Integer.MIN_VALUE && east == top && interior(x + 1, z, 1, 0, top)
                    || east == Integer.MIN_VALUE && west == top && interior(x - 1, z, -1, 0, top)
                    || north == Integer.MIN_VALUE && south == top && interior(x, z + 1, 0, 1, top)
                    || south == Integer.MIN_VALUE && north == top && interior(x, z - 1, 0, -1, top);
        }

        private boolean interior(int x, int z, int dx, int dz, int top) throws ReflectiveOperationException {
            return top(x + dx, z + dz) == top && top(x + dz, z + dx) == top && top(x - dz, z - dx) == top;
        }
    }
}
