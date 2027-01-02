package dev.xantha.vss.mixin.minecraft;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.xantha.vss.networking.server.hints.PlayerFlight;
import java.util.function.BiFunction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.BlockCollisions;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.CollisionGetter;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.phys.AABB;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(BlockCollisions.class)
abstract class PlayerFlightCollisionMixin {
    @Unique private ServerPlayer vss$flyer;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void vss$rememberFlyer(CollisionGetter world, Entity entity, AABB box, boolean suffocating,
                                   BiFunction<?, ?, ?> result, CallbackInfo ci) {
        if (entity instanceof ServerPlayer player && world == player.level()) vss$flyer = player;
    }

    @WrapOperation(method = "getChunk", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/CollisionGetter;getChunkForCollisions(II)Lnet/minecraft/world/level/BlockGetter;"))
    private BlockGetter vss$flightChunk(CollisionGetter world, int x, int z, Operation<BlockGetter> original) {
        if (vss$flyer != null && world instanceof ServerLevel level && level == vss$flyer.level()
                && level.getServer().isSameThread()) {
            if (PlayerFlight.skipping(vss$flyer)) return PlayerFlight.collisionChunk(level.getChunkSource(), x, z);
            if (PlayerFlight.ridgeAir(vss$flyer, x, z)) return EmptyBlockGetter.INSTANCE;
            BlockGetter chunk = original.call(world, x, z);
            // A turn can cross an unticketed side column before the packet is accepted.
            return chunk == null && PlayerFlight.inCorridor(vss$flyer) ? level.getChunk(x, z) : chunk;
        }
        return original.call(world, x, z);
    }
}
