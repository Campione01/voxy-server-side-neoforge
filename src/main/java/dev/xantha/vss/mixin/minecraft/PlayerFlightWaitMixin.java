package dev.xantha.vss.mixin.minecraft;

import net.minecraft.server.level.ServerChunkCache;
import org.spongepowered.asm.mixin.Mixin;

// The plugin checks the merged cache miss. An injector here can collide with Lithium's overwrite.
@Mixin(ServerChunkCache.class)
abstract class PlayerFlightWaitMixin {}
