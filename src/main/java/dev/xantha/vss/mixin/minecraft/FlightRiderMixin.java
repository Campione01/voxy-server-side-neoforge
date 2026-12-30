package dev.xantha.vss.mixin.minecraft;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import dev.xantha.vss.networking.server.hints.PlayerFlight;
import dev.xantha.vss.networking.server.hints.FlightCruise;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(Entity.class)
abstract class FlightRiderMixin {
    @Inject(method = "getInBlockState", at = @At("HEAD"), cancellable = true)
    private void vss$feet(CallbackInfoReturnable<BlockState> result) {
        // Return before vanilla stores inBlockState and Lithium observes the cache write.
        if ((Object)this instanceof ServerPlayer player && (FlightCruise.overGap(player)
                || PlayerFlight.skipping(player) && PlayerFlight.missing(player, player.blockPosition())
                || PlayerFlight.ridgeFeet(player)))
            result.setReturnValue(Blocks.AIR.defaultBlockState());
    }

    @Inject(method = "isInWall", at = @At("HEAD"), cancellable = true)
    private void vss$wall(CallbackInfoReturnable<Boolean> result) {
        if ((Object)this instanceof ServerPlayer player && FlightCruise.overGap(player))
            result.setReturnValue(false);
    }

    // NeoForge appends a synchronous getChunk after updating position and notifying the level.
    @ModifyExpressionValue(method = "setPosRaw", require = 0, at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/entity/Entity;isAddedToLevel()Z", remap = false))
    private boolean vss$avoidRiderLoad(boolean added) {
        if (!added || !((Object)this instanceof ServerPlayer player)) return added;
        if (FlightCruise.skipping(player) || PlayerFlight.skipping(player) || PlayerFlight.ridgeFeet(player)) return false;
        PlayerFlight.beforeRiderLoad(player);
        return true;
    }
}
