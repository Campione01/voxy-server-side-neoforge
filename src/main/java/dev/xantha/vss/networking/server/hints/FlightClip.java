package dev.xantha.vss.networking.server.hints;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.material.Fluids;

/** Vanilla fall-distance ray traversal, with non-loading lookups across chunk boundaries. */
public record FlightClip(ServerPlayer player) implements BlockGetter {
    @Override public int getHeight() { return player.serverLevel().getHeight(); }
    @Override public int getMinBuildHeight() { return player.serverLevel().getMinBuildHeight(); }

    @Override public BlockEntity getBlockEntity(BlockPos pos) {
        return PlayerFlight.missing(player, pos) ? null : player.serverLevel().getBlockEntity(pos);
    }

    @Override public BlockState getBlockState(BlockPos pos) {
        return PlayerFlight.missing(player, pos) ? Blocks.AIR.defaultBlockState() : player.serverLevel().getBlockState(pos);
    }

    @Override public FluidState getFluidState(BlockPos pos) {
        return PlayerFlight.missing(player, pos) ? Fluids.EMPTY.defaultFluidState() : player.serverLevel().getFluidState(pos);
    }
}
