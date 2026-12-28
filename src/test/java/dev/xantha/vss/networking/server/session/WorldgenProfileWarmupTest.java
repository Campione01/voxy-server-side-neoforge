package dev.xantha.vss.networking.server.session;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.mojang.authlib.GameProfile;
import dev.xantha.vss.common.VSSConstants;
import dev.xantha.vss.config.VSSServerConfig;
import dev.xantha.vss.networking.VSSNetworking;
import dev.xantha.vss.networking.payloads.WorldgenProfileS2CPayload;
import dev.xantha.vss.networking.server.runtime.ServerLifecycleGuard;
import dev.xantha.vss.networking.server.state.PlayerRequestRegistry;
import dev.xantha.vss.networking.server.state.PlayerRequestState;
import dev.xantha.vss.testutil.MinecraftTestBootstrap;
import java.util.List;
import java.util.UUID;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.players.PlayerList;
import net.minecraft.world.level.Level;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class WorldgenProfileWarmupTest {
    @BeforeAll static void bootstrap() { MinecraftTestBootstrap.initialize(); }

    private final MinecraftServer server = mock(MinecraftServer.class);
    private final ServerLevel level = mock(ServerLevel.class);
    private final PlayerList players = mock(PlayerList.class);
    private final PlayerRequestRegistry registry = new PlayerRequestRegistry();
    private final PlayerSessionManager sessions = new PlayerSessionManager(registry, null, () -> {}, new ServerLifecycleGuard());
    private final WorldgenProfileS2CPayload profile = new WorldgenProfileS2CPayload(
            WorldgenProfileS2CPayload.FORMAT_VERSION, 42L, 1L, List.of());
    private boolean enabled, prediction;

    @BeforeEach void setup() {
        enabled = VSSServerConfig.CONFIG.enabled;
        prediction = VSSServerConfig.CONFIG.enablePredictionSync;
        VSSServerConfig.CONFIG.enabled = VSSServerConfig.CONFIG.enablePredictionSync = true;
        when(server.isSameThread()).thenReturn(true);
        when(server.getLevel(Level.OVERWORLD)).thenReturn(level);
        when(server.getPlayerList()).thenReturn(players);
        when(level.dimension()).thenReturn(Level.OVERWORLD);
        when(level.getServer()).thenReturn(server);
    }

    @AfterEach void cleanup() {
        VSSServerConfig.CONFIG.enabled = enabled;
        VSSServerConfig.CONFIG.enablePredictionSync = prediction;
        sessions.clearWorldgenProfiles();
    }

    private ServerPlayer register() {
        UUID id = UUID.randomUUID();
        var player = mock(ServerPlayer.class);
        when(player.getUUID()).thenReturn(id);
        when(player.getGameProfile()).thenReturn(new GameProfile(id, "test"));
        when(player.level()).thenReturn(level);
        when(player.serverLevel()).thenReturn(level);
        when(players.getPlayer(id)).thenReturn(player);
        var state = new PlayerRequestState();
        state.setClientCapabilities(VSSConstants.CAPABILITY_PREDICTIVE_WORLDGEN);
        registry.put(id, state);
        return player;
    }

    @Test void prewarmUsesTheDeliveryCacheAndRevisionChangesDoNotRebuild() {
        try (var cache = mockStatic(WorldgenProfileCache.class); var network = mockStatic(VSSNetworking.class)) {
            cache.when(() -> WorldgenProfileCache.build(server, 1L, Level.OVERWORLD)).thenReturn(profile);
            sessions.warmWorldgenProfile(server);
            var player = register();
            sessions.refresh(server);
            network.verify(() -> VSSNetworking.sendToPlayer(player, profile));
            var updated = WorldgenProfileHolder.cachedFor(server, 2L, Level.OVERWORLD);
            assertEquals(2L, updated.revision());
            assertTrue(profile.sameWorldgen(updated));
            assertNull(WorldgenProfileHolder.cachedFor(server, 2L, Level.NETHER));
            cache.verify(() -> WorldgenProfileCache.build(server, 1L, Level.OVERWORLD), times(1));
        }
    }

    @Test void theHostsClientReadsOnlyAFinishedProfileOfItsOwnServerAndNeverWaitsForABuild() throws Exception {
        try (var cache = mockStatic(WorldgenProfileCache.class)) {
            cache.when(() -> WorldgenProfileCache.build(server, 1L, Level.OVERWORLD)).thenReturn(profile);
            assertNull(sessions.finishedWorldgenProfile(server, Level.OVERWORLD));
            sessions.warmWorldgenProfile(server);
            // A build for another dimension holds the class lock for seconds.
            synchronized (WorldgenProfileHolder.class) {
                assertSame(profile, java.util.concurrent.CompletableFuture.supplyAsync(
                        () -> sessions.finishedWorldgenProfile(server, Level.OVERWORLD)).get(10, java.util.concurrent.TimeUnit.SECONDS));
            }
            assertNull(sessions.finishedWorldgenProfile(server, Level.NETHER));
            assertNull(sessions.finishedWorldgenProfile(mock(MinecraftServer.class), Level.OVERWORLD));
            VSSServerConfig.CONFIG.enablePredictionSync = false;
            assertNull(sessions.finishedWorldgenProfile(server, Level.OVERWORLD));
            VSSServerConfig.CONFIG.enablePredictionSync = true;
            sessions.clearWorldgenProfiles();
            assertNull(sessions.finishedWorldgenProfile(server, Level.OVERWORLD));
            cache.verify(() -> WorldgenProfileCache.build(any(), anyLong(), any()), times(1));
        }
    }

    @Test void failedWarmupRetriesOnlyOnceForTheWholeBatchAndSkipsReplacedSessions() {
        try (var cache = mockStatic(WorldgenProfileCache.class); var network = mockStatic(VSSNetworking.class)) {
            cache.when(() -> WorldgenProfileCache.build(server, 1L, Level.OVERWORLD))
                    .thenThrow(new NoSuchMethodError("optional mod")).thenReturn(profile);
            sessions.warmWorldgenProfile(server);
            var first = register();
            var second = register();
            var stale = register();
            sessions.refresh(server);
            cache.verify(() -> WorldgenProfileCache.build(server, 1L, Level.OVERWORLD), times(1));
            registry.put(stale.getUUID(), new PlayerRequestState());
            sessions.tickWorldgenProfiles(server);
            sessions.tickWorldgenProfiles(server);
            cache.verify(() -> WorldgenProfileCache.build(server, 1L, Level.OVERWORLD), times(2));
            network.verify(() -> VSSNetworking.sendToPlayer(first, profile));
            network.verify(() -> VSSNetworking.sendToPlayer(second, profile));
            network.verify(() -> VSSNetworking.sendToPlayer(stale, profile), never());
        }
    }

    @Test void coldDimensionsBuildOnSeparateTicks() throws ReflectiveOperationException {
        try (var cache = mockStatic(WorldgenProfileCache.class); var network = mockStatic(VSSNetworking.class)) {
            cache.when(() -> WorldgenProfileCache.build(server, 1L, Level.OVERWORLD)).thenReturn(profile);
            var netherProfile = new WorldgenProfileS2CPayload(
                    WorldgenProfileS2CPayload.FORMAT_VERSION, 43L, 1L, List.of());
            cache.when(() -> WorldgenProfileCache.build(server, 1L, Level.NETHER)).thenReturn(netherProfile);
            var nether = mock(ServerLevel.class);
            when(nether.dimension()).thenReturn(Level.NETHER);
            when(nether.getServer()).thenReturn(server);
            var first = register();
            var second = register();
            when(second.level()).thenReturn(nether);
            when(second.serverLevel()).thenReturn(nether);
            sessions.refresh(server);
            cache.verifyNoInteractions();
            sessions.tickWorldgenProfiles(server);
            cache.verify(() -> WorldgenProfileCache.build(eq(server), eq(1L), any()), times(1));
            sessions.tickWorldgenProfiles(server);
            cache.verify(() -> WorldgenProfileCache.build(server, 1L, Level.OVERWORLD));
            cache.verify(() -> WorldgenProfileCache.build(server, 1L, Level.NETHER));
            network.verify(() -> VSSNetworking.sendToPlayer(first, profile));
            network.verify(() -> VSSNetworking.sendToPlayer(second, netherProfile));
            network.verify(() -> VSSNetworking.sendToPlayer(first, netherProfile), never());

            var owner = ServerPlayer.class.getField("server");
            owner.setAccessible(true);
            owner.set(first, server);
            when(first.level()).thenReturn(nether);
            when(first.serverLevel()).thenReturn(nether);
            sessions.dimensionChanged(first);
            network.verify(() -> VSSNetworking.sendToPlayer(first, netherProfile));
            network.verify(() -> VSSNetworking.sendToPlayer(second, netherProfile), times(1));
            cache.verify(() -> WorldgenProfileCache.build(eq(server), anyLong(), any()), times(2));
        }
    }

    @Test void disabledPredictionReloadAndWrongThreadNeverStartCapture() {
        try (var cache = mockStatic(WorldgenProfileCache.class); var network = mockStatic(VSSNetworking.class)) {
            VSSServerConfig.CONFIG.enablePredictionSync = false;
            sessions.warmWorldgenProfile(server);
            VSSServerConfig.CONFIG.enablePredictionSync = true;
            register();
            sessions.refresh(server);
            sessions.clearWorldgenProfiles();
            sessions.tickWorldgenProfiles(server);
            when(server.isSameThread()).thenReturn(false);
            sessions.warmWorldgenProfile(server);
            assertThrows(IllegalStateException.class, () -> WorldgenProfileHolder.payloadFor(server, 1L, Level.OVERWORLD));
            cache.verifyNoInteractions();
        }
    }
}
