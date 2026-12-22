package dev.xantha.vss.client.prediction;

import dev.xantha.vss.common.VSSLogger;
import dev.xantha.vss.common.worldgen.FreeTerraForgedVariant;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;

/** Surface water elevation from the same hydrology function as FreeTerraForged's surface pass. */
final class FreeTerraForgedWater {
    private static final String RILL = "fluvialRill";
    private final Object levels;
    private final Method scale, hydrology, river, lake, wetland;
    private final Field terrain, riverLevel, waterTable, continentScale, continentModifier;
    private final float ocean;
    private final Field ultraLevel;
    private final int ultraSeaLevel;
    /** RTF 0.0.9's WaterSurfaceResolver.surfaceY(Cell, Levels): the top water block, or noWater. Null in other releases. */
    private final Method overlaySurface;
    private final int noWater;
    /** RTF 0.0.9's Cell.fluvialRill and WaterSurfaceResolver.floorY(Cell, Levels): the top block of a narrow rill's bed. Both or neither. */
    private final Field rill;
    private final Method rillFloor;

    FreeTerraForgedWater(Object context) throws ReflectiveOperationException {
        ClassLoader loader = context.getClass().getClassLoader();
        var variant = FreeTerraForgedVariant.fromClass(context.getClass());
        String prefix = variant.worldgenClass("cell.");
        levels = context.getClass().getField("levels").get(context);
        scale = levels.getClass().getMethod("scale", float.class);
        ocean = levels.getClass().getField("water").getFloat(levels);
        Class<?> cell = loader.loadClass(prefix + "Cell");
        terrain = cell.getField("terrain");
        ultraLevel = variant == FreeTerraForgedVariant.ULTRA ? cell.getField("waterLevel") : null;
        ultraSeaLevel = ultraLevel == null ? 0 : levels.getClass().getField("waterY").getInt(levels);
        overlaySurface = overlaySurface(variant, loader, cell, levels.getClass());
        noWater = overlaySurface == null ? Integer.MIN_VALUE
                : overlaySurface.getDeclaringClass().getField("NO_WATER").getInt(null);
        rillFloor = overlaySurface == null ? null : rillFloor(overlaySurface.getDeclaringClass(), cell, levels.getClass());
        rill = rillFloor == null ? null : cell.getField(RILL);
        if (ultraLevel != null || overlaySurface != null) {
            riverLevel = waterTable = continentScale = continentModifier = null;
            river = lake = wetland = hydrology = null;
            return;
        }
        Field waterLevel;
        try {
            waterLevel = cell.getField("riverWaterLevel");
        } catch (NoSuchFieldException legacyRelease) {
            // 6001/6002 use the generator's ordinary sea-level fluid picker.
            waterLevel = null;
        }
        riverLevel = waterLevel;
        if (riverLevel == null) {
            waterTable = continentScale = continentModifier = null;
            river = lake = wetland = hydrology = null;
            return;
        }
        waterTable = cell.getField("waterTable");
        river = terrain.getType().getMethod("isRiver");
        lake = terrain.getType().getMethod("isLake");
        wetland = terrain.getType().getMethod("isWetland");
        Class<?> hydrologyType = loader.loadClass(prefix + "rivermap.ContinentalHydrology");
        Method waterHeight;
        try {
            waterHeight = hydrologyType.getMethod("getComplexWaterHeight", float.class, float.class, float.class);
        } catch (NoSuchMethodException legacyRelease) {
            waterHeight = hydrologyType.getMethod("getWeightedWaterHeight", float.class);
        }
        hydrology = waterHeight;
        continentScale = hydrology.getParameterCount() == 3 ? cell.getField("globalContinentScale") : null;
        continentModifier = hydrology.getParameterCount() == 3 ? cell.getField("continentSizeModifier") : null;
    }

    /** Whether RTF's Cell has the fields of 0.0.9's hydrology, so that a missing class or method is a change and not an earlier release. */
    static boolean hydrologyCell(Class<?> cell) {
        try {
            cell.getField("fluvialWaterLevel");
            return true;
        } catch (NoSuchFieldException earlierRelease) {
            return false;
        }
    }

    private static Method overlaySurface(FreeTerraForgedVariant variant, ClassLoader loader, Class<?> cell, Class<?> levels) {
        if (variant != FreeTerraForgedVariant.LEGACY) return null;
        Class<?> resolver;
        try {
            resolver = loader.loadClass(variant.worldgenClass("surface.fluvial.WaterSurfaceResolver"));
        } catch (ClassNotFoundException absent) {
            if (hydrologyCell(cell)) VSSLogger.warn("Rivers and lakes of RTF's REALISTIC hydrology are not predicted: the class "
                    + absent.getMessage() + " is missing");
            return null;
        }
        try {
            Method surface = resolver.getMethod("surfaceY", cell, levels);
            Field dry = resolver.getField("NO_WATER");
            if (Modifier.isStatic(surface.getModifiers()) && surface.getReturnType() == int.class
                    && Modifier.isStatic(dry.getModifiers()) && dry.getType() == int.class) return surface;
        } catch (NoSuchMethodException | NoSuchFieldException changed) {
            // Same answer as a changed return type: only the water is left out.
        }
        VSSLogger.warn("Rivers and lakes of RTF's REALISTIC hydrology are not predicted: " + resolver.getName()
                + " lacks the static int surfaceY(Cell, Levels) or NO_WATER");
        return null;
    }

    private static Method rillFloor(Class<?> resolver, Class<?> cell, Class<?> levels) {
        try {
            Method floor = resolver.getMethod("floorY", cell, levels);
            cell.getField(RILL);
            if (Modifier.isStatic(floor.getModifiers()) && floor.getReturnType() == int.class) return floor;
        } catch (NoSuchMethodException | NoSuchFieldException changed) {
            // Same answer as a changed return type: only the narrow rills are left out.
        }
        VSSLogger.warn("Narrow rills of RTF's REALISTIC hydrology stay under the predicted ground: Cell." + RILL + " or the static int "
                + resolver.getName() + ".floorY(Cell, Levels) is missing");
        return null;
    }

    /**
     * Top face of the bed RTF gives a narrow rill's column when it places the water; Integer.MIN_VALUE in every other column.
     * The cell's height, and so the density, keeps the ground from before that cut.
     */
    int rillGroundY(Object cell) throws ReflectiveOperationException {
        return rill == null || rill.get(cell) == null ? Integer.MIN_VALUE : (int) rillFloor.invoke(null, cell, levels) + 1;
    }

    /** Whether the water comes from RTF 0.0.9's hydrology cells. */
    boolean hydrology() { return overlaySurface != null; }

    int surfaceY(Object cell) throws ReflectiveOperationException {
        if (overlaySurface != null) {
            // The rill, block-exact bed and sea rules have their own order there. VSS stores the water block's top face.
            int top = (int) overlaySurface.invoke(null, cell, levels);
            return top == noWater ? Integer.MIN_VALUE : top + 1;
        }
        if (ultraLevel != null) {
            float level = ultraLevel.getFloat(cell);
            if (level <= 0) return Integer.MIN_VALUE;
            int y = (int) scale.invoke(levels, level);
            return y > ultraSeaLevel ? y + 1 : Integer.MIN_VALUE;
        }
        if (riverLevel == null) return Integer.MIN_VALUE;
        Object kind = terrain.get(cell);
        if (kind == null || riverLevel.getFloat(cell) <= 0
                || !((boolean) river.invoke(kind) || (boolean) lake.invoke(kind) || (boolean) wetland.invoke(kind))) {
            return Integer.MIN_VALUE;
        }
        float uplift = hydrology.getParameterCount() == 1
                ? (float) hydrology.invoke(null, waterTable.getFloat(cell))
                : (float) hydrology.invoke(null, waterTable.getFloat(cell),
                        continentScale.getFloat(cell), continentModifier.getFloat(cell));
        // The mod places a water block at waterY inclusively; VSS stores its top face.
        return 1 + Math.max((int) scale.invoke(levels, ocean), (int) scale.invoke(levels, ocean + uplift));
    }
}
