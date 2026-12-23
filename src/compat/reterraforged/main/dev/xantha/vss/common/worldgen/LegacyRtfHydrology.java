package dev.xantha.vss.common.worldgen;

import com.google.gson.JsonObject;
import dev.xantha.vss.common.VSSLogger;
import java.lang.reflect.Method;
import net.minecraft.server.level.ServerLevel;

/**
 * Which levels ReTerraForged generates without the Overworld's REALISTIC rivers and lakes. A level on the Overworld's noise
 * settings shares them unless RTF keeps it out (its preset's overworldTerrainOverrides, among other reasons). A client cannot
 * find out: RTF's lookup for contexts built outside a level goes by preset and seed, never by dimension. So the server asks the
 * level RTF initialized, and the answer travels in the generator root. RTF is reached by reflection only.
 */
public final class LegacyRtfHydrology {
    /** The interface RTF adds to RandomState. */
    public static final String STATE = "raccoonman.reterraforged.world.worldgen.RTFRandomState";
    /** Generator root: true for a level that is kept out, absent for every other level and before RTF 0.0.9. */
    public static final String FIELD = "vss_rtf_without_hydrology";

    private LegacyRtfHydrology() { }

    /** Either side: whether the ReTerraForged of this class loader has REALISTIC hydrology, as every release since 0.0.9. */
    public static boolean released(ClassLoader loader) {
        try {
            Class.forName("raccoonman.reterraforged.world.worldgen.cell.fluvial.FluvialOverlay", false, loader);
            return true;
        } catch (ClassNotFoundException earlierRelease) {
            return false;
        }
    }

    /** Either side: what the server recorded in this generator root. */
    public static boolean keptOut(JsonObject generatorRoot) {
        return generatorRoot.has(FIELD) && generatorRoot.get(FIELD).getAsBoolean();
    }

    /** Server side, for a loaded level; false for the Overworld itself. */
    public static boolean keptOut(ServerLevel level) {
        try {
            return keptOut(level.getChunkSource().randomState(), level.getServer().overworld().getChunkSource().randomState());
        } catch (ReflectiveOperationException | RuntimeException | LinkageError failure) {
            // Rivers missing from the far view are the smaller error than rivers this level does not have.
            VSSLogger.warn("ReTerraForged did not say whether " + level.dimension().location()
                    + " shares the Overworld's REALISTIC rivers; its prediction leaves them out: " + failure);
            return true;
        }
    }

    /**
     * RTF's answer from the RandomStates of a level and of its server's Overworld: RTF generates both, the Overworld with a
     * REALISTIC overlay and this level without one.
     */
    public static boolean keptOut(Object state, Object overworld) throws ReflectiveOperationException {
        if (state == overworld) return false;
        Class<?> api = api(state);
        Method overlay;
        try {
            overlay = api == null ? null : api.getMethod("fluvialOverlay");
        } catch (NoSuchMethodException absent) {
            overlay = null;
        }
        if (overlay == null) {
            if (released(state.getClass().getClassLoader())) VSSLogger.warnOnce("ReTerraForged has no " + STATE + (api == null ? "" : ".fluvialOverlay()")
                    + " any more: levels that it keeps out of the Overworld's REALISTIC rivers are predicted with them");
            return false;
        }
        return overlay.invoke(overworld) != null && api.getMethod("generatorContext").invoke(state) != null
                && overlay.invoke(state) == null;
    }

    private static Class<?> api(Object state) {
        for (Class<?> type = state.getClass(); type != null; type = type.getSuperclass())
            for (Class<?> api : type.getInterfaces()) if (api.getName().equals(STATE)) return api;
        return null;
    }
}
