package dev.xantha.vss.mixin.minecraft;

import dev.xantha.vss.networking.server.hints.FlightRegions;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.LevelChunk;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

@Mixin(Level.class)
abstract class PlayerFlightReadMixin implements FlightRegions.Owner {
    @Unique private final FlightRegions vss$regions = new FlightRegions();

    @Override public FlightRegions vss$flightRegions() { return vss$regions; }

    // Scope Y to the actual lookup. Ordinary reads need no ThreadLocal, stack walk or allocation.
    @Redirect(method = "getBlockState", require = 1, at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/Level;getChunk(II)Lnet/minecraft/world/level/chunk/LevelChunk;"))
    private LevelChunk vss$blockChunk(Level level, int x, int z, BlockPos pos) {
        var tick = vss$regions.current();
        if (tick == null) return level.getChunk(x, z);
        int previous = tick.swapY(pos.getY());
        try {
            return level.getChunk(x, z);
        } finally {
            tick.swapY(previous);
        }
    }

    @Redirect(method = "getFluidState", require = 1, at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/Level;getChunkAt(Lnet/minecraft/core/BlockPos;)Lnet/minecraft/world/level/chunk/LevelChunk;"))
    private LevelChunk vss$fluidChunk(Level level, BlockPos pos) {
        var tick = vss$regions.current();
        if (tick == null) return level.getChunkAt(pos);
        int previous = tick.swapY(pos.getY());
        try {
            return level.getChunkAt(pos);
        } finally {
            tick.swapY(previous);
        }
    }
}
