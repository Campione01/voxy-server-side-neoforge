package dev.xantha.vss.mixin.minecraft;

import dev.xantha.vss.networking.server.hints.FlightRegions;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.chunk.ChunkAccess;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ChunkAccess.class)
abstract class PlayerFlightChunkMixin {
    @Shadow @Final protected ChunkPos chunkPos;
    @Shadow @Final protected LevelHeightAccessor levelHeightAccessor;

    // Both ProtoChunk and LevelChunk pass here before publication, even with async saves.
    @Inject(method = "<init>", at = @At("RETURN"))
    private void vss$visitChunk(CallbackInfo ci) {
        if (levelHeightAccessor instanceof ServerLevel level)
            ((FlightRegions.Owner) level).vss$flightRegions().visit(chunkPos.toLong());
    }
}
