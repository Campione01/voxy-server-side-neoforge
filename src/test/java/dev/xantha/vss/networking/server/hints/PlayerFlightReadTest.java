package dev.xantha.vss.networking.server.hints;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import dev.xantha.vss.common.VSSConstants;
import dev.xantha.vss.networking.server.state.PlayerRequestRegistry;
import dev.xantha.vss.networking.server.state.PlayerRequestState;
import dev.xantha.vss.testutil.MinecraftTestBootstrap;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.ArrayList;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Stream;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.commands.PlaceCommand;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.util.RandomSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.MoverType;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructurePlaceSettings;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate;
import net.neoforged.neoforge.event.EventHooks;
import net.neoforged.neoforge.network.registration.NetworkRegistry;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.players.PlayerList;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LevelReader;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.CollisionGetter;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.FixedBiomeSource;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.UpgradeData;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.chunk.storage.RegionFile;
import net.minecraft.world.level.chunk.storage.RegionStorageInfo;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.material.Fluids;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedStatic;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.util.Annotations;

class PlayerFlightReadTest {
    @BeforeAll static void bootstrap() { MinecraftTestBootstrap.initialize(); }

    @TempDir Path region;
    private final BlockPos pos = new BlockPos(16, 560, -1);
    private final FlightPolicy.Course course = new FlightPolicy.Course(9, 8, 560, -1, 8, 0, 0, 0);
    private final FlightRegions regions = new FlightRegions();
    private final MinecraftServer server = mock(MinecraftServer.class);
    private final ServerPlayer player = mock(ServerPlayer.class);
    private final ServerChunkCache chunks = mock(ServerChunkCache.class);
    private final LevelChunk chunk = mock(LevelChunk.class);
    private final UUID id = UUID.randomUUID();
    private final PlayerRequestRegistry registry = new PlayerRequestRegistry();
    private ServerLevel level;
    private BlockState stored = Blocks.OAK_SLAB.defaultBlockState().setValue(BlockStateProperties.WATERLOGGED, true);
    private boolean loaded;
    private int tickets, waits;
    private MockedStatic<FlightTransit> transit;
    private MockedStatic<FlightReads> reads;

    // Run the actual Level read, remove, destroy and set methods. Only the chunk storage is in memory.
    private ServerLevel world() {
        var world = mock(ServerLevel.class, withSettings().extraInterfaces(FlightRegions.Owner.class));
        when(((FlightRegions.Owner) world).vss$flightRegions()).thenReturn(regions);
        when(world.getServer()).thenReturn(server);
        when(world.dimension()).thenReturn(Level.OVERWORLD);
        when(world.getMaxBuildHeight()).thenReturn(568);
        when(world.dimensionType()).thenReturn(mock(DimensionType.class));
        when(world.getChunkSource()).thenReturn(chunks);
        when(world.isOutsideBuildHeight(any(BlockPos.class))).thenAnswer(a -> a.<BlockPos>getArgument(0).getY() >= 568);
        doCallRealMethod().when(world).getChunkAt(any());
        doCallRealMethod().when(world).getChunk(anyInt(), anyInt());
        doCallRealMethod().when(world).getChunk(anyInt(), anyInt(), any());
        doCallRealMethod().when(world).getChunk(anyInt(), anyInt(), any(), anyBoolean());
        doCallRealMethod().when(world).setBlock(any(), any(), anyInt());
        doCallRealMethod().when(world).setBlock(any(), any(), anyInt(), anyInt());
        doCallRealMethod().when(world).removeBlock(any(), anyBoolean());
        doCallRealMethod().when(world).destroyBlock(any(), anyBoolean(), any(), anyInt());
        doCallRealMethod().when(world).getBlockState(any(BlockPos.class));
        doCallRealMethod().when(world).getFluidState(any(BlockPos.class));
        return world;
    }

    private BlockState movementBlock(Level world, BlockPos target) {
        var air = PlayerFlight.movementAir(player, world, target);
        return air != null ? air : world.getBlockState(target);
    }

    @BeforeEach void enter() {
        level = world();
        var main = Thread.currentThread();
        when(server.isSameThread()).thenAnswer(a -> Thread.currentThread() == main);
        when(chunks.getChunkNow(anyInt(), anyInt())).thenAnswer(a -> loaded ? chunk : null);
        when(chunks.getChunk(anyInt(), anyInt(), eq(ChunkStatus.FULL), eq(true))).thenAnswer(a -> {
            if (!loaded) {
                var air = PlayerFlight.coldRead(level, a.getArgument(0), a.getArgument(1));
                if (air != null) return air;
                tickets++;
                waits++;
                regions.visit(ChunkPos.asLong(a.getArgument(0), a.getArgument(1)));
                loaded = true;
            }
            return chunk;
        });
        when(chunk.getBlockState(any())).thenAnswer(a -> stored);
        when(chunk.getFluidState(any(BlockPos.class))).thenAnswer(a -> stored.getFluidState());
        when(chunk.setBlockState(any(), any(), anyBoolean())).thenAnswer(a -> {
            BlockState old = stored;
            stored = a.getArgument(1);
            return old;
        });
        var players = mock(PlayerList.class);
        when(server.getPlayerList()).thenReturn(players);
        when(players.getPlayers()).thenReturn(List.of(player));
        when(players.getPlayer(id)).thenReturn(player);
        when(player.getUUID()).thenReturn(id);
        when(player.level()).thenReturn(level);
        when(player.serverLevel()).thenReturn(level);
        when(player.chunkPosition()).thenAnswer(a -> new ChunkPos((int) player.getX() >> 4, -1));
        when(player.isAlive()).thenReturn(true);
        when(player.isFallFlying()).thenReturn(true);
        when(player.getY()).thenReturn(560.0);
        when(player.getZ()).thenReturn(-1.0);
        when(player.getBoundingBox()).thenReturn(new AABB(8, 560, -1, 9, 562, 0));
        var session = new PlayerRequestState();
        session.setClientCapabilities(VSSConstants.CAPABILITY_PREDICTIVE_WORLDGEN);
        registry.put(id, session);
        transit = mockStatic(FlightTransit.class);
        try (var policy = mockStatic(PlayerFlight.class, CALLS_REAL_METHODS);
             var terrain = mockStatic(FlightTerrain.class)) {
            policy.when(() -> PlayerFlight.allowsFlight(level, player)).thenReturn(true);
            terrain.when(() -> FlightTerrain.predict(eq(level), any())).thenAnswer(call ->
                    CompletableFuture.completedFuture(new FlightPolicy.Scan(call.getArgument(1), 80)));
            terrain.when(() -> FlightTerrain.clearLoaded(eq(level), any(), any())).thenReturn(true);
            for (int i = 1; i <= 9; i++) {
                when(server.getTickCount()).thenReturn(i);
                when(player.getX()).thenReturn(8.0 * i - 64);
                PlayerFlight.tick(server, registry);
            }
        }
        assertTrue(PlayerFlight.skipping(player));
    }

    @AfterEach void exit() {
        if (reads != null) reads.close();
        when(player.isRemoved()).thenReturn(true);
        PlayerFlight.forget(id);
        transit.close();
        assertFalse(PlayerFlight.skipping(player));
    }

    enum Case { NO_TICKET, PENDING, TOWER, ABOVE, DISTANT, OTHER_LEVEL, WORKER, NOT_SKIPPING }

    @ParameterizedTest @EnumSource(Case.class)
    void reads(Case test) {
        regions.prefetch(region, course);
        loaded = test == Case.TOWER;
        when(chunks.hasChunk(1, -1)).thenReturn(loaded || test == Case.PENDING);
        if (test == Case.NOT_SKIPPING) when(player.onGround()).thenReturn(true);
        var world = test == Case.OTHER_LEVEL ? world() : level;
        var target = test == Case.ABOVE ? pos.above(8) : test == Case.DISTANT ? pos.offset(9, 0, 0) : pos;
        Runnable check = () -> {
            boolean skip = test == Case.NO_TICKET || test == Case.PENDING || test == Case.ABOVE;
            BlockState expected = !skip ? stored : (test == Case.ABOVE ? Blocks.VOID_AIR : Blocks.AIR).defaultBlockState();
            assertSame(expected, movementBlock(world, target));
            assertSame(expected, PlayerFlight.frictionBlock(world, target, player));
            assertSame(expected.getFluidState(), PlayerFlight.collisionFluid(world, target, player));
            if (test == Case.TOWER) assertSame(stored, movementBlock(world, pos.west()));
            int count = skip || test == Case.TOWER ? 0 : 1;
            assertEquals(count, tickets);
            assertEquals(count, waits);
            if (skip) {
                verify(world, never()).getBlockState(target);
                verify(world, never()).getFluidState(target);
                verify(chunks, never()).getChunk(anyInt(), anyInt(), any(), anyBoolean());
            }
        };
        if (test == Case.WORKER) CompletableFuture.runAsync(check).join();
        else check.run();
    }

    @Test void openRegionUsesItsLocationTableBeforePadding() throws IOException {
        Path file = region.resolve("r.0.-1.mca");
        var info = new RegionStorageInfo("flight", Level.OVERWORLD, "chunk");
        try (var open = new RegionFile(info, file, region, false)) {
            var blank = new FlightRegions();
            blank.prefetch(region, course);
            assertEquals(FlightRegions.Status.EMPTY, blank.status(1, -1));
            try (var out = open.getChunkDataOutputStream(new ChunkPos(1, -1))) {
                out.writeInt(42);
            }
            assertNotEquals(0, Files.size(file) % 4096);
            regions.prefetch(region, course);
            assertEquals(FlightRegions.Status.UNCONFIRMED, regions.status(1, -1));
            assertEquals(FlightRegions.Status.EMPTY, regions.status(2, -1));
            assertEquals(FlightRegions.Status.EMPTY, regions.status(32, -1));
        }
    }

    private void persisted() throws IOException {
        ByteBuffer data = ByteBuffer.allocate(12288);
        data.putInt(4 * (31 * 32 + 1), 0x201);
        Files.write(region.resolve("r.0.-1.mca"), data.array());
        regions.prefetch(region, course);
        assertEquals(0, tickets);
    }

    // Mockito inserts interceptors and dispatches each real Level method twice on the stack.
    // Keep the actual MC call chain, including the caller above the public getter.
    private void coldStorage(StackWalker.StackFrame... context) {
        var access = mock(RegistryAccess.class);
        @SuppressWarnings("unchecked") Registry<Biome> biomes = mock(Registry.class);
        when(level.registryAccess()).thenReturn(access);
        when(access.registryOrThrow(Registries.BIOME)).thenReturn(biomes);
        when(level.getHeight()).thenReturn(568);
        when(level.getSectionsCount()).thenReturn(36);
        // The unmodified test world has no RoadWeaver host, even with the optional mod on the classpath.
        var outer = context.length == 0 ? List.of(frame(EventHooks.class, "fireServerTickPre")) : List.of(context);
        reads = mockStatic(FlightReads.class, call -> {
            String method = call.getMethod().getName();
            if (method.equals("previewing")) return false;
            if (!(method.equals("caller") || method.equals("biomeCaller"))
                    || call.getArguments().length > 0 && !(call.getArgument(0) instanceof Boolean)) return call.callRealMethod();
            return StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE).walk(frames -> {
                    var chain = new ArrayList<StackWalker.StackFrame>();
                    frames.dropWhile(f -> f.getDeclaringClass() != ServerChunkCache.class).forEach(f -> {
                        var type = f.getDeclaringClass();
                        if (context.length != 0 && type == PlayerFlightReadTest.class) return;
                        if (type != ServerChunkCache.class && type != Level.class && type != LevelReader.class
                                && type != BlockGetter.class && type != StructureTemplate.class
                                && !type.getPackageName().equals("java.util.stream")
                                && type != PlayerFlightReadTest.class) return;
                        if (!chain.isEmpty() && chain.getLast().getDeclaringClass() == type
                                && chain.getLast().getMethodName().equals(f.getMethodName())
                                && chain.getLast().getDescriptor().equals(f.getDescriptor())) return;
                        chain.add(f);
                    });
                    if (method.equals("biomeCaller"))
                        return FlightReads.biomeCaller(chain.stream().dropWhile(f -> f.getDeclaringClass() == ServerChunkCache.class)
                                .iterator(), call.getArgument(0));
                    chain.addAll(outer);
                    if (call.getArguments().length == 0) return FlightReads.caller(chain.iterator());
                    return FlightReads.caller(chain.iterator(), call.getArgument(0));
                });
        });
    }

    @Test void pendingBiomesUseTheGeneratorOnlyUntilTheFirstVisit() throws Exception {
        coldStorage();
        regions.prefetch(region, course);
        var generated = Holder.direct(mock(Biome.class));
        var saved = Holder.direct(mock(Biome.class));
        var generator = mock(ChunkGenerator.class);
        var source = new FixedBiomeSource(generated);
        var state = mock(RandomState.class);
        when(chunks.getGenerator()).thenReturn(generator);
        when(chunks.randomState()).thenReturn(state);
        when(generator.getBiomeSource()).thenReturn(source);
        when(chunks.hasChunk(1, -1)).thenReturn(true);
        var mixin = Class.forName("dev.xantha.vss.mixin.minecraft.PlayerFlightWaitMixin");
        var receiver = mock(mixin, CALLS_REAL_METHODS);
        var field = mixin.getDeclaredField("level");
        field.setAccessible(true);
        field.set(receiver, level);
        var read = mixin.getDeclaredMethod("vss$flightRead", int.class, int.class, ChunkStatus.class, boolean.class,
                org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable.class);
        read.setAccessible(true);
        when(chunks.getChunk(1, -1, ChunkStatus.BIOMES, false)).thenAnswer(call -> {
            var result = new org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable<LevelChunk>("getChunk", true);
            read.invoke(receiver, 1, -1, ChunkStatus.BIOMES, false, result);
            if (result.isCancelled()) return result.getReturnValue();
            waits++;
            return chunk;
        });
        when(chunk.getNoiseBiome(4, 140, -1)).thenReturn(saved);
        doCallRealMethod().when(level).getNoiseBiome(4, 140, -1);
        doCallRealMethod().when(level).getUncachedNoiseBiome(4, 140, -1);
        assertSame(generated, level.getNoiseBiome(4, 140, -1));
        assertEquals(0, waits);
        assertSame(chunk, level.getChunk(1, -1, ChunkStatus.BIOMES, false));
        assertEquals(1, waits);
        regions.visit(ChunkPos.asLong(1, -1));
        assertSame(saved, level.getNoiseBiome(4, 140, -1));
        assertEquals(2, waits);
        verify(level).getUncachedNoiseBiome(4, 140, -1);
    }

    @Test void aboveWorldFlightWarmsHeadersBeforeTheFirstColdRead() throws Exception {
        PlayerFlight.forget(id);
        when(server.getWorldPath(LevelResource.ROOT)).thenReturn(region);
        when(player.getY()).thenReturn(1300.0);
        when(player.getBoundingBox()).thenReturn(new AABB(16, 1300, -1, 17, 1302, 0));
        coldStorage(frame(LivingEntity.class, "localvar$bbja000$winteroverhaul$changeFriction"),
                frame(ServerPlayer.class, "doTick"));
        var headers = spy(regions);
        var cache = spy(headers.cache());
        doReturn(cache).when(headers).cache();
        var ready = new java.util.concurrent.CountDownLatch(1);
        doAnswer(call -> {
            call.callRealMethod();
            ready.countDown();
            return null;
        }).when(cache).prefetch(any(), any());
        when(((FlightRegions.Owner) level).vss$flightRegions()).thenReturn(headers);
        try (var policy = mockStatic(PlayerFlight.class, CALLS_REAL_METHODS)) {
            policy.when(() -> PlayerFlight.allowsFlight(level, player)).thenReturn(true);
            for (int i = 1; i <= 9; i++) {
                when(server.getTickCount()).thenReturn(i);
                when(player.getX()).thenReturn(8.0 * i - 56);
                PlayerFlight.moved(player);
                PlayerFlight.tick(server, registry);
                if (i == 5) {
                    assertTrue(ready.await(3, java.util.concurrent.TimeUnit.SECONDS));
                    assertFalse(PlayerFlight.skipping(player));
                    assertEquals(FlightRegions.Status.EMPTY, headers.status(1, -1), "header during warmup");
                }
            }
            assertTrue(PlayerFlight.skipping(player));
            // Reproduce Lithium's chunk lookup before its height check with the real Level getter.
            BlockPos high = pos.atY(1300);
            when(level.isOutsideBuildHeight(high)).thenReturn(false);
            assertTrue(level.getBlockState(high).isAir());
            assertEquals(0, waits);
            assertEquals(0, tickets);
            verify(chunks, never()).getGenerator();
        }
    }

    @Test void streamForwardsOnlyAReadAndStillChecksTheEntireStack() {
        var read = frame(Level.class, "getBlockState");
        var stream = frame(java.util.stream.Stream.class, "noneMatch");
        var states = frame(BlockGetter.class, "lambda$getBlockStates$0");
        var loaded = frame(LevelReader.class, "getBlockStatesIfLoaded");
        var move = frame(net.minecraft.world.entity.Entity.class, "move");
        var tick = frame(ServerPlayer.class, "doTick");
        assertSame(move, FlightReads.caller(List.of(read, stream, states, loaded, move, tick).iterator()));
        assertNull(FlightReads.caller(List.of(read, stream, states, loaded, move, tick,
                frame(PlaceCommand.class, "placeFeature")).iterator()));
        assertNull(FlightReads.caller(List.of(read, stream, frame(BlockGetter.class, "lambda$clip$1"), move, tick).iterator()));
        assertNull(FlightReads.caller(List.of(read, stream).iterator()));
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void queuedLookaheadLeavesRoomForRegionHeaders(boolean urgentFirst) throws Exception {
        when(server.getWorldPath(LevelResource.ROOT)).thenReturn(region);
        var busy = new java.util.concurrent.CountDownLatch(2);
        var release = new java.util.concurrent.Semaphore(0);
        var workers = FlightSamples.submit(FlightSamples.Priority.FAR, 2, i -> {
            busy.countDown();
            try { release.acquire(); }
            catch (InterruptedException ex) { throw new AssertionError(ex); }
        });
        try {
            assertTrue(busy.await(3, java.util.concurrent.TimeUnit.SECONDS));
            var waiting = new ArrayList<CompletableFuture<Void>>();
            for (int i = 0; i < 4; i++) {
                var priority = urgentFirst && i % 2 == 0 ? FlightSamples.Priority.TURN : FlightSamples.Priority.FAR;
                waiting.add(FlightSamples.submit(priority, 1, n -> {}));
            }
            assertNull(FlightSamples.submit(FlightSamples.Priority.TURN, 1, n -> {}));
            if (urgentFirst) {
                FlightPolicy.Height height = (x, z) -> 80;
                try (var terrain = mockStatic(FlightTerrain.class, call ->
                        call.getMethod().getName().equals("sampler") ? height : call.callRealMethod())) {
                    long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(10);
                    var turn = FlightTerrain.predict(level, course, true, deadline);
                    assertNotNull(turn);
                    FlightTerrain.prefetch(level, course);
                    assertNull(FlightSamples.submit(FlightSamples.Priority.NEAR, 1, n -> {}));
                    waiting.add(FlightSamples.submit(FlightSamples.Priority.URGENT, 1, n -> {}));
                    assertNull(FlightSamples.submit(FlightSamples.Priority.URGENT, 1, n -> {}));
                    assertThrows(java.util.concurrent.TimeoutException.class,
                            () -> turn.get(deadline - System.nanoTime(), java.util.concurrent.TimeUnit.NANOSECONDS));
                    assertTrue(turn.cancel(false)); // Same cancellation as discardPending after a timeout.
                    var replacement = FlightSamples.submit(FlightSamples.Priority.URGENT, 1, n -> {});
                    assertNotNull(replacement);
                    waiting.add(replacement);
                }
            } else FlightTerrain.prefetch(level, course);
            release.release();
            CompletableFuture.allOf(waiting.toArray(CompletableFuture[]::new)).get(3, java.util.concurrent.TimeUnit.SECONDS);
            assertEquals(FlightRegions.Status.EMPTY, regions.status(1, -1));
        } finally {
            release.release(2);
            workers.get(3, java.util.concurrent.TimeUnit.SECONDS);
        }
    }

    @Test void placementAndTeleportPredicatesDoNotBorrowTheOuterTick() {
        for (String name : List.of("isEmptyBlock", "isWaterAt", "containsAnyLiquid")) {
            var entry = frame(Level.class, name.equals("isWaterAt") ? "getFluidState" : "getBlockState");
            assertNull(FlightReads.caller(List.of(entry, frame(LevelReader.class, name),
                    frame(PlayerFlightReadTest.class, "execute"), frame(ServerPlayer.class, "doTick")).iterator()), name);
        }
    }

    @Test void removeWaterloggedSlabKeepsWater() throws IOException {
        coldStorage();
        persisted();
        assertTrue(level.removeBlock(pos, false));
        assertTrue(stored.is(Blocks.WATER));
        assertEquals(1, waits);
    }

    @Test void destroyUnloadedSavedBlock() throws IOException {
        coldStorage();
        stored = Blocks.STONE.defaultBlockState();
        persisted();
        assertTrue(level.destroyBlock(pos, false, null, 512));
        assertTrue(stored.isAir());
        assertEquals(1, waits);
    }

    @Test void placeOnlyInAirCannotReplaceSavedBlock() throws IOException {
        coldStorage();
        persisted();
        if (level.getBlockState(pos).isAir()) level.setBlock(pos, Blocks.DIRT.defaultBlockState(), 3);
        assertTrue(stored.is(Blocks.OAK_SLAB));
        assertEquals(1, waits);
    }

    private void blockEntityReads(StackWalker.StackFrame... context) throws ReflectiveOperationException {
        coldStorage(context);
        var thread = Level.class.getDeclaredField("thread");
        thread.setAccessible(true);
        thread.set(level, Thread.currentThread());
        doCallRealMethod().when(level).getBlockEntity(pos);
    }

    private void assertRealBlockEntityRead() {
        var air = regions.air(level);
        var chest = mock(ChestBlockEntity.class);
        when(chunk.getBlockEntity(pos, LevelChunk.EntityCreationType.IMMEDIATE)).thenReturn(chest);
        assertSame(chest, level.getBlockEntity(pos));
        assertEquals(1, waits);
        assertSame(chunk, level.getChunkAt(pos));
        assertTrue(air.getBlockEntitiesPos().isEmpty());
        verify(level, never()).addFreshBlockEntities(any());
    }

    @Test void showerCoreGetsTheRealBlockEntityAtPlayerTick() throws Exception {
        blockEntityReads(frame(getClass(), "bathAt"), frame(getClass(), "tick"), frame(EventHooks.class, "firePlayerTickPost"));
        regions.prefetch(region, course);
        assertRealBlockEntityRead();
    }

    @Test void worldRotationGetsTheRealBlockEntityAtServerTick() throws Exception {
        blockEntityReads(frame(getClass(), "tick"), frame(EventHooks.class, "fireServerTickPost"));
        regions.prefetch(region, course);
        when(chunks.hasChunk(1, -1)).thenReturn(true);
        assertRealBlockEntityRead();
    }

    // Use the real lazy BlockGetter mapping and JDK terminal operation, substituting only the outer consumer.
    private Stream<BlockState> flightStream(StackWalker.StackFrame... context) {
        coldStorage(context);
        regions.prefetch(region, course);
        stored = Blocks.LAVA.defaultBlockState();
        doCallRealMethod().when(level).getBlockStates(any(AABB.class));
        return level.getBlockStates(new AABB(pos).deflate(0.1));
    }

    @Test void entityMoveStreamReadsAirWithoutLoading() {
        var blocks = flightStream(frame(Entity.class, "move"), frame(ServerGamePacketListenerImpl.class, "handleMovePlayer"));
        assertTrue(blocks.noneMatch(state -> state.is(Blocks.LAVA)));
        verify(level).getBlockState(pos);
        assertEquals(0, waits);
    }

    @Test void oasisSurfacingFindsLavaAtLevelTick() {
        var blocks = flightStream(frame(getClass(), "burns"), frame(getClass(), "bringUp"),
                frame(getClass(), "tick"), frame(EventHooks.class, "fireLevelTickPost"));
        boolean burns = blocks.anyMatch(state -> state.is(Blocks.LAVA));
        assertAll(() -> assertTrue(burns), () -> assertEquals(1, waits));
    }

    @Test void modStreamFindsLavaEvenAtPlayerTick() {
        var blocks = flightStream(frame(getClass(), "read"), frame(EventHooks.class, "firePlayerTickPost"));
        boolean found = blocks.anyMatch(state -> state.is(Blocks.LAVA));
        assertAll(() -> assertTrue(found), () -> assertEquals(1, waits));
    }

    @Test void savedChestIsReadFromTheRealChunk() throws Exception {
        blockEntityReads(frame(getClass(), "read"), frame(ServerPlayer.class, "doTick"));
        persisted();
        assertRealBlockEntityRead();
    }

    @Test void setSavedBlockDirectlyUsesStorage() throws IOException {
        coldStorage();
        persisted();
        assertTrue(level.setBlock(pos, Blocks.DIRT.defaultBlockState(), 3));
        assertTrue(stored.is(Blocks.DIRT));
        assertEquals(1, waits);
    }

    @Test void coldReadCannotSupplyTheNextWriterOrHideItsUpdate() {
        coldStorage();
        regions.prefetch(region, course);
        assertTrue(level.getBlockState(pos).isAir());
        assertTrue(level.getFluidState(pos).isEmpty());
        assertEquals(0, waits);
        assertFalse(loaded);
        var air = regions.air(level);
        assertTrue(air.getSections().length > 0);
        for (var section : air.getSections()) assertTrue(section.hasOnlyAir());
        assertTrue(level.setBlock(pos, Blocks.DIRT.defaultBlockState(), 3));
        assertSame(chunk, level.getChunkAt(pos));
        assertTrue(level.getBlockState(pos).is(Blocks.DIRT));
        assertTrue(air.getBlockState(pos).isAir());
        assertEquals(1, waits);
    }

    @Test void activeRoadPreviewGetsTheRealChunk() {
        coldStorage();
        regions.prefetch(region, course);
        reads.when(() -> FlightReads.previewing(level, 1, -1)).thenReturn(true);
        assertSame(stored, level.getBlockState(pos));
        assertEquals(1, waits);
    }

    @Test void directGetChunkAfterAirIsRealEvenBeforeAnyWrite() {
        coldStorage();
        regions.prefetch(region, course);
        assertTrue(level.getBlockState(pos).isAir());
        assertEquals(0, waits);
        assertSame(chunk, level.getChunk(1, -1));
        assertEquals(1, waits);
    }

    @Test void vanillaRemoveMustReadFluidEvenOnAnUntouchedChunk() {
        coldStorage();
        regions.prefetch(region, course);
        assertTrue(level.removeBlock(pos, false));
        assertTrue(stored.is(Blocks.WATER));
    }

    @Test void structurePlacesDrySlabInWaterWithoutLosingTheSource() {
        var source = mock(Level.class);
        var dry = Blocks.OAK_SLAB.defaultBlockState().setValue(BlockStateProperties.WATERLOGGED, false);
        when(source.getBlockState(any())).thenReturn(dry);
        var template = new StructureTemplate();
        template.fillFromWorld(source, BlockPos.ZERO, new BlockPos(1, 1, 1), false, null);
        stored = Blocks.WATER.defaultBlockState();
        coldStorage();
        regions.prefetch(region, course);
        assertTrue(template.placeInWorld(level, pos, pos, new StructurePlaceSettings().setKnownShape(true)
                .setIgnoreEntities(true), RandomSource.create(1L), 3));
        assertEquals(1, waits);
        assertTrue(stored.is(Blocks.OAK_SLAB));
        assertTrue(stored.getValue(BlockStateProperties.WATERLOGGED));
        assertTrue(stored.getFluidState().isSource());
    }

    @Test void thirdPartyFeatureUnderPlaceCommandReadsStoneEvenInsideTick() {
        coldStorage(frame(getClass(), "place"), frame(PlaceCommand.class, "placeFeature"), frame(ServerPlayer.class, "doTick"));
        regions.prefetch(region, course);
        stored = Blocks.STONE.defaultBlockState();
        if (level.getBlockState(pos).isAir()) level.setBlock(pos, Blocks.ICE.defaultBlockState(), 3);
        assertTrue(stored.is(Blocks.STONE));
        assertEquals(1, waits);
    }

    @Test void modPacketCannotBorrowOuterMovement() {
        coldStorage(frame(getClass(), "read"), frame(ServerPlayer.class, "tick"), frame(NetworkRegistry.class, "handleModdedPayload"));
        regions.prefetch(region, course);
        assertSame(stored, level.getBlockState(pos));
        assertEquals(1, waits);
    }

    @Test void witherRoseAndWrappedWritesDoNotBorrowMovement() {
        var tick = frame(ServerPlayer.class, "tick");
        var read = frame(Level.class, "getBlockState");
        assertNull(FlightReads.caller(List.of(read, frame(getClass(), "read"),
                frame(Level.class, "setBlock$mixinextras$wrapped$123"), tick).iterator()));
        coldStorage(frame(LivingEntity.class, "createWitherRose"), tick);
        regions.prefetch(region, course);
        assertSame(stored, level.getBlockState(pos));
        assertEquals(1, waits);
    }

    @Test void mergedMovementReadKeepsAir() {
        coldStorage(frame(LivingEntity.class, "localvar$bbja000$winteroverhaul$changeFriction"),
                frame(ServerGamePacketListenerImpl.class, "handleMovePlayer"));
        regions.prefetch(region, course);
        assertTrue(level.getBlockState(pos).isAir());
        assertEquals(0, waits);
    }

    @Test void entityTickAuthorizesOnlyThePlayerChunkAndNeverAWritingStack() {
        var reader = frame(getClass(), "read");
        var event = frame(EventHooks.class, "fireEntityTickPre$mixinlite$scope$0");
        coldStorage(reader, event);
        regions.prefetch(region, course);
        assertTrue(level.getBlockState(pos.offset(-8, 0, 0)).isAir());
        assertEquals(0, waits);
        assertSame(stored, level.getBlockState(pos));
        assertEquals(1, waits);
        assertNull(FlightReads.caller(List.of(frame(Level.class, "getBlockState"), reader, event,
                frame(Level.class, "setBlock")).iterator(), true));
    }

    @Test void thirdPartyReadRequiresTickOrMovement() {
        var feet = frame(getClass(), "outputs");
        assertNull(FlightReads.caller(List.of(frame(Level.class, "getBlockState"), feet).iterator()));
        coldStorage(feet, frame(EventHooks.class, "fireServerTickPre$mixinlite$scope$0"));
        regions.prefetch(region, course);
        assertTrue(level.getBlockState(pos).isAir());
        assertEquals(0, waits);
    }

    @Test void unknownWrapperAndRayCannotBorrowTheRead() {
        var frames = new ArrayList<StackWalker.StackFrame>();
        frames.add(frame(ServerChunkCache.class, "getChunk"));
        frames.add(frame(Level.class, "getChunk"));
        frames.add(frame(Level.class, "getBlockState$mixinextras$wrapped$289"));
        frames.add(frame(Level.class, "mixinextras$bridge$getBlockState$mixinextras$wrapped$289$290"));
        frames.add(frame(Level.class, "wrapMethod$bgl000$confluence$wrap"));
        frames.add(frame(Level.class, "getBlockState"));
        var caller = frame(PlayerFlightReadTest.class, "read");
        frames.add(caller);
        frames.add(frame(ServerPlayer.class, "doTick"));
        assertSame(caller, FlightReads.caller(frames.iterator()));
        frames.add(2, frame(Level.class, "unknownWrapper"));
        assertNull(FlightReads.caller(frames.iterator()));
        frames.remove(2);
        frames.set(frames.size()-2, frame(net.minecraft.world.level.BlockGetter.class, "lambda$clip$0"));
        assertNull(FlightReads.caller(frames.iterator()));
    }

    enum Landing { FALL, SIX, FULL, BRAKE, CRUISE_BURST, DESCENT_BURST, NO_STALL }

    @Test void landingDamageMatchesVanilla() throws Exception { descentBeforeCollision(Landing.FALL); }
    @Test void excessiveDropWaitsBeforeCollision() throws Exception { descentBeforeCollision(Landing.SIX); }
    @Test void completedChunkStopsDescent() throws Exception { descentBeforeCollision(Landing.FULL); }
    @Test void brakingOnlyHoldsUntilFull() throws Exception { descentBeforeCollision(Landing.BRAKE); }
    @Test void delayedCruiseKeepsSkipping() throws Exception { descentBeforeCollision(Landing.CRUISE_BURST); }
    @Test void delayedDescentStopsAtClearanceLimit() throws Exception { descentBeforeCollision(Landing.DESCENT_BURST); }
    @Test void twoDropsWithoutAStallMustWait() throws Exception { descentBeforeCollision(Landing.NO_STALL); }

    private void descentBeforeCollision(Landing test) throws Exception {
        PlayerFlight.forget(id);
        coldStorage(frame(ServerPlayer.class, "doCheckFallDamage"), frame(ServerGamePacketListenerImpl.class, "handleMovePlayer"));
        regions.prefetch(region, course);
        var pos = new Vec3[]{new Vec3(8, 560, -8)};
        var floor = new int[]{339};
        var entry = Class.forName("dev.xantha.vss.mixin.minecraft.PlayerFlightPacketMixin");
        var receiver = mock(entry, CALLS_REAL_METHODS);
        var wrapper = java.util.Arrays.stream(entry.getDeclaredMethods())
                .filter(m -> m.getName().equals("vss$beforeCollision")).findFirst().orElse(null);
        if (wrapper != null) wrapper.setAccessible(true);
        var packet = mock(ServerboundMovePlayerPacket.class);
        when(packet.hasPosition()).thenReturn(true);
        var collisions = Class.forName("dev.xantha.vss.mixin.minecraft.PlayerFlightCollisionMixin");
        var visitor = mock(collisions, CALLS_REAL_METHODS);
        var flyer = collisions.getDeclaredField("vss$flyer");
        flyer.setAccessible(true);
        flyer.set(visitor, player);
        var read = collisions.getDeclaredMethod("vss$flightChunk", CollisionGetter.class, int.class, int.class, Operation.class);
        read.setAccessible(true);
        Operation<BlockGetter> storage = args -> {
            if (!loaded) {
                waits++;
                loaded = true;
            }
            return chunk;
        };
        when(level.getChunkForCollisions(anyInt(), anyInt())).thenAnswer(call ->
                read.invoke(visitor, level, call.getArgument(0), call.getArgument(1), storage));
        when(level.getWorldBorder()).thenReturn(mock(net.minecraft.world.level.border.WorldBorder.class));
        doCallRealMethod().when(level).getBlockCollisions(eq(player), any());
        when(chunks.hasChunk(anyInt(), anyInt())).thenReturn(true);
        when(chunk.getBlockState(any())).thenAnswer(call -> call.<BlockPos>getArgument(0).getY() < floor[0]
                ? Blocks.STONE.defaultBlockState() : Blocks.AIR.defaultBlockState());
        when(player.getX()).thenAnswer(a -> pos[0].x);
        when(player.getY()).thenAnswer(a -> pos[0].y);
        when(player.getZ()).thenAnswer(a -> pos[0].z);
        when(player.getBoundingBox()).thenAnswer(a -> new AABB(pos[0].x - .3, pos[0].y, -8.3, pos[0].x + .3, pos[0].y + 1.8, -7.7));
        when(player.blockPosition()).thenAnswer(a -> BlockPos.containing(pos[0]));
        when(player.getOnPosLegacy()).thenAnswer(a -> BlockPos.containing(pos[0].x, pos[0].y - 0.2, pos[0].z));
        when(player.isFallFlying()).thenReturn(test == Landing.CRUISE_BURST);
        when(player.getAbilities()).thenReturn(new net.minecraft.world.entity.player.Abilities());
        try (var policy = mockStatic(PlayerFlight.class, CALLS_REAL_METHODS);
             var terrain = mockStatic(FlightTerrain.class)) {
            policy.when(() -> PlayerFlight.allowsFlight(level, player)).thenReturn(true);
            long[] delay = {0};
            policy.when(PlayerFlight::nanoTime).thenAnswer(a -> server.getTickCount() * 50_000_000L + delay[0]);
            terrain.when(() -> FlightTerrain.clearLoaded(eq(level), any(), any())).thenReturn(true);
            terrain.when(() -> FlightTerrain.predict(eq(level), any())).thenAnswer(a -> {
                FlightPolicy.Course start = a.getArgument(1);
                var line = new FlightPath(start);
                int[] tops = new int[line.points(FlightPath.LENGTH).length];
                java.util.Arrays.fill(tops, floor[0]);
                line.append(tops);
                return CompletableFuture.completedFuture(line.view(start));
            });
            for (int i = 1; i <= 19; i++) {
                when(server.getTickCount()).thenReturn(i);
                pos[0] = new Vec3(8 * (i - 18), 560, -8);
                PlayerFlight.tick(server, registry);
            }
            assertTrue(PlayerFlight.skipping(player));
            clearInvocations(chunks);
            class Movement {
                boolean grounded;
                void packet(Vec3 delta) throws Exception {
                    Operation<Void> move = args -> {
                        assertSame(delta, args[2]);
                        Vec3 actual = Entity.collideBoundingBox(player, delta, player.getBoundingBox(), level, List.of());
                        grounded = actual.y > delta.y;
                        pos[0] = pos[0].add(actual);
                        when(player.onGround()).thenReturn(grounded);
                        return null;
                    };
                    // Without a packet wrapper (the previous release), vanilla moves first.
                    if (wrapper == null) move.call(player, MoverType.PLAYER, delta);
                    else wrapper.invoke(receiver, player, MoverType.PLAYER, delta, move, packet);
                    PlayerFlight.moved(player);
                }
            }
            var step = new Movement();
            when(server.getTickCount()).thenReturn(20);
            if (test == Landing.CRUISE_BURST) {
                delay[0] = 1_250_000_000L; // One regular tick plus 25 missed ticks.
                for (int i = 0; i < 26; i++) {
                    step.packet(new Vec3(8, -0.2, 0));
                    assertTrue(PlayerFlight.skipping(player), "packet " + (i + 1));
                }
                PlayerFlight.tick(server, registry);
                assertTrue(PlayerFlight.skipping(player));
                assertEquals(0, waits);
                return;
            }
            if (test == Landing.DESCENT_BURST || test == Landing.NO_STALL) {
                Vec3 drop = new Vec3(0, -3, 0);
                step.packet(drop);
                assertTrue(PlayerFlight.ridge(player));
                assertEquals(0, waits);
                if (test == Landing.DESCENT_BURST) {
                    PlayerFlight.tick(server, registry);
                    delay[0] = 1_250_000_000L;
                    when(server.getTickCount()).thenReturn(21);
                    for (int i = 0; i < 26; i++) {
                        step.packet(drop);
                        assertTrue(PlayerFlight.ridge(player), "packet " + (i + 1));
                    }
                    for (int tick = 22; tick <= 27; tick++) {
                        PlayerFlight.tick(server, registry);
                        when(server.getTickCount()).thenReturn(tick);
                        step.packet(drop);
                    }
                    PlayerFlight.tick(server, registry);
                    assertEquals(122, pos[0].y - floor[0]);
                    assertTrue(PlayerFlight.ridge(player));
                    assertEquals(0, waits);
                    when(server.getTickCount()).thenReturn(28);
                }
                step.packet(drop);
                assertFalse(PlayerFlight.ridge(player));
                assertEquals(1, waits);
                return;
            }
            if (test == Landing.SIX) {
                step.packet(new Vec3(0, -6, 0));
                assertEquals(1, waits);
                assertFalse(PlayerFlight.ridge(player));
                return;
            }
            if (test == Landing.BRAKE) {
                step.packet(new Vec3(3, 0, 0));
                assertTrue(PlayerFlight.ridge(player));
                step.packet(Vec3.ZERO);
                assertTrue(PlayerFlight.ridge(player));
                assertEquals(0, waits);
                loaded = true;
                PlayerFlight.tick(server, registry);
                assertFalse(PlayerFlight.ridge(player));
                return;
            }
            if (test == Landing.FULL) {
                step.packet(new Vec3(0, -3, 0));
                assertTrue(PlayerFlight.ridge(player));
                loaded = true;
                floor[0] = 556;
                step.packet(new Vec3(0, -2, 0));
                assertTrue(step.grounded);
                assertEquals(556, pos[0].y);
                assertFalse(PlayerFlight.ridge(player));
                assertEquals(0, waits);
                return;
            }
            var damage = fallDamage(pos);
            for (int i = 1; i <= 74; i++) {
                when(server.getTickCount()).thenReturn(19 + i);
                double y = pos[0].y;
                step.packet(new Vec3(0, -3, 0));
                if (i == 1) {
                    verify(chunks).move(player);
                    verify(chunks).addRegionTicket(any(), eq(new ChunkPos(0, -1)), eq(0), eq(id));
                }
                assertEquals(i <= 33, PlayerFlight.ridge(player));
                assertFalse(PlayerFlight.skipping(player));
                assertEquals(i <= 33 ? 0 : 1, waits);
                player.doCheckFallDamage(0, pos[0].y - y, 0, step.grounded);
                PlayerFlight.tick(server, registry);
            }
            assertTrue(step.grounded);
            assertEquals(339, pos[0].y);
            assertTrue(damage[0] > 0);
            int landed = damage[0];
            // Repeat the same vanilla fall over the already loaded floor with no flight window.
            PlayerFlight.forget(id);
            damage[0] = 0;
            pos[0] = new Vec3(8, 560, -8);
            for (int i = 1; i <= 74; i++) {
                double y = pos[0].y;
                step.packet(new Vec3(0, -3, 0));
                player.doCheckFallDamage(0, pos[0].y - y, 0, step.grounded);
            }
            assertEquals(landed, damage[0]);
        }
    }

    private int[] fallDamage(Vec3[] pos) throws Exception {
        int[] damage = {0};
        player.mainSupportingBlockPos = java.util.Optional.empty();
        doCallRealMethod().when(player).touchingUnloadedChunk();
        doCallRealMethod().when(level).hasChunksAt(anyInt(), anyInt(), anyInt(), anyInt());
        doCallRealMethod().when(level).hasChunk(anyInt(), anyInt());
        doCallRealMethod().when(player).doCheckFallDamage(anyDouble(), anyDouble(), anyDouble(), anyBoolean());
        doCallRealMethod().when(player).resetFallDistance();
        doReturn(net.minecraft.world.entity.EntityType.PLAYER).when(player).getType();
        when(player.getAttributeValue(Attributes.SAFE_FALL_DISTANCE)).thenReturn(3.0);
        when(player.getAttributeValue(Attributes.FALL_DAMAGE_MULTIPLIER)).thenReturn(1.0);
        var sources = mock(net.minecraft.world.damagesource.DamageSources.class);
        when(player.damageSources()).thenReturn(sources);
        when(level.damageSources()).thenReturn(sources);
        var calculate = LivingEntity.class.getDeclaredMethod("calculateFallDamage", float.class, float.class);
        calculate.setAccessible(true);
        calculate.invoke(doCallRealMethod().when(player), anyFloat(), anyFloat());
        when(player.causeFallDamage(anyFloat(), anyFloat(), any())).thenAnswer(call -> {
            assertEquals(339, pos[0].y);
            damage[0] = (int)calculate.invoke(player, call.getArgument(0), call.getArgument(1));
            return true;
        });
        return damage;
    }

    @Test void ridgeKeepsTicketsAndOnlyBypassesProvenEmptyCollisionCells() {
        try (var policy = mockStatic(PlayerFlight.class, CALLS_REAL_METHODS);
             var terrain = mockStatic(FlightTerrain.class)) {
            policy.when(() -> PlayerFlight.allowsFlight(level, player)).thenReturn(true);
            terrain.when(() -> FlightTerrain.predict(eq(level), any())).thenAnswer(call ->
                    CompletableFuture.completedFuture(new FlightPolicy.Scan(call.getArgument(1), 507)));
            terrain.when(() -> FlightTerrain.clearLoaded(eq(level), any(), any())).thenReturn(true);
            for (int tick = 10; tick <= 14; tick++) {
                when(server.getTickCount()).thenReturn(tick);
                when(player.getX()).thenReturn(8.0 * tick - 64);
                PlayerFlight.tick(server, registry);
            }
        }
        assertFalse(PlayerFlight.skipping(player));
        assertFalse(PlayerFlight.outside(id, level));
        assertFalse(PlayerFlight.ridgeAir(player, 3, -1));
        regions.prefetch(region, course);
        assertTrue(PlayerFlight.ridgeAir(player, 3, -1));
        assertFalse(PlayerFlight.ridgeAir(player, 1, -1));
        loaded = true;
        assertFalse(PlayerFlight.ridgeAir(player, 3, -1));
        loaded = false;
        regions.visit(ChunkPos.asLong(3, -1));
        assertFalse(PlayerFlight.ridgeAir(player, 3, -1));
    }

    private static StackWalker.StackFrame frame(Class<?> type, String name) {
        var frame = mock(StackWalker.StackFrame.class);
        doReturn(type).when(frame).getDeclaringClass();
        when(frame.getClassName()).thenReturn(type.getName());
        when(frame.getMethodName()).thenReturn(name);
        return frame;
    }

    @Test void fullChunkLeavesEightDependenciesEmptyUntilPromotion() throws Exception {
        // The unit JVM does not weave Minecraft. Check the declared target, then invoke
        // the compiled callback with the same two constructor arguments as the real weave.
        var mixin = Class.forName("dev.xantha.vss.mixin.minecraft.PlayerFlightChunkMixin");
        var node = new ClassNode();
        try (var in = mixin.getResourceAsStream("PlayerFlightChunkMixin.class")) {
            new ClassReader(in).accept(node, ClassReader.SKIP_CODE);
        }
        List<Type> targets = Annotations.getValue(Annotations.getInvisible(node, Mixin.class), "value");
        assertEquals(List.of(Type.getType(LevelChunk.class)), targets);
        var receiver = mock(mixin);
        var visit = mixin.getDeclaredMethod("vss$visitChunk", CallbackInfo.class, Level.class, ChunkPos.class);
        visit.setAccessible(true);

        var access = mock(RegistryAccess.class);
        @SuppressWarnings("unchecked") Registry<Biome> biomes = mock(Registry.class);
        when(level.registryAccess()).thenReturn(access);
        when(access.registryOrThrow(Registries.BIOME)).thenReturn(biomes);
        when(level.getHeight()).thenReturn(568);
        regions.prefetch(region, course);
        var row = new ProtoChunk[9];
        for (int i = 0; i < row.length; i++)
            row[i] = new ProtoChunk(new ChunkPos(i, -1), UpgradeData.EMPTY, level, biomes, null);
        var center = new LevelChunk(level, row[0], null);
        visit.invoke(receiver, null, level, center.getPos());
        assertEquals(FlightRegions.Status.VISITED, regions.status(0, -1));
        for (int i = 1; i <= 8; i++) assertEquals(FlightRegions.Status.EMPTY, regions.status(i, -1));

        // A later proto-only disk write does not invalidate this session's empty header.
        persisted();
        assertEquals(FlightRegions.Status.EMPTY, regions.status(1, -1));
        var promoted = new LevelChunk(level, row[1], null);
        visit.invoke(receiver, null, level, promoted.getPos());
        assertEquals(FlightRegions.Status.VISITED, regions.status(1, -1));
        assertEquals(FlightRegions.Status.EMPTY, regions.status(2, -1));
    }

    @Test void generatedAndQueuedChunkStaysVisitedAcrossUnload() {
        regions.prefetch(region, course);
        stored = Blocks.AIR.defaultBlockState();
        assertTrue(movementBlock(level, pos).isAir());
        assertEquals(0, tickets);
        assertTrue(level.setBlock(pos, Blocks.STONE.defaultBlockState(), 3));
        assertSame(stored, movementBlock(level, pos));
        assertEquals(FlightRegions.Status.VISITED, regions.status(1, -1));
        loaded = false; // Disk header is still absent while the save is queued.
        regions.prefetch(region, course);
        assertTrue(movementBlock(level, pos).is(Blocks.STONE));
        assertEquals(2, waits);
    }

    @Test void onlyTheFlyerCanReadAnUntouchedCellAsEmpty() {
        regions.prefetch(region, course);
        var other = mock(ServerPlayer.class);
        when(other.level()).thenReturn(level);
        when(other.getUUID()).thenReturn(UUID.randomUUID());
        assertNull(PlayerFlight.movementAir(other, level, pos));
        assertTrue(PlayerFlight.collisionFluid(level, pos, player).isEmpty());
        assertSame(stored.getFluidState(), PlayerFlight.collisionFluid(level, pos, other));
        assertEquals(1, waits);
    }

    @Test void pendingSavedNeighbourIsReadEvenWhenTheCenterIsAir() throws IOException {
        persisted();
        when(chunks.hasChunk(1, -1)).thenReturn(true);
        assertTrue(movementBlock(level, pos.west()).isAir());
        assertEquals(0, tickets);
        assertSame(stored.getFluidState(), PlayerFlight.collisionFluid(level, pos, player));
        assertSame(stored, movementBlock(level, pos));
        assertEquals(1, waits);
    }

    @Test void unknownAndPartialHeaderCannotProveAbsence() throws IOException {
        assertEquals(FlightRegions.Status.UNCONFIRMED, regions.status(1, -1));
        Files.write(region.resolve("r.0.-1.mca"), new byte[4096]);
        regions.prefetch(region, course);
        assertEquals(FlightRegions.Status.UNCONFIRMED, regions.status(1, -1));
        assertSame(stored, movementBlock(level, pos));
    }
}
