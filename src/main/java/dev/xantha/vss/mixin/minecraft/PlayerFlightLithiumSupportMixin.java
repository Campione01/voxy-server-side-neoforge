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
import org.spongepowered.asm.mixin.injection.At;

@Pseudo
@Mixin(targets = "net.caffeinemc.mods.lithium.common.entity.LithiumEntityCollisions", remap = false)
abstract class PlayerFlightLithiumSupportMixin {
    // Descending movement probes the floor before the sweep. A pending FULL can block even this shortcut.
    @WrapOperation(method = "getCollisionShapeBelowEntityFallback(Lnet/minecraft/world/level/Level;Lnet/minecraft/world/entity/Entity;Lnet/minecraft/world/phys/AABB;)Lnet/minecraft/world/phys/shapes/VoxelShape;",
            require = 0, at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/Level;getChunk(IILnet/minecraft/world/level/chunk/status/ChunkStatus;Z)Lnet/minecraft/world/level/chunk/ChunkAccess;"))
    private static ChunkAccess vss$flightSupport(Level world, int x, int z, ChunkStatus status, boolean create,
                                                 Operation<ChunkAccess> original, Level source, Entity entity, AABB box) {
        if (!create && status == ChunkStatus.FULL && world == source && entity instanceof ServerPlayer player
                && world instanceof ServerLevel level && level == player.level() && level.getServer().isSameThread()) {
            if (PlayerFlight.skipping(player))
                return PlayerFlight.collisionChunk(player, x, z) instanceof ChunkAccess chunk ? chunk : null;
            if (PlayerFlight.ridgeAir(player, x, z)) return null;
        }
        return original.call(world, x, z, status, create);
    }
}
