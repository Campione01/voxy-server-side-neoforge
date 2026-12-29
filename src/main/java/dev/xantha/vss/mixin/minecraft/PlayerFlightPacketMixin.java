package dev.xantha.vss.mixin.minecraft;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import dev.xantha.vss.networking.server.hints.PlayerFlight;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.entity.MoverType;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ServerGamePacketListenerImpl.class)
abstract class PlayerFlightPacketMixin {
    @Shadow public ServerPlayer player;

    @Inject(method = "teleport(DDDFFLjava/util/Set;)V", at = @At("HEAD"))
    private void vss$cancelRecovery(CallbackInfo ci) {
        PlayerFlight.teleported(player);
    }

    @WrapOperation(method = "handleMovePlayer", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/level/ServerPlayer;move(Lnet/minecraft/world/entity/MoverType;Lnet/minecraft/world/phys/Vec3;)V"))
    private void vss$beforeCollision(ServerPlayer player, MoverType type, Vec3 delta, Operation<Void> move,
                                    @Local(argsOnly = true) ServerboundMovePlayerPacket packet) {
        if (packet.hasPosition()) PlayerFlight.beforeMove(player, delta);
        move.call(player, type, delta);
    }

    // Read the authoritative position only after vanilla movement and collision checks.
    @Inject(method = "handleMovePlayer", at = @At("RETURN"))
    private void vss$afterPosition(ServerboundMovePlayerPacket packet, CallbackInfo ci) {
        PlayerFlight.moved(player);
    }
}
