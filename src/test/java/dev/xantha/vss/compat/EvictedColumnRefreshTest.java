package dev.xantha.vss.compat;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

import dev.xantha.vss.common.PositionUtil;
import dev.xantha.vss.networking.VSSNetworking;
import dev.xantha.vss.networking.client.LodRequestManager;
import dev.xantha.vss.networking.payloads.BatchChunkRequestC2SPayload;
import dev.xantha.vss.networking.payloads.SessionConfigS2CPayload;
import dev.xantha.vss.testutil.MinecraftTestBootstrap;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.MockedStatic;

/** What a client asks for after Voxy's full queue evicted sections of columns it had received. */
class EvictedColumnRefreshTest {
    private static final long STAMP = 1_000L;
    private static final int[] SECTIONS = {0};
    @TempDir Path game;
    private final Minecraft minecraft = mock(Minecraft.class);
    private final List<Request> sent = new ArrayList<>();
    private MockedStatic<VSSNetworking> network;
    private Object previousMinecraft;
    private VoxyIngestBytecodeTest.Probe voxy;
    private LodRequestManager manager;

    private record Request(int id, long position, long timestamp, boolean generation, boolean probe) { }
    private interface Ingest { boolean run() throws Throwable; }

    @BeforeAll static void bootstrap() throws Exception {
        if (net.neoforged.fml.loading.FMLPaths.GAMEDIR.get() == null)
            net.neoforged.fml.loading.FMLPaths.loadAbsolutePaths(Files.createTempDirectory("vss-evicted"));
        MinecraftTestBootstrap.initialize();
    }

    @BeforeEach void join() throws Exception {
        minecraft.player = mock(LocalPlayer.class);
        enter(Level.OVERWORLD);
        field(Minecraft.class, "gameDirectory").set(minecraft, game.toFile());
        previousMinecraft = field(Minecraft.class, "instance").get(null);
        field(Minecraft.class, "instance").set(null, minecraft);
        network = mockStatic(VSSNetworking.class);
        network.when(() -> VSSNetworking.sendToServer(any())).thenAnswer(call -> {
            if (call.getArgument(0) instanceof BatchChunkRequestC2SPayload batch)
                for (int i = 0; i < batch.count(); i++) sent.add(new Request(batch.requestIds()[i], batch.packedPositions()[i],
                        batch.clientTimestamps()[i], batch.allowGeneration()[i], batch.cacheProbe()[i]));
            return null;
        });
        startWorld(64);
    }

    @AfterEach void leave() throws Exception {
        manager.disconnect();
        VoxyIngestTracker.resetWorld();
        network.close();
        field(Minecraft.class, "instance").set(null, previousMinecraft);
        forgetPresence();
    }

    @Test void anEvictedColumnIsAskedForExactlyOnceAfterTheQueueIsEmpty() throws Throwable {
        for (int x = 0; x < 3; x++) receive(x, STAMP); // The third section evicts the first.
        voxy.process();
        ticks(20);
        assertEquals(List.of(), requestsFor(0), "Voxy still has sections to do");

        drain();
        ticks(1);
        assertEquals(1, requestsFor(0).size());
        Request again = requestsFor(0).get(0);
        assertTrue(again.timestamp > 0 && again.timestamp < STAMP, "the server only answers a client that has an older column");
        assertFalse(again.generation || again.probe);

        assertEquals(LodRequestManager.ColumnProcessingResult.APPLIED, answer(again, STAMP));
        ticks(40);
        drain();
        ticks(40);
        assertEquals(1, requestsFor(0).size());
        for (int x = 1; x < 3; x++) assertEquals(List.of(), requestsFor(x));
    }

    @Test void aColumnThatIsEvictedEveryTimeWaitsLongerEachTime() throws Throwable {
        receive(0, STAMP);
        evict();
        drain();
        long asked = System.nanoTime();
        ticks(1);
        assertEquals(1, requestsFor(0).size());
        for (long waitMillis = 1_000; waitMillis <= 2_000; waitMillis *= 2) {
            int before = requestsFor(0).size();
            answer(requestsFor(0).get(before - 1), STAMP);
            evict();
            drain();
            long tick;
            do {
                Thread.sleep(5);
                tick = System.nanoTime();
                assertTrue(tick - asked < 30_000_000_000L, "never asked for again");
                ticks(1);
            } while (requestsFor(0).size() == before);
            assertTrue(System.nanoTime() - asked >= waitMillis * 1_000_000, "asked again within " + waitMillis + " ms");
            assertEquals(before + 1, requestsFor(0).size());
            asked = tick;
        }
    }

    @Test void aLongListIsAskedForInPartsThatCannotFillTheQueueAgain() throws Throwable {
        for (int x = -40; x < 40; x++) {
            receive(x, STAMP);
            evict();
            drain();
        }
        ticks(40);
        var first = refreshes();
        assertEquals(64, first.size());
        for (Request request : first) deliver(request.id, request.position, STAMP, () -> true);
        ticks(40);
        assertEquals(80, refreshes().size());
        assertEquals(80, refreshes().stream().map(Request::position).distinct().count());
    }

    @Test void withoutAnEvictionEveryRequestStaysTheSame() throws Throwable {
        startAgain(6);
        List<Request> untouched = requestsWhile(false);
        startAgain(6);
        List<Request> busy = requestsWhile(true);
        assertTrue(untouched.size() > 170, "every column once and the changed ones again");
        assertEquals(untouched, busy);
    }

    /** Several rounds of changes, with Voxy replacing one section by a newer copy and finishing, or without any Voxy work. */
    private List<Request> requestsWhile(boolean voxyWorks) throws Throwable {
        sent.clear();
        long[] changing = {PositionUtil.packPosition(0, 0), PositionUtil.packPosition(1, 0)};
        int answered = 0;
        for (int round = 0; round < 6; round++) {
            long stamp = STAMP + round;
            if (round > 0) manager.onDirtyColumns(changing, new long[] {stamp, stamp});
            ticks(3);
            while (answered < sent.size()) {
                Request request = sent.get(answered++);
                int x = PositionUtil.unpackX(request.position);
                boolean ingest = voxyWorks && (request.position == changing[0] || request.position == changing[1]);
                deliver(request.id, request.position, stamp,
                        () -> !ingest || voxy.offer(new Object(), x) && voxy.offer(new Object(), x));
            }
            ticks(3);
            drain();
            ticks(3);
        }
        return List.copyOf(sent);
    }

    @Test void aNewerDeliveryMakesTheExtraRequestUnnecessary() throws Throwable {
        for (int x = 0; x < 3; x++) receive(x, STAMP);
        drain();
        receive(0, STAMP + 1);
        drain();
        ticks(40);
        assertEquals(List.of(), requestsFor(0));
    }

    /** The terrain add-on refuses a column whose section was dropped while it was being submitted. */
    @Test void aRefusedDeliveryIsRetriedOnceAndNotAskedForTwice() throws Throwable {
        ticks(1);
        for (int x = 0; x < 3; x++) answer(requestsFor(x).get(0), STAMP); // The third section evicts the first.
        Request refused = requestsFor(3).get(0);
        assertEquals(LodRequestManager.ColumnProcessingResult.FAILED, deliver(refused.id, refused.position, STAMP, () -> {
            assertTrue(voxy.offer(new Object(), 3));
            return VoxyIngestTracker.pendingColumn(3, 0);
        }));
        drain();
        long start = System.nanoTime();
        while (requestsFor(3).size() == 1) {
            assertTrue(System.nanoTime() - start < 30_000_000_000L, "never retried");
            Thread.sleep(5);
            ticks(1);
        }
        ticks(40);
        assertEquals(2, requestsFor(3).size());
        assertEquals(2, requestsFor(0).size());
    }

    @Test void anotherDimensionNeverAsksForWhatWasLostInTheLastOne() throws Throwable {
        for (int x = 0; x < 3; x++) receive(x, STAMP); // Evicts 0 before the change.
        voxy.process();
        ticks(1);
        sent.clear();
        enter(Level.NETHER);
        ticks(1);
        voxy.offerNative(new Object(), 50); // Evicts 1 after it.
        for (int x = 0; x < 3; x++) {
            Request ordinary = requestsFor(x).get(0);
            assertEquals(LodRequestManager.ColumnProcessingResult.APPLIED,
                    deliver(ordinary.id, ordinary.position, STAMP, () -> true));
        }
        sent.clear();
        drain();
        ticks(40);
        for (int x = 0; x < 3; x++) assertEquals(List.of(), requestsFor(x));
    }

    @Test void leavingTheWorldKeepsNothingAndWithoutASessionNothingIsAsked() throws Throwable {
        for (int x = 0; x < 3; x++) receive(x, STAMP);
        drain();
        manager.disconnect();
        ticks(40);
        assertEquals(List.of(), sent);

        startAgain(64);
        for (int x = 0; x < 3; x++) push(x, STAMP, () -> true);
        ticks(40);
        for (int x = 0; x < 3; x++) assertEquals(List.of(), requestsFor(x));
    }

    private void startAgain(int distance) throws Exception {
        manager.disconnect();
        VoxyIngestTracker.resetWorld();
        startWorld(distance);
    }

    private void startWorld(int distance) throws Exception {
        forgetPresence();
        voxy = VoxyIngestBytecodeTest.fixture();
        manager = new LodRequestManager("evicted");
        manager.onSessionConfig(new SessionConfigS2CPayload(1, true, distance, 0, 0, 0, 0, 0, 0, false, 0L, 1L));
    }

    private void enter(ResourceKey<Level> dimension) {
        var level = mock(ClientLevel.class);
        when(level.dimension()).thenReturn(dimension);
        minecraft.level = level;
    }

    private void receive(int x, long timestamp) { push(x, timestamp, () -> voxy.offer(new Object(), x)); }

    /** A column the server sends by itself, as long as the client has not asked for it yet. */
    private void push(int x, long timestamp, Ingest ingest) {
        assertEquals(LodRequestManager.ColumnProcessingResult.APPLIED, deliver(-1, PositionUtil.packPosition(x, 0), timestamp, ingest));
    }

    private LodRequestManager.ColumnProcessingResult answer(Request request, long timestamp) {
        return deliver(request.id, request.position, timestamp,
                () -> voxy.offer(new Object(), PositionUtil.unpackX(request.position)));
    }

    private LodRequestManager.ColumnProcessingResult deliver(int id, long position, long timestamp, Ingest ingest) {
        return manager.processColumnIfCurrent(id, minecraft.level.dimension(), PositionUtil.unpackX(position),
                PositionUtil.unpackZ(position), timestamp, SECTIONS, () -> {
                    try { return ingest.run(); }
                    catch (Throwable failure) { throw new AssertionError(failure); }
                });
    }

    /** Two sections of Voxy's own push the only waiting one out. */
    private void evict() throws Throwable {
        voxy.offerNative(new Object(), 100);
        voxy.offerNative(new Object(), 101);
    }

    private void drain() throws Throwable { while (voxy.queued().get() > 0) voxy.process(); }

    private void ticks(int count) { for (int i = 0; i < count; i++) manager.tick(); }

    private List<Request> requestsFor(int x) {
        return sent.stream().filter(request -> request.position == PositionUtil.packPosition(x, 0)).toList();
    }

    /** Requests for columns the client has already. */
    private List<Request> refreshes() { return sent.stream().filter(request -> request.timestamp > 0).toList(); }

    private static void forgetPresence() throws Exception {
        Class<?> cache = Class.forName("dev.xantha.vss.networking.client.ClientLodPresenceCache");
        ((Map<?, ?>) field(cache, "scopes").get(null)).clear();
        field(cache, "loaded").setBoolean(null, true); // Nothing is read from the game directory.
        field(cache, "updatesSinceSave").setInt(null, 0);
        field(cache, "lastSaveNanos").setLong(null, System.nanoTime());
    }

    private static Field field(Class<?> type, String name) throws Exception {
        Field field = type.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }
}
