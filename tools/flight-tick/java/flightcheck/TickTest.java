package flightcheck;

import com.mojang.authlib.GameProfile;
import dev.xantha.vss.common.VSSConstants;
import dev.xantha.vss.config.VSSServerConfig;
import dev.xantha.vss.networking.server.hints.FlightRegions;
import dev.xantha.vss.networking.server.VSSServerNetworking;
import dev.xantha.vss.networking.server.hints.PlayerFlight;
import dev.xantha.vss.networking.server.state.PlayerRequestRegistry;
import dev.xantha.vss.networking.server.state.PlayerRequestState;
import io.netty.bootstrap.Bootstrap;
import io.netty.channel.*;
import io.netty.channel.local.LocalChannel;
import io.netty.util.ReferenceCountUtil;
import net.minecraft.advancements.critereon.LocationPredicate;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.network.Connection;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.UnconfiguredPipelineHandler;
import net.minecraft.network.protocol.game.*;
import net.minecraft.server.level.*;
import net.minecraft.server.network.CommonListenerCookie;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.entity.EntityTickList;
import net.minecraft.world.level.levelgen.structure.BuiltinStructures;
import net.neoforged.fml.common.Mod;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.tick.EntityTickEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate;

import java.util.UUID;

@Mod("vssflighttest")
@GameTestHolder("vssflighttest")
@PrefixGameTestTemplate(false)
public final class TickTest {
    private static GameTestHelper test;
    private static ServerPlayer player;
    private static Channel client;
    private static int step, age, start, firstChunk, warm;
    private static boolean measuring, returning;
    private static int entity, pre, post, connection, probes, waits, tickets;
    public static int depth, ticks, criteria, locations;

    private static void registerCounters() {
        NeoForge.EVENT_BUS.addListener(TickTest::before);
        NeoForge.EVENT_BUS.addListener(TickTest::after);
        NeoForge.EVENT_BUS.addListener(TickTest::pre);
        NeoForge.EVENT_BUS.addListener(TickTest::post);
    }

    public static boolean me(Object who) { return measuring && who == player; }
    public static void begin(Object who, boolean world) {
        if (!me(who)) return;
        depth++;
        if (world) entity++;
        else connection++;
    }
    public static void end(Object who) { if (me(who)) depth--; }
    public static void miss(int x, int z, ChunkStatus status, boolean load, boolean unfinished) {
        if (load) tickets++;
        if (unfinished) waits++;
        if (load || unfinished)
            System.out.println("A44 demand " + x + "," + z + " " + status + " load=" + load + " wait=" + unfinished);
    }

    private static void pre(EntityTickEvent.Pre event) {
        if (!me(event.getEntity())) return;
        pre++;
        var pos = player.blockPosition();
        var level = player.serverLevel();
        var side = pos.south();
        // The same bubble-column state query as the wing check, including the adjacent row.
        check(!level.getBlockState(pos).is(Blocks.BUBBLE_COLUMN), "bubble");
        check(level.getBlockState(side.above(8)).isAir(), "air");
        check(level.getFluidState(side.below(8)).isEmpty(), "fluid");
        check(java.util.stream.Stream.of(side).map(level::getBlockState).allMatch(s -> s.isAir()), "stream");
        check(level.getBiome(pos) != null, "biome");
        var stronghold = level.registryAccess().registryOrThrow(Registries.STRUCTURE)
                .getHolderOrThrow(BuiltinStructures.STRONGHOLD);
        check(!LocationPredicate.Builder.inStructure(stronghold).build().matches(level,
                side.getX(), side.getY(), side.getZ()), "unloaded structure awarded");
        probes++;
    }

    private static void post(EntityTickEvent.Post event) {
        if (me(event.getEntity())) post++;
    }

    private static void check(boolean value, String reason) {
        if (!value) {
            if (failure == null) failure = "A44 " + reason;
        }
    }

    private static Object field(Class<?> owner, Object target, String name) {
        try {
            var f = owner.getDeclaredField(name);
            f.setAccessible(true);
            return f.get(target);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }
    // Execute the verified conflicting call sites on loaded terrain outside the timed flight.
    private static void wrappedLookups(ServerLevel level, BlockPos pos) {
        String folder = System.getProperty("flight.wrap");
        if (folder == null) return;
        var regions = ((FlightRegions.Owner) level).vss$flightRegions();
        var prior = regions.current();
        var tick = new FlightRegions.Tick(player);
        try {
            var lookup = java.lang.invoke.MethodHandles.lookup();
            regions.current(tick);
            for (String name : java.util.List.of("LevelCalls", "WallCalls")) {
                var type = lookup.defineClass(java.nio.file.Files.readAllBytes(java.nio.file.Path.of(folder, name + ".class")));
                int count = 0;
                for (var method : type.getDeclaredMethods()) {
                    String op = method.getName();
                    if (op.equals("getBlockState"))
                        check(method.invoke(null, level, pos) == level.getBlockState(pos), op);
                    else if (op.equals("getFluidState"))
                        check(method.invoke(null, level, pos) == level.getFluidState(pos), op);
                    else if (op.startsWith("lambda$isInWall$"))
                        method.invoke(null, player, player.getBoundingBox(), pos);
                    else continue;
                    count++;
                    int ours = type.getField("vss").getInt(null), wrap = type.getField("wrap").getInt(null);
                    if (ours != count || wrap != count || tick.swapY(Integer.MIN_VALUE) != Integer.MIN_VALUE)
                        throw new AssertionError(op + " vss=" + ours + " wrap=" + wrap);
                    System.out.println("A44 conflict " + op + " vss=1 wrap=1");
                }
                if (count != (name.equals("LevelCalls") ? 2 : 1)) throw new AssertionError(name + " " + count);
            }
        } catch (ReflectiveOperationException | java.io.IOException e) {
            throw new IllegalStateException(e);
        } finally {
            regions.current(prior);
        }
    }

    private static Channel serverChannel;
    private static boolean clean(ServerLevel level) {
        var chunk = player.chunkPosition();
        var source = level.getChunkSource();
        var distance = source.chunkMap.getDistanceManager();
        var map = (it.unimi.dsi.fastutil.longs.Long2ObjectMap<?>)field(DistanceManager.class, distance, "tickets");
        var list = (EntityTickList)field(ServerLevel.class, level, "entityTickList");
        var at = (java.util.Collection<?>)map.get(chunk.toLong());
        return list.contains(player) && (at == null || at.isEmpty()) && !distance.inEntityTickingRange(chunk.toLong())
                && source.getChunkNow(chunk.x, chunk.z) == null && !source.hasChunk(chunk.x, chunk.z);
    }

    @GameTest(template = "bastion/mobs/empty", templateNamespace = "minecraft", timeoutTicks = 240)
    public static void flight(GameTestHelper helper) {
        registerCounters();
        var world = helper.getLevel();
        var server = world.getServer();
        var address = server.getConnection().startMemoryChannel();
        client = new Bootstrap().group(new DefaultEventLoopGroup(1)).channel(LocalChannel.class)
                .handler(new ChannelInboundHandlerAdapter() {
                    @Override public void channelRead(ChannelHandlerContext ctx, Object msg) {
                        ReferenceCountUtil.release(msg);
                    }
                }).connect(address).syncUninterruptibly().channel();
        test = helper;
        helper.onEachTick(() -> {
            if (test == null) return;
            if (player == null) {
                var connections = server.getConnection().getConnections();
                if (connections.isEmpty() || !connections.getFirst().isConnected()) return;
                var network = connections.getFirst();
                serverChannel = (Channel)field(Connection.class, network, "channel");
                // Start at PLAY on a real local transport. No authentication or external socket.
                serverChannel.pipeline().replace("decoder", "inbound_config", new UnconfiguredPipelineHandler.Inbound());
                var profile = new GameProfile(UUID.randomUUID(), "TestFlight");
                // Negotiate matching channels with NeoForge's test helper on the live connection.
                net.neoforged.neoforge.network.registration.NetworkRegistry.configureMockConnection(network);
                var cookie = new CommonListenerCookie(profile, 0, ClientInformation.createDefault(), false,
                        net.neoforged.neoforge.network.connection.ConnectionType.NEOFORGE);
                network.setupOutboundProtocol(GameProtocols.CLIENTBOUND_TEMPLATE.bind(
                        RegistryFriendlyByteBuf.decorator(server.registryAccess(), cookie.connectionType())));
                server.getPlayerList().setViewDistance(2);
                server.getPlayerList().setSimulationDistance(2);
                player = new ServerPlayer(server, world, profile, cookie.clientInformation());
                player.moveTo(32768.5, 300, 65535.5, -90, 0);
                try {
                    server.getPlayerList().placeNewPlayer(network, player, cookie);
                } catch (RuntimeException error) {
                    error.printStackTrace();
                    throw error;
                }
                player.getAbilities().flying = true;
                wrappedLookups(world, helper.absolutePos(BlockPos.ZERO));
                VSSServerConfig.CONFIG.debugLogging = true;
                var session = new PlayerRequestState();
                session.setClientCapabilities(VSSConstants.CAPABILITY_PREDICTIVE_WORLDGEN);
                ((PlayerRequestRegistry)field(VSSServerNetworking.class, null, "PLAYER_REGISTRY")).put(player.getUUID(), session);
                confirm();
                System.out.println("A44 PLAY " + player.position() + " " + world.getChunkSource().getGenerator());
            }
            if (failure != null) { test = null; helper.fail(failure); return; }
            if (warm == 4) { test = null; helper.succeed(); return; }
            if (returning) return;
            send(new ServerboundMovePlayerPacket.Pos(player.getX() + 8, 300, 65535.5, false));
        });
    }

    private static void send(Object packet) {
        client.writeAndFlush(packet).syncUninterruptibly();
        serverChannel.eventLoop().submit(() -> {}).syncUninterruptibly();
    }

    private static void confirm() {
        send(new ServerboundAcceptTeleportationPacket((int)field(
                net.minecraft.server.network.ServerGamePacketListenerImpl.class, player.connection, "awaitingTeleport")));
    }

    private static String failure;
    private static void before(ServerTickEvent.Pre event) {
        if (test == null || player == null || failure != null) return;
        var level = player.serverLevel();
        if (returning) {
            var pos = player.chunkPosition();
            if (level.getChunkSource().chunkMap.getDistanceManager().inEntityTickingRange(pos.toLong())
                    && level.getChunkSource().getChunkNow(pos.x, pos.z) != null) age = player.tickCount;
            else age = -1;
            return;
        }
        var skip = PlayerFlight.skipping(player);
        if (step == 0 && (!skip || !clean(level))) return;
        if (!skip || !clean(level)) { check(false, "lost no-ticket segment at " + step); return; }
        if (step == 0) { start = player.tickCount; firstChunk = player.chunkPosition().x; }
        age = player.tickCount;
        measuring = true;
        System.out.println("A44 before " + step + " " + player.position() + " age=" + age
                + " SKIP listed=true tickets=0 inRange=false chunkNow=null");
    }

    private static void after(ServerTickEvent.Post event) {
        if (test == null || player == null || failure != null) return;
        if (returning && age != -1) {
            check(player.tickCount == age + 1, "loaded age");
            System.out.println("A44 loaded " + (++warm) + " age=" + player.tickCount);
        }
        if (!measuring) return;
        measuring = false;
        step++;
        System.out.println("A44 after " + step + " age=" + player.tickCount + " world=" + entity
                + " pre=" + pre + " tick=" + ticks + " post=" + post + " doTick=" + connection
                + " TICK=" + criteria + " LOCATION=" + locations + " waits=" + waits + " sync=" + tickets);
        check(player.tickCount == age + 1 && player.tickCount == start + step, "age delta at " + step);
        check(entity == step && pre == step && post == step && ticks == step && criteria == step
                && connection == step && probes == step && depth == 0, "tick chain at " + step);
        check(waits == 0 && tickets == 0, "player waited");
        if (step != 40 || failure != null) return;
        check(locations == 2 && player.chunkPosition().x > firstChunk, "location trigger or no crossing");
        returning = true;
        player.connection.teleport(32768.5, 300, 65535.5, -90, 0);
        confirm();
    }
}
