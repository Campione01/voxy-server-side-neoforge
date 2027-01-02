package dev.xantha.vss.networking.server.hints;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import dev.xantha.vss.common.VSSConstants;
import dev.xantha.vss.compat.transform.FlightChunkAccess;
import dev.xantha.vss.compat.transform.FlightCompatibility;
import dev.xantha.vss.networking.server.state.PlayerRequestRegistry;
import dev.xantha.vss.networking.server.state.PlayerRequestState;
import dev.xantha.vss.testutil.MinecraftTestBootstrap;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.ArrayList;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Stream;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.Registries;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.commands.PlaceCommand;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.util.RandomSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.MoverType;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructurePlaceSettings;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate;
import net.neoforged.neoforge.event.EventHooks;
import net.neoforged.neoforge.network.registration.NetworkRegistry;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.players.PlayerList;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LevelReader;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.FixedBiomeSource;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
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
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedStatic;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.VarInsnNode;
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

    private static CompoundTag record(ChunkStatus status) {
        var tag = new CompoundTag();
        tag.putInt("xPos", 1);
        tag.putInt("zPos", -1);
        tag.putInt("DataVersion", SharedConstants.getCurrentVersion().getDataVersion().getVersion());
        tag.putString("Status", BuiltInRegistries.CHUNK_STATUS.getKey(status).toString());
        tag.putByteArray("unused", new byte[128]);
        return tag;
    }

    private Path store(CompoundTag tag) throws IOException {
        Path file = region.resolve("r.0.-1.mca");
        var info = new RegionStorageInfo("flight", Level.OVERWORLD, "chunk");
        try (var open = new RegionFile(info, file, region, false);
             var out = open.getChunkDataOutputStream(new ChunkPos(1, -1))) {
            NbtIo.write(tag, out);
        }
        return file;
    }

    static Stream<ChunkStatus> partials() {
        return ChunkStatus.getStatusList().stream().filter(s -> s != ChunkStatus.FULL);
    }

    @ParameterizedTest @MethodSource("partials")
    void partialRecordYieldsOnlyUntilFirstVisit(ChunkStatus status) throws IOException {
        coldStorage();
        store(record(status));
        regions.prefetch(region, course);
        assertEquals(FlightRegions.Status.EMPTY, regions.status(1, -1));
        assertTrue(level.getBlockState(pos).isAir());
        assertEquals(0, waits);
        assertTrue(level.setBlock(pos, Blocks.STONE.defaultBlockState(), 3));
        assertEquals(FlightRegions.Status.VISITED, regions.status(1, -1));
        loaded = false;
        assertTrue(level.getBlockState(pos).is(Blocks.STONE));
        assertEquals(2, waits);
    }

    @ParameterizedTest @ValueSource(strings = {"full", "position", "old", "retrogen", "unknown", "truncated", "external"})
    void occupiedRecordNeedsEvidence(String kind) throws IOException {
        coldStorage();
        var tag = record(kind.equals("full") ? ChunkStatus.FULL : ChunkStatus.BIOMES);
        switch (kind) {
            case "position" -> tag.putInt("xPos", 2);
            case "old" -> tag.putInt("DataVersion", tag.getInt("DataVersion") - 1);
            case "retrogen" -> tag.put("below_zero_retrogen", new CompoundTag());
            case "unknown" -> tag.putString("Status", "test:other");
        }
        var file = store(tag);
        if (kind.equals("external") || kind.equals("truncated")) {
            var data = ByteBuffer.wrap(Files.readAllBytes(file));
            int offset = (data.getInt(4 * (31 * 32 + 1)) >>> 8) * 4096;
            if (kind.equals("external")) {
                data.put(offset + 4, (byte)(data.get(offset + 4) | 128));
                Files.write(file, data.array());
            } else Files.write(file, java.util.Arrays.copyOf(data.array(), offset + 4 + data.getInt(offset) - 1));
        }
        regions.prefetch(region, course);
        assertEquals(FlightRegions.Status.UNCONFIRMED, regions.status(1, -1));
        assertSame(stored, level.getBlockState(pos));
        assertEquals(1, waits);
    }

    @Test void blendedSpawnWithoutRetrogenReadsRealBlock() throws IOException {
        coldStorage();
        var tag = record(ChunkStatus.SPAWN);
        tag.put("blending_data", new CompoundTag());
        store(tag);
        regions.prefetch(region, course);
        assertEquals(FlightRegions.Status.UNCONFIRMED, regions.status(1, -1));
        assertSame(stored, level.getBlockState(pos));
        assertEquals(1, waits);
    }

    @Test void changedLocationDuringParseReadsRealBlock() throws IOException {
        coldStorage();
        var file = store(record(ChunkStatus.BIOMES));
        try (var nbt = mockStatic(NbtIo.class, CALLS_REAL_METHODS)) {
            nbt.when(() -> NbtIo.parse(any(), any(), any())).thenAnswer(call -> {
                call.callRealMethod();
                try (var channel = FileChannel.open(file, StandardOpenOption.WRITE)) {
                    channel.write(ByteBuffer.allocate(4), 4 * (31 * 32 + 1));
                }
                return null;
            });
            regions.prefetch(region, course);
            nbt.verify(() -> NbtIo.parse(any(), any(), any()));
        }
        assertEquals(FlightRegions.Status.UNCONFIRMED, regions.status(1, -1));
        assertSame(stored, level.getBlockState(pos));
        assertEquals(1, waits);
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

    // Execute the actual merged miss branch. The backing store begins at the original blocking call.
    static class Miss {
        ServerLevel level;
        ChunkHolder visible;
        LevelChunk chunk;
        int[] waits;

        Miss(ServerLevel level, ChunkHolder visible, LevelChunk chunk, int[] waits) {
            this.level = level;
            this.visible = visible;
            this.chunk = chunk;
            this.waits = waits;
        }

        ChunkHolder getVisibleChunkIfPresent(long key) {
            assertEquals(ChunkPos.asLong(1, -1), key);
            return visible;
        }

        ChunkAccess getChunk(int x, int z, ChunkStatus status, boolean load) {
            var ready = visible.getChunkIfPresentUnchecked(status);
            if (ready != null) return ready;
            waits[0]++;
            return chunk;
        }
    }

    static Stream<String> caches() {
        return System.getenv("VSS_LITHIUM_WOVEN") == null ? Stream.of("vanilla") : Stream.of("pack", "lithium");
    }

    private static ClassNode vanillaCache() throws IOException {
        var cache = new ClassNode();
        try (var bytes = ServerChunkCache.class.getResourceAsStream("ServerChunkCache.class")) {
            new ClassReader(bytes).accept(cache, ClassReader.SKIP_FRAMES | ClassReader.SKIP_DEBUG);
        }
        return cache;
    }

    @Test void missingBlockingSiteLeavesCacheUntouchedAndFlightDisabled() throws Exception {
        var cache = vanillaCache();
        var method = cache.methods.stream().filter(m -> m.name.equals("getChunk")
                && m.desc.endsWith("Z)Lnet/minecraft/world/level/chunk/ChunkAccess;")).findFirst().orElseThrow();
        for (var insn : method.instructions)
            if (insn instanceof MethodInsnNode call && call.name.equals("getChunkFutureMainThread"))
                call.name = "unknownMiss";
        var original = method.instructions.toArray();
        FlightChunkAccess.apply(cache);
        assertArrayEquals(original, method.instructions.toArray());
        assertFalse(cache.interfaces.contains(Type.getInternalName(PlayerFlight.WaitHook.class)));
        assertFalse(PlayerFlight.allowsFlight(level, player));
    }

    private void installMiss(String mode, ChunkHolder visible, int[] misses) throws Exception {
        var cache = new ClassNode();
        if (mode.equals("vanilla")) {
            cache = vanillaCache();
            FlightChunkAccess.apply(cache);
        } else {
            var file = mode.equals("pack") ? Path.of(System.getenv("VSS_PACK_CACHE"))
                    : Path.of(System.getenv("VSS_LITHIUM_WOVEN"), Type.getInternalName(ServerChunkCache.class) + ".class");
            new ClassReader(Files.readAllBytes(file)).accept(cache, ClassReader.SKIP_FRAMES | ClassReader.SKIP_DEBUG);
        }
        assertTrue(cache.interfaces.contains(Type.getInternalName(PlayerFlight.WaitHook.class)));
        var probe = new ClassNode();
        try (var bytes = Miss.class.getResourceAsStream("PlayerFlightReadTest$Miss.class")) {
            new ClassReader(bytes).accept(probe, ClassReader.SKIP_FRAMES | ClassReader.SKIP_DEBUG);
        }
        var entry = probe.methods.stream().filter(m -> m.name.equals("getChunk")).findFirst().orElseThrow();
        int sites = 0;
        for (var method : cache.methods) for (var op : method.instructions.toArray()) {
            if (!(op instanceof MethodInsnNode call) || !call.name.equals("coldRead")) continue;
            assertEquals(entry.desc, method.desc);
            var compare = op;
            while (compare.getOpcode() != Opcodes.IF_ACMPNE) compare = compare.getPrevious();
            var end = ((JumpInsnNode) compare).label;
            var start = op;
            while (start.getOpcode() != Opcodes.ILOAD || ((VarInsnNode) start).var != 4)
                start = start.getPrevious();
            var blocking = mode.equals("lithium") ? "getChunkBlocking" : "getChunkFutureMainThread";
            var next = end.getNext();
            while (!(next instanceof MethodInsnNode)) next = next.getNext();
            assertEquals(blocking, ((MethodInsnNode) next).name);
            var branch = new InsnList();
            for (var insn = start; ; ) {
                next = insn.getNext();
                if (insn instanceof FieldInsnNode f && f.owner.equals(cache.name)) f.owner = probe.name;
                if (insn instanceof MethodInsnNode m && m.owner.equals(cache.name)) m.owner = probe.name;
                method.instructions.remove(insn);
                branch.add(insn);
                if (insn == end) break;
                insn = next;
            }
            entry.instructions.insert(branch);
            sites++;
        }
        assertEquals(1, sites);
        var writer = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
        probe.accept(writer);
        var type = java.lang.invoke.MethodHandles.lookup().defineHiddenClass(writer.toByteArray(), true).lookupClass();
        var receiver = type.getDeclaredConstructors()[0].newInstance(level, visible, chunk, misses);
        var read = type.getDeclaredMethod("getChunk", int.class, int.class, ChunkStatus.class, boolean.class);
        doAnswer(call -> read.invoke(receiver, call.getArguments())).when(chunks).getChunk(eq(1), eq(-1), any(), anyBoolean());
    }

    @ParameterizedTest @MethodSource("caches")
    void pendingBiomesUseTheGeneratorOnlyUntilTheFirstVisit(String mode) throws Exception {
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
        var visible = mock(ChunkHolder.class);
        var misses = new int[1];
        installMiss(mode, visible, misses);
        assertTrue(level.getBlockState(pos).isAir());
        when(chunk.getNoiseBiome(4, 140, -1)).thenReturn(saved);
        doCallRealMethod().when(level).getNoiseBiome(4, 140, -1);
        doCallRealMethod().when(level).getUncachedNoiseBiome(4, 140, -1);
        assertSame(generated, level.getNoiseBiome(4, 140, -1));
        assertEquals(0, misses[0]);
        assertSame(chunk, level.getChunk(1, -1, ChunkStatus.BIOMES, false));
        assertEquals(1, misses[0]);
        var proto = mock(ProtoChunk.class);
        var completed = Holder.direct(mock(Biome.class));
        when(proto.getNoiseBiome(4, 140, -1)).thenReturn(completed);
        when(visible.getChunkIfPresentUnchecked(ChunkStatus.BIOMES)).thenReturn(proto);
        assertSame(completed, level.getNoiseBiome(4, 140, -1));
        assertEquals(1, misses[0]);
        when(visible.getChunkIfPresentUnchecked(ChunkStatus.BIOMES)).thenReturn(null);
        regions.visit(ChunkPos.asLong(1, -1));
        assertSame(saved, level.getNoiseBiome(4, 140, -1));
        assertSame(stored, level.getBlockState(pos));
        assertEquals(3, misses[0]);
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
        store(record(ChunkStatus.FULL));
        regions.prefetch(region, course);
        assertTrue(level.removeBlock(pos, false));
        assertTrue(stored.is(Blocks.WATER));
        assertEquals(1, waits);
    }

    @Test void destroyUnloadedSavedBlock() throws IOException {
        coldStorage();
        stored = Blocks.STONE.defaultBlockState();
        store(record(ChunkStatus.FULL));
        regions.prefetch(region, course);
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

    @Test void tickReadRequiresTheCurrentPlayerAndAnExactHeight() {
        regions.prefetch(region, course);
        var reader = frame(getClass(), "pure");
        var event = frame(EventHooks.class, "fireEntityTickPre");
        coldStorage(reader, event);
        var tick = new FlightRegions.Tick(player);
        regions.current(tick);
        assertNull(PlayerFlight.coldRead(level, 1, -1)); // No Y.
        tick.swapY(551);
        assertNull(PlayerFlight.coldRead(level, 1, -1));
        tick.swapY(569);
        assertNull(PlayerFlight.coldRead(level, 1, -1));
        var chain = List.of(frame(Level.class, "getChunk"), frame(Level.class, "getBlockState"),
                frame(Stream.class, "map"), reader, event);
        reads.when(() -> FlightReads.tickCaller(false)).thenAnswer(call ->
                FlightReads.caller(chain.iterator(), false, true));
        tick.swapY(552);
        assertNotNull(PlayerFlight.coldRead(level, 1, -1));
        tick.swapY(568);
        assertNotNull(PlayerFlight.coldRead(level, 1, -1));
        assertNull(PlayerFlight.coldRead(level, 2, -1));
        assertFalse(PlayerFlight.tickHeight(560, 552, 552, 568));
        assertFalse(PlayerFlight.tickHeight(560, 552, 553, 568));
        assertFalse(PlayerFlight.tickHeight(560, 552, FlightPolicy.UNKNOWN, 568));
        assertFalse(PlayerFlight.tickHeight(569, 567, Integer.MIN_VALUE, 568));
        var other = mock(ServerPlayer.class);
        when(other.level()).thenReturn(level);
        when(other.getUUID()).thenReturn(id);
        regions.current(new FlightRegions.Tick(other));
        regions.current().swapY(560);
        assertNull(PlayerFlight.coldRead(level, 1, -1));
        regions.current(null);
        assertSame(stored, level.getBlockState(pos));
        assertEquals(1, waits);
    }

    @Test void tickReadDoesNotSupplyAChunkToOtherAccessorsOrWriters() {
        var access = frame(Level.class, "getChunk");
        var reader = frame(getClass(), "query");
        var event = frame(EventHooks.class, "fireEntityTickPost");
        var at = frame(Level.class, "getChunkAt");
        var fluid = frame(Level.class, "getFluidState");
        var stream = frame(Stream.class, "map");
        for (String name : List.of("getBlockEntity", "getHeight", "getChunk")) {
            assertNull(FlightReads.caller(List.of(access, frame(Level.class, name), reader, event).iterator(), false, true));
        }
        assertNull(FlightReads.caller(List.of(access, at, fluid, stream, reader,
                frame(Level.class, "setBlock"), event).iterator(), false, true));
        assertNull(FlightReads.caller(List.of(access, at, fluid, stream, reader, event).iterator(), false, false));
        assertSame(reader, FlightReads.caller(List.of(access, at, fluid, stream, reader, event).iterator(), false, true));
    }

    @Test void losingTheHeightHookOnlyLeavesTheOriginalFeetRule() {
        coldStorage(frame(getClass(), "query"), frame(EventHooks.class, "fireEntityTickPre"));
        regions.prefetch(region, course);
        regions.current(new FlightRegions.Tick(player));
        assertTrue(level.getBlockState(pos.west(8)).isAir());
        assertEquals(0, waits);
        assertSame(stored, level.getBlockState(pos));
        assertEquals(1, waits);
    }

    @Test void rangeAndNestedTicksStayLocalToTheSkippingPlayer() throws Exception {
        var mixin = Class.forName("dev.xantha.vss.mixin.minecraft.PlayerFlightTickMixin");
        var target = mock(mixin, withSettings().extraInterfaces(FlightRegions.Owner.class));
        when(((FlightRegions.Owner) target).vss$flightRegions()).thenReturn(regions);
        var range = mixin.getDeclaredMethod("vss$flightRange", boolean.class, Entity.class);
        var wrap = mixin.getDeclaredMethod("vss$flightTick", Entity.class,
                com.llamalad7.mixinextras.injector.wrapoperation.Operation.class);
        range.setAccessible(true);
        wrap.setAccessible(true);
        var other = mock(ServerPlayer.class);
        when(other.getUUID()).thenReturn(UUID.randomUUID());
        assertEquals(true, range.invoke(target, false, player));
        var outer = new FlightRegions.Tick(player);
        regions.current(outer);
        for (Entity entity : List.of(other, mock(Entity.class))) {
            assertEquals(false, range.invoke(target, false, entity));
            assertEquals(true, range.invoke(target, true, entity));
            com.llamalad7.mixinextras.injector.wrapoperation.Operation<Void> body = args -> {
                assertNull(regions.current());
                assertSame(entity, args[0]);
                return null;
            };
            wrap.invoke(target, entity, body);
            assertSame(outer, regions.current());
        }
        regions.current(null);
    }

    // Exercise the actual injected try/finally with a receiver whose chunk calls can throw.
    static class HeightProbe implements FlightRegions.Owner {
        final Level level;
        HeightProbe(Level level) { this.level = level; }
        public FlightRegions vss$flightRegions() { return ((FlightRegions.Owner) level).vss$flightRegions(); }
        BlockState getBlockState(BlockPos pos) { return level.getChunk(1, -1).getBlockState(pos); }
        net.minecraft.world.level.material.FluidState getFluidState(BlockPos pos) {
            return level.getChunkAt(pos).getFluidState(pos);
        }
    }

    @Test void nestedFluidLookupRestoresTheBlockHeightEvenWhenItThrows() throws Exception {
        var node = new ClassNode();
        try (var in = HeightProbe.class.getResourceAsStream("PlayerFlightReadTest$HeightProbe.class")) {
            new ClassReader(in).accept(node, 0);
        }
        FlightCompatibility.guardReads(node);
        var writer = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
        node.accept(writer);
        var type = java.lang.invoke.MethodHandles.lookup().defineHiddenClass(writer.toByteArray(), true).lookupClass();
        var probe = type.getDeclaredConstructor(Level.class).newInstance(level);
        var tick = new FlightRegions.Tick(player);
        regions.current(tick);
        var block = type.getDeclaredMethod("getBlockState", BlockPos.class);
        var fluid = type.getDeclaredMethod("getFluidState", BlockPos.class);
        var inner = pos.below(8);
        doAnswer(call -> {
            assertEquals(552, tick.y);
            throw new IllegalStateException("nested");
        }).when(level).getChunkAt(inner);
        doAnswer(call -> {
            assertEquals(567, tick.y);
            var ex = assertThrows(java.lang.reflect.InvocationTargetException.class, () -> fluid.invoke(probe, inner));
            assertEquals("nested", ex.getCause().getMessage());
            assertEquals(567, tick.y);
            return chunk;
        }).when(level).getChunk(1, -1);
        assertSame(stored, block.invoke(probe, pos.above(7)));
        assertEquals(Integer.MIN_VALUE, tick.y);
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

    private enum Exit { BRAKE, TURN, STOP, HURT, LAND, MODE, SKIP, BLOCKED, CORRECTION, TELEPORT,
        LEVEL, LOGOUT, DEATH, SPECTATOR, TIMEOUT }

    private void position(int tick, double x) {
        when(server.getTickCount()).thenReturn(tick);
        when(player.getX()).thenReturn(x);
        PlayerFlight.moved(player);
        PlayerFlight.tick(server, registry);
    }

    private void crossPeak(MockedStatic<PlayerFlight> policy, MockedStatic<FlightTerrain> terrain, int top) {
        policy.when(() -> PlayerFlight.allowsFlight(level, player)).thenReturn(true);
        policy.when(PlayerFlight::nanoTime).thenAnswer(call -> server.getTickCount() * FlightPolicy.NANOS_PER_TICK);
        terrain.when(() -> FlightTerrain.predict(eq(level), any())).thenAnswer(call -> {
            FlightPolicy.Course start = call.getArgument(1);
            return CompletableFuture.completedFuture(new FlightPolicy.Scan(start, start.tick() == 13 ? top : 80));
        });
        terrain.when(() -> FlightTerrain.clearLoaded(eq(level), any(), any())).thenReturn(true);
        for (int i = 10; i <= 14; i++) position(i, 8.0 * i - 64);
        assertFalse(PlayerFlight.skipping(player));
        assertTrue(PlayerFlight.suppressTickets(player));
    }

    @ParameterizedTest @EnumSource(Exit.class)
    void corridorReturnsOnlyTheFlyersTickets(Exit exit) throws Exception {
        var other = mock(ServerPlayer.class);
        when(other.getUUID()).thenReturn(UUID.randomUUID());
        when(other.level()).thenReturn(level);
        var mapType = Class.forName("dev.xantha.vss.mixin.minecraft.FlightChunkMapMixin");
        var map = mock(mapType);
        var callback = org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable.class;
        var skip = mapType.getDeclaredMethod("vss$flightTickets", ServerPlayer.class, callback);
        skip.setAccessible(true);
        var ordinary = new java.util.HashSet<UUID>();
        doAnswer(call -> {
            ServerPlayer p = call.getArgument(0);
            var decision = new org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable<Boolean>("skipPlayer", true, false);
            skip.invoke(map, p, decision);
            if (decision.getReturnValue()) ordinary.remove(p.getUUID());
            else ordinary.add(p.getUUID());
            return null;
        }).when(chunks).move(any());
        chunks.move(other);
        var held = new java.util.HashSet<ChunkPos>();
        doAnswer(call -> {
            assertEquals(id, call.getArgument(3));
            held.add(call.getArgument(1));
            assertTrue(held.size() <= 32);
            return null;
        }).when(chunks).addRegionTicket(any(), any(), eq(0), any());
        doAnswer(call -> {
            assertEquals(id, call.getArgument(3));
            assertTrue(held.remove((ChunkPos)call.getArgument(1)));
            return null;
        }).when(chunks).removeRegionTicket(any(), any(), eq(0), any());
        try (var policy = mockStatic(PlayerFlight.class, CALLS_REAL_METHODS);
             var terrain = mockStatic(FlightTerrain.class)) {
            crossPeak(policy, terrain, 540);
            assertEquals(java.util.Set.of(other.getUUID()), ordinary);
            assertTrue(held.contains(new ChunkPos(3, -1)));
            switch (exit) {
                case BRAKE -> position(15, 53);
                case TURN -> { when(player.getZ()).thenReturn(3.0); position(15, 48 + 8 * Math.cos(Math.toRadians(30))); }
                case STOP -> position(55, 48);
                case HURT -> { player.hurtTime = 5; position(15, 56); }
                case LAND -> { when(player.onGround()).thenReturn(true); position(15, 56); }
                case MODE -> {
                    when(player.getAbilities()).thenReturn(new net.minecraft.world.entity.player.Abilities());
                    when(player.isFallFlying()).thenReturn(false);
                    position(15, 56);
                }
                case SKIP -> {
                    position(15, 56);
                    position(16, 64);
                    assertTrue(PlayerFlight.skipping(player));
                }
                case BLOCKED -> { player.horizontalCollision = true; position(15, 56); }
                case CORRECTION -> PlayerFlight.blocked(player);
                case TELEPORT -> PlayerFlight.teleported(player);
                case LEVEL -> { var next = world(); when(player.level()).thenReturn(next); PlayerFlight.tick(server, registry); }
                case LOGOUT -> PlayerFlight.forget(id);
                case DEATH -> { when(player.isAlive()).thenReturn(false); position(15, 56); }
                case SPECTATOR -> { when(player.isSpectator()).thenReturn(true); position(15, 56); }
                case TIMEOUT -> position(1215, 56);
            }
            assertTrue(held.isEmpty(), held.toString());
            assertEquals(exit == Exit.SKIP, PlayerFlight.suppressTickets(player));
            if (exit != Exit.LEVEL && exit != Exit.LOGOUT && exit != Exit.SKIP) assertTrue(ordinary.contains(id));
            chunks.move(other);
            assertTrue(ordinary.contains(other.getUUID()));
        }
    }

    @Test void corridorRestoresTheRingAtFortyFiveDegreesOfGradualTurn() {
        try (var policy = mockStatic(PlayerFlight.class, CALLS_REAL_METHODS);
             var terrain = mockStatic(FlightTerrain.class)) {
            crossPeak(policy, terrain, 540);
            terrain.when(() -> FlightTerrain.predict(eq(level), any())).thenAnswer(call ->
                    CompletableFuture.completedFuture(new FlightPolicy.Scan(call.getArgument(1), 540)));
            double x = player.getX(), z = player.getZ();
            for (int angle = 5; angle <= 45; angle += 5) {
                x += 8 * Math.cos(Math.toRadians(angle));
                z += 8 * Math.sin(Math.toRadians(angle));
                when(player.getZ()).thenReturn(z);
                position(14 + angle / 5, x);
                assertEquals(angle < 45, PlayerFlight.inCorridor(player));
                assertEquals(angle < 45, PlayerFlight.suppressTickets(player), "angle " + angle);
            }
        }
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void corridorFollowsFiveHundredBlocksOfMouseAndHeightJitter(boolean elytra) {
        var random = new java.util.Random(20261216L);
        flyCorridor(elytra, 65, distance -> 65 * (0.99 + 0.02 * random.nextDouble()));
    }

    @Test void corridorSurvivesGradualSlowdownFrom68To64() {
        flyCorridor(true, 68, distance -> 68 - 4 * distance / 500);
    }

    private void flyCorridor(boolean elytra, double initialSpeed, java.util.function.DoubleUnaryOperator speedAt) {
        PlayerFlight.forget(id);
        var abilities = new net.minecraft.world.entity.player.Abilities();
        abilities.flying = !elytra;
        when(player.getAbilities()).thenReturn(abilities);
        when(player.isFallFlying()).thenReturn(elytra);
        try (var policy = mockStatic(PlayerFlight.class, CALLS_REAL_METHODS);
             var terrain = mockStatic(FlightTerrain.class)) {
            policy.when(() -> PlayerFlight.allowsFlight(level, player)).thenReturn(true);
            policy.when(PlayerFlight::nanoTime).thenAnswer(call -> server.getTickCount() * FlightPolicy.NANOS_PER_TICK);
            terrain.when(() -> FlightTerrain.predict(eq(level), any())).thenAnswer(call -> {
                FlightPolicy.Course start = call.getArgument(1);
                return CompletableFuture.completedFuture(new FlightPolicy.Scan(start, start.tick() < 13 ? 80 : 540));
            });
            terrain.when(() -> FlightTerrain.clearLoaded(eq(level), any(), any())).thenReturn(true);
            double x = 0, z = player.getZ(), distance = 0;
            // Two small decreases just as the low-clearance scan arrives.
            for (int i = 1; i <= 14; i++) {
                x += (initialSpeed + Math.min(2, 14 - i) * 0.05) / 20;
                position(i, x);
            }
            assertFalse(PlayerFlight.skipping(player));
            assertTrue(PlayerFlight.suppressTickets(player));
            for (int tick = 15; distance < 500; tick++) {
                int sign = (tick & 1) == 0 ? -1 : 1;
                double speed = speedAt.applyAsDouble(distance) / 20;
                x += speed * Math.cos(Math.toRadians(sign * 0.3));
                z += speed * Math.sin(Math.toRadians(sign * 0.3));
                when(player.getY()).thenReturn(sign > 0 ? 560.2 : 560.0);
                when(player.getZ()).thenReturn(z);
                position(tick, x);
                assertFalse(PlayerFlight.skipping(player));
                assertTrue(PlayerFlight.suppressTickets(player), "tick " + tick);
                distance += speed;
            }
        }
    }

    @Test void corridorSurvivesIdleCatchUpTicksAfterStall() {
        try (var policy = mockStatic(PlayerFlight.class, CALLS_REAL_METHODS);
             var terrain = mockStatic(FlightTerrain.class)) {
            crossPeak(policy, terrain, 540);
            policy.when(PlayerFlight::nanoTime).thenReturn(3_700_000_000L);
            position(15, 56);
            for (int tick = 16; tick <= 22; tick++) {
                when(server.getTickCount()).thenReturn(tick);
                PlayerFlight.tick(server, registry);
                assertTrue(PlayerFlight.suppressTickets(player));
                assertFalse(PlayerFlight.skipping(player));
            }
        }
    }

    @Test void corridorKeepsEntityTicksWithoutAnAirReadScope() throws Exception {
        var type = Class.forName("dev.xantha.vss.mixin.minecraft.PlayerFlightTickMixin");
        var mixin = mock(type, withSettings().extraInterfaces(FlightRegions.Owner.class));
        when(((FlightRegions.Owner) mixin).vss$flightRegions()).thenReturn(regions);
        var range = type.getDeclaredMethod("vss$flightRange", boolean.class, Entity.class);
        var wrap = type.getDeclaredMethod("vss$flightTick", Entity.class,
                com.llamalad7.mixinextras.injector.wrapoperation.Operation.class);
        range.setAccessible(true);
        wrap.setAccessible(true);
        when(level.getProfiler()).thenReturn(net.minecraft.util.profiling.InactiveProfiler.INSTANCE);
        doCallRealMethod().when(level).tickNonPassenger(player);
        com.llamalad7.mixinextras.injector.wrapoperation.Operation<Void> tick = args -> {
            assertNull(regions.current());
            level.tickNonPassenger((Entity)args[0]);
            return null;
        };
        try (var policy = mockStatic(PlayerFlight.class, CALLS_REAL_METHODS);
             var terrain = mockStatic(FlightTerrain.class)) {
            crossPeak(policy, terrain, 507);
            for (int i = 14; i <= 17; i++) {
                if (i > 14) position(i, 8.0 * i - 64);
                assertTrue(PlayerFlight.ridge(player));
                if ((boolean)range.invoke(null, false, player)) wrap.invoke(mixin, player, tick);
                assertEquals(i - 13, player.tickCount);
            }
            verify(player, times(4)).tick();
        }
    }

    @ParameterizedTest @ValueSource(booleans = {true, false})
    void fluidProbeDoesNotLoadTheNextLaneOverFiveHundredBlocks(boolean ridge) {
        PlayerFlight.forget(id);
        when(player.getX()).thenReturn(14.5);
        doAnswer(a -> new AABB(14.2,560,player.getZ()-0.3,14.8,561.8,player.getZ()+0.3))
                .when(player).getBoundingBox();
        doAnswer(a -> BlockPos.containing(14.5,560,player.getZ())).when(player).blockPosition();
        doAnswer(a -> new ChunkPos(player.blockPosition())).when(player).chunkPosition();
        var full = new java.util.HashSet<ChunkPos>();
        doAnswer(a -> full.contains(new ChunkPos(a.getArgument(0), a.getArgument(1))) ? chunk : null)
                .when(chunks).getChunkNow(anyInt(), anyInt());
        doAnswer(a -> {
            full.add(new ChunkPos(a.getArgument(0), a.getArgument(1)));
            return chunk;
        }).when(chunks).getChunk(anyInt(), anyInt(), eq(ChunkStatus.FULL), eq(true));
        try (var policy = mockStatic(PlayerFlight.class, CALLS_REAL_METHODS);
             var terrain = mockStatic(FlightTerrain.class)) {
            policy.when(() -> PlayerFlight.allowsFlight(level, player)).thenReturn(true);
            policy.when(PlayerFlight::nanoTime).thenAnswer(a -> server.getTickCount() * FlightPolicy.NANOS_PER_TICK);
            terrain.when(() -> FlightTerrain.predict(eq(level), any())).thenAnswer(a -> {
                FlightPolicy.Course start = a.getArgument(1);
                return CompletableFuture.completedFuture(new FlightPolicy.Scan(start,
                        start.tick() < 13 ? 80 : ridge ? 507 : 540));
            });
            terrain.when(() -> FlightTerrain.clearLoaded(eq(level), any(), any())).thenReturn(true);
            for (int i = 1; i <= 139; i++) {
                when(server.getTickCount()).thenReturn(i);
                when(player.getZ()).thenReturn(556.0 - i * 4);
                PlayerFlight.moved(player);
                PlayerFlight.tick(server, registry);
                if (i < 14) continue;
                assertTrue(PlayerFlight.inCorridor(player));
                assertEquals(ridge, PlayerFlight.ridge(player));
                assertTrue(PlayerFlight.fluidColumns(player, level));
            }
        }
        assertTrue(full.size() >= 32);
        assertTrue(full.stream().allMatch(pos -> pos.x == 0), full::toString);
    }

    @Test void contactWithWebSurvivesAnUnticketedEmptyNeighbour() throws Exception {
        try (var policy = mockStatic(PlayerFlight.class, CALLS_REAL_METHODS);
             var terrain = mockStatic(FlightTerrain.class)) {
            crossPeak(policy, terrain, 507);
        }
        regions.prefetch(region, course);
        when(player.getBoundingBox()).thenReturn(new AABB(47.7,560,-1.3,48.3,561.8,-0.7));
        when(chunks.getChunkNow(2, -1)).thenReturn(chunk);
        assertTrue(PlayerFlight.ridgeAir(player, 3, -1));
        assertFalse(level.hasChunksAt(47,-2,48,-1));
        var web = new BlockPos(47,560,-1);
        doAnswer(a -> {
            BlockPos min = a.getArgument(0), max = a.getArgument(1);
            return PlayerFlight.contactChunks(player, level, min.getX(), min.getZ(), max.getX(), max.getZ());
        }).when(level).hasChunksAt(any(BlockPos.class), any(BlockPos.class));
        doAnswer(a -> {
            BlockPos at = a.getArgument(0);
            var air = PlayerFlight.movementAir(player,level,at);
            if (at.getX() == 48) return java.util.Objects.requireNonNull(air);
            assertNull(air);
            return (web.equals(at) ? Blocks.COBWEB : Blocks.AIR).defaultBlockState();
        }).when(level).getBlockState(any(BlockPos.class));
        var abilities = Player.class.getDeclaredField("abilities");
        abilities.setAccessible(true);
        abilities.set(player, new net.minecraft.world.entity.player.Abilities());
        doCallRealMethod().when(player).makeStuckInBlock(any(), any());
        var inside = Entity.class.getDeclaredMethod("checkInsideBlocks");
        inside.setAccessible(true);
        inside.invoke(doCallRealMethod().when(player));
        inside.invoke(player);
        var multiplier = Entity.class.getDeclaredField("stuckSpeedMultiplier");
        multiplier.setAccessible(true);
        assertEquals(0.25, ((Vec3)multiplier.get(player)).x);
        verify(chunks, never()).getChunk(anyInt(), anyInt(), eq(ChunkStatus.FULL), eq(true));
    }

    @ParameterizedTest @CsvSource({"true,true", "true,false", "false,true", "false,false"})
    void unticketedSideWallStopsEntityMove(boolean ridge, boolean saved) throws Exception {
        checkSideWall(ridge, saved, false, false, movement -> {
            installCollisionCallback();
            player.move(MoverType.PLAYER, movement);
        });
    }

    @ParameterizedTest @ValueSource(booleans = {true, false})
    void savedTowerStopsSkippingPlayer(boolean ticketed) throws Exception {
        checkSideWall(false, true, true, ticketed, movement -> {
            installCollisionCallback();
            player.move(MoverType.PLAYER, movement);
        });
    }

    @org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named = "VSS_LITHIUM_WOVEN", matches = ".+")
    @ParameterizedTest @ValueSource(booleans = {true, false})
    void savedTowerStopsSkippingPlayerWithLithium(boolean ticketed) throws Exception {
        lithiumWall(false, true, true, ticketed);
    }

    @org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named = "VSS_LITHIUM_WOVEN", matches = ".+")
    @ParameterizedTest @CsvSource({"true,true", "true,false", "false,true", "false,false"})
    void unticketedSideWallStopsEntityMoveWithLithium(boolean ridge, boolean saved) throws Exception {
        lithiumWall(ridge, saved, false, false);
    }

    private void lithiumWall(boolean ridge, boolean saved, boolean skip, boolean ticketed) throws Exception {
        var woven = Path.of(System.getenv("VSS_LITHIUM_WOVEN"));
        var jar = Path.of(System.getenv("VSS_LITHIUM_JAR"));
        try (var loader = new LithiumCollisions(woven, jar)) {
            var collision = loader.entry(woven);
            // Both the downward shortcut and the sweep must leave pending columns alone during SKIP.
            var empty = new FlightRegions();
            empty.prefetch(region, course);
            assertEquals(FlightRegions.Status.EMPTY, empty.status(0, -1));
            when(((FlightRegions.Owner) level).vss$flightRegions()).thenReturn(empty);
            when(level.getWorldBorder()).thenReturn(new net.minecraft.world.level.border.WorldBorder());
            when(chunks.hasChunk(0, -1)).thenReturn(true);
            var down = new Vec3(0, -0.25, 0);
            assertEquals(down, collision.invoke(null, player, down, player.getBoundingBox(), level, List.of()));
            verify(chunks, never()).getChunk(anyInt(), anyInt(), eq(ChunkStatus.FULL), anyBoolean());

            when(((FlightRegions.Owner) level).vss$flightRegions()).thenReturn(regions);
            checkSideWall(ridge, saved, skip, ticketed, movement -> {
                // The unit JVM has vanilla Entity. Route only its static collision call to the woven entry.
                try (var dispatch = mockStatic(Entity.class, call -> call.getMethod().getName().equals("collideBoundingBox")
                        ? collision.invoke(null, call.getArguments()) : call.callRealMethod())) {
                    player.move(MoverType.PLAYER, movement);
                    dispatch.verify(() -> Entity.collideBoundingBox(same(player), eq(movement), any(), same(level), any()));
                }
                verify(level, never()).getBlockCollisions(same(player), any());
            });
        }
    }

    // Keep the two static movement methods together without loading unrelated mixins from the woven Entity.
    private static final class LithiumCollisions extends java.net.URLClassLoader {
        LithiumCollisions(Path woven, Path jar) throws IOException {
            super(new java.net.URL[]{woven.toUri().toURL(), jar.toUri().toURL()}, PlayerFlightReadTest.class.getClassLoader());
        }

        java.lang.reflect.Method entry(Path woven) throws Exception {
            for (String name : List.of("movement.ChunkAwareBlockCollisionSweeper", "LithiumEntityCollisions")) {
                var type = loadClass("net.caffeinemc.mods.lithium.common.entity." + name);
                assertTrue(PlayerFlight.WaitHook.class.isAssignableFrom(type), name);
                assertEquals(woven.toUri().toURL(), type.getProtectionDomain().getCodeSource().getLocation());
            }
            var entity = new ClassNode();
            new ClassReader(Files.readAllBytes(woven.resolve(Type.getInternalName(Entity.class) + ".class")))
                    .accept(entity, ClassReader.SKIP_DEBUG);
            var writer = new ClassWriter(0);
            String owner = "WovenFlightCollisions";
            writer.visit(entity.version, Opcodes.ACC_PUBLIC, owner, null, "java/lang/Object", null);
            int redirects = 0;
            for (var method : entity.methods) {
                if (!method.name.equals("collideBoundingBox") && !method.name.endsWith("lithium$CollideMovement")) continue;
                for (var op : method.instructions) {
                    if (op instanceof MethodInsnNode call && call.owner.equals(entity.name)
                            && call.name.endsWith("lithium$CollideMovement")) {
                        call.owner = owner;
                        redirects++;
                    }
                }
                method.accept(writer);
            }
            assertEquals(1, redirects, "Lithium movement must own the collision entry");
            writer.visitEnd();
            byte[] bytes = writer.toByteArray();
            return defineClass(owner, bytes, 0, bytes.length).getMethod("collideBoundingBox",
                    Entity.class, Vec3.class, AABB.class, Level.class, List.class);
        }
    }

    @FunctionalInterface private interface WallMove { void move(Vec3 movement) throws Exception; }

    private void checkSideWall(boolean ridge, boolean saved, boolean skip, boolean ticketed, WallMove move) throws Exception {
        PlayerFlight.forget(id);
        when(player.getX()).thenReturn(14.5);
        when(player.getBoundingBox()).thenAnswer(a -> new AABB(14.2, 560, player.getZ() - 0.3,
                14.8, 561.8, player.getZ() + 0.3));
        doAnswer(a -> new ChunkPos(player.blockPosition())).when(player).chunkPosition();
        doAnswer(a -> BlockPos.containing(player.getX(), 560, player.getZ())).when(player).blockPosition();
        var side = new ChunkPos(1, -1);
        if (saved) saveWall(side);
        try (var policy = mockStatic(PlayerFlight.class, CALLS_REAL_METHODS);
             var terrain = mockStatic(FlightTerrain.class)) {
            policy.when(() -> PlayerFlight.allowsFlight(level, player)).thenReturn(true);
            policy.when(PlayerFlight::nanoTime).thenAnswer(a -> server.getTickCount() * FlightPolicy.NANOS_PER_TICK);
            terrain.when(() -> FlightTerrain.predict(eq(level), any())).thenAnswer(a -> {
                FlightPolicy.Course start = a.getArgument(1);
                return CompletableFuture.completedFuture(new FlightPolicy.Scan(start,
                        skip || start.tick() < 13 ? 80 : ridge ? 507 : 540));
            });
            terrain.when(() -> FlightTerrain.clearLoaded(eq(level), any(), any())).thenReturn(true);
            for (int tick = 1; tick <= 14; tick++) {
                when(server.getTickCount()).thenReturn(tick);
                when(player.getZ()).thenReturn(103.5 - 8 * tick);
                PlayerFlight.moved(player);
                PlayerFlight.tick(server, registry);
            }
            assertEquals(ridge, PlayerFlight.ridge(player));
            assertEquals(skip, PlayerFlight.skipping(player));
            assertEquals(!skip, PlayerFlight.inCorridor(player));
            verify(chunks, never()).addRegionTicket(any(), eq(side), anyInt(), any());
            if (saved) regions.prefetch(region, new FlightPolicy.Course(14, 14.5, 560, -8.5, 0, 0, -8, 0));
            if (skip) assertEquals(FlightRegions.Status.UNCONFIRMED, regions.status(1, -1));
            when(chunks.hasChunk(1, -1)).thenReturn(ticketed);
            assertFalse(PlayerFlight.ridgeAir(player, 1, -1));
            when(level.getProfiler()).thenReturn(net.minecraft.util.profiling.InactiveProfiler.INSTANCE);
            when(level.getWorldBorder()).thenReturn(new net.minecraft.world.level.border.WorldBorder());
            doCallRealMethod().when(level).getBlockCollisions(eq(player), any());
            stored = Blocks.AIR.defaultBlockState();
            var center = new LevelChunk(level, wallColumn(new ChunkPos(0, -1)), null);
            when(chunks.getChunk(0, -1, ChunkStatus.FULL, false)).thenReturn(center);
            when(chunks.getChunkNow(0, -1)).thenReturn(center);
            var completed = new java.util.concurrent.atomic.AtomicReference<LevelChunk>();
            when(chunks.getChunk(1, -1, ChunkStatus.FULL, false)).thenAnswer(a -> completed.get());
            doAnswer(a -> completed.get()).when(chunks).getChunkNow(1, -1);
            doAnswer(a -> {
                completed.set(buildWall(side, saved));
                return completed.get();
            }).when(chunks).getChunk(1, -1, ChunkStatus.FULL, true);
            assertNull(level.getChunkSource().getChunkNow(1, -1));
            doCallRealMethod().when(level).getChunkForCollisions(1, -1);
            assertNull(level.getChunkForCollisions(1, -1));
            verify(chunks, never()).getChunk(1, -1, ChunkStatus.FULL, true);
            prepareMove();
            move.move(new Vec3(3, 0, 0));
            assertTrue(player.horizontalCollision);
            assertEquals(15.7, player.getX(), 1.0e-6);
            if (skip) assertTrue(PlayerFlight.skipping(player));
            verify(chunks, times(1)).getChunk(1, -1, ChunkStatus.FULL, true);
        }
    }

    private static com.mojang.serialization.Codec<PalettedContainer<BlockState>> wallCodec() {
        return PalettedContainer.codecRW(net.minecraft.world.level.block.Block.BLOCK_STATE_REGISTRY, BlockState.CODEC,
                PalettedContainer.Strategy.SECTION_STATES, Blocks.AIR.defaultBlockState());
    }

    private void saveWall(ChunkPos side) throws IOException {
        var states = new PalettedContainer<>(net.minecraft.world.level.block.Block.BLOCK_STATE_REGISTRY,
                Blocks.AIR.defaultBlockState(), PalettedContainer.Strategy.SECTION_STATES);
        for (int y = 0; y < 3; y++)
            states.set(0, y, -9 - side.getMinBlockZ(), Blocks.BRICKS.defaultBlockState());
        var tag = record(ChunkStatus.FULL);
        tag.put("block_states", wallCodec().encodeStart(net.minecraft.nbt.NbtOps.INSTANCE, states).getOrThrow());
        store(tag);
    }

    private ProtoChunk wallColumn(ChunkPos side) {
        var access = mock(RegistryAccess.class);
        @SuppressWarnings("unchecked") Registry<Biome> biomes = mock(Registry.class);
        when(level.registryAccess()).thenReturn(access);
        when(access.registryOrThrow(Registries.BIOME)).thenReturn(biomes);
        when(level.getHeight()).thenReturn(576);
        when(level.getSectionsCount()).thenReturn(36);
        var height = net.minecraft.world.level.LevelHeightAccessor.create(0, level.getHeight());
        return new ProtoChunk(side, UpgradeData.EMPTY, height, biomes, null);
    }

    private LevelChunk buildWall(ChunkPos side, boolean saved) throws IOException {
        var proto = wallColumn(side);
        if (saved) {
            var info = new RegionStorageInfo("flight", Level.OVERWORLD, "chunk");
            try (var file = new RegionFile(info, region.resolve("r.0.-1.mca"), region, false);
                 var in = file.getChunkDataInputStream(side)) {
                var states = wallCodec().parse(net.minecraft.nbt.NbtOps.INSTANCE,
                        NbtIo.read(in).getCompound("block_states")).getOrThrow();
                proto.getSections()[35] = new LevelChunkSection(states, proto.getSection(35).getBiomes());
            }
        } else {
            for (int y = 544; y < 564; y++)
                proto.setBlockState(new BlockPos(16, y, -9), Blocks.STONE.defaultBlockState(), false);
        }
        return new LevelChunk(level, proto, null);
    }

    // Run vanilla's iterator. The unit JVM supplies the same operation at the call site as MixinExtras.
    private void installCollisionCallback() throws Exception {
        var type = Class.forName("dev.xantha.vss.mixin.minecraft.PlayerFlightCollisionMixin");
        var mixin = mock(type);
        var field = type.getDeclaredField("vss$flyer");
        field.setAccessible(true);
        field.set(mixin, player);
        var collision = type.getDeclaredMethod("vss$flightChunk", net.minecraft.world.level.CollisionGetter.class,
                int.class, int.class, com.llamalad7.mixinextras.injector.wrapoperation.Operation.class);
        collision.setAccessible(true);
        doAnswer(a -> {
            com.llamalad7.mixinextras.injector.wrapoperation.Operation<BlockGetter> original =
                    args -> level.getChunk((int)args[1], (int)args[2], ChunkStatus.FULL, false);
            return collision.invoke(mixin, level, a.getArgument(0), a.getArgument(1), original);
        }).when(level).getChunkForCollisions(anyInt(), anyInt());
    }

    private void prepareMove() throws Exception {
        var start = new Vec3(player.getX(), player.getY(), player.getZ());
        var fields = java.util.Map.of("level", level, "stuckSpeedMultiplier", Vec3.ZERO, "position", start,
                "blockPosition", player.blockPosition(), "chunkPosition", player.chunkPosition(),
                "levelCallback", net.minecraft.world.level.entity.EntityInLevelCallback.NULL);
        for (var entry : fields.entrySet()) {
            var field = Entity.class.getDeclaredField(entry.getKey());
            field.setAccessible(true);
            field.set(player, entry.getValue());
        }
        var abilities = Player.class.getDeclaredField("abilities");
        abilities.setAccessible(true);
        abilities.set(player, new net.minecraft.world.entity.player.Abilities());
        var edge = Player.class.getDeclaredMethod("maybeBackOffFromEdge", Vec3.class, MoverType.class);
        edge.setAccessible(true);
        edge.invoke(doCallRealMethod().when(player), any(Vec3.class), eq(MoverType.PLAYER));
        var emission = Player.class.getDeclaredMethod("getMovementEmission");
        emission.setAccessible(true);
        emission.invoke(doCallRealMethod().when(player));
        when(player.getOnPosLegacy()).thenReturn(new BlockPos(14, 559, -9));
        when(player.getOnPos()).thenReturn(new BlockPos(14, 559, -9));
        when(player.getDeltaMovement()).thenReturn(Vec3.ZERO);
        doCallRealMethod().when(player).getX();
        doCallRealMethod().when(player).setPosRaw(anyDouble(), anyDouble(), anyDouble());
        doCallRealMethod().when(player).setPos(anyDouble(), anyDouble(), anyDouble());
        doCallRealMethod().when(player).move(any(), any());
    }

    @Test void clearanceDoesNotAuthorizeAirForEditsOrCollision() throws Exception {
        try (var policy = mockStatic(PlayerFlight.class, CALLS_REAL_METHODS);
             var terrain = mockStatic(FlightTerrain.class)) {
            crossPeak(policy, terrain, 540);
            var target = new BlockPos(48, 560, -1);
            regions.prefetch(region, course);
            assertFalse(PlayerFlight.ridgeAir(player, 3, -1));
            assertNull(PlayerFlight.movementAir(player, level, target));
            assertTrue(level.removeBlock(target, false));
            assertTrue(stored.is(Blocks.WATER));
            assertTrue(level.setBlock(target, Blocks.STONE.defaultBlockState(), 3));
            assertTrue(stored.is(Blocks.STONE));
            var type = Class.forName("dev.xantha.vss.mixin.minecraft.PlayerFlightCollisionMixin");
            var mixin = mock(type);
            var field = type.getDeclaredField("vss$flyer");
            field.setAccessible(true);
            field.set(mixin, player);
            var collision = type.getDeclaredMethod("vss$flightChunk", net.minecraft.world.level.CollisionGetter.class,
                    int.class, int.class, com.llamalad7.mixinextras.injector.wrapoperation.Operation.class);
            collision.setAccessible(true);
            doCallRealMethod().when(level).getChunkForCollisions(3, -1);
            when(chunks.getChunk(3, -1, ChunkStatus.FULL, false)).thenReturn(chunk);
            com.llamalad7.mixinextras.injector.wrapoperation.Operation<net.minecraft.world.level.BlockGetter> original =
                    args -> level.getChunkForCollisions((int)args[1], (int)args[2]);
            var real = (net.minecraft.world.level.BlockGetter) collision.invoke(mixin, level, 3, -1, original);
            assertFalse(real.getBlockState(target).getCollisionShape(real, target).isEmpty());
            assertTrue(level.destroyBlock(target, false, null, 512));
            assertTrue(stored.isAir());
        }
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
        assertTrue(PlayerFlight.suppressTickets(player));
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
