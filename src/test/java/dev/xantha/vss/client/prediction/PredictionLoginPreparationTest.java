package dev.xantha.vss.client.prediction;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import dev.xantha.vss.api.VSSApi;
import dev.xantha.vss.api.VoxelColumnConsumer;
import dev.xantha.vss.config.VSSClientConfig;
import dev.xantha.vss.networking.client.VSSClientNetworking;
import dev.xantha.vss.networking.payloads.WorldgenProfileS2CPayload;
import dev.xantha.vss.networking.payloads.WorldgenProfileS2CPayload.DimensionProfile;
import dev.xantha.vss.networking.server.VSSServerNetworking;
import java.io.IOException;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.core.BlockPos;
import net.minecraft.network.Connection;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.storage.LevelResource;
import net.neoforged.neoforge.client.event.ClientPlayerNetworkEvent;
import net.neoforged.neoforge.event.level.LevelEvent;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedStatic;

/** A run started at login shows nothing by itself: the server's packet adopts it, and everything else drops it whole. */
class PredictionLoginPreparationTest {
    private static DimensionProfile overworld;
    @TempDir Path world;
    private final BlockingQueue<Runnable> clientTasks = new LinkedBlockingQueue<>();
    private final AtomicInteger prepares = new AtomicInteger(), decodes = new AtomicInteger(), closedSamplers = new AtomicInteger();
    private final List<ClientWorldgenProfileDecoder.Session> sessions = new CopyOnWriteArrayList<>();
    private final Minecraft minecraft = mock(Minecraft.class);
    private final IntegratedServer server = mock(IntegratedServer.class);
    private MockedStatic<ClientWorldgenProfileDecoder> decoders;
    private Object previousMinecraft;
    private boolean enabled, loading, remember, receive;
    /** What decoding this dimension does; replaced by the tests that stop or fail in it. */
    private volatile Decode decode = (active, cached, ready) -> {
        // A server without an address has no cache folder, and its decode gets no place to show one.
        if (cached != null) cached.accept(Level.OVERWORLD, PredictionCacheStartupTest.cacheSampler(overworld));
        ready.accept(Level.OVERWORLD, generator());
    };
    private volatile IOException unprepared;
    private volatile boolean unsupported, realDecoder;

    private interface Decode {
        void run(BooleanSupplier active, BiConsumer<ResourceKey<Level>, ClientTerrainSampler> cached,
                BiConsumer<ResourceKey<Level>, ClientTerrainSampler> ready) throws Exception;
    }

    @BeforeAll static void bootstrap() {
        ClientTerrainSamplerTest.bootstrapMinecraft();
        overworld = new DimensionProfile(Level.OVERWORLD.location(), 42, -64, 384, "noise", "minecraft:overworld", 1);
    }

    @BeforeEach void joinASavedWorld() throws Exception {
        enabled = VSSClientConfig.CONFIG.enablePrediction;
        loading = VSSClientConfig.CONFIG.enablePredictionLoading;
        remember = VSSClientConfig.CONFIG.rememberTerrain;
        receive = VSSClientConfig.CONFIG.receiveServerLods;
        VSSClientConfig.CONFIG.enablePrediction = VSSClientConfig.CONFIG.enablePredictionLoading = true;
        VSSClientConfig.CONFIG.rememberTerrain = VSSClientConfig.CONFIG.receiveServerLods = true;
        ClientPredictionState.clear();
        minecraft.level = level();
        minecraft.player = mock(LocalPlayer.class);
        var game = Minecraft.class.getDeclaredField("gameDirectory");
        game.setAccessible(true);
        game.set(minecraft, world.resolve("game").toFile());
        var connection = mock(ClientPacketListener.class);
        when(minecraft.getConnection()).thenReturn(connection);
        when(minecraft.getSingleplayerServer()).thenReturn(server);
        when(server.getWorldPath(LevelResource.ROOT)).thenReturn(world.resolve("save"));
        doAnswer(call -> { clientTasks.add(call.getArgument(0)); return null; }).when(minecraft).execute(any(Runnable.class));
        previousMinecraft = field(Minecraft.class, "instance", minecraft);
        try (var disk = PredictionCacheStorage.current().open(new ClientTerrainSampler(42, overworld))) { assertNotNull(disk); }
        // A static mock belongs to the thread that opened it, and registries are decoded on the decoder thread.
        onDecoder(() -> {
            decoders = mockStatic(ClientWorldgenProfileDecoder.class, CALLS_REAL_METHODS);
            decoders.when(() -> ClientWorldgenProfileDecoder.prepare(any(), any(), any(), any())).thenAnswer(call -> {
                prepares.incrementAndGet();
                if (unprepared != null) throw unprepared;
                // Without a snapshot the backends alone decide; the decoder itself is the real one.
                if (realDecoder) return new ClientWorldgenProfileDecoder.Session(call.getArgument(0),
                        net.minecraft.core.RegistryAccess.EMPTY, new com.google.gson.JsonObject(), null, null, () -> "test");
                var session = mock(ClientWorldgenProfileDecoder.Session.class);
                doAnswer(decoding -> {
                    decodes.incrementAndGet();
                    decode.run(decoding.getArgument(1), decoding.getArgument(3), decoding.getArgument(2));
                    return null;
                }).when(session).decode(any(), any(), any(), any());
                when(session.unsupported(Level.OVERWORLD)).thenReturn(unsupported);
                sessions.add(session);
                return session;
            });
            return null;
        });
    }

    @AfterEach void leave() throws Exception {
        ClientPredictionState.clear();
        settle();
        onDecoder(() -> { decoders.close(); return null; });
        field(Minecraft.class, "instance", previousMinecraft);
        VSSClientConfig.CONFIG.enablePrediction = enabled;
        VSSClientConfig.CONFIG.enablePredictionLoading = loading;
        VSSClientConfig.CONFIG.rememberTerrain = remember;
        VSSClientConfig.CONFIG.receiveServerLods = receive;
    }

    @Test void nothingShowsBeforeThePacketAndNothingIsDecodedTwiceAfterIt() throws Exception {
        ClientPredictionState.prepareAtLogin(profile(1, 42), null, new CompletableFuture<>());
        onDecoder(() -> null);
        assertEquals(1, decodes.get());
        assertTrue(clientTasks.isEmpty(), "a frozen client thread must not find a queue of installations");
        assertInvisible();

        ClientPredictionState.accept(profile(2, 42));
        settle();
        var manager = managers().get(Level.OVERWORLD);
        assertTrue(manager.generationReady());
        assertEquals(true, state("profileReady"));
        assertEquals(2L, state("revision"));
        assertEquals(false, state("dimensionInitializing"));
        assertNull(state("loginRun"));

        ClientPredictionState.accept(profile(2, 42));
        settle();
        assertSame(manager, managers().get(Level.OVERWORLD));
        assertEquals(1, prepares.get());
        assertEquals(1, decodes.get());
        assertEquals(0, closedSamplers.get());
    }

    @Test void aPacketDuringTheRunShowsTheCacheBeforeTheGeneratorIsReady() throws Exception {
        var opened = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        decode = (active, cached, ready) -> {
            cached.accept(Level.OVERWORLD, PredictionCacheStartupTest.cacheSampler(overworld));
            opened.countDown();
            assertTrue(resume.await(10, TimeUnit.SECONDS));
            ready.accept(Level.OVERWORLD, generator());
        };
        try {
            ClientPredictionState.prepareAtLogin(profile(1, 42), null, new CompletableFuture<>());
            assertTrue(opened.await(10, TimeUnit.SECONDS));
            assertInvisible();
            ClientPredictionState.accept(profile(1, 42));
            runClientTasks();
            var early = managers().get(Level.OVERWORLD);
            assertFalse(early.generationReady());
            assertEquals(true, state("dimensionInitializing"), "ticks must not start a second decode beside the run");
            resume.countDown();
            settle();
            assertSame(early, managers().get(Level.OVERWORLD));
            assertTrue(early.generationReady());
            assertEquals(1, decodes.get());
        } finally { resume.countDown(); }
    }

    private enum End { LOGOUT, LEVEL_UNLOAD, NEW_TAGS, OTHER_WORLD }

    @ParameterizedTest @EnumSource(End.class) void aFinishedRunThatIsNotConfirmedLeavesNothingOpen(End end) throws Exception {
        ClientPredictionState.prepareAtLogin(profile(1, 42), null, new CompletableFuture<>());
        onDecoder(() -> null);
        endRun(end);
        assertDropped(end, 1);
    }

    @ParameterizedTest @EnumSource(End.class) void aRunEndedWhileDecodingStopsAndLeavesNothingOpen(End end) throws Exception {
        var opened = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        var whole = decode;
        decode = (active, cached, ready) -> {
            cached.accept(Level.OVERWORLD, PredictionCacheStartupTest.cacheSampler(overworld));
            opened.countDown();
            assertTrue(resume.await(10, TimeUnit.SECONDS));
            ClientWorldgenProfileDecoder.checkActive(active);
            fail("a dropped run must not go on to its generator");
        };
        try {
            ClientPredictionState.prepareAtLogin(profile(1, 42), null, new CompletableFuture<>());
            assertTrue(opened.await(10, TimeUnit.SECONDS));
            endRun(end);
            decode = whole;
            resume.countDown();
            assertDropped(end, 0);
        } finally { resume.countDown(); }
    }

    /** Minecraft.disconnect empties the client's task queue, and only then announces the logout. */
    @ParameterizedTest @ValueSource(strings = {"login run", "registries", "dimension"})
    void installationsDroppedByTheDisconnectAreClosed(String waiting) throws Exception {
        if (waiting.equals("login run")) ClientPredictionState.prepareAtLogin(profile(1, 42), null, new CompletableFuture<>());
        onDecoder(() -> null);
        ClientPredictionState.accept(profile(1, 42));
        onDecoder(() -> null);
        if (waiting.equals("dimension")) {
            runClientTasks();
            onDecoder(() -> null);
        }
        assertFalse(clientTasks.isEmpty());
        clientTasks.clear();
        VSSClientNetworking.onClientLogout(null);
        settle();
        verify(sessions.get(0)).close();
        assertEquals(waiting.equals("registries") ? 0 : 1, closedSamplers.get());
        assertInvisible();
        assertTrue(((Set<?>) state("clientTasks")).isEmpty());
        assertEquals(1, prepares.get());
    }

    private void endRun(End end) {
        switch (end) {
            case LOGOUT -> ClientPredictionState.clear();
            case LEVEL_UNLOAD -> VSSClientNetworking.onClientLevelUnload(new LevelEvent.Unload(minecraft.level));
            case NEW_TAGS -> ClientPredictionState.tagsChanged();
            case OTHER_WORLD -> ClientPredictionState.accept(profile(1, 43));
        }
    }

    /** The cache folder is deleted after each test, which fails on Windows while any cache is still open. */
    private void assertDropped(End end, int samplersOfTheRun) throws Exception {
        settle();
        assertNull(state("loginRun"));
        verify(sessions.get(0)).close();
        assertEquals(samplersOfTheRun, closedSamplers.get());
        if (end != End.OTHER_WORLD) {
            assertInvisible();
            assertEquals(1, prepares.get());
            minecraft.level = level();
            ClientPredictionState.accept(profile(1, 42));
            settle();
        }
        assertEquals(2, prepares.get(), "the packet starts from nothing");
        assertTrue(managers().get(Level.OVERWORLD).generationReady());
        assertEquals(samplersOfTheRun, closedSamplers.get());
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void aRunThatFailedIsRepeatedFromThePacketAsIfThereHadBeenNone(boolean decoding) throws Exception {
        var whole = decode;
        if (decoding) decode = (active, cached, ready) -> {
            cached.accept(Level.OVERWORLD, PredictionCacheStartupTest.cacheSampler(overworld));
            throw new IllegalStateException("not ready at login");
        };
        else unprepared = new IOException("not ready at login");
        ClientPredictionState.prepareAtLogin(profile(1, 42), null, new CompletableFuture<>());
        onDecoder(() -> null);
        assertInvisible();
        decode = whole;
        unprepared = null;
        ClientPredictionState.accept(profile(1, 42));
        settle();
        assertEquals(2, prepares.get());
        assertTrue(managers().get(Level.OVERWORLD).generationReady());
        assertNull(state("loginRun"));
        assertEquals(false, state("dimensionInitializing"));
    }

    @Test void theMaintenanceDelayStartsWhenTheCacheIsInstalled() throws Exception {
        var storage = PredictionCacheStorage.current();
        var draft = spy(PredictionCacheStartupTest.cacheSampler(overworld));
        var disk = mock(PredictionDiskCache.class,
                org.mockito.AdditionalAnswers.delegatesTo(storage.openExisting(draft)));
        decode = (active, cached, ready) -> {
            doReturn(disk).when(draft).takePrepared();
            cached.accept(Level.OVERWORLD, draft);
            ready.accept(Level.OVERWORLD, generator());
        };
        ClientPredictionState.prepareAtLogin(profile(1, 42), null, new CompletableFuture<>());
        onDecoder(() -> null);
        verify(disk, never()).installed();
        ClientPredictionState.accept(profile(1, 42));
        settle();
        assertSame(disk, managers().get(Level.OVERWORLD).diskCache());
        verify(disk).installed();
    }

    /** The decoder only logs both failures. Another mod's data may simply not have been there at login. */
    @ParameterizedTest @ValueSource(strings = {"backend", "reconstruction", "unknown generator"})
    void onlyAFailureIsDecodedAgain(String cause) throws Exception {
        realDecoder = true;
        var opens = new AtomicInteger();
        PredictionTerrainBackends.register(new PredictionTerrainBackend() {
            @Override public String id() { return "test:login"; }
            @Override public int priority() { return Integer.MAX_VALUE; }
            @Override public Optional<ClientTerrainSampler> open(DimensionProfile profile, long seed,
                                                                 net.minecraft.core.RegistryAccess registries) {
                boolean login = opens.incrementAndGet() == 1;
                if (cause.equals("unknown generator")) return Optional.empty();
                if (!login) return Optional.of(generator());
                if (cause.equals("backend")) throw new IllegalStateException("not ready at login");
                return Optional.of(new ClientTerrainSampler(42, overworld) {
                    @Override void bindDimensionType(com.google.gson.JsonObject root) {
                        throw new IllegalStateException("not ready at login");
                    }
                });
            }
        });
        try {
            ClientPredictionState.prepareAtLogin(profile(1, 42), null, new CompletableFuture<>());
            onDecoder(() -> null);
            assertEquals(1, opens.get());
            ClientPredictionState.accept(profile(1, 42));
            settle();
            boolean again = !cause.equals("unknown generator");
            assertEquals(again ? 2 : 1, opens.get());
            assertEquals(again ? 2 : 1, prepares.get());
            var manager = managers().get(Level.OVERWORLD);
            assertEquals(again, manager != null && manager.generationReady());
            assertNull(state("loginRun"));
            assertEquals(false, state("dimensionInitializing"));
        } finally { PredictionTerrainBackends.unregister("test:login"); }
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void aDimensionWithoutAGeneratorIsNotDecodedTwice(boolean cache) throws Exception {
        unsupported = true;
        decode = (active, cached, ready) -> {
            if (cache) cached.accept(Level.OVERWORLD, PredictionCacheStartupTest.cacheSampler(overworld));
        };
        ClientPredictionState.prepareAtLogin(profile(1, 42), null, new CompletableFuture<>());
        onDecoder(() -> null);
        ClientPredictionState.accept(profile(1, 42));
        runClientTasks();
        var shown = managers().get(Level.OVERWORLD);
        assertEquals(cache, shown != null);
        settle();
        assertEquals(1, decodes.get());
        assertEquals(1, prepares.get());
        assertSame(shown, managers().get(Level.OVERWORLD), "the cache stays on screen");
        assertNull(state("loginRun"));
        assertEquals(false, state("dimensionInitializing"));
    }

    private enum Login { REMOTE, OPEN_TO_LAN_GUEST, NO_FINISHED_PROFILE, LOADING_OFF, HOST }

    @ParameterizedTest @EnumSource(Login.class) void onlyAHostWithAFinishedProfilePreparesAtLogin(Login login) throws Exception {
        var connection = mock(Connection.class);
        when(connection.isMemoryConnection()).thenReturn(login != Login.REMOTE && login != Login.OPEN_TO_LAN_GUEST);
        if (login == Login.REMOTE) when(minecraft.getSingleplayerServer()).thenReturn(null);
        if (login == Login.LOADING_OFF) VSSClientConfig.CONFIG.enablePredictionLoading = false;
        // The integrated server has not answered yet: the run must not wait for it.
        when(server.submit(any(Supplier.class))).thenReturn(new CompletableFuture<BlockPos>());
        // A world made from the command line has no saved player.
        when(server.getWorldData()).thenReturn(mock(net.minecraft.world.level.storage.WorldData.class));
        var consumer = mock(VoxelColumnConsumer.class);
        VSSApi.registerColumnConsumer(consumer);
        try (var profiles = mockStatic(VSSServerNetworking.class)) {
            profiles.when(() -> VSSServerNetworking.finishedWorldgenProfile(server, Level.OVERWORLD))
                    .thenReturn(login == Login.NO_FINISHED_PROFILE ? null : profile(1, 42));
            VSSClientNetworking.onClientLogin(new ClientPlayerNetworkEvent.LoggingIn(null, minecraft.player, connection));
            onDecoder(() -> null);
            assertEquals(login == Login.HOST ? 1 : 0, decodes.get());
            assertEquals(login == Login.HOST, state("loginRun") != null);
            assertInvisible();
            VSSClientConfig.CONFIG.enablePredictionLoading = true;
            ClientPredictionState.accept(profile(1, 42));
            settle();
            assertEquals(1, decodes.get());
            assertTrue(managers().get(Level.OVERWORLD).generationReady());
        } finally {
            VSSApi.removeColumnConsumer(consumer);
            VSSClientNetworking.stopClientSessionForWorldShutdown();
        }
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void theReadAheadStartsOnlyFromAKnownPosition(boolean known) throws Exception {
        var seen = new ArrayList<Object>();
        decode = (active, cached, ready) -> {
            var current = PredictionCacheSampler.Warmup.class.getDeclaredField("CURRENT");
            current.setAccessible(true);
            Object warmup = ((ThreadLocal<?>) current.get(null)).get();
            for (String name : List.of("located", "x", "z")) {
                var field = PredictionCacheSampler.Warmup.class.getDeclaredField(name);
                field.setAccessible(true);
                seen.add(field.get(warmup));
            }
            ready.accept(Level.OVERWORLD, generator());
        };
        ClientPredictionState.prepareAtLogin(profile(1, 42), known ? new BlockPos(17456, 80, -18588) : null,
                new CompletableFuture<>());
        onDecoder(() -> null);
        assertEquals(known ? List.of(true, 17456, -18588) : List.of(false, 0, 0), seen);
    }

    private void assertInvisible() throws Exception {
        assertTrue(managers().isEmpty());
        assertEquals(false, state("profileReady"));
        assertNull(state("acceptedProfile"));
        assertNull(state("preparedProfile"));
        assertEquals(false, state("dimensionInitializing"));
        assertTrue(((Set<?>) state("requestedDimensions")).isEmpty());
    }

    private ClientTerrainSampler generator() {
        return new ClientTerrainSampler(42, overworld) {
            @Override public void close() { super.close(); closedSamplers.incrementAndGet(); }
        };
    }
    private static WorldgenProfileS2CPayload profile(long revision, long seed) {
        return new WorldgenProfileS2CPayload(WorldgenProfileS2CPayload.FORMAT_VERSION, seed, revision, 0, 1, new byte[]{1},
                List.of(overworld));
    }
    private static ClientLevel level() {
        var level = mock(ClientLevel.class);
        when(level.dimension()).thenReturn(Level.OVERWORLD);
        return level;
    }
    /** Runs both threads until neither has work for the other; an installation can start another decode. */
    private void settle() throws Exception {
        do {
            runClientTasks();
            onDecoder(() -> null);
            PredictionResources.awaitRetired();
        } while (!clientTasks.isEmpty());
        onDecoder(() -> null);
    }
    private void runClientTasks() { for (Runnable task; (task = clientTasks.poll()) != null; ) task.run(); }
    private static void onDecoder(Callable<?> task) throws Exception {
        ((ExecutorService) state("PROFILE_DECODER")).submit(task).get(20, TimeUnit.SECONDS);
    }
    @SuppressWarnings("unchecked") private static Map<ResourceKey<Level>, PredictionTileManager> managers() throws Exception {
        return (Map<ResourceKey<Level>, PredictionTileManager>) state("MANAGERS");
    }
    private static Object state(String name) throws Exception {
        var field = ClientPredictionState.class.getDeclaredField(name);
        field.setAccessible(true);
        return field.get(null);
    }
    private static Object field(Class<?> type, String name, Object value) throws Exception {
        var field = type.getDeclaredField(name);
        field.setAccessible(true);
        Object previous = field.get(null);
        field.set(null, value);
        return previous;
    }
}
