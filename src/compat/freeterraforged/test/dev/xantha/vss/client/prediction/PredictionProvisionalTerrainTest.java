package dev.xantha.vss.client.prediction;

import static dev.xantha.vss.client.prediction.PredictionPlanningTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

import dev.xantha.vss.client.prediction.PredictionTileManager.PredictionTile;
import dev.xantha.vss.client.prediction.PredictionTileManager.PredictionTileKey;
import dev.xantha.vss.common.PositionUtil;
import dev.xantha.vss.config.VSSClientConfig;
import dev.xantha.vss.networking.payloads.WorldgenProfileS2CPayload.DimensionProfile;
import java.util.*;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.IntPredicate;
import java.util.function.Supplier;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.junit.jupiter.api.*;

/** Terrain whose rivers the generator has not decided is shown without them, and replaced once it has. */
@SuppressWarnings("unchecked")
class PredictionProvisionalTerrainTest {
    private static final long SECOND = TimeUnit.SECONDS.toNanos(1), NOT_COMING = Long.MAX_VALUE;
    private static final int RIGHT = 64, PROVISIONAL = 90;

    private interface Waits { Long nanos(int x, int z); }

    /** An add-on's wait that does what the test says and notes what it hears. */
    static final class News implements PredictionInputWait {
        volatile boolean arrived, closed;
        volatile int band = Integer.MAX_VALUE;
        volatile double playerX;
        volatile long forNanos;

        @Override public boolean arrived() { return arrived; }
        @Override public void wanted(int band, double playerX, double playerZ, long forNanos) {
            this.band = band;
            this.playerX = playerX;
            this.forNanos = forNanos;
        }
        @Override public PredictionInputWait and(PredictionInputWait other) {
            other.close();
            return this;
        }
        @Override public void close() { closed = true; }
    }

    /** Staged like RTF's world: ground first, the surface chunk by chunk. */
    private static final class World extends ClientTerrainSampler {
        final List<Long> reads = Collections.synchronizedList(new ArrayList<>());
        /** Null where a column is decided, else how long its input has been outstanding. */
        volatile Waits waits = (x, z) -> null;
        /** What tells when the input is there. An add-on that cannot tell gives null. */
        volatile Supplier<PredictionInputWait> told = () -> null;
        volatile World withoutRivers;
        volatile int firstAxis = 8;
        /** Whether the grid with a cell for every block takes the finished columns of whole chunks. */
        volatile boolean wholeChunks;
        private final int height, biome;
        private final List<String> biomes;

        World(int height, int biome, String... biomes) {
            super(42, new DimensionProfile(Level.OVERWORLD.location(), 42, -64, 384, "noise", "overworld", 77));
            this.height = height;
            this.biome = biome;
            this.biomes = List.of(biomes);
        }

        private void read(int x, int z) {
            reads.add(PositionUtil.packPosition(x, z));
            Long waited = waits.nanos(x, z);
            if (waited != null) throw waited == NOT_COMING ? PredictionWorkDeferred.unavailable() : PredictionWorkDeferred.awaiting(waited, told.get());
        }

        @Override int initialTerrainCellAxis(int lod) { return firstAxis; }
        @Override boolean supportsLodGrid() { return true; }
        @Override boolean stagedSurface() { return true; }
        @Override boolean supportsFarDecorations() { return true; }
        @Override boolean interiorTerrain() { return true; }
        @Override boolean basicInteriorTerrain() { return false; }
        @Override boolean preferChunkSurfaceGrid(int step) { return wholeChunks && step == 1; }
        @Override boolean sampleLodGridRequest(int x, int z, int step, int size, ClientColumnSample[] target,
                                               boolean preview, BooleanSupplier valid) {
            assertTrue(preview, "only previews leave the surface to the finish");
            return FreeTerraForgedGrid.sample(x, z, step, size, size, target, 0, size, valid, (bx, bz) -> {
                read(bx, bz);
                return PredictionSurfaceRefinement.basic(PredictionVoxelFixtures.sample(height).withBiomeIndex(biome));
            });
        }
        @Override ClientColumnSample sampleInterior(int x, int z) {
            read(x, z);
            return PredictionColumnVolume.sample(0, 96, y -> y < height ? PredictionMaterialPalette.stoneIndex() : -1, id -> 0)
                    .asSample().withBiomeIndex(biome);
        }
        @Override List<String> cacheBiomes() { return biomes; }
        @Override boolean snowAt(int index, BlockPos pos) { return false; }
        @Override ClientTerrainSampler provisional() { return withoutRivers; }
        @Override boolean decided(int minX, int minZ, int maxX, int maxZ) {
            for (int z = minZ; z <= maxZ; z += 64) for (int x = minX; x <= maxX; x += 64) if (waits.nanos(x, z) != null) return false;
            return true;
        }
    }

    private final PredictionCpuBudget cpu = PredictionCpuBudget.fixed(1);
    private final PredictionMemoryBudget memory = new PredictionMemoryBudget(
            512L * PredictionMemoryBudget.MIB, 0, () -> Long.MAX_VALUE, System::nanoTime, 1);
    private final World world = new World(RIGHT, 0, "minecraft:river", "minecraft:beach");
    private VSSClientConfig saved;
    private PredictionTileManager manager;
    private Map<PredictionTileKey, PredictionTile> ready;
    private Map<PredictionTileKey, Long> retries;

    @BeforeAll static void bootstrap() { ClientTerrainSamplerTest.bootstrapMinecraft(); }

    @BeforeEach void setup() throws Exception {
        saved = VSSClientConfig.CONFIG;
        VSSClientConfig.CONFIG = new VSSClientConfig();
        // The coarsest tiles are 1,024 blocks wide, 8 cells of 128, and theirs 512, 32 cells of 16 where a grid waits.
        VSSClientConfig.CONFIG.predictionDistanceBlocks = 1024;
        VSSClientConfig.CONFIG.predictionFarDecorations = true;
        VSSClientConfig.CONFIG.predictionExactDistanceBlocks = 1024;
        world.withoutRivers = new World(PROVISIONAL, 1, "minecraft:plains", "minecraft:river");
        manager = new PredictionTileManager(Level.OVERWORLD, world, memory, null, cpu);
        set(manager, "unifiedVoxy", true);
        ready = (Map<PredictionTileKey, PredictionTile>) get(manager, "ready");
        retries = (Map<PredictionTileKey, Long>) get(manager, "deferredUntil");
    }

    @AfterEach void cleanup() {
        manager.close();
        world.withoutRivers.close();
        VSSClientConfig.CONFIG = saved;
    }

    private Object call(String name, Object... args) throws Exception {
        var method = Arrays.stream(PredictionTileManager.class.getDeclaredMethods())
                .filter(m -> m.getName().equals(name) && m.getParameterCount() == args.length).findFirst().orElseThrow();
        method.setAccessible(true);
        return method.invoke(manager, args);
    }

    /** The first grid of a tile that the view asks for has this many cells along one side, and so does its last. */
    private PredictionTileKey want(int x, int z, int lod, int axis) throws Exception {
        var key = new PredictionTileKey(Level.OVERWORLD, x, z, lod);
        world.firstAxis = axis;
        ((Set<PredictionTileKey>) get(manager, "desiredKeys")).add(key);
        ((Set<PredictionTileKey>) get(manager, "terrainLeaves")).add(key);
        for (var name : List.of("terrainTargets", "ordinaryTargets")) {
            var targets = new HashMap<>((Map<PredictionTileKey, Integer>) get(manager, name));
            targets.put(key, axis);
            set(manager, name, Map.copyOf(targets));
        }
        return key;
    }

    /** A tile whose grid waits for its input, under a resident parent. */
    private PredictionTileKey wantFine() throws Exception {
        var parent = PredictionVoxelFixtures.tile(0, 0, 4, manager.layout());
        ready.putIfAbsent(parent.key(), parent);
        return want(0, 0, 3, 32);
    }

    /** One build through the real entry. Returns the resident tile, null while there is none. */
    private PredictionTile build(PredictionTileKey key) throws Exception {
        retries.clear();
        world.reads.clear();
        assertEquals("QUEUED", call("enqueue", key, 0, 0).toString());
        var workers = (ThreadPoolExecutor) get(manager, "executor");
        long deadline = System.nanoTime() + 15 * SECOND;
        while ((manager.pendingCount() != 0 || workers.getActiveCount() != 0 || !workers.getQueue().isEmpty())
                && System.nanoTime() < deadline) Thread.sleep(5);
        assertEquals(0, manager.pendingCount(), manager.surfaceDiagnostics());
        assertEquals(0, manager.failedTileCount(), manager.surfaceDiagnostics());
        assertEquals(0, memory.activeBuildCount());
        return ready.get(key);
    }

    private static PredictionProvisionalTerrain.Look look(PredictionTile tile) { return tile.data().provisional; }

    /** As if the tile had been trying for a minute and its next read were due. */
    private static void age(PredictionTile tile) throws Exception {
        long now = System.nanoTime();
        set(look(tile), "sinceNanos", now - 60 * SECOND);
        set(look(tile), "nextNanos", now);
    }

    /** Whether the tile is offered for its first plants when the renderer shows it far away. */
    private boolean wantsPlants(PredictionTileKey key) throws Exception {
        var shown = (Set<PredictionTileKey>) get(manager, "voxyDetailTargets");
        shown.add(key);
        set(manager, "cameraBlockX", -4000D);
        try { return (boolean) call("previewDemand", key); }
        finally {
            set(manager, "cameraBlockX", 0D);
            shown.remove(key);
        }
    }

    private static void assertColumns(PredictionTile tile, IntPredicate right) {
        int row = tile.cellAxis() + 1;
        for (int i = 0; i < tile.samples().length; i++) {
            var sample = tile.samples()[i];
            int x = tile.baseBlockX() + i % row * tile.spacingBlocks();
            assertEquals(right.test(x) ? RIGHT : PROVISIONAL, sample.surfaceY(), "x=" + x);
            assertEquals(!right.test(x), sample.terrainHint(), "x=" + x);
            assertEquals(0, sample.biomeIndex(), "the river of this world's own palette");
        }
    }

    @Test void coarseTileIsDrawnAtOnceWithoutAskingAndReplacedByTheRightOne() throws Exception {
        var key = want(0, 0, 4, 8);
        set(manager, "surfaceDesired", Set.of(key));
        world.waits = (x, z) -> 0L;
        var first = build(key);
        assertTrue(world.reads.isEmpty(), "the generator would hear about the horizon before the player's surroundings");
        assertColumns(first, x -> false);
        assertEquals(10 * 10, look(first).columns);
        assertTrue(first.data().hintedTerrain, "it must not reach the disk");
        assertFalse((boolean) call("surfaceBuildReady", key), "no plants on terrain that is about to move");
        assertFalse(wantsPlants(key), "what waits for the first plants would wait for minutes");
        assertEquals("DEFERRED", call("enqueue", key, 0, 0).toString(), "the next read is not due");

        world.waits = (x, z) -> 60 * SECOND;
        age(first);
        assertSame(first, build(key), "nothing new came of it");
        assertEquals(9, world.reads.size(), "one read is enough to learn that a square of 1,024 blocks waits");
        long pause = (long) get(look(first), "nextNanos") - System.nanoTime();
        assertTrue(pause > 25 * SECOND && pause <= 30 * SECOND, "next read in " + pause);

        world.waits = (x, z) -> null;
        age(first);
        var right = build(key);
        assertColumns(right, x -> true);
        assertNull(look(right));
        assertFalse(right.data().hintedTerrain);
        assertTrue(wantsPlants(key));
        for (int i = 0; i < 20 && PredictionSurfaceRefinement.pending(right); i++) right = build(key);
        assertTrue((boolean) call("surfaceBuildReady", key), manager.surfaceDiagnostics());
    }

    @Test void fineTileWaitsTenSecondsAndThenStandsInOnlyForWhatIsMissing() throws Exception {
        var key = wantFine();
        world.waits = (x, z) -> x >= 256 ? 9 * SECOND : null;
        assertNull(build(key));
        long left = retries.get(key) - System.nanoTime();
        assertTrue(left > 0 && left <= SECOND, "back when the patience ends, not in " + left);

        world.waits = (x, z) -> x >= 256 ? 10 * SECOND : null;
        var mixed = build(key);
        assertColumns(mixed, x -> x < 256);
        assertEquals(17 * 34, look(mixed).columns);
        for (long point : world.reads) assertTrue(PositionUtil.unpackX(point) >= 256, "a finished column was read again");

        // What the client has captured since cannot wait for the rest.
        ((Set<PredictionTileKey>) get(manager, "dirtyTiles")).add(key);
        world.waits = (x, z) -> x >= 256 ? 0L : null;
        var captured = build(key);
        assertNotSame(mixed, captured);
        assertColumns(captured, x -> x < 256);

        world.waits = (x, z) -> null;
        age(captured);
        var right = build(key);
        assertColumns(right, x -> true);
        assertNull(look(right));
    }

    @Test void inputThatIsNotComingIsNotWaitedForButLookedAtAgain() throws Exception {
        var key = wantFine();
        world.waits = (x, z) -> NOT_COMING;
        var tile = build(key);
        assertColumns(tile, x -> false);
        long pause = (long) get(look(tile), "nextNanos") - System.nanoTime();
        assertTrue(pause > 50 * SECOND && pause <= 60 * SECOND, "next read in " + pause);
        world.waits = (x, z) -> null;
        age(tile);
        assertColumns(build(key), x -> true);
    }

    @Test void rightTerrainStaysAtItsSpacing() throws Exception {
        var key = want(0, 0, 4, 8);
        var tile = build(key);
        for (int i = 0; i < 20 && PredictionSurfaceRefinement.pending(tile); i++) tile = build(key);
        assertColumns(tile, x -> true);
        ((Set<PredictionTileKey>) get(manager, "dirtyTiles")).add(key);
        world.waits = (x, z) -> NOT_COMING;
        assertSame(tile, build(key));
        assertFalse(world.reads.isEmpty(), "the border columns are not kept, so the build had to read");
    }

    // A distant tile that is no node of the renderer keeps a grid that is fine enough on screen.
    @Test void aGridThatIsFineEnoughOnScreenStillGetsItsRivers() throws Exception {
        var key = want(0, 0, 4, 8);
        var eye = new Vec3(-20_000, 80, 512);
        set(manager, "cameraBlockX", eye.x);
        set(manager, "cameraBlockZ", eye.z);
        set(manager, "workView", PredictionWorkView.rendered(PredictionVoxelFixtures.projection(70),
                new Matrix4f().lookAlong(1, 0, 0, 0, 1, 0), eye, new Vec3(1, 0, 0), 1));
        // A finished build would admit more work on its own.
        ((PredictionDispatch<?>) get(manager, "dispatch")).close();
        world.waits = (x, z) -> 0L;
        var first = build(key);
        assertColumns(first, x -> false);
        assertTrue((double) call("visualScale", key) > 0, "the size on screen is known");
        world.waits = (x, z) -> null;
        assertEquals("DEFERRED", call("enqueue", key, 0, 0).toString(), "the next read is not due");
        age(first);
        assertColumns(build(key), x -> true);
    }

    @Test void aGridOfWholeChunksInSlicesWaitsAndStandsInLikeAnyOther() throws Exception {
        var parent = PredictionVoxelFixtures.tile(0, 0, 1, manager.layout());
        ready.put(parent.key(), parent);
        var key = want(0, 0, 0, 32);
        var coarse = build(key);
        for (int i = 0; i < 20 && PredictionSurfaceRefinement.pending(coarse); i++) coarse = build(key);
        assertColumns(coarse, x -> true);

        world.wholeChunks = true;
        ((Set<PredictionTileKey>) get(manager, "voxyDetailTargets")).add(key);
        // RTF decides in squares, so its borders are borders of the sampler's regions too. The tile touches one.
        world.waits = (x, z) -> x >= 64 ? 9 * SECOND : null;
        assertSame(coarse, build(key));
        assertTrue(retries.containsKey(key));
        var finished = new HashSet<>(world.reads);
        finished.removeIf(point -> PositionUtil.unpackX(point) >= 64);
        assertFalse(finished.isEmpty());

        world.waits = (x, z) -> x >= 64 ? 10 * SECOND : null;
        var mixed = build(key);
        assertEquals(64, mixed.cellAxis());
        for (int i = 0; i < mixed.samples().length; i++) {
            int x = i % 65, z = i / 65;
            // The coarse grid had every second column.
            boolean right = x < 64 || z % 2 == 0;
            assertEquals(right ? RIGHT : PROVISIONAL, mixed.samples()[i].surfaceY(), "x=" + x + " z=" + z);
            assertEquals(!right, mixed.samples()[i].terrainHint(), "x=" + x + " z=" + z);
        }
        assertTrue(Collections.disjoint(finished, world.reads), "a finished column was read again");
        assertEquals(2L, ((PredictionDenseAdmission) get(manager, "denseAdmission")).snapshot().get("sliceTurns"));

        world.waits = (x, z) -> null;
        age(mixed);
        assertColumns(build(key), x -> true);
    }

    @Test void coarseTileKeepsWhatIsRightAndTilesInsideItAskOnlyThere() throws Exception {
        // One tile of 4,096 blocks, 8 cells of 512.
        set(manager, "layout", VssLodLayout.of(4096, 2, true, true));
        var wide = want(0, 0, 6, 8);
        world.waits = (x, z) -> 0L;
        var tile = build(wide);
        world.waits = (x, z) -> x >= 3072 ? 60 * SECOND : null;
        age(tile);
        tile = build(wide);
        assertColumns(tile, x -> x < 3072);
        assertEquals(3 * 10, look(tile).columns);

        // The input of both halves has left the generator's memory since.
        world.waits = (x, z) -> 0L;
        assertNull(build(want(0, 0, 5, 8)), "the right terrain is on screen there");
        assertFalse(world.reads.isEmpty());
        assertColumns(build(want(1, 0, 5, 8)), x -> false);
        assertTrue(world.reads.isEmpty());
    }

    @Test void neighboursFollowTheFirstRightTileAndTheDistanceYieldsToWaitingTiles() throws Exception {
        world.waits = (x, z) -> 0L;
        var first = build(want(0, 0, 4, 8));
        var second = build(want(1, 0, 4, 8));
        age(second);
        assertTrue(look(second).due(System.nanoTime()));
        assertNull(build(wantFine()));
        assertFalse(look(second).due(System.nanoTime()), "a finer tile is waiting for its own input");
        assertFalse(look(first).due(System.nanoTime()));
        set(get(manager, "provisionalTerrain"), "waitingNanos", System.nanoTime() + 60 * SECOND);
        long next = (long) get(look(second), "nextNanos");
        assertFalse(look(second).due(next + 29 * SECOND), "finer tiles go first for half a minute");
        assertTrue(look(second).due(next + 30 * SECOND), "a landmass that takes minutes holds up the horizon");

        world.waits = (x, z) -> null;
        set(get(manager, "provisionalTerrain"), "waitingNanos", System.nanoTime() - 15 * SECOND);
        assertFalse(look(first).due(System.nanoTime()), "its own time has not come");
        world.firstAxis = 8;
        assertColumns(build(second.key()), x -> true);
        assertTrue(look(first).due(System.nanoTime()), "one landmass is decided as a whole");
        assertColumns(build(first.key()), x -> true);
    }

    /** The tiles whose terrain the planner would have built so many seconds from now. */
    private List<PredictionTileKey> planned(int seconds) throws Exception {
        var input = (PredictionSchedulePreparation.Input) call("schedulingInput", System.nanoTime() + seconds * SECOND);
        return PredictionSchedulePreparation.build(input).work().stream().map(PredictionSchedulePreparation.Request::key).toList();
    }

    @Test void aTileThatIsToldReadsAgainOnlyOnTheNews() throws Exception {
        var key = wantFine();
        set(manager, "scheduledPlan", List.of(key));
        set(manager, "cameraBlockX", 100D);
        world.told = News::new;
        world.waits = (x, z) -> x >= 256 ? 10 * SECOND : null;
        var mixed = build(key);
        var news = (News) get(look(mixed), "wait");
        assertEquals(List.of(), planned(100), "it would find out nothing");
        assertEquals(PredictionWorkView.VISIBLE, news.band);
        assertEquals(100D, news.playerX);
        assertEquals(List.of(key), planned(121), "the news can get lost");

        // Half of what is missing arrives. The tile stays as it is until it has the rest or no more news come.
        news.arrived = true;
        assertFalse(look(mixed).due((long) get(look(mixed), "readNanos") + SECOND / 2), "the pages of a large tile arrive one by one");
        set(look(mixed), "readNanos", System.nanoTime() - SECOND);
        assertEquals(List.of(key), planned(0));
        world.waits = (x, z) -> x >= 384 ? 10 * SECOND : null;
        assertSame(mixed, build(key));
        assertTrue(news.closed);
        var rest = (News) get(look(mixed), "wait");
        assertEquals(List.of(), planned(9));
        assertEquals(List.of(key), planned(11));

        rest.arrived = true;
        set(look(mixed), "readNanos", System.nanoTime() - SECOND);
        world.waits = (x, z) -> null;
        var right = build(key);
        assertColumns(right, x -> true);
        assertNull(look(right));
        assertTrue(rest.closed);
    }

    @Test void aTileThatIsToldNeitherFollowsItsNeighbourNorYieldsToWaitingTiles() throws Exception {
        world.waits = (x, z) -> 0L;
        var first = build(want(0, 0, 4, 8));
        var second = build(want(1, 0, 4, 8));
        world.waits = (x, z) -> 60 * SECOND;
        world.told = News::new;
        age(first);
        assertSame(first, build(first.key()));
        var news = (News) get(look(first), "wait");

        world.waits = (x, z) -> null;
        age(second);
        assertColumns(build(second.key()), x -> true);
        long later = System.nanoTime() + SECOND;
        set(get(manager, "provisionalTerrain"), "waitingNanos", later - 15 * SECOND);
        assertFalse(look(first).due(later), "its own input is not there");
        news.arrived = true;
        set(get(manager, "provisionalTerrain"), "waitingNanos", later);
        assertTrue(look(first).due(later), "what is there already takes nothing from the finer tiles");
    }

    /** The player looks along +z at covered terrain. Level 3 tiles are 512 blocks wide, level 4 tiles 1,024. */
    private void watchFirstRing() throws Exception {
        set(manager, "layout", VssLodLayout.of(8192, 6, true, false));
        set(manager, "workView", PredictionWorkView.of(8, 80, 8, 0, 0, 1, 70, 1.6));
        set(manager, "cameraBlockX", 8D);
        set(manager, "cameraBlockZ", 8D);
        set(manager, "decorationRange", new PredictionDecorationRange(true, 8192, 8, 8));
        set(manager, "loadingDisplayProgress", new PredictionLoadingProgress(10, 9, 0, 0));
        // A finished build would admit more work on its own.
        ((PredictionDispatch<?>) get(manager, "dispatch")).close();
    }

    /** A level 4 tile on its first grid, for which the renderer wants the full one. */
    private PredictionTileKey parent(int x) throws Exception {
        var key = want(x, 1, 4, 8);
        ((Set<PredictionTileKey>) get(manager, "voxyDetailTargets")).add(key);
        assertEquals(8, build(key).cellAxis());
        return key;
    }

    private void nextPass() throws Exception { ((PredictionDispatch.Waits<?>) get(manager, "waits")).nextTurn(); }

    private void assertHeld(PredictionTileKey parent) throws Exception {
        nextPass();
        assertEquals("DEFERRED", call("enqueue", parent, 0, 0).toString());
        assertTrue(((Set<PredictionTileKey>) get(manager, "nearUpgrades")).contains(parent), "it has to wait for the first ring");
    }

    private void assertFullGrid(PredictionTileKey parent) throws Exception {
        nextPass();
        assertEquals(manager.layout().cellAxis(4), build(parent).cellAxis());
    }

    // Full grids wait up to 150 seconds for the terrain and first plants of the visible first ring. A landmass can take longer.
    @Test void undecidedGroundOfTheFirstRingHoldsNoFullGrid() throws Exception {
        watchFirstRing();
        world.waits = (x, z) -> 0L;
        var shown = parent(0);
        var ring = want(0, 2, 3, 8);
        assertHeld(shown);
        assertNotNull(look(build(ring)));
        world.waits = (x, z) -> PredictionWorkDeferred.PATIENCE_NANOS; // The full grid is fine enough to wait for its own ground.
        assertFullGrid(shown);

        world.waits = (x, z) -> null;
        var next = parent(-1);
        set(get(manager, "provisionalTerrain"), "waitingNanos", System.nanoTime() - 15 * SECOND);
        age(ready.get(ring));
        assertNull(look(build(ring)));
        assertHeld(next); // Now the ring tile owes the view its plants like any other.
    }

    @Test void aRingTileUnderRightTerrainHoldsFullGridsOnlyForItsOwnPatience() throws Exception {
        watchFirstRing();
        var shown = parent(0);
        var ring = want(0, 2, 3, 8);
        // The input of the right parent has left the generator's memory since.
        world.waits = (x, z) -> PredictionWorkDeferred.PATIENCE_NANOS - 1;
        assertNull(build(ring));
        assertHeld(shown);
        world.waits = (x, z) -> PredictionWorkDeferred.PATIENCE_NANOS;
        assertNotNull(look(build(ring)));
        assertFullGrid(shown);
    }
}
