package dev.xantha.vss.mixin.minecraft;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.xantha.vss.networking.server.hints.PlayerFlight;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.phys.AABB;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Pseudo
@Mixin(targets = "net.caffeinemc.mods.lithium.common.entity.movement.ChunkAwareBlockCollisionSweeper", remap = false)
abstract class PlayerFlightLithiumCollisionMixin {
    @Unique private ServerPlayer vss$flyer;

    @Inject(method = "<init>(Lnet/minecraft/world/level/Level;Lnet/minecraft/world/entity/Entity;Lnet/minecraft/world/phys/AABB;Z)V",
            at = @At("RETURN"), require = 0)
    private void vss$rememberFlyer(Level world, Entity entity, AABB box, boolean hideLast, CallbackInfo ci) {
        if (entity instanceof ServerPlayer player && world == player.level()) vss$flyer = player;
    }

    @WrapOperation(method = "nextSection()Z", require = 0, at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/Level;getChunk(IILnet/minecraft/world/level/chunk/status/ChunkStatus;Z)Lnet/minecraft/world/level/chunk/ChunkAccess;"))
    private ChunkAccess vss$flightChunk(Level world, int x, int z, ChunkStatus status, boolean create,
                                        Operation<ChunkAccess> original) {
        if (!create && status == ChunkStatus.FULL && vss$flyer != null && world instanceof ServerLevel level
                && level == vss$flyer.level() && level.getServer().isSameThread()) {
            // The sweeper consumes sections directly and advances past a null chunk.
            if (PlayerFlight.skipping(vss$flyer))
                return PlayerFlight.collisionChunk(level.getChunkSource(), x, z) instanceof ChunkAccess chunk ? chunk : null;
            if (PlayerFlight.ridgeAir(vss$flyer, x, z)) return null;
            ChunkAccess chunk = original.call(world, x, z, status, create);
            return chunk == null && PlayerFlight.inCorridor(vss$flyer) ? level.getChunk(x, z) : chunk;
        }
        return original.call(world, x, z, status, create);
    }
}
