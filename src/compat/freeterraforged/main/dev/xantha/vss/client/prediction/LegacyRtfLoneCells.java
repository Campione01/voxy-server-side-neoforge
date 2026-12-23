package dev.xantha.vss.client.prediction;

import dev.xantha.vss.common.worldgen.FreeTerraForgedVariant;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;

/**
 * Cells of an RTF context that leaves out the hydrology, each from RTF's terrain function alone. What is read there is replaced
 * later and is not worth a terrain tile, so it lacks what the tile's filters move, a few blocks.
 */
final class LegacyRtfLoneCells {
    private static final class Column { int x, z; Object cell; }

    private final MethodHandle cell, read;
    private final ThreadLocal<Column> columns = ThreadLocal.withInitial(Column::new);

    LegacyRtfLoneCells(Object context) throws ReflectiveOperationException {
        var handles = MethodHandles.publicLookup();
        Class<?> type = context.getClass().getClassLoader().loadClass(FreeTerraForgedVariant.LEGACY.worldgenClass("cell.Cell"));
        Object lookup = context.getClass().getField("lookup").get(context);
        cell = handles.unreflectConstructor(type.getConstructor()).asType(MethodType.methodType(Object.class));
        var apply = handles.unreflect(lookup.getClass().getMethod("applyCell", type, int.class, int.class, boolean.class, boolean.class));
        // Load no tile, and work out the climate.
        read = MethodHandles.insertArguments(apply.bindTo(lookup), 3, false, true)
                .asType(MethodType.methodType(void.class, Object.class, int.class, int.class));
    }

    /** The cell of a block column, for this thread until it asks for another column. */
    Object cellAt(int x, int z) throws Throwable {
        Column last = columns.get();
        if (last.cell == null || last.x != x || last.z != z) {
            last.cell = null;
            Object column = (Object) cell.invokeExact();
            read.invokeExact(column, x, z);
            last.x = x;
            last.z = z;
            last.cell = column;
        }
        return last.cell;
    }
}
