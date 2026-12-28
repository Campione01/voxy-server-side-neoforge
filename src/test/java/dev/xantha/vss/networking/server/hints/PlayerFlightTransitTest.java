package dev.xantha.vss.networking.server.hints;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import dev.xantha.vss.common.VSSConstants;
import dev.xantha.vss.common.VSSLogger;
import dev.xantha.vss.config.VSSServerConfig;
import dev.xantha.vss.networking.server.state.PlayerRequestRegistry;
import dev.xantha.vss.networking.server.state.PlayerRequestState;
import dev.xantha.vss.testutil.MinecraftTestBootstrap;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.players.PlayerList;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.phys.AABB;
import net.neoforged.fml.ModList;
import net.neoforged.fml.loading.FMLPaths;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

public class PlayerFlightTransitTest {
    @BeforeAll static void bootstrap() {
        MinecraftTestBootstrap.initialize();
        if (FMLPaths.GAMEDIR.get() == null) FMLPaths.loadAbsolutePaths(Path.of("build", "tmp", "flight-tests"));
    }

    @Test void missingApiYieldsOnlyWhenInstalledAndWarnsOnce() {
        try (var list = mockStatic(ModList.class); var log = mockStatic(VSSLogger.class)) {
            var mods = mock(ModList.class);
            list.when(ModList::get).thenReturn(mods);
            assertFalse(new FlightTransit("missing.PlayerFlightTransit").active(null));
            log.verifyNoInteractions();
            when(mods.isLoaded("rotp_mih")).thenReturn(true);
            var probe = new FlightTransit("missing.PlayerFlightTransit");
            assertTrue(probe.active(null));
            assertTrue(probe.active(null));
            log.verify(() -> VSSLogger.warnOnce(contains("ROTP")));
        }
    }

    public static boolean blocksMove(ServerPlayer player) {
        return player.isChangingDimension();
    }

    @Test void publicQueryFollowsThePlayerAndStopsCallingABrokenController() {
        var player = mock(ServerPlayer.class);
        when(player.isChangingDimension()).thenReturn(false, true, false).thenThrow(new NoSuchMethodError());
        try (var list = mockStatic(ModList.class); var log = mockStatic(VSSLogger.class)) {
            var mods = mock(ModList.class);
            list.when(ModList::get).thenReturn(mods);
            when(mods.isLoaded("jojo_ripples")).thenReturn(true);
            var probe = new FlightTransit(PlayerFlightTransitTest.class.getName());
            assertFalse(probe.active(player));
            assertTrue(probe.active(player));
            assertFalse(probe.active(player));
            assertTrue(probe.active(player));
            assertTrue(probe.active(player));
            verify(player, times(4)).isChangingDimension();
            log.verify(() -> VSSLogger.warnOnce(contains("ROTP")));
        }
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void activeWindowYieldsBeforeTheNextTickAndRestoresNormalTicketsOnce(boolean packet) {
        assertTrue(new VSSServerConfig().playerFlightSkip);
        var server = mock(MinecraftServer.class);
        var players = mock(PlayerList.class);
        var level = mock(ServerLevel.class);
        var chunks = mock(ServerChunkCache.class);
        var player = mock(ServerPlayer.class);
        var id = UUID.randomUUID();
        when(server.isSameThread()).thenReturn(true);
        when(server.getPlayerList()).thenReturn(players);
        when(players.getPlayers()).thenReturn(List.of(player));
        when(players.getPlayer(id)).thenReturn(player);
        when(level.getServer()).thenReturn(server);
        when(level.getChunkSource()).thenReturn(chunks);
        when(level.dimension()).thenReturn(Level.OVERWORLD);
        when(level.dimensionType()).thenReturn(mock(DimensionType.class));
        when(player.getUUID()).thenReturn(id);
        when(player.level()).thenReturn(level);
        when(player.isAlive()).thenReturn(true);
        when(player.isFallFlying()).thenReturn(true);
        when(player.getY()).thenReturn(340.0);
        when(player.getBoundingBox()).thenReturn(new AABB(0, 340, 0, 1, 342, 1));
        var registry = new PlayerRequestRegistry();
        var session = new PlayerRequestState();
        session.setClientCapabilities(VSSConstants.CAPABILITY_PREDICTIVE_WORLDGEN);
        registry.put(id, session);
        try (var policy = mockStatic(PlayerFlight.class, CALLS_REAL_METHODS);
             var transit = mockStatic(FlightTransit.class);
             var terrain = mockStatic(FlightTerrain.class)) {
            policy.when(() -> PlayerFlight.allowsFlight(level, player)).thenReturn(true);
            terrain.when(() -> FlightTerrain.predict(eq(level), any())).thenAnswer(call ->
                    CompletableFuture.completedFuture(new FlightPolicy.Scan(call.getArgument(1), 80)));
            terrain.when(() -> FlightTerrain.clearLoaded(eq(level), any(), any())).thenReturn(true);
            for (int tick = 1; tick <= 9; tick++) {
                when(server.getTickCount()).thenReturn(tick);
                when(player.getX()).thenReturn(8.0 * tick);
                PlayerFlight.tick(server, registry);
            }
            assertTrue(PlayerFlight.skipping(player));
            assertTrue(PlayerFlight.outside(id, level));
            verify(chunks).move(player);

            transit.when(() -> FlightTransit.blocksMove(player)).thenReturn(true);
            transit.clearInvocations();
            when(server.isSameThread()).thenReturn(false);
            assertTrue(PlayerFlight.outside(id, level));
            transit.verifyNoInteractions();
            when(server.isSameThread()).thenReturn(true);
            assertFalse(PlayerFlight.skipping(player));
            assertFalse(PlayerFlight.outside(id, level));
            if (packet) {
                PlayerFlight.moved(player);
                verify(chunks, times(2)).move(player);
            }
            when(server.getTickCount()).thenReturn(10);
            PlayerFlight.tick(server, registry);
            transit.when(() -> FlightTransit.blocksMove(player)).thenReturn(false);
            assertFalse(PlayerFlight.outside(id, level));
            when(server.getTickCount()).thenReturn(11);
            when(player.getX()).thenReturn(80.0);
            PlayerFlight.tick(server, registry);
            assertFalse(PlayerFlight.skipping(player));
            verify(chunks, times(2)).move(player);
            verify(chunks, never()).addRegionTicket(any(), any(), anyInt(), any());
        } finally {
            PlayerFlight.forget(id);
        }
    }
}
