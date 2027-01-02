package dev.xantha.vss.mixin.minecraft;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import dev.xantha.vss.networking.server.hints.FlightRegions;
import dev.xantha.vss.networking.server.hints.PlayerFlight;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

@Mixin(ServerLevel.class)
abstract class PlayerFlightTickMixin {
    // Keep all the surrounding vanilla checks, including the vehicle and removal checks.
    @Unique
    private static boolean vss$flightRange(boolean ticking, Entity entity) {
        return ticking || entity instanceof ServerPlayer player && PlayerFlight.suppressTickets(player);
    }

    @WrapMethod(method = "tickNonPassenger")
    private void vss$flightTick(Entity entity, Operation<Void> original) {
        var regions = ((FlightRegions.Owner) this).vss$flightRegions();
        var previous = regions.current();
        var player = entity instanceof ServerPlayer p && PlayerFlight.skipping(p) ? p : null;
        if (previous == null && player == null) {
            original.call(entity);
            return;
        }
        regions.current(player == null ? null : new FlightRegions.Tick(player));
        try {
            original.call(entity);
        } finally {
            regions.current(previous);
        }
    }

    // Passenger ticks are nested inside tickNonPassenger and must not borrow the rider's proof.
    @WrapMethod(method = "tickPassenger")
    private void vss$flightPassenger(Entity vehicle, Entity passenger, Operation<Void> original) {
        var regions = ((FlightRegions.Owner) this).vss$flightRegions();
        var previous = regions.current();
        if (previous == null) {
            original.call(vehicle, passenger);
            return;
        }
        regions.current(null);
        try {
            original.call(vehicle, passenger);
        } finally {
            regions.current(previous);
        }
    }
}
