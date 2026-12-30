package flightcheck.competitor;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

@Mixin(Level.class)
abstract class TakenRead {
    @Redirect(method = "getBlockState", require = 1, at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/Level;getChunk(II)Lnet/minecraft/world/level/chunk/LevelChunk;"))
    private LevelChunk competitor$read(Level level, int x, int z) {
        return level.getChunk(x, z);
    }
}

@Mixin(Level.class)
abstract class WrappedRead {
    @WrapOperation(method = "getBlockState", require = 1, at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/Level;getChunk(II)Lnet/minecraft/world/level/chunk/LevelChunk;"))
    private LevelChunk competitor$wrap(Level level, int x, int z, Operation<LevelChunk> original) {
        return original.call(level, x, z);
    }

    @WrapOperation(method = "getFluidState", require = 1, at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/Level;getChunkAt(Lnet/minecraft/core/BlockPos;)Lnet/minecraft/world/level/chunk/LevelChunk;"))
    private LevelChunk competitor$wrap(Level level, BlockPos pos, Operation<LevelChunk> original) {
        return original.call(level, pos);
    }
}

@Mixin(Entity.class)
abstract class WrappedWall {
    @WrapOperation(method = "/^lambda\\$isInWall\\$[0-9]+$/", require = 1, at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/Level;getBlockState(Lnet/minecraft/core/BlockPos;)Lnet/minecraft/world/level/block/state/BlockState;"))
    private BlockState competitor$wrap(Level level, BlockPos pos, Operation<BlockState> original) {
        return original.call(level, pos);
    }
}
