package dev.xantha.vss.networking.server.hints;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import dev.xantha.vss.common.VSSConstants;
import dev.xantha.vss.common.VSSLogger;
import dev.xantha.vss.config.VSSServerConfig;
import dev.xantha.vss.networking.server.state.PlayerRequestRegistry;
import dev.xantha.vss.networking.server.state.PlayerRequestState;
import dev.xantha.vss.testutil.MinecraftTestBootstrap;
import java.lang.ref.WeakReference;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.Registries;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.players.PlayerList;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.phys.AABB;
import net.neoforged.fml.ModList;
import net.neoforged.fml.loading.FMLPaths;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.params.provider.EnumSource;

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
        exercise(packet, null);
    }

    @Test void retiringAFlightDropsTheLevelEvenDuringColdLookahead(@TempDir Path root) throws Exception {
        for (boolean shutdown : new boolean[]{false, true}) {
            var release = new CountDownLatch(1);
            var calls = new AtomicInteger();
            int stopped;
            try {
                var old = retireDuringExtension(shutdown, root, release, calls);
                stopped = calls.get();
                for (int i = 0; i < 100 && old.get() != null; i++) {
                    System.gc();
                    Thread.sleep(10);
                }
                assertNull(old.get(), "level retained while workers blocked, shutdown=" + shutdown);
            } finally {
                release.countDown();
                PlayerFlight.reset();
            }
            FlightSamples.submit(FlightSamples.Priority.FAR, 1, n -> {}).get(3, TimeUnit.SECONDS);
            assertEquals(stopped, calls.get(), "no more heights after retirement");
        }
    }

    private static WeakReference<ServerLevel> retireDuringExtension(boolean shutdown, Path root,
            CountDownLatch release, AtomicInteger calls) throws Exception {
        var level = mock(ServerLevel.class, withSettings().extraInterfaces(FlightRegions.Owner.class));
        var regions = new FlightRegions();
        when(((FlightRegions.Owner)level).vss$flightRegions()).thenReturn(regions);
        var access = mock(RegistryAccess.class);
        @SuppressWarnings("unchecked") Registry<Biome> biomes = mock(Registry.class);
        when(level.registryAccess()).thenReturn(access);
        when(access.registryOrThrow(Registries.BIOME)).thenReturn(biomes);
        when(level.getHeight()).thenReturn(1296);
        when(level.getSectionsCount()).thenReturn(81);
        when(level.getMaxBuildHeight()).thenReturn(1216);
        when(level.dimension()).thenReturn(Level.OVERWORLD);
        when(level.dimensionType()).thenReturn(mock(DimensionType.class));
        var chunks = mock(ServerChunkCache.class);
        when(level.getChunkSource()).thenReturn(chunks);
        assertSame(level, regions.air(level).getLevel());
        var server = mock(MinecraftServer.class);
        var players = mock(PlayerList.class);
        var player = mock(ServerPlayer.class);
        var id = UUID.randomUUID();
        when(level.getServer()).thenReturn(server);
        when(server.getWorldPath(net.minecraft.world.level.storage.LevelResource.ROOT)).thenReturn(root);
        when(server.getPlayerList()).thenReturn(players);
        when(players.getPlayer(id)).thenReturn(player);
        when(players.getPlayers()).thenReturn(List.of(player));
        when(player.getUUID()).thenReturn(id);
        when(player.level()).thenReturn(level);
        when(player.isAlive()).thenReturn(true);
        when(player.isFallFlying()).thenReturn(true);
        when(player.getY()).thenReturn(560.0);
        when(player.getBoundingBox()).thenReturn(new AABB(0, 560, 0, 1, 562, 1));
        var registry = new PlayerRequestRegistry();
        var session = new PlayerRequestState();
        session.setClientCapabilities(VSSConstants.CAPABILITY_PREDICTIVE_WORLDGEN);
        registry.put(id, session);
        var busy = new CountDownLatch(2);
        FlightPolicy.Height sample = (x, z) -> {
            calls.incrementAndGet();
            if (x > 64 + 8 * FlightPath.nextEnd(0, false)) {
                busy.countDown();
                try { release.await(); }
                catch (InterruptedException ex) { throw new AssertionError(ex); }
            }
            return 80;
        };
        var first = new CompletableFuture<FlightPolicy.Scan>();
        try (var policy = mockStatic(PlayerFlight.class, CALLS_REAL_METHODS);
             var transit = mockStatic(FlightTransit.class);
             var terrain = mockStatic(FlightTerrain.class, call -> {
                 if (call.getMethod().getName().equals("sampler")) return sample;
                 if (call.getMethod().getName().equals("clearLoaded")) return true;
                 Object answer = call.callRealMethod();
                 if (call.getMethod().getName().equals("predict") && call.getArguments().length == 2)
                     ((CompletableFuture<?>)answer).thenAccept(value -> first.complete((FlightPolicy.Scan)value));
                 return answer;
             })) {
            policy.when(() -> PlayerFlight.allowsFlight(level, player)).thenReturn(true);
            for (int i = 1; i <= 8; i++) {
                when(server.getTickCount()).thenReturn(i);
                when(player.getX()).thenReturn(8.0 * i);
                PlayerFlight.tick(server, registry);
            }
            var line = first.get(3, TimeUnit.SECONDS).line();
            assertTrue(busy.await(3, TimeUnit.SECONDS));
            assertFalse(line.stopped);
            if (shutdown) {
                PlayerFlight.reset(); // Completed but not yet collected by the next server tick.
            } else {
                when(server.getTickCount()).thenReturn(9);
                when(player.getX()).thenReturn(72.0);
                PlayerFlight.tick(server, registry);
                assertTrue(PlayerFlight.skipping(player));
                PlayerFlight.forget(id);
            }
            assertTrue(line.stopped);
            assertFalse(PlayerFlight.outside(id, level));
            policy.clearInvocations();
            terrain.clearInvocations();
            transit.clearInvocations();
        }
        // Mockito records player.level() and chunks.move(player) outside the level's object graph.
        // Drop just this fixture's handlers. Keep the actual sentinel and both worker stacks intact.
        for (Object fixture : List.of(chunks, players, player, server, level))
            org.mockito.Mockito.framework().clearInlineMock(fixture);
        return new WeakReference<>(level);
    }

    enum Approach { CRUISE, DESCENT, DIVE, BRAKING, LOW, TRANSIT, LOGOUT, DIMENSION, LEFT,
        HOLD, ABOVE, EDGE, COLD, TURN, STALE, UNKNOWN, TURN_DIVE, SKY_CURVE, BURSTS, BUSY, SAME_TICK,
        RESUME, EXPIRED, TELEPORT, TOWER, HURT, RESCAN_PACKET, RESCAN_TICK, RESCAN_UNKNOWN, RESCAN_LOW, RESCAN_BUSY,
        RESCAN_PAIR, RESCAN_FAILED_CHARGED, RIDGE, BELOW_RIDGE, LOW_CURVE, TURN_UNPROVEN,
        TICK_TURN_HURT, LONG_DIVE, BACKLOG, EARLY_FAN, NO_STALL, HURT_BATCH, NO_BUDGET,
        LINE_ENTRY, TELEPORT_BATCH, DIVE_BATCH, MISSING_EDGE, ORDINARY, ORDINARY_DONE, STEEP_DROP,
        CRUISE_JITTER, KEY_RELEASE, CROSS_MINIMUM }

    @ParameterizedTest @EnumSource(Approach.class)
    void landingOverlap(Approach approach) { exercise(false, approach); }

    @ParameterizedTest @ValueSource(ints = {5, 4})
    void interruptedBurstNeedsFreshWarmup(int descendingPackets) {
        exercise(false, null, descendingPackets);
    }

    @Test void diagonalLandingIncludesBothCornersOfTheCollisionBox() {
        var level = mock(ServerLevel.class);
        var player = mock(ServerPlayer.class);
        var chunks = mock(ServerChunkCache.class);
        when(level.getChunkSource()).thenReturn(chunks);
        when(player.getBoundingBox()).thenReturn(new AABB(9.7, 560, 13.7, 10.3, 562, 14.3));
        var id = UUID.randomUUID();
        var issued = new java.util.LinkedHashSet<ChunkPos>();
        doAnswer(call -> {
            issued.add(call.getArgument(1));
            return null;
        }).when(chunks).addRegionTicket(any(), any(ChunkPos.class), eq(0), eq(id));
        new FlightPlatform.Landing(level, id).follow(player,
                new FlightPolicy.Course(10, 10, 560, 14, 8, -3, 8, 0), 10, false);
        assertEquals(java.util.Set.of(new ChunkPos(0, 0), new ChunkPos(0, 1), new ChunkPos(1, 0), new ChunkPos(1, 1)),
                java.util.Set.copyOf(issued.stream().limit(4).toList()));
        assertTrue(issued.size() <= 32);
    }

    @Test void exitRouteCoversBothRowsAndFollowsTheAcceptedPosition() {
        var level = mock(ServerLevel.class);
        var chunks = mock(ServerChunkCache.class);
        var player = mock(ServerPlayer.class);
        var id = UUID.randomUUID();
        when(level.getChunkSource()).thenReturn(chunks);
        when(player.getBoundingBox()).thenAnswer(call -> new AABB(player.getX() - 0.3, 560, 6798.8,
                player.getX() + 0.3, 562, 6799.4));
        when(player.getX()).thenReturn(-32488.0);
        when(player.getZ()).thenReturn(6799.1);
        when(player.chunkPosition()).thenAnswer(call -> new ChunkPos((int)Math.floor(player.getX() / 16), 424));
        var issued = new java.util.LinkedHashSet<ChunkPos>();
        doAnswer(call -> {
            assertTrue(issued.add(call.getArgument(1)));
            assertTrue(issued.size() <= 32);
            return null;
        }).when(chunks).addRegionTicket(any(), any(ChunkPos.class), eq(0), eq(id));
        doAnswer(call -> {
            assertTrue(issued.remove((ChunkPos)call.getArgument(1)));
            return null;
        }).when(chunks).removeRegionTicket(any(), any(ChunkPos.class), eq(0), eq(id));
        var path = new FlightPlatform.Landing(level, id);
        var course = new FlightPolicy.Course(10, -32488, 560, 6799.1, 14.85, -3, 0, 0);
        path.follow(player, course, 10, false);
        assertEquals(32, issued.size());
        int index = 0;
        for (var chunk : issued) {
            assertEquals(-2031 + index / 2, chunk.x);
            assertEquals(424 + index % 2, chunk.z);
            index++;
        }
        when(player.getX()).thenReturn(-32473.15);
        path.follow(player, new FlightPolicy.Course(11, player.getX(), 557, 6799.1, 14.85, -3, 0, 0), 11, false);
        assertEquals(32, issued.size());
        assertFalse(issued.contains(new ChunkPos(-2031, 424)));
        assertTrue(issued.contains(new ChunkPos(-2015, 425)));
        path.release();
        assertTrue(issued.isEmpty());
    }

    private void exercise(boolean packet, Approach approach) {
        exercise(packet, approach, 0);
    }

    private void exercise(boolean packet, Approach approach, int descendingPackets) {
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
        when(level.getMaxBuildHeight()).thenReturn(1216);
        when(level.getChunkSource()).thenReturn(chunks);
        when(level.dimension()).thenReturn(Level.OVERWORLD);
        when(level.dimensionType()).thenReturn(mock(DimensionType.class));
        when(player.getUUID()).thenReturn(id);
        when(player.level()).thenReturn(level);
        when(player.isAlive()).thenReturn(true);
        when(player.isFallFlying()).thenReturn(true);
        double height = approach == Approach.LONG_DIVE ? 333.0 : approach == Approach.LOW ? 239.0 :
                approach == Approach.ABOVE || approach == Approach.SKY_CURVE ? 1300.0 :
                approach == Approach.EDGE ? 1217.0 : 340.0;
        when(player.getY()).thenReturn(height);
        when(player.getBoundingBox()).thenAnswer(call -> new AABB(player.getX() - 0.5, height, player.getZ() - 0.5,
                player.getX() + 0.5, height + 2, player.getZ() + 0.5));
        when(player.chunkPosition()).thenAnswer(call -> new ChunkPos(
                (int) Math.floor(player.getX() / 16), (int) Math.floor(player.getZ() / 16)));
        var held = new java.util.HashMap<ChunkPos,Integer>();
        doAnswer(call -> {
            held.merge(call.getArgument(1), 1, Integer::sum);
            assertTrue(held.size() <= 32);
            return null;
        }).when(chunks).addRegionTicket(any(), any(ChunkPos.class), eq(0), eq(id));
        doAnswer(call -> {
            assertNotNull(held.remove((ChunkPos)call.getArgument(1)));
            return null;
        }).when(chunks).removeRegionTicket(any(), any(ChunkPos.class), eq(0), eq(id));
        var registry = new PlayerRequestRegistry();
        var session = new PlayerRequestState();
        session.setClientCapabilities(VSSConstants.CAPABILITY_PREDICTIVE_WORLDGEN);
        registry.put(id, session);
        try (var policy = mockStatic(PlayerFlight.class, CALLS_REAL_METHODS);
             var transit = mockStatic(FlightTransit.class);
             var terrain = mockStatic(FlightTerrain.class)) {
            policy.when(() -> PlayerFlight.allowsFlight(level, player)).thenReturn(true);
            policy.when(PlayerFlight::nanoTime).thenAnswer(call -> server.getTickCount() * 50_000_000L);
            terrain.when(() -> FlightTerrain.predict(eq(level), any())).thenAnswer(call ->
                    CompletableFuture.completedFuture(new FlightPolicy.Scan(call.getArgument(1), 80)));
            terrain.when(() -> FlightTerrain.predict(eq(level), any(), eq(true))).thenAnswer(call ->
                    CompletableFuture.completedFuture(new FlightPolicy.Scan(call.getArgument(1), 80)));
            terrain.when(() -> FlightTerrain.predict(eq(level), any(), anyBoolean(), anyLong())).thenAnswer(call -> {
                FlightPolicy.Course start = call.getArgument(1);
                return (boolean)call.getArgument(2) ? FlightTerrain.predict(level, start, true) : FlightTerrain.predict(level, start);
            });
            terrain.when(() -> FlightTerrain.clearLoaded(eq(level), any(), any())).thenReturn(true);
            if (descendingPackets != 0) {
                terrain.when(() -> FlightTerrain.predict(eq(level), any())).thenAnswer(call -> {
                    FlightPolicy.Course start = call.getArgument(1);
                    var line = new FlightPath(start);
                    int[] tops = new int[line.points(FlightPath.LENGTH).length];
                    java.util.Arrays.fill(tops, 80);
                    line.append(tops);
                    return CompletableFuture.completedFuture(line.view(start));
                });
                // The warmup completes on tick 8, before the first proof is picked up.
                for (int tick = 1; tick <= 8; tick++) {
                    when(server.getTickCount()).thenReturn(tick);
                    when(player.getX()).thenReturn(8.0 * tick);
                    PlayerFlight.tick(server, registry);
                }
                terrain.verify(() -> FlightTerrain.predict(eq(level), argThat(c -> c.tick() == 8)));
                when(server.getTickCount()).thenReturn(9);
                policy.when(PlayerFlight::nanoTime).thenAnswer(call -> (server.getTickCount() + 1L) * 50_000_000L);
                for (int n = 1; n <= 5; n++) {
                    when(player.getX()).thenReturn(64.0 + 8 * n);
                    when(player.getY()).thenReturn(height - 0.4 * Math.min(n, descendingPackets));
                    PlayerFlight.moved(player);
                }
                PlayerFlight.tick(server, registry);
                assertFalse(PlayerFlight.outside(id, level), "borrowed warmup at burst end");
                verify(chunks, never()).move(player);
                int needed = FlightPolicy.playerWarmup(true) - (5 - descendingPackets);
                for (int flat = 1; flat <= needed; flat++) {
                    when(server.getTickCount()).thenReturn(9 + flat);
                    when(player.getX()).thenReturn(104.0 + 8 * flat);
                    PlayerFlight.moved(player);
                    PlayerFlight.tick(server, registry);
                    assertEquals(flat == needed, PlayerFlight.skipping(player), "flat step " + flat);
                }
                terrain.verify(() -> FlightTerrain.predict(eq(level), any()), times(1));
                verify(chunks).move(player);
                return;
            }
            if (approach == Approach.MISSING_EDGE) {
                when(player.getZ()).thenReturn(15.9);
                doAnswer(call -> new AABB(player.getX() - 0.3, height, 15.6,
                        player.getX() + 0.3, height + 1.8, 16.2)).when(player).getBoundingBox();
                when(chunks.getChunkNow(anyInt(), eq(0))).thenReturn(mock(LevelChunk.class));
            }
            if (approach == Approach.LINE_ENTRY) {
                int[] origin = {0};
                terrain.when(() -> FlightTerrain.predict(eq(level), any())).thenAnswer(call -> {
                    FlightPolicy.Course start = call.getArgument(1);
                    origin[0] = start.tick();
                    var line = new FlightPath(start);
                    int[] tops = new int[line.points(FlightPath.LENGTH).length];
                    java.util.Arrays.fill(tops, (int)height - 111);
                    line.append(tops);
                    return CompletableFuture.completedFuture(line.view(start));
                });
                for (int tick = 1; tick <= 21; tick++) {
                    when(server.getTickCount()).thenReturn(tick);
                    when(player.getX()).thenReturn(8.0 * tick);
                    boolean clear = origin[0] != 0 && tick - origin[0] >= 12;
                    when(player.getY()).thenReturn(clear ? height + 1 : height);
                    PlayerFlight.tick(server, registry);
                    assertEquals(clear, PlayerFlight.skipping(player), "tick " + tick);
                }
                assertTrue(PlayerFlight.outside(id, level));
                terrain.verify(() -> FlightTerrain.predict(eq(level), any()), times(1));
                verify(chunks).move(player);
                return;
            }
            if (approach == Approach.TELEPORT_BATCH) {
                when(server.getTickCount()).thenReturn(1);
                PlayerFlight.tick(server, registry);
                PlayerFlight.teleported(player);
                when(server.getTickCount()).thenReturn(2);
                PlayerFlight.tick(server, registry); // No new position yet.
                for (int batch = 1; batch <= 3; batch++) {
                    when(server.getTickCount()).thenReturn(batch + 2);
                    policy.when(PlayerFlight::nanoTime).thenReturn(100_000_000L + batch * 1_050_000_000L);
                    for (int n = 1; n <= 20; n++) {
                        when(player.getX()).thenReturn(8.0 * (20 * (batch - 1) + n));
                        PlayerFlight.moved(player);
                        boolean in = batch == 3 || batch == 2 && n >= FlightPolicy.playerWarmup(true);
                        assertEquals(in, PlayerFlight.skipping(player), "batch " + batch + " packet " + n);
                    }
                    PlayerFlight.tick(server, registry);
                    assertEquals(batch >= 2, PlayerFlight.outside(id, level));
                }
                verify(chunks).move(player);
                return;
            }
            if (approach == Approach.COLD) when(server.getAverageTickTimeNanos()).thenReturn(40_000_000L);
            // Keep the long-dive case on one row so it still has to reach chunk 30.
            if (approach == Approach.LONG_DIVE) when(player.getZ()).thenReturn(8.0);
            for (int tick = 1; tick <= 9; tick++) {
                when(server.getTickCount()).thenReturn(tick);
                when(player.getX()).thenReturn((approach == Approach.CROSS_MINIMUM ? 1.58 : 8.0) * tick);
                PlayerFlight.tick(server, registry);
            }
            assertTrue(PlayerFlight.skipping(player));
            assertTrue(PlayerFlight.outside(id, level));
            verify(chunks).move(player);
            if (approach == Approach.COLD) return;
            if (approach == Approach.CROSS_MINIMUM) {
                double x = player.getX();
                for (int tick = 10; tick <= 12; tick++) {
                    x += 1.58 - (tick - 9) * 0.03;
                    when(server.getTickCount()).thenReturn(tick);
                    when(player.getX()).thenReturn(x);
                    when(player.getY()).thenReturn(height - (tick - 9) * 0.2);
                    PlayerFlight.moved(player);
                    assertEquals(tick < 12, PlayerFlight.skipping(player));
                    if (tick < 12) assertEquals(tick == 11, !held.isEmpty());
                    PlayerFlight.tick(server, registry);
                }
                return;
            }

            if (approach == Approach.DIVE_BATCH) {
                when(player.getY()).thenReturn(height - 3);
                for (int batch = 1; batch <= 2; batch++) {
                    when(server.getTickCount()).thenReturn(9 + batch);
                    policy.when(PlayerFlight::nanoTime).thenReturn(450_000_000L + batch * 400_000_000L);
                    for (int n = 1; n <= 8; n++) {
                        when(player.getX()).thenReturn(72.0 + 8 * (8 * (batch - 1) + n));
                        PlayerFlight.moved(player);
                        assertEquals(batch == 2 && n >= FlightPolicy.playerWarmup(true), PlayerFlight.skipping(player));
                    }
                    PlayerFlight.tick(server, registry);
                    assertEquals(batch == 2, PlayerFlight.outside(id, level));
                }
                verify(chunks, times(3)).move(player);
                return;
            }
            if (approach == Approach.MISSING_EDGE) {
                terrain.when(() -> FlightTerrain.predict(eq(level), any())).thenAnswer(call -> new CompletableFuture<>());
                var waited = new java.util.concurrent.atomic.AtomicBoolean();
                terrain.when(() -> FlightTerrain.predict(eq(level), any(), eq(false), anyLong())).thenAnswer(call -> {
                    FlightPolicy.Course start = call.getArgument(1);
                    return new CompletableFuture<FlightPolicy.Scan>() {
                        @Override public FlightPolicy.Scan get(long timeout, TimeUnit unit) {
                            waited.set(timeout > 0);
                            complete(new FlightPolicy.Scan(start, 80));
                            return join();
                        }
                    };
                });
                for (int tick = 10; tick <= 18; tick++) {
                    when(server.getTickCount()).thenReturn(tick);
                    when(player.getX()).thenReturn(8.0 * tick);
                    PlayerFlight.tick(server, registry);
                    assertTrue(PlayerFlight.skipping(player));
                }
                verify(chunks, atLeastOnce()).getChunkNow(anyInt(), eq(1));
                assertTrue(waited.get());
                verify(chunks).move(player);
                return;
            }

            if (approach == Approach.EARLY_FAN) {
                when(player.getX()).thenReturn(80.0);
                when(player.getZ()).thenReturn(0.4);
                PlayerFlight.moved(player);
                assertTrue(PlayerFlight.skipping(player));
                terrain.verify(() -> FlightTerrain.anticipate(eq(level), any(), doubleThat(turn -> turn > 0)));
                terrain.verify(() -> FlightTerrain.predict(eq(level), any(), anyBoolean(), anyLong()), never());
                return;
            }
            if (approach == Approach.BACKLOG || approach == Approach.NO_STALL || approach == Approach.HURT_BATCH) {
                when(server.getTickCount()).thenReturn(10);
                // A sharp turn with no proof first tears down the original window.
                terrain.when(() -> FlightTerrain.predict(eq(level), any(), eq(true))).thenReturn(new CompletableFuture<>());
                when(player.getZ()).thenReturn(8.0);
                PlayerFlight.moved(player);
                assertFalse(PlayerFlight.skipping(player));
                if (approach != Approach.NO_STALL) policy.when(PlayerFlight::nanoTime).thenReturn(2_500_000_000L);
                if (approach == Approach.HURT_BATCH) player.hurtTime = 4;
                for (int n = 1; n <= FlightPolicy.playerWarmup(true) + 2; n++) {
                    when(player.getZ()).thenReturn(8.0 * (n + 1));
                    PlayerFlight.moved(player);
                    assertEquals(approach == Approach.BACKLOG && n >= FlightPolicy.playerWarmup(true),
                            PlayerFlight.skipping(player), "packet " + n);
                }
                PlayerFlight.tick(server, registry);
                assertEquals(approach == Approach.BACKLOG, PlayerFlight.outside(id, level));
                verify(chunks, times(approach == Approach.BACKLOG ? 3 : 2)).move(player);
                return;
            }
            if (approach == Approach.NO_BUDGET) {
                var limits = new java.util.ArrayList<Long>();
                long[] clock = {2_500_000_000L};
                policy.when(PlayerFlight::nanoTime).thenAnswer(call -> clock[0]);
                terrain.when(() -> FlightTerrain.predict(eq(level), any())).thenAnswer(call -> new CompletableFuture<>());
                terrain.when(() -> FlightTerrain.predict(eq(level), any(), eq(false), anyLong())).thenAnswer(call -> {
                    FlightPolicy.Course start = call.getArgument(1);
                    long deadline = call.getArgument(3);
                    return new CompletableFuture<FlightPolicy.Scan>() {
                        @Override public FlightPolicy.Scan get(long timeout, TimeUnit unit) {
                            limits.add(unit.toNanos(timeout));
                            assertEquals(deadline, clock[0] + unit.toNanos(timeout));
                            clock[0] = deadline;
                            var fresh = new FlightPolicy.Scan(start, 80);
                            complete(fresh);
                            return fresh;
                        }
                    };
                });
                for (int x = 80; x <= 520; x += 8) {
                    when(player.getX()).thenReturn((double)x);
                    PlayerFlight.moved(player);
                    assertEquals(x < 520, PlayerFlight.skipping(player));
                }
                assertEquals(List.of(300_000_000L, 200_000_000L), limits);
                return;
            }

            if (approach == Approach.RIDGE || approach == Approach.BELOW_RIDGE) {
                boolean ridge = approach == Approach.RIDGE;
                when(server.getAverageTickTimeNanos()).thenReturn(45_000_000L);
                terrain.when(() -> FlightTerrain.predict(eq(level), any())).thenAnswer(call -> {
                    FlightPolicy.Course start = call.getArgument(1);
                    int gap = start.tick() == 13 ? (ridge ? 48 : 47) : 112;
                    return CompletableFuture.completedFuture(new FlightPolicy.Scan(start, (int) height - gap));
                });
                int back = ridge ? 19 : 16;
                for (int tick = 10; tick <= back; tick++) {
                    when(server.getTickCount()).thenReturn(tick);
                    when(player.getX()).thenReturn(8.0 * tick);
                    PlayerFlight.tick(server, registry);
                    assertEquals(tick < 14 || tick == back, PlayerFlight.skipping(player));
                    assertEquals(PlayerFlight.skipping(player), PlayerFlight.outside(id, level));
                    if (tick == 14) {
                        assertFalse(held.isEmpty());
                        verify(chunks, times(2)).move(player);
                    }
                }
                verify(chunks, times(3)).move(player);
                return;
            }

            if (approach == Approach.ABOVE || approach == Approach.EDGE || approach == Approach.HOLD) {
                when(server.getAverageTickTimeNanos()).thenReturn(45_000_000L);
                for (int i = 1; i <= 5; i++) {
                    when(player.getX()).thenReturn(72.0 + 12 * i);
                    assertTrue(PlayerFlight.skipping(player));
                    PlayerFlight.moved(player);
                }
                for (int tick = 10; tick <= 14; tick++) {
                    when(server.getTickCount()).thenReturn(tick);
                    PlayerFlight.tick(server, registry);
                    assertTrue(PlayerFlight.skipping(player));
                }
                terrain.verify(() -> FlightTerrain.predict(eq(level), any()),
                        approach == Approach.ABOVE ? never() : atLeastOnce());
                verify(chunks, times(1)).move(player);
                return;
            }
            if (approach == Approach.TICK_TURN_HURT) {
                double x = 72, z = 0;
                int warmed = 13 + FlightPolicy.playerWarmup(true);
                for (int tick = 10; tick <= warmed; tick++) {
                    double angle = Math.toRadians(tick < 12 ? 0 : tick == 12 ? 6 : 12);
                    x += 8 * Math.cos(angle);
                    z += 8 * Math.sin(angle);
                    when(server.getTickCount()).thenReturn(tick);
                    when(player.getX()).thenReturn(x);
                    when(player.getZ()).thenReturn(z);
                    player.hurtTime = tick == 13 ? 1 : 0;
                    PlayerFlight.tick(server, registry);
                    assertEquals(tick < 13 || tick == warmed, PlayerFlight.skipping(player), "tick " + tick);
                    assertFalse(PlayerFlight.ridge(player));
                }
                return;
            }
            if (approach == Approach.LONG_DIVE) {
                assertTrue(held.isEmpty());
                when(player.getX()).thenReturn(92.0);
                when(player.getY()).thenReturn(height - 3); // 330 - 40 * 3 - 80 = 130 blocks of clearance.
                PlayerFlight.moved(player);
                assertFalse(PlayerFlight.skipping(player));
                assertTrue(held.containsKey(new ChunkPos(30, 0)));
                return;
            }
            if (approach == Approach.TURN_DIVE) {
                when(player.getZ()).thenReturn(8.0);
                PlayerFlight.moved(player);
                assertTrue(PlayerFlight.ridge(player));
                assertTrue(held.isEmpty());
                when(player.getZ()).thenReturn(16.0);
                when(player.getY()).thenReturn(height - 3);
                PlayerFlight.moved(player);
                assertFalse(PlayerFlight.ridge(player));
                assertTrue(held.containsKey(new ChunkPos(4, 11)));
                verify(chunks, times(3)).move(player);
                return;
            }
            if (approach == Approach.LOW_CURVE) {
                var low = new CompletableFuture<FlightPolicy.Scan>();
                terrain.when(() -> FlightTerrain.predict(eq(level), any())).thenAnswer(call -> {
                    FlightPolicy.Course start = call.getArgument(1);
                    return start.tick() == 13 ? low : CompletableFuture.completedFuture(new FlightPolicy.Scan(start, 80));
                });
                for (int t = 10; t <= 13; t++) {
                    when(server.getTickCount()).thenReturn(t);
                    when(player.getX()).thenReturn(8.0 * t);
                    PlayerFlight.tick(server, registry);
                }
                double x = 104, z = 0;
                when(server.getTickCount()).thenReturn(14);
                for (int degrees : new int[]{6, 12}) {
                    if (degrees == 12) low.complete(new FlightPolicy.Scan(
                            new FlightPolicy.Course(13, 104, height, 0, 8, 0, 0, 0), (int) height - 47));
                    x += 8 * Math.cos(Math.toRadians(degrees));
                    z += 8 * Math.sin(Math.toRadians(degrees));
                    when(player.getX()).thenReturn(x);
                    when(player.getZ()).thenReturn(z);
                    PlayerFlight.moved(player);
                    assertEquals(degrees == 6, PlayerFlight.skipping(player));
                }
                PlayerFlight.tick(server, registry);
                for (int t = 15; t <= 16; t++) {
                    when(server.getTickCount()).thenReturn(t);
                    x += 8 * Math.cos(Math.toRadians(12));
                    z += 8 * Math.sin(Math.toRadians(12));
                    when(player.getX()).thenReturn(x);
                    when(player.getZ()).thenReturn(z);
                    PlayerFlight.tick(server, registry);
                    assertFalse(PlayerFlight.skipping(player));
                    assertFalse(PlayerFlight.ridge(player));
                }
                terrain.verify(() -> FlightTerrain.predict(eq(level), argThat(c -> c.tick() > 13)), never());
                return;
            }
            if (approach == Approach.SKY_CURVE) {
                double x = 72, z = 0;
                for (int degrees : new int[]{6, 12}) {
                    x += 8 * Math.cos(Math.toRadians(degrees));
                    z += 8 * Math.sin(Math.toRadians(degrees));
                    when(player.getX()).thenReturn(x);
                    when(player.getZ()).thenReturn(z);
                    PlayerFlight.moved(player);
                    assertEquals(degrees == 6, PlayerFlight.skipping(player));
                }
                assertTrue(PlayerFlight.ridge(player));
                terrain.verify(() -> FlightTerrain.predict(eq(level), any(), eq(true)), never());
                assertTrue(held.isEmpty());
                return;
            }
            if (approach == Approach.BUSY) {
                terrain.when(() -> FlightTerrain.predict(eq(level), any())).thenReturn(null);
                double x = 72;
                for (int tick = 10; tick <= 13; tick++) {
                    when(server.getTickCount()).thenReturn(tick);
                    for (int i = 0; i < 3; i++) {
                        x += 8;
                        when(player.getX()).thenReturn(x);
                        PlayerFlight.moved(player);
                        assertTrue(PlayerFlight.skipping(player));
                    }
                    PlayerFlight.tick(server, registry);
                    // Rejection at halfway must not postpone the regular five-tick refresh.
                    assertEquals(tick < 13, PlayerFlight.skipping(player));
                }
                terrain.verify(() -> FlightTerrain.predict(eq(level), argThat(c -> c.x() == 144)), times(2));
                assertFalse(held.isEmpty());
                return;
            }
            if (approach == Approach.RESCAN_PACKET || approach == Approach.RESCAN_PAIR
                    || approach == Approach.RESCAN_FAILED_CHARGED) {
                when(server.getTickCount()).thenReturn(10);
                boolean failFirst = approach == Approach.RESCAN_FAILED_CHARGED;
                long[] clock = {500_000_000L};
                policy.when(PlayerFlight::nanoTime).thenAnswer(call -> clock[0]);
                var limits = new java.util.ArrayList<Long>();
                var old = new CompletableFuture<FlightPolicy.Scan>();
                terrain.when(() -> FlightTerrain.predict(eq(level), any())).thenAnswer(call -> {
                    FlightPolicy.Course start = call.getArgument(1);
                    if (start.x() == 144) return old;
                    if (start.x() == 224) return CompletableFuture.completedFuture(new FlightPolicy.Scan(start, 80));
                    return new CompletableFuture<FlightPolicy.Scan>() {
                        @Override public FlightPolicy.Scan get(long timeout, TimeUnit unit) {
                            long wait = approach == Approach.RESCAN_PACKET && limits.isEmpty() ? 300_000_000L : 100_000_000L;
                            limits.add(unit.toNanos(timeout));
                            assertTrue(unit.toNanos(timeout) >= wait);
                            clock[0] += wait;
                            int top = failFirst && limits.size() == 1 ? FlightPolicy.UNKNOWN : 80;
                            var result = new FlightPolicy.Scan(start, top);
                            complete(result);
                            return result;
                        }
                    };
                });
                for (int x = 80; x <= 216; x += 8) {
                    when(player.getX()).thenReturn((double)x);
                    PlayerFlight.moved(player);
                    assertEquals(x < 216 || !failFirst, PlayerFlight.skipping(player));
                }
                assertTrue(old.isCancelled());
                terrain.verify(() -> FlightTerrain.predict(level, new FlightPolicy.Course(10, 216, height, 0, 8, 0, 0, 0)));
                if (failFirst) {
                    // A failed proof charges its elapsed time, without discarding the remaining budget.
                    PlayerFlight.tick(server, registry);
                    for (int t = 11; t <= 12; t++) {
                        when(server.getTickCount()).thenReturn(t);
                        when(player.getX()).thenReturn(216.0 + 8 * (t - 10));
                        PlayerFlight.tick(server, registry);
                    }
                    assertTrue(PlayerFlight.skipping(player));
                    clock[0] = 1_550_000_000L;
                }
                int end = failFirst ? 376 : 368;
                for (int x = failFirst ? 240 : 224; x <= end; x += 8) {
                    when(player.getX()).thenReturn((double)x);
                    PlayerFlight.moved(player);
                    assertTrue(PlayerFlight.skipping(player));
                }
                terrain.verify(() -> FlightTerrain.predict(eq(level), argThat(c -> c.x() == end)));
                assertEquals(approach == Approach.RESCAN_PACKET ? List.of(300_000_000L, 200_000_000L)
                        : List.of(300_000_000L, 300_000_000L), limits);
                verify(chunks, times(failFirst ? 3 : 1)).move(player);
                assertTrue(held.isEmpty());
                return;
            }
            if (approach == Approach.RESCAN_TICK || approach == Approach.RESCAN_UNKNOWN
                    || approach == Approach.RESCAN_LOW || approach == Approach.RESCAN_BUSY) {
                var old = new CompletableFuture<FlightPolicy.Scan>();
                terrain.when(() -> FlightTerrain.predict(eq(level), any())).thenAnswer(call -> {
                    FlightPolicy.Course start = call.getArgument(1);
                    if (start.tick() == 13) return old;
                    if (approach == Approach.RESCAN_BUSY) return null;
                    int top = (int)height - (approach == Approach.RESCAN_LOW ? 111 : 112);
                    return CompletableFuture.completedFuture(new FlightPolicy.Scan(start, top));
                });
                boolean continued = approach == Approach.RESCAN_TICK || approach == Approach.RESCAN_UNKNOWN;
                for (int tick = 10; tick <= 18; tick++) {
                    if (tick == 18 && approach == Approach.RESCAN_UNKNOWN)
                        old.complete(new FlightPolicy.Scan(new FlightPolicy.Course(13, 104, height, 0, 8, 0, 0, 0),
                                FlightPolicy.UNKNOWN));
                    when(server.getTickCount()).thenReturn(tick);
                    when(player.getX()).thenReturn(8.0 * tick);
                    PlayerFlight.tick(server, registry);
                    assertEquals(tick < 18 || continued, PlayerFlight.skipping(player));
                }
                terrain.verify(() -> FlightTerrain.predict(level, new FlightPolicy.Course(18, 144, height, 0, 8, 0, 0, 0)));
                if (approach != Approach.RESCAN_UNKNOWN) assertTrue(old.isCancelled());
                verify(chunks, times(continued ? 1 : 2)).move(player);
                return;
            }
            if (approach == Approach.SAME_TICK) {
                when(server.getTickCount()).thenReturn(10);
                var next = new CompletableFuture<FlightPolicy.Scan>();
                terrain.when(() -> FlightTerrain.predict(eq(level), any())).thenAnswer(call -> {
                    FlightPolicy.Course start = call.getArgument(1);
                    return start.x() == 144 ? CompletableFuture.completedFuture(new FlightPolicy.Scan(start, 80)) : next;
                });
                for (int x = 80; x <= 232; x += 8) {
                    when(player.getX()).thenReturn((double)x);
                    PlayerFlight.moved(player);
                    assertTrue(PlayerFlight.skipping(player));
                }
                var origin = new FlightPolicy.Course(10, 224, height, 0, 8, 0, 0, 0);
                terrain.verify(() -> FlightTerrain.predict(level, origin));
                next.complete(new FlightPolicy.Scan(origin, FlightPolicy.UNKNOWN));
                for (int x = 240; x <= 288; x += 8) {
                    when(player.getX()).thenReturn((double)x);
                    PlayerFlight.moved(player);
                    assertTrue(PlayerFlight.skipping(player));
                }
                when(player.getX()).thenReturn(296.0);
                PlayerFlight.moved(player);
                assertFalse(PlayerFlight.skipping(player));
                assertFalse(held.isEmpty());
                return;
            }
            if (approach == Approach.BURSTS) {
                double x = 72;
                for (int tick = 10; tick <= 15; tick++) {
                    when(server.getTickCount()).thenReturn(tick);
                    for (int i = 0; i < 4; i++) {
                        x += 8;
                        when(player.getX()).thenReturn(x);
                        PlayerFlight.moved(player);
                        assertTrue(PlayerFlight.skipping(player));
                    }
                    PlayerFlight.tick(server, registry);
                    if (tick == 12) terrain.verify(() -> FlightTerrain.predict(eq(level),
                            argThat(course -> course.tick() == 12 && course.x() == 144)));
                    assertTrue(PlayerFlight.skipping(player));
                }
                verify(chunks).move(player);
                return;
            }
            if (approach == Approach.TURN_UNPROVEN) {
                terrain.when(() -> FlightTerrain.predict(eq(level), any(), eq(true))).thenAnswer(call ->
                        CompletableFuture.completedFuture(new FlightPolicy.Scan(call.getArgument(1), FlightPolicy.UNKNOWN)));
                when(player.getZ()).thenReturn(8.0);
                PlayerFlight.moved(player);
                assertFalse(PlayerFlight.skipping(player));
                assertFalse(PlayerFlight.ridge(player));
                assertFalse(held.isEmpty());
                return;
            }
            if (approach == Approach.TURN) {
                for (int i = 0; i <= FlightPolicy.playerWarmup(true); i++) {
                    when(server.getTickCount()).thenReturn(10 + i);
                    when(player.getZ()).thenReturn(8.0 * (i + 1));
                    PlayerFlight.moved(player);
                    PlayerFlight.tick(server, registry);
                    assertEquals(i < FlightPolicy.playerWarmup(true), PlayerFlight.ridge(player));
                    assertEquals(i == FlightPolicy.playerWarmup(true), PlayerFlight.skipping(player));
                }
                verify(chunks, times(3)).move(player);
                return;
            }
            if (approach == Approach.STALE || approach == Approach.UNKNOWN || approach == Approach.RESUME
                    || approach == Approach.EXPIRED || approach == Approach.TELEPORT || approach == Approach.TOWER
                    || approach == Approach.HURT) {
                terrain.when(() -> FlightTerrain.predict(eq(level), any())).thenAnswer(call ->
                        approach == Approach.STALE ? new CompletableFuture<FlightPolicy.Scan>()
                        : CompletableFuture.completedFuture(new FlightPolicy.Scan(call.getArgument(1), FlightPolicy.UNKNOWN)));
                int end = 18;
                for (int tick = 10; tick <= end; tick++) {
                    when(server.getTickCount()).thenReturn(tick);
                    when(player.getX()).thenReturn(8.0 * tick);
                    PlayerFlight.moved(player);
                    PlayerFlight.tick(server, registry);
                    assertEquals(tick < end, PlayerFlight.skipping(player));
                }
                assertFalse(held.isEmpty());
                if (approach == Approach.STALE || approach == Approach.UNKNOWN) return;
                when(server.getAverageTickTimeNanos()).thenReturn(40_000_000L);
                if (approach == Approach.TELEPORT) {
                    PlayerFlight.teleported(player);
                    assertTrue(held.isEmpty());
                }
                if (approach == Approach.EXPIRED) policy.when(PlayerFlight::nanoTime).thenReturn(10_900_000_000L);
                var fresh = new CompletableFuture<FlightPolicy.Scan>();
                terrain.when(() -> FlightTerrain.predict(eq(level), any())).thenReturn(fresh);
                when(server.getTickCount()).thenReturn(19);
                for (int x = 152; x <= 184; x += 8) {
                    when(player.getX()).thenReturn((double)x);
                    PlayerFlight.moved(player);
                }
                PlayerFlight.tick(server, registry);
                assertFalse(PlayerFlight.skipping(player));
                var start = new FlightPolicy.Course(19, 184, height, 0, 8, 0, 0, 0);
                if (approach == Approach.EXPIRED || approach == Approach.TELEPORT) {
                    terrain.verify(() -> FlightTerrain.predict(level, start), never());
                    return;
                }
                terrain.verify(() -> FlightTerrain.predict(level, start));
                fresh.complete(new FlightPolicy.Scan(start, 228));
                if (approach == Approach.TOWER)
                    terrain.when(() -> FlightTerrain.clearLoaded(eq(level), any(), any())).thenReturn(false);
                when(server.getTickCount()).thenReturn(20);
                when(player.getX()).thenReturn(192.0);
                if (approach == Approach.HURT) player.hurtTime = 1;
                PlayerFlight.moved(player);
                if (approach == Approach.HURT) player.hurtTime = 0;
                PlayerFlight.tick(server, registry);
                assertEquals(approach == Approach.RESUME, PlayerFlight.skipping(player));
                if (approach == Approach.RESUME) assertTrue(held.isEmpty());
                return;
            }

            if (approach == Approach.LOW) {
                // A steady flight 159 blocks above terrain no longer needs landing tickets.
                assertTrue(held.isEmpty());
                verify(chunks, never()).addRegionTicket(any(), any(), anyInt(), any());
                return;
            }
            verify(chunks, never()).addRegionTicket(any(), any(), anyInt(), any());
            if (approach == Approach.CRUISE_JITTER) {
                var random = new java.util.Random(20261216L);
                double x = player.getX(), z = player.getZ(), distance = 0;
                for (int tick = 10; distance < 500; tick++) {
                    double speed = 8 * (0.99 + 0.02 * random.nextDouble());
                    int sign = (tick & 1) == 0 ? 1 : -1;
                    x += speed * Math.cos(Math.toRadians(sign * 0.3));
                    z += speed * Math.sin(Math.toRadians(sign * 0.3));
                    when(server.getTickCount()).thenReturn(tick);
                    when(player.getX()).thenReturn(x);
                    when(player.getZ()).thenReturn(z);
                    when(player.getY()).thenReturn(sign > 0 ? height + 0.2 : height);
                    PlayerFlight.moved(player);
                    PlayerFlight.tick(server, registry);
                    assertTrue(PlayerFlight.skipping(player), "tick " + tick);
                    distance += speed;
                }
                verify(chunks, never()).addRegionTicket(any(), any(), anyInt(), any());
                return;
            }
            if (approach == Approach.KEY_RELEASE) {
                double x = player.getX(), speed = 8;
                for (int tick = 10; tick <= 11; tick++) {
                    speed *= 0.91;
                    x += speed;
                    when(server.getTickCount()).thenReturn(tick);
                    when(player.getX()).thenReturn(x);
                    PlayerFlight.moved(player);
                    assertEquals(tick == 11, !held.isEmpty());
                    PlayerFlight.tick(server, registry);
                    assertTrue(PlayerFlight.skipping(player));
                    assertEquals(tick == 11, !held.isEmpty());
                }
                return;
            }
            if (approach == Approach.CRUISE) {
                for (int tick = 10; tick < 50; tick++) {
                    when(server.getTickCount()).thenReturn(tick);
                    when(player.getX()).thenReturn(8.0 * tick);
                    PlayerFlight.moved(player);
                    PlayerFlight.tick(server, registry);
                    assertTrue(PlayerFlight.skipping(player));
                }
                verify(chunks, never()).addRegionTicket(any(), any(), anyInt(), any());
                return;
            }
            if (approach == Approach.STEEP_DROP) {
                when(server.getTickCount()).thenReturn(10);
                when(player.getX()).thenReturn(80.0);
                when(player.getY()).thenReturn(height - 6);
                assertFalse(PlayerFlight.skipping(player));
                doAnswer(call -> {
                    assertEquals(22, held.size());
                    for (int x = 4; x <= 14; x++)
                        for (int z = -1; z <= 0; z++) assertEquals(1, held.get(new ChunkPos(x, z)));
                    return null;
                }).when(level).getChunk(5, 0);
                PlayerFlight.beforeRiderLoad(player);
                level.getChunk(5, 0);
                verify(level).getChunk(5, 0);
                assertTrue(PlayerFlight.outside(id, level));
                PlayerFlight.moved(player);
                assertFalse(PlayerFlight.outside(id, level));
                assertTrue(held.containsKey(new ChunkPos(15, 0)));
                return;
            }
            if (approach == Approach.ORDINARY || approach == Approach.ORDINARY_DONE) {
                when(server.getTickCount()).thenReturn(10);
                when(player.getX()).thenReturn(80.0);
                when(player.getY()).thenReturn(height - 3);
                PlayerFlight.moved(player);
                assertFalse(held.isEmpty());
                when(level.isPositionEntityTicking(player.blockPosition())).thenReturn(true);
                when(server.getTickCount()).thenReturn(11);
                when(player.getX()).thenReturn(88.0);
                PlayerFlight.moved(player);
                assertTrue(held.isEmpty());
                PlayerFlight.tick(server, registry);
                assertTrue(held.isEmpty());
                if (approach == Approach.ORDINARY_DONE) {
                    for (int tick = 12; tick <= 30; tick++) {
                        when(server.getTickCount()).thenReturn(tick);
                        PlayerFlight.tick(server, registry);
                    }
                    clearInvocations(chunks);
                    when(level.isPositionEntityTicking(player.blockPosition())).thenReturn(false);
                    when(server.getTickCount()).thenReturn(31);
                    when(player.getX()).thenReturn(96.0);
                    PlayerFlight.moved(player);
                    assertTrue(held.isEmpty());
                    verify(chunks, never()).addRegionTicket(any(), any(), anyInt(), any());
                    return;
                }
                when(level.isPositionEntityTicking(player.blockPosition())).thenReturn(false);
                when(server.getTickCount()).thenReturn(12);
                when(player.getX()).thenReturn(96.0);
                PlayerFlight.moved(player);
                assertTrue(held.containsKey(new ChunkPos(6, 0)));
                assertTrue(held.containsKey(new ChunkPos(7, -1)));
                return;
            }
            if (approach == Approach.BRAKING) {
                when(player.getX()).thenReturn(79.5);
                PlayerFlight.moved(player);
                assertTrue(held.isEmpty());
                when(player.getX()).thenReturn(86.5);
                PlayerFlight.moved(player);
                assertTrue(held.containsKey(new ChunkPos(14,0)));
                return;
            }
            if (approach != null) {
                when(server.getTickCount()).thenReturn(10);
                when(player.getX()).thenReturn(80.0);
                when(player.getY()).thenReturn(height - (approach == Approach.DIVE || approach == Approach.LEFT ? 3.0 : 0.4));
                boolean exit = approach == Approach.DIVE || approach == Approach.LEFT;
                if (exit) {
                    // Even a synchronous first read during vanilla handoff must see the whole route.
                    doAnswer(call -> {
                        assertFalse(PlayerFlight.skipping(player));
                        assertEquals(24, held.size());
                        for (int x = 4; x <= 15; x++)
                            for (int z = -1; z <= 0; z++) assertEquals(1, held.get(new ChunkPos(x, z)));
                        chunks.getChunk(5, 0, net.minecraft.world.level.chunk.status.ChunkStatus.FULL, true);
                        return null;
                    }).when(chunks).move(player);
                }
                PlayerFlight.moved(player);
                if (exit) verify(chunks).getChunk(5, 0, net.minecraft.world.level.chunk.status.ChunkStatus.FULL, true);
                assertEquals(exit ? 24 : 11, held.size());
                for (int x=5; x<=15; x++) assertEquals(1,held.get(new ChunkPos(x,0)));
                PlayerFlight.tick(server,registry);
                assertTrue(held.values().stream().allMatch(count -> count == 1));
                if (approach == Approach.DIVE || approach == Approach.LEFT) {
                    assertFalse(PlayerFlight.skipping(player));
                    when(server.getTickCount()).thenReturn(14);
                    PlayerFlight.tick(server, registry);
                    assertEquals(2,held.get(new ChunkPos(5,0)));
                    if (approach == Approach.LEFT) when(player.getX()).thenReturn(592.0);
                    else {
                        when(player.onGround()).thenReturn(true);
                        when(chunks.getChunkNow(5,0)).thenReturn(mock(LevelChunk.class));
                    }
                    when(server.getTickCount()).thenReturn(15);
                    PlayerFlight.tick(server, registry);
                } else {
                    assertTrue(PlayerFlight.skipping(player));
                    if (approach == Approach.DESCENT) return;
                    if (approach == Approach.LOGOUT) PlayerFlight.forget(id);
                    if (approach == Approach.DIMENSION) {
                        when(player.level()).thenReturn(mock(ServerLevel.class));
                        PlayerFlight.tick(server,registry);
                    }
                    if (approach == Approach.TRANSIT) {
                        transit.when(() -> FlightTransit.blocksMove(player)).thenReturn(true);
                        PlayerFlight.moved(player);
                        verify(chunks,times(2)).move(player);
                    }
                }
                assertTrue(held.isEmpty());
                return;
            }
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
