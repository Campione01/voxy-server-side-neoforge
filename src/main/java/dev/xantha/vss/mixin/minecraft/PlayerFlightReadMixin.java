package dev.xantha.vss.mixin.minecraft;

import dev.xantha.vss.networking.server.hints.FlightRegions;
import net.minecraft.world.level.Level;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

@Mixin(value = Level.class, priority = 1)
abstract class PlayerFlightReadMixin implements FlightRegions.Owner {
    @Unique private final FlightRegions vss$regions = new FlightRegions();

    @Override public FlightRegions vss$flightRegions() { return vss$regions; }
}
