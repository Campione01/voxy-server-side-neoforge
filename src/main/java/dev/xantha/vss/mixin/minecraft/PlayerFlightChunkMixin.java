package dev.xantha.vss.mixin.minecraft;

import com.llamalad7.mixinextras.sugar.Local;
import dev.xantha.vss.networking.server.hints.FlightRegions;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.LevelChunk;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(LevelChunk.class)
abstract class PlayerFlightChunkMixin {
    // Loads and promotions share this constructor. Generation dependencies are still ProtoChunks.
    @Inject(method = "<init>(Lnet/minecraft/world/level/Level;Lnet/minecraft/world/level/ChunkPos;"
            + "Lnet/minecraft/world/level/chunk/UpgradeData;Lnet/minecraft/world/ticks/LevelChunkTicks;"
            + "Lnet/minecraft/world/ticks/LevelChunkTicks;J[Lnet/minecraft/world/level/chunk/LevelChunkSection;"
            + "Lnet/minecraft/world/level/chunk/LevelChunk$PostLoadProcessor;"
            + "Lnet/minecraft/world/level/levelgen/blending/BlendingData;)V", at = @At("RETURN"))
    private void vss$visitChunk(CallbackInfo ci, @Local(argsOnly = true) Level level,
                                @Local(argsOnly = true) ChunkPos pos) {
        if (level instanceof ServerLevel server && server.dimension() == Level.OVERWORLD)
            ((FlightRegions.Owner) server).vss$flightRegions().visit(pos.toLong());
    }
}
