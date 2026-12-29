package dev.xantha.vss.mixin.minecraft;

import com.llamalad7.mixinextras.sugar.Local;
import dev.xantha.vss.networking.server.hints.PlayerFlight;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(ServerChunkCache.class)
abstract class PlayerFlightWaitMixin {
    @Shadow @Final private ServerLevel level;

    // Return from the cache miss itself, before tickets, managedBlock and storeInCache.
    @Inject(method = "getChunk", cancellable = true, at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/level/ServerChunkCache;getChunkFutureMainThread(IILnet/minecraft/world/level/chunk/status/ChunkStatus;Z)Ljava/util/concurrent/CompletableFuture;"))
    private void vss$flightRead(int x, int z, ChunkStatus status, boolean load, CallbackInfoReturnable<ChunkAccess> result,
                                @Local ChunkHolder visible) {
        if (load && status == ChunkStatus.FULL) {
            var chunk = PlayerFlight.coldRead(level, x, z);
            if (chunk != null) result.setReturnValue(chunk);
        } else if (!load && status == ChunkStatus.BIOMES
                && (visible == null || visible.getChunkIfPresentUnchecked(status) == null)
                && PlayerFlight.coldBiome(level, x, z)) {
            // LevelReader will ask the generator, just as it does without a ticket.
            result.setReturnValue(null);
        }
    }
}
