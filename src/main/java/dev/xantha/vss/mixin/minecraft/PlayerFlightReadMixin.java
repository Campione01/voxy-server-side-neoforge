package dev.xantha.vss.mixin.minecraft;

import dev.xantha.vss.networking.server.hints.FlightRegions;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.LevelChunk;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

@Mixin(value = Level.class, priority = 1)
abstract class PlayerFlightReadMixin implements FlightRegions.Owner {
    @Unique private final FlightRegions vss$regions = new FlightRegions();

    @Override public FlightRegions vss$flightRegions() { return vss$regions; }

    // Scope Y to the actual lookup. Ordinary reads need no ThreadLocal, stack walk or allocation.
    @Unique
    private static LevelChunk vss$blockChunk(Level level, int x, int z, BlockPos pos) {
        var tick = ((FlightRegions.Owner) level).vss$flightRegions().current();
        if (tick == null) return level.getChunk(x, z);
        int previous = tick.swapY(pos.getY());
        try {
            return level.getChunk(x, z);
        } finally {
            tick.swapY(previous);
        }
    }

    @Unique
    private static LevelChunk vss$fluidChunk(Level level, BlockPos pos) {
        var tick = ((FlightRegions.Owner) level).vss$flightRegions().current();
        if (tick == null) return level.getChunkAt(pos);
        int previous = tick.swapY(pos.getY());
        try {
            return level.getChunkAt(pos);
        } finally {
            tick.swapY(previous);
        }
    }
}
