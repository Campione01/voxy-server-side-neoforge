package dev.xantha.vss.client.prediction;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mockStatic;

import dev.xantha.vss.common.worldgen.FreeTerraForgedVariant;
import java.io.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.*;

public class PredictionYieldGridTest {
    @BeforeAll static void bootstrap() { ClientTerrainSamplerTest.bootstrapMinecraft(); }

    private static final int START = -129, SIZE = 4, STEP = 64;

    // Exercise the actual Legacy readStorage + lookup method handles without a game instance.
    public static final class Context {
        public final Storage cache = new Storage();
    }

    public static final class Storage {
        int provides;
        public Tile provideAtChunk(int chunkX, int chunkZ) {
            provides++;
            return new Tile(chunkX >> 3, chunkZ >> 3);
        }
    }

    public record Tile(int tx, int tz) {
        public int lookup(int x, int z) {
            assertEquals(Math.floorDiv(x, 128), tx);
            assertEquals(Math.floorDiv(z, 128), tz);
            return Math.floorMod(31*x + z, 190);
        }
    }

    private static FreeTerraForgedCells cells(Context context) throws ReflectiveOperationException {
        try (var variant = mockStatic(FreeTerraForgedVariant.class)) {
            variant.when(() -> FreeTerraForgedVariant.fromClass(Context.class)).thenReturn(FreeTerraForgedVariant.LEGACY);
            return new FreeTerraForgedCells(context);
        }
    }

    private static PredictionSurfaceTerrainSampler backend(Context context, FreeTerraForgedSamples cache)
            throws ReflectiveOperationException {
        var cells = cells(context);
        return new PredictionSurfaceTerrainSampler(new ClientTerrainSampler(42, PredictionTeleportLoadingTest.PROFILE) {
            @Override boolean sampleLodGridRequest(int x, int z, int step, int size, ClientColumnSample[] samples,
                                                   boolean preview, BooleanSupplier current) {
                return FreeTerraForgedGrid.sample(x,z,step,size,size,samples,0,size,current,(bx,bz) ->
                        cache.get(bx, bz, () -> {
                            // An optional missing neighbour has a non-loading answer.
                            if (bx == 63 && bz == START) return PredictionVoxelFixtures.sample(88);
                            return PredictionVoxelFixtures.sample((int) cells.cellAt(bx,bz));
                        }));
            }
        });
    }

    private static byte[] bytes(ClientColumnSample[] samples) throws IOException {
        var buffer = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(buffer)) {
            for (var sample : samples) PredictionSampleStore.writeSample(out, sample);
        }
        return buffer.toByteArray();
    }

    @Test void yieldingEachFilteredMissPreservesGridBytesAcrossNegativeTilesAndCaptures() throws Exception {
        var target = new ClientColumnSample[SIZE*SIZE];
        var complete = PredictionVoxelFixtures.sample(71);
        var captured = PredictionWallEvidenceTest.captured(93);
        target[1] = complete;
        target[2] = captured;
        var reference = target.clone();
        reference[4] = captured;
        var sync = new Context();
        try (var cache = new FreeTerraForgedSamples(32); var backend = backend(sync,cache)) {
            cache.get(START,START,() -> PredictionVoxelFixtures.sample(77));
            assertTrue(backend.sampleLodGridRequest(START,START,STEP,SIZE,reference,true,()->true));
            assertEquals(11, sync.cache.provides);
        }

        var context = new Context();
        var transferred = new HashSet<Integer>();
        var consumed = new HashSet<Integer>();
        try (var cache = new FreeTerraForgedSamples(32); var backend = backend(context,cache)) {
            cache.get(START,START,() -> PredictionVoxelFixtures.sample(77));
            PredictionGridWait.Reader reader = (storage, x, z, index, surrender) -> {
                assertSame(context.cache, storage);
                assertEquals(START + (index%SIZE)*STEP, x);
                assertEquals(START + (index/SIZE)*STEP, z);
                assertTrue(index >= 4, "no transfer on a cache hit, filled cell or non-loading probe");
                if (transferred.add(index)) {
                    assertTrue(surrender.getAsBoolean());
                    throw new PredictionGridWait.Yield();
                }
                assertTrue(consumed.add(index), "a completed cell must not be read again");
                return new Tile(x >> 7, z >> 7);
            };
            for (int i=4; i<target.length; i++) {
                try (var scope = PredictionGridWait.install(reader)) {
                    assertThrows(PredictionGridWait.Yield.class, () ->
                            backend.sampleLodGridRequest(START,START,STEP,SIZE,target,true,()->true));
                }
                assertTrue(transferred.contains(i));
                assertNull(target[i]);
                assertSame(complete,target[1]);
                assertSame(captured,target[2]);
                assertTrue(target[0].surfacePending());
                assertTrue(target[3].surfacePending());
                // A real capture supersedes the first pending coordinate.
                if (i == 4) target[i] = captured;
            }
            try (var scope = PredictionGridWait.install(reader)) {
                assertFalse(backend.sampleLodGridRequest(START,START,STEP,SIZE,target,true,()->false));
                assertNull(target[target.length-1]);
                assertTrue(backend.sampleLodGridRequest(START,START,STEP,SIZE,target,true,()->true));
            }
            assertEquals(11, consumed.size());
            assertFalse(consumed.contains(4));
            assertEquals(0, context.cache.provides);
            assertTrue(cache.diagnostics().endsWith(",failures=0"), cache.diagnostics());
            var expected = bytes(reference);
            var actual = bytes(target);
            assertArrayEquals(expected, actual);
            System.out.println("GRID_EQUAL cells=" + target.length + " transfers=" + transferred.size()
                    + " consumed=" + consumed.size() + " bytes=" + actual.length);
        }
    }

    @Test void synchronousReaderKeepsTheOwnerAndReceivesExactlyOneAnswer() throws Exception {
        var context = new Context();
        var follower = new AtomicReference<Future<ClientColumnSample>>();
        var grid = new ClientColumnSample[1];
        try (var cache = new FreeTerraForgedSamples(2); var backend = backend(context,cache);
             var executor = Executors.newSingleThreadExecutor();
             var scope = PredictionGridWait.install((storage, x, z, index, surrender) -> {
                 follower.set(executor.submit(() -> cache.get(x,z,()->fail("duplicate owner"))));
                 long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                 while (cache.performanceSnapshot().get("waits") == 0 && System.nanoTime() < deadline)
                     Thread.sleep(1);
                 assertFalse(surrender.getAsBoolean(), "an existing reader needs this exact result");
                 return new Tile(x >> 7, z >> 7);
             })) {
            assertTrue(backend.sampleLodGridRequest(START,START,STEP,1,grid,true,()->true));
            assertNotNull(follower.get());
            var answer = follower.get().get(5,TimeUnit.SECONDS);
            assertSame(answer,cache.get(START,START,()->fail("answer was not cached")));
            assertEquals(PredictionSurfaceRefinement.basic(answer),grid[0]);
            assertEquals(0,context.cache.provides);
        }
    }
}
