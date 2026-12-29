package dev.xantha.vss.networking.server.hints;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import dev.xantha.vss.common.VSSConstants;
import dev.xantha.vss.networking.server.state.PlayerRequestRegistry;
import dev.xantha.vss.networking.server.state.PlayerRequestState;
import dev.xantha.vss.testutil.MinecraftTestBootstrap;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.Registries;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.players.PlayerList;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.UpgradeData;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.chunk.storage.RegionFile;
import net.minecraft.world.level.chunk.storage.RegionStorageInfo;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.material.Fluids;
import net.minecraft.world.phys.AABB;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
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
    private ServerLevel level;
    private BlockState stored = Blocks.OAK_SLAB.defaultBlockState().setValue(BlockStateProperties.WATERLOGGED, true);
    private boolean loaded;
    private int tickets, waits;
    private MockedStatic<FlightTransit> transit;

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
        when(player.isAlive()).thenReturn(true);
        when(player.isFallFlying()).thenReturn(true);
        when(player.getY()).thenReturn(560.0);
        when(player.getZ()).thenReturn(-1.0);
        when(player.getBoundingBox()).thenReturn(new AABB(8, 560, -1, 9, 562, 0));
        var registry = new PlayerRequestRegistry();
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

    @Test void removeWaterloggedSlabKeepsWater() throws IOException {
        persisted();
        assertTrue(level.removeBlock(pos, false));
        assertTrue(stored.is(Blocks.WATER));
        assertEquals(1, waits);
    }

    @Test void destroyUnloadedSavedBlock() throws IOException {
        stored = Blocks.STONE.defaultBlockState();
        persisted();
        assertTrue(level.destroyBlock(pos, false, null, 512));
        assertTrue(stored.isAir());
        assertEquals(1, waits);
    }

    @Test void placeOnlyInAirCannotReplaceSavedBlock() throws IOException {
        persisted();
        if (level.getBlockState(pos).isAir()) level.setBlock(pos, Blocks.DIRT.defaultBlockState(), 3);
        assertTrue(stored.is(Blocks.OAK_SLAB));
        assertEquals(1, waits);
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
