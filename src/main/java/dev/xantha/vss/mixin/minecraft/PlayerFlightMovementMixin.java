package dev.xantha.vss.mixin.minecraft;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.xantha.vss.networking.server.hints.FlightCruise;
import dev.xantha.vss.networking.server.hints.FlightClip;
import dev.xantha.vss.networking.server.hints.PlayerFlight;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.material.Fluids;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(Entity.class)
abstract class PlayerFlightMovementMixin {
    @WrapOperation(method = "touchingUnloadedChunk", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/Level;hasChunksAt(IIII)Z"))
    private boolean vss$fluidColumns(Level level, int x0, int z0, int x1, int z1, Operation<Boolean> original) {
        return original.call(level, x0, z0, x1, z1) || (Object)this instanceof ServerPlayer player
                && PlayerFlight.fluidColumns(player, level);
    }

    @WrapOperation(method = "updateFluidHeightAndDoFluidPushing()V", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/Level;getFluidState(Lnet/minecraft/core/BlockPos;)Lnet/minecraft/world/level/material/FluidState;"))
    private FluidState vss$contactFluid(Level level, BlockPos pos, Operation<FluidState> original) {
        if ((Object)this instanceof ServerPlayer player && player.level() == level
                && PlayerFlight.ridgeAir(player, pos.getX() >> 4, pos.getZ() >> 4)
                && PlayerFlight.inCorridor(player)) return Fluids.EMPTY.defaultFluidState();
        return original.call(level, pos);
    }

    @WrapOperation(method = "checkInsideBlocks", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/Level;hasChunksAt(Lnet/minecraft/core/BlockPos;Lnet/minecraft/core/BlockPos;)Z"))
    private boolean vss$insideColumns(Level level, BlockPos min, BlockPos max, Operation<Boolean> original) {
        return original.call(level, min, max) || (Object)this instanceof ServerPlayer player
                && max.getY() >= level.getMinBuildHeight() && min.getY() < level.getMaxBuildHeight()
                && PlayerFlight.contactChunks(player, level, min.getX(), min.getZ(), max.getX(), max.getZ());
    }

    @WrapOperation(method = "move", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/Level;clip(Lnet/minecraft/world/level/ClipContext;)Lnet/minecraft/world/phys/BlockHitResult;"))
    private BlockHitResult vss$flightRay(Level level, ClipContext ray, Operation<BlockHitResult> original) {
        if ((Object)this instanceof ServerPlayer player && PlayerFlight.skipping(player))
            return new FlightClip(player).clip(ray);
        return original.call(level, ray);
    }

    @WrapOperation(method = {"spawnSprintParticle", "getPrimaryStepSoundBlockPos",
            "getBlockJumpFactor", "checkInsideBlocks"}, at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/Level;getBlockState(Lnet/minecraft/core/BlockPos;)Lnet/minecraft/world/level/block/state/BlockState;"))
    private BlockState vss$movementCell(Level level, BlockPos pos, Operation<BlockState> original) {
        BlockState air = PlayerFlight.movementAir((Entity)(Object)this, level, pos);
        return air != null ? air : original.call(level, pos);
    }

    // Keep vanilla movement, collision resolution and validation. Only missing cells read as air.
    @WrapOperation(method = {"move", "getOnPos(F)Lnet/minecraft/core/BlockPos;", "getBlockSpeedFactor", "getBlockStateOnLegacy", "getBlockStateOn"},
            at = @At(value = "INVOKE", target = "Lnet/minecraft/world/level/Level;getBlockState(Lnet/minecraft/core/BlockPos;)Lnet/minecraft/world/level/block/state/BlockState;"))
    private BlockState vss$flightBlock(Level level, BlockPos pos, Operation<BlockState> original) {
        if ((Object)this instanceof ServerPlayer player && PlayerFlight.skipping(player)
                && PlayerFlight.missing(player, pos)) return Blocks.AIR.defaultBlockState();
        return original.call(level, pos);
    }

    // NeoForge delegates the feet lookup to IEntityExtension instead of reading the fluid here.
    @WrapOperation(method = "updateSwimming", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/entity/Entity;canStartSwimming()Z", remap = false))
    private boolean vss$flightSwimming(Entity entity, Operation<Boolean> original) {
        if (entity instanceof ServerPlayer player && (PlayerFlight.skipping(player)
                ? PlayerFlight.missing(player, player.blockPosition())
                : FlightCruise.skipping(player) && !player.level().hasChunkAt(player.blockPosition()))) return false;
        return original.call(entity);
    }

    @WrapOperation(method = "updateFluidOnEyes",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/world/level/Level;getFluidState(Lnet/minecraft/core/BlockPos;)Lnet/minecraft/world/level/material/FluidState;"))
    private FluidState vss$flightFluid(Level level, BlockPos pos, Operation<FluidState> original) {
        if ((Object)this instanceof ServerPlayer player && (PlayerFlight.skipping(player)
                ? PlayerFlight.missing(player, pos)
                : FlightCruise.skipping(player) && !level.hasChunkAt(pos))) return Fluids.EMPTY.defaultFluidState();
        return original.call(level, pos);
    }
}
