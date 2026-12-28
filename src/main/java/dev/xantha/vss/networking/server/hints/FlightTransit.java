package dev.xantha.vss.networking.server.hints;

import dev.xantha.vss.common.VSSLogger;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import net.minecraft.server.level.ServerPlayer;
import net.neoforged.fml.ModList;

/** ROTP owns the player through landing until it hands movement back to vanilla. */
final class FlightTransit {
    private static final class Support {
        static final FlightTransit transit = new FlightTransit("rotp.core.api.control.PlayerFlightTransit");
    }

    static boolean blocksMove(ServerPlayer player) {
        return Support.transit.active(player);
    }

    private MethodHandle query;
    private boolean failed;

    FlightTransit(String api) {
        try {
            var mods = ModList.get();
            if (!mods.isLoaded("jojo_ripples") && !mods.isLoaded("rotp_mih")) return;
            Class<?> type = Class.forName(api, false, FlightTransit.class.getClassLoader());
            query = MethodHandles.publicLookup().findStatic(type, "blocksMove",
                    MethodType.methodType(boolean.class, ServerPlayer.class));
        } catch (ReflectiveOperationException | RuntimeException | LinkageError failure) {
            disable(failure);
        }
    }

    boolean active(ServerPlayer player) {
        if (query == null) return failed;
        try {
            return (boolean) query.invokeExact(player);
        } catch (Throwable failure) {
            if (failure instanceof Error fatal && !(failure instanceof LinkageError)) throw fatal;
            disable(failure);
            return true;
        }
    }

    private void disable(Throwable failure) {
        query = null;
        failed = true;
        VSSLogger.warnOnce("Disabling player flight skip because ROTP flight transit is unavailable: " + failure);
    }
}
