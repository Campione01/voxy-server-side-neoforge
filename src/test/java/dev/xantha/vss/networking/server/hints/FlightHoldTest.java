package dev.xantha.vss.networking.server.hints;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import dev.xantha.vss.networking.server.hints.FlightPolicy.Course;
import dev.xantha.vss.networking.server.hints.FlightPolicy.Scan;
import dev.xantha.vss.networking.server.hints.PlayerFlight.Reason;
import dev.xantha.vss.testutil.MinecraftTestBootstrap;
import java.lang.invoke.MethodHandles;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.BlockCollisions;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.CollisionGetter;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.material.Fluids;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.CollisionContext;
import net.minecraft.world.phys.shapes.Shapes;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.ClassNode;

class FlightHoldTest {
    @BeforeAll static void bootstrap() { MinecraftTestBootstrap.initialize(); }

    @Test void keepOriginalCorridorAndDeadlineWhileAccelerating() {
        var start = new Course(10, 0, 300, 0, 3, 0, 0, 0);
        var scan = new Scan(start, 188);
        var faster = new Course(11, 5, 300, 0, 5, 0, 0, 0);
        assertFalse(faster.steadyPlayer(start, true));
        assertTrue(faster.steadyPlayer(start, true, true));
        assertEquals(Reason.SKIP, faster.path(scan, 19, 900_000_000L));
        assertEquals(Reason.SKIP, faster.path(scan, 20, 450_000_000L));
        assertEquals(Reason.STALE, faster.path(scan, 20, 450_000_001L));
        assertTrue(faster.highEnough(scan));
        assertFalse(faster.highEnough(new Scan(start, 189)));
        assertEquals(Reason.LATERAL, new Course(12, 10, 300, 17, 5, 0, 0, 0).path(scan, 20, 1));
        assertEquals(Reason.COURSE, new Course(12, 10, 300, 0, 0, 0, 5, 0).path(scan, 20, 1));
        assertFalse(new Course(11, 17, 300, 0, 17, 0, 0, 0).steadyPlayer(start, true, true));
    }

    @Test void requestBeforeTheLastTwoSteps() {
        var scan = new Scan(new Course(10, 0, 300, 0, 3, 0, 0, 0), 188);
        assertEquals(Reason.SKIP, new Course(12, 54, 300, 0, 5, 0, 0, 0).path(scan, 20, 1));
        assertEquals(Reason.AHEAD, new Course(12, 55, 300, 0, 5, 0, 0, 0).path(scan, 20, 1));
        assertEquals(Reason.AHEAD, new Course(12, 61, 300, 0, 5, 0, 0, 0).path(scan, 20, 1));
    }

    @Test void lateralExitTakesPriorityOverRescanningAhead() {
        var scan = new Scan(new Course(10, 0, 300, 0, 3, 0, 0, 0), 188);
        assertEquals(Reason.LATERAL, new Course(12, 61, 300, 17, 5, 0, 0, 0).path(scan, 20, 1));
    }

    @Test void bottomMustClearTheCeilingByMoreThanOneMovementPacket() {
        assertFalse(FlightPolicy.aboveBuildHeight(1217, 1216));
        assertFalse(FlightPolicy.aboveBuildHeight(1217.01, 1216));
        assertFalse(FlightPolicy.aboveBuildHeight(1232, 1216));
        assertTrue(FlightPolicy.aboveBuildHeight(1232.01, 1216));
        assertTrue(FlightPolicy.aboveBuildHeight(1300, 1216));
    }

    @Test void movementNeedsAReadyChunkEvenWithAFullTicket() {
        var player = mock(ServerPlayer.class);
        var level = mock(ServerLevel.class);
        var chunks = mock(ServerChunkCache.class);
        when(player.serverLevel()).thenReturn(level);
        when(level.getChunkSource()).thenReturn(chunks);
        var pos = new BlockPos(-1, 340, 16);
        when(level.hasChunkAt(pos)).thenReturn(true);
        when(chunks.hasChunk(-1, 1)).thenReturn(true);
        assertTrue(PlayerFlight.missing(player, pos));
        when(chunks.getChunkNow(-1, 1)).thenReturn(mock(LevelChunk.class));
        assertFalse(PlayerFlight.missing(player, pos));
        verify(chunks, never()).getChunk(anyInt(), anyInt(), any(), anyBoolean());
    }

    @Test void fallRayCrossesPendingChunkWithoutReadingTheLevel() {
        var player = mock(ServerPlayer.class);
        var level = mock(ServerLevel.class);
        var chunks = mock(ServerChunkCache.class);
        when(player.serverLevel()).thenReturn(level);
        when(level.getChunkSource()).thenReturn(chunks);
        when(level.hasChunkAt(any(BlockPos.class))).thenReturn(true);
        when(chunks.hasChunk(1, 0)).thenReturn(true);
        var view = new FlightClip(player);
        var pos = new BlockPos(16, 340, 0);
        var ray = new ClipContext(new Vec3(15.5, 341, 0.5), new Vec3(17.5, 339, 0.5),
                ClipContext.Block.FALLDAMAGE_RESETTING, ClipContext.Fluid.ANY, CollisionContext.empty());
        assertEquals(HitResult.Type.MISS, view.clip(ray).getType());
        assertNull(view.getBlockEntity(pos));
        verify(chunks, atLeastOnce()).getChunkNow(1, 0);
        verify(level, never()).getBlockEntity(any());
        verify(level, never()).getBlockState(any());
        verify(level, never()).getFluidState(any());
    }

    @Test void travelSkipsBothOriginalReadsUntilTheTicketIsReady() throws Exception {
        var player = mock(ServerPlayer.class);
        var level = mock(ServerLevel.class);
        var chunks = mock(ServerChunkCache.class);
        when(player.serverLevel()).thenReturn(level);
        when(level.getChunkSource()).thenReturn(chunks);
        var pos = new BlockPos(16, 340, 0);
        when(level.hasChunkAt(pos)).thenReturn(true);
        when(chunks.hasChunk(1, 0)).thenReturn(true);
        var handlers = travelHandlers();
        try (var flight = mockStatic(PlayerFlight.class, CALLS_REAL_METHODS)) {
            flight.when(() -> PlayerFlight.skipping(player)).thenReturn(true);
            for (var name : List.of("vss$flightBlock", "vss$flightFluid")) {
                var method = handlers.getMethod(name, Object.class, Level.class, BlockPos.class, Operation.class);
                Operation<?> original = args -> fail("travel tried to read a pending chunk");
                Object expected = name.endsWith("Block") ? Blocks.AIR.defaultBlockState() : Fluids.EMPTY.defaultFluidState();
                assertSame(expected, method.invoke(null, player, level, pos, original));
            }
            verify(chunks, times(2)).getChunkNow(1, 0);
        }
    }

    // Run the compiled wrappers with an explicit receiver in local slot zero, as on LivingEntity.
    private static Class<?> travelHandlers() throws Exception {
        var node = new ClassNode();
        try (var in = FlightHoldTest.class.getResourceAsStream("/dev/xantha/vss/mixin/minecraft/PlayerFlightTravelMixin.class")) {
            new ClassReader(in).accept(node, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        }
        var out = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
        out.visit(node.version, Opcodes.ACC_PUBLIC, Type.getInternalName(FlightHoldTest.class) + "$Travel",
                null, "java/lang/Object", null);
        for (var method : node.methods) {
            if (method.name.startsWith("vss$")) method.accept(out.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC,
                    method.name, "(Ljava/lang/Object;" + method.desc.substring(1), null, null));
        }
        out.visitEnd();
        return MethodHandles.lookup().defineHiddenClass(out.toByteArray(), true).lookupClass();
    }

    @Test void pendingChunkVisitsAirShapesInOrderWithoutWaiting(@org.junit.jupiter.api.io.TempDir java.nio.file.Path root) {
        var player = mock(ServerPlayer.class);
        var level = mock(ServerLevel.class, withSettings().extraInterfaces(FlightRegions.Owner.class));
        var server = mock(net.minecraft.server.MinecraftServer.class);
        var regions = new FlightRegions();
        regions.prefetch(root, new Course(1, 0, 560, 0, 8, 0, 0, 0));
        when(player.serverLevel()).thenReturn(level);
        when(level.getServer()).thenReturn(server);
        when(server.isSameThread()).thenReturn(true);
        when(((FlightRegions.Owner) level).vss$flightRegions()).thenReturn(regions);
        var chunks = mock(ServerChunkCache.class);
        when(level.getChunkSource()).thenReturn(chunks);
        when(chunks.hasChunk(0, 0)).thenReturn(true);
        var pending = PlayerFlight.collisionChunk(player, 0, 0);
        assertSame(EmptyBlockGetter.INSTANCE, pending);
        var loaded = mock(LevelChunk.class);
        when(loaded.getBlockState(any())).thenReturn(Blocks.AIR.defaultBlockState());
        when(chunks.getChunkNow(0, 0)).thenReturn(loaded);
        var ready = PlayerFlight.collisionChunk(player, 0, 0);
        assertSame(loaded, ready);
        var absent = PlayerFlight.collisionChunk(player, 1, 0);
        assertNull(absent);
        var visits = walk(ready);
        assertEquals(List.of(2, 3, 2, 3), visits);
        assertEquals(visits, walk(pending));
        assertTrue(walk(absent).isEmpty());
        verify(level, never()).getChunk(anyInt(), anyInt());
        verify(chunks, never()).getChunk(anyInt(), anyInt(), any(), anyBoolean());
    }

    // Observe shape callbacks on both traversals, including the first air hit.
    private static List<Integer> walk(BlockGetter chunk) {
        var world = mock(CollisionGetter.class);
        var visits = new ArrayList<Integer>();
        if (chunk != null) {
            var view = mock(BlockGetter.class);
            var air = mock(BlockState.class);
            when(view.getBlockState(any())).thenAnswer(call -> {
                assertSame(Blocks.AIR.defaultBlockState(), chunk.getBlockState(call.getArgument(0)));
                return air;
            });
            when(air.getCollisionShape(eq(world), any(), any())).thenAnswer(call -> {
                visits.add(call.<BlockPos>getArgument(1).getX());
                return Shapes.empty();
            });
            when(world.getChunkForCollisions(0, 0)).thenReturn(view);
        }
        var box = new AABB(2.1, 1215.2, 2.1, 3.9, 1215.9, 2.9);
        for (int pass = 0; pass < 2; pass++) {
            var collisions = new BlockCollisions<>(world, null, box, false, (pos, shape) -> shape);
            assertFalse(collisions.hasNext());
        }
        return visits;
    }
}
