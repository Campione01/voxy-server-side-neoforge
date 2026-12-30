package flightcheck.instrument;

import flightcheck.TickTest;
import net.minecraft.advancements.CriteriaTriggers;
import net.minecraft.advancements.critereon.PlayerTrigger;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import java.util.concurrent.CompletableFuture;

@Mixin(ServerLevel.class)
abstract class CountTicks {
    @Inject(method = "tickNonPassenger", at = @At("HEAD"))
    private void open(Entity who, CallbackInfo ci) { TickTest.begin(who, true); }
    @Inject(method = "tickNonPassenger", at = @At("RETURN"))
    private void close(Entity who, CallbackInfo ci) { TickTest.end(who); }
}

@Mixin(ServerPlayer.class)
abstract class CountPlayers {
    @Inject(method = "tick", at = @At("HEAD"))
    private void entityTick(CallbackInfo ci) { if (TickTest.me(this)) TickTest.ticks++; }
    @Inject(method = "doTick", at = @At("HEAD"))
    private void connectionTick(CallbackInfo ci) { TickTest.begin(this, false); }
    @Inject(method = "doTick", at = @At("RETURN"))
    private void done(CallbackInfo ci) { TickTest.end(this); }
}

@Mixin(PlayerTrigger.class)
abstract class CountCriteria {
    @Inject(method = "trigger(Lnet/minecraft/server/level/ServerPlayer;)V", at = @At("HEAD"))
    private void hit(ServerPlayer who, CallbackInfo ci) {
        if (!TickTest.me(who)) return;
        if ((Object)this == CriteriaTriggers.TICK) TickTest.criteria++;
        if ((Object)this == CriteriaTriggers.LOCATION) TickTest.locations++;
    }
}

@Mixin(ServerChunkCache.class)
abstract class CountWaits {
    @Inject(method = "getChunkFutureMainThread", at = @At("RETURN"))
    private void future(int x, int z, ChunkStatus status, boolean load,
                        CallbackInfoReturnable<CompletableFuture<?>> ci) {
        if (TickTest.depth > 0) TickTest.miss(x, z, status, load, !ci.getReturnValue().isDone());
    }
}
