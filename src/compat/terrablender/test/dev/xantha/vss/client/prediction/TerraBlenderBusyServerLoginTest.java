package dev.xantha.vss.client.prediction;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import dev.xantha.vss.api.VSSApi;
import dev.xantha.vss.api.VoxelColumnConsumer;
import dev.xantha.vss.client.prediction.PredictionTileManager.PredictionTileKey;
import dev.xantha.vss.config.VSSClientConfig;
import dev.xantha.vss.networking.client.VSSClientNetworking;
import dev.xantha.vss.networking.payloads.WorldgenProfileS2CPayload;
import dev.xantha.vss.networking.server.VSSServerNetworking;
import dev.xantha.vss.testutil.TerrainPredictionFixtures;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Supplier;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.DoubleTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.network.Connection;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.players.PlayerList;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraft.world.level.storage.WorldData;
import net.neoforged.neoforge.client.event.ClientPlayerNetworkEvent;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

/** The server thread is stuck for the whole login, as in a large pack. The first records are read all the same. */
class TerraBlenderBusyServerLoginTest {
    private static final BlockPos HOME = new BlockPos(17456, 80, -18588), AWAY = new BlockPos(-3000, 70, 5000);
    @TempDir Path world;
    private final BlockingQueue<Runnable> clientTasks = new LinkedBlockingQueue<>();
    private final ExecutorService serverThread = Executors.newSingleThreadExecutor();
    private final CountDownLatch serverFree = new CountDownLatch(1);
    private final Minecraft minecraft = mock(Minecraft.class);
    private final IntegratedServer server = mock(IntegratedServer.class);
    private final VSSClientConfig saved = VSSClientConfig.CONFIG;
    private WorldgenProfileS2CPayload payload;
    private List<PredictionTerrainBackend> backends;
    private Object previousMinecraft;

    @BeforeAll static void bootstrap() { TerrainPredictionFixtures.bootstrap(); }

    @BeforeEach void aSavedWorldWithRecordsAtBothPlaces() throws Exception {
        VSSClientConfig.CONFIG = new VSSClientConfig();
        VSSClientConfig.CONFIG.enablePrediction = VSSClientConfig.CONFIG.enablePredictionLoading = true;
        VSSClientConfig.CONFIG.rememberTerrain = VSSClientConfig.CONFIG.receiveServerLods = true;
        backends = PredictionTerrainBackends.snapshot();
        PredictionTerrainBackends.register(new TerraBlenderBackend());
        ClientPredictionState.clear();
        minecraft.level = mock(ClientLevel.class);
        when(minecraft.level.dimension()).thenReturn(Level.OVERWORLD);
        minecraft.player = mock(LocalPlayer.class);
        var game = Minecraft.class.getDeclaredField("gameDirectory");
        game.setAccessible(true);
        game.set(minecraft, world.resolve("game").toFile());
        var connection = mock(ClientPacketListener.class);
        var registries = TerrainPredictionFixtures.access().freeze();
        when(connection.registryAccess()).thenReturn(registries);
        when(minecraft.getConnection()).thenReturn(connection);
        when(minecraft.getSingleplayerServer()).thenReturn(server);
        doAnswer(call -> { clientTasks.add(call.getArgument(0)); return null; }).when(minecraft).execute(any(Runnable.class));
        when(server.getWorldPath(LevelResource.ROOT)).thenReturn(world.resolve("save"));
        previousMinecraft = instance(minecraft);

        payload = TerraBlenderRequiredRoutingTest.routedProfile();
        try (var session = ClientWorldgenProfileDecoder.prepare(payload, TerrainPredictionFixtures.access(), () -> true)) {
            var full = new ArrayList<ClientTerrainSampler>();
            session.decode(Level.OVERWORLD, () -> true, (dimension, sampler) -> full.add(sampler));
            try (var original = full.getFirst(); var disk = PredictionCacheStorage.current().open(original)) {
                int settings = 3 | PredictionVoxelCache.SURFACE_PREVIEW_VERSION
                        | PredictionVegetation.runtimeSettings(Level.OVERWORLD.location());
                for (var at : List.of(HOME, AWAY)) try (var lease = disk.lease(record(at))) {
                    var tile = new PredictionTileKey(Level.OVERWORLD, record(at).x(), record(at).z(), 0);
                    assertTrue(disk.writeVoxelsLater(lease, PredictionVoxelCacheTest.tile(tile, 64, true),
                            settings, PredictionVoxelCache.identity(original)).get(10, TimeUnit.SECONDS));
                }
            }
        }
        var players = mock(PlayerList.class);
        var player = mock(ServerPlayer.class);
        when(player.blockPosition()).thenReturn(HOME);
        when(players.getPlayer(any())).thenReturn(player);
        when(server.getPlayerList()).thenReturn(players);
        when(server.submit(any(Supplier.class))).thenAnswer(call ->
                CompletableFuture.supplyAsync(call.<Supplier<?>>getArgument(0), serverThread));
        serverThread.execute(() -> {
            try { serverFree.await(); }
            catch (InterruptedException stopped) { Thread.currentThread().interrupt(); }
        });
    }

    @AfterEach void leave() throws Exception {
        serverFree.countDown();
        serverThread.shutdown();
        assertTrue(serverThread.awaitTermination(10, TimeUnit.SECONDS));
        VSSClientNetworking.stopClientSessionForWorldShutdown();
        settle();
        instance(previousMinecraft);
        VSSClientConfig.CONFIG = saved;
        PredictionTerrainBackends.unregister("terrablender");
        backends.forEach(PredictionTerrainBackends::register);
        PredictionCacheTestFiles.awaitBackgroundClose();
    }

    @Test void theSaveTellsWhereToReadWhileTheServerIsBusy() throws Exception {
        savedPlayer("minecraft:overworld", HOME);
        var disk = login();
        assertEquals(1, serverFree.getCount());
        assertEquals(Set.of(record(HOME)), readAhead(disk));
        answer();
        assertEquals(Set.of(record(HOME)), readAhead(disk), "the answer agrees with the save");
    }

    @Test void aPlayerStandingElsewhereMovesTheReadAhead() throws Exception {
        savedPlayer("minecraft:overworld", AWAY);
        var disk = login();
        assertEquals(Set.of(record(AWAY)), readAhead(disk));
        answer();
        assertEquals(Set.of(record(HOME)), readAhead(disk));
    }

    @Test void withoutASavedPositionTheAnswerStartsTheReadAhead() throws Exception {
        savedPlayer("minecraft:the_nether", AWAY);
        var disk = login();
        assertEquals(Set.of(), readAhead(disk), "a position in another dimension says nothing here");
        answer();
        assertEquals(Set.of(record(HOME)), readAhead(disk));
    }

    @Test void anAnswerAfterTheFirstCameraChangesNothing() throws Exception {
        savedPlayer("minecraft:overworld", AWAY);
        var disk = login();
        assertEquals(Set.of(record(AWAY)), readAhead(disk));
        disk.startupOrigin(HOME.getX(), HOME.getZ());
        answer();
        assertEquals(Set.of(record(AWAY)), readAhead(disk));
    }

    /** Logs in through the event, then lets the server's packet show the cache that was prepared meanwhile. */
    private PredictionDiskCache login() throws Exception {
        var connection = mock(Connection.class);
        when(connection.isMemoryConnection()).thenReturn(true);
        var consumer = mock(VoxelColumnConsumer.class);
        VSSApi.registerColumnConsumer(consumer);
        try (var profiles = mockStatic(VSSServerNetworking.class)) {
            profiles.when(() -> VSSServerNetworking.finishedWorldgenProfile(server, Level.OVERWORLD)).thenReturn(payload);
            VSSClientNetworking.onClientLogin(new ClientPlayerNetworkEvent.LoggingIn(null, minecraft.player, connection));
        } finally { VSSApi.removeColumnConsumer(consumer); }
        assertNotNull(state("loginRun"));
        onDecoder();
        ClientPredictionState.accept(payload);
        settle();
        var manager = ((Map<?, ?>) state("MANAGERS")).get(Level.OVERWORLD);
        var disk = ((PredictionTileManager) manager).diskCache();
        assertNotNull(disk);
        return disk;
    }

    private void answer() throws Exception {
        serverFree.countDown();
        serverThread.submit(() -> { }).get(10, TimeUnit.SECONDS);
    }

    private void savedPlayer(String dimension, BlockPos at) {
        var tag = new CompoundTag();
        tag.putString("Dimension", dimension);
        var position = new ListTag();
        for (double value : new double[]{at.getX() + .5, at.getY(), at.getZ() + .5}) position.add(DoubleTag.valueOf(value));
        tag.put("Pos", position);
        var data = mock(WorldData.class);
        when(data.getLoadedPlayerTag()).thenReturn(tag);
        when(server.getWorldData()).thenReturn(data);
    }

    private static PredictionDiskCache.Key record(BlockPos at) {
        return PredictionDiskCache.Key.voxels(Math.floorDiv(at.getX(), 64), Math.floorDiv(at.getZ(), 64), 0);
    }

    private static Set<?> readAhead(PredictionDiskCache disk) throws Exception {
        // The answer, the header probes and the reads follow each other on one thread.
        for (int step = 0; step < 4; step++) {
            disk.flush();
            PredictionCacheTestFiles.awaitBackgroundClose();
        }
        var field = PredictionDiskCache.class.getDeclaredField("readAhead");
        field.setAccessible(true);
        return Set.copyOf(((Map<?, ?>) field.get(disk)).keySet());
    }

    private void settle() throws Exception {
        do {
            for (Runnable task; (task = clientTasks.poll()) != null; ) task.run();
            onDecoder();
            PredictionResources.awaitRetired();
        } while (!clientTasks.isEmpty());
    }

    private static void onDecoder() throws Exception {
        ((ExecutorService) state("PROFILE_DECODER")).submit(() -> { }).get(60, TimeUnit.SECONDS);
    }

    private static Object state(String name) throws Exception {
        var field = ClientPredictionState.class.getDeclaredField(name);
        field.setAccessible(true);
        return field.get(null);
    }

    private static Object instance(Object value) throws Exception {
        var field = Minecraft.class.getDeclaredField("instance");
        field.setAccessible(true);
        Object previous = field.get(null);
        field.set(null, value);
        return previous;
    }
}
