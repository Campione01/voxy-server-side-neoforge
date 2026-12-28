package dev.xantha.vss.client.prediction;

import dev.xantha.vss.common.VSSLogger;
import dev.xantha.vss.common.worldgen.FreeTerraForgedVariant;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.invoke.WrongMethodTypeException;

/**
 * Single cells of RTF 0.0.9's REALISTIC hydrology for previews, which make no terrain tile for them. RTF answers from a tile
 * when it has one, like the ground of the preview, and from its terrain function otherwise. A tile of the same column that is
 * being made at that moment is waited for, as in the preview's own reads of that column's height and biome.
 */
final class LegacyRtfDecidedCells {
    private final MethodHandle retain, ready, owns, cell, read;

    /** Null without hydrology: an earlier release, another variant, FLAT, or a client whose server's landscape is not here. */
    static LegacyRtfDecidedCells of(Object context) throws ReflectiveOperationException {
        if (FreeTerraForgedVariant.fromClass(context.getClass()) != FreeTerraForgedVariant.LEGACY) return null;
        java.lang.reflect.Method hydrology;
        try { hydrology = context.getClass().getMethod("fluvialOverlay"); }
        catch (NoSuchMethodException absent) {
            if (FreeTerraForgedWater.hydrologyCell(cellType(context))) warn(context.getClass().getName() + ".fluvialOverlay() is missing");
            return null;
        }
        Object overlay = hydrology.invoke(context);
        if (overlay == null) return null;
        try {
            return new LegacyRtfDecidedCells(context, overlay, hydrology.getReturnType());
        } catch (ReflectiveOperationException | WrongMethodTypeException changed) {
            warn(changed.toString());
            return null;
        }
    }

    private static void warn(String reason) {
        VSSLogger.warn("Previews show no river, lake or rill of RTF's REALISTIC hydrology until their surface is refined: " + reason);
    }

    private static Class<?> cellType(Object context) throws ClassNotFoundException {
        return context.getClass().getClassLoader().loadClass(FreeTerraForgedVariant.LEGACY.worldgenClass("cell.Cell"));
    }

    private LegacyRtfDecidedCells(Object context, Object overlay, Class<?> overlayType) throws ReflectiveOperationException {
        var handles = MethodHandles.publicLookup();
        Class<?> cellType = cellType(context);
        Object lookup = context.getClass().getField("lookup").get(context);
        Class<?>[] area = {int.class, int.class, int.class, int.class};
        retain = handles.unreflect(overlayType.getMethod("retainRange", area)).bindTo(overlay)
                .asType(MethodType.methodType(AutoCloseable.class, area));
        ready = handles.unreflect(overlayType.getMethod("ready", overlayType, int.class, int.class, int.class, int.class)).bindTo(overlay)
                .asType(MethodType.methodType(boolean.class, area));
        owns = handles.unreflect(overlayType.getMethod("owns", float.class, float.class)).bindTo(overlay)
                .asType(MethodType.methodType(boolean.class, float.class, float.class));
        cell = handles.unreflectConstructor(cellType.getConstructor()).asType(MethodType.methodType(Object.class));
        var apply = handles.unreflect(lookup.getClass().getMethod("applyCell", cellType, int.class, int.class, boolean.class, boolean.class));
        // Neither load a tile nor work out the climate.
        read = MethodHandles.insertArguments(apply.bindTo(lookup), 3, false, false)
                .asType(MethodType.methodType(void.class, Object.class, int.class, int.class));
    }

    /** Whether everything that can affect a rectangle of blocks, edges included, is decided and in memory. Asks RTF for nothing. */
    boolean decided(int minX, int minZ, int maxX, int maxZ) {
        try (var lease = (AutoCloseable) retain.invokeExact(minX, minZ, maxX, maxZ)) {
            return (boolean) ready.invokeExact(minX, minZ, maxX, maxZ);
        } catch (Throwable failure) { throw hydrologyFailure("RTF hydrology query failed", failure); }
    }

    /**
     * The cell of a block column, for this caller alone. Null where no landmass owns the column, so that RTF places no water
     * above the sea there. RTF forgets a landmass long before the tiles made from it, so one that is not in memory says nothing
     * about water. The column is read then too, and takes what its ground took: a tile, or the wait for the landmass.
     */
    Object cellAt(int x, int z) {
        // The lease keeps what ready() saw in memory until the cell is read.
        try (var lease = (AutoCloseable) retain.invokeExact(x, z, x, z)) {
            if ((boolean) ready.invokeExact(x, z, x, z) && !(boolean) owns.invokeExact((float) x, (float) z)) return null;
            Object column = (Object) cell.invokeExact();
            read.invokeExact(column, x, z);
            return column;
        } catch (Throwable failure) { throw hydrologyFailure("RTF hydrology cell query failed", failure); }
    }

    private static RuntimeException hydrologyFailure(String message, Throwable failure) {
        PredictionWorkDeferred.rethrowSignal(failure);
        if (failure instanceof RuntimeException runtime) return runtime;
        if (failure instanceof Error error) throw error;
        return new IllegalStateException(message, failure);
    }
}
