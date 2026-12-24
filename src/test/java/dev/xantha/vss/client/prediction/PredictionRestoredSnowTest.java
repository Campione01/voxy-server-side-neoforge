package dev.xantha.vss.client.prediction;

import static dev.xantha.vss.client.prediction.PredictionPlanningTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

import dev.xantha.vss.client.prediction.PredictionTileManager.*;
import dev.xantha.vss.client.prediction.PredictionVoxySource.*;
import dev.xantha.vss.config.VSSClientConfig;
import dev.xantha.vss.networking.payloads.WorldgenProfileS2CPayload.DimensionProfile;
import dev.xantha.vss.testutil.TerrainPredictionFixtures;
import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.world.level.*;
import net.minecraft.world.level.biome.*;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.RandomState;
import org.junit.jupiter.api.*;

/** A biome source that has to generate terrain first, as after joining a world again, must not keep the snow away. */
@SuppressWarnings("unchecked")
class PredictionRestoredSnowTest {
    /** Level of tiles that are restored with their snow, and of tiles that get it afterwards. */
    private static final int NARROW = 3, WIDE = 4;
    /** Every tile is described in 64 parts of its width, west to east. */
    private static final int PARTS = 64, GROUND = 64, CROWN = 76;
    private final CountDownLatch source = new CountDownLatch(1);
    private final PredictionMemoryBudget budget = new PredictionMemoryBudget(1024L * PredictionMemoryBudget.MIB, 0,
            () -> Long.MAX_VALUE, System::nanoTime, 2);
    /** Part of each tile of the tested level up to which the source is cold. */
    private volatile int coldParts = PARTS, level = NARROW;
    private volatile boolean summer, undecided;
    private VSSClientConfig saved;
    private PredictionTileManager manager;

    @BeforeAll static void bootstrap() { PredictionCanopyTest.bootstrap(); }

    @BeforeEach void setup() throws Exception {
        saved = VSSClientConfig.CONFIG;
        VSSClientConfig.CONFIG = new VSSClientConfig();
        manager = new PredictionTileManager(Level.OVERWORLD, sampler(), budget, null, PredictionCpuBudget.fixed(2));
        set(manager, "unifiedVoxy", true);
    }

    @AfterEach void cleanup() {
        source.countDown();
        if (manager != null) manager.close();
        VSSClientConfig.CONFIG = saved;
    }

    private ClientTerrainSampler sampler() {
        var biomes = TerrainPredictionFixtures.access().registryOrThrow(Registries.BIOME);
        var cold = biomes.getHolderOrThrow(Biomes.SNOWY_PLAINS);
        var warm = biomes.getHolderOrThrow(Biomes.PLAINS);
        var slow = new BiomeSource() {
            @Override protected com.mojang.serialization.MapCodec<? extends BiomeSource> codec() { throw new UnsupportedOperationException(); }
            @Override protected java.util.stream.Stream<Holder<Biome>> collectPossibleBiomes() { return java.util.stream.Stream.of(cold, warm); }
            @Override public Holder<Biome> getNoiseBiome(int x, int y, int z, Climate.Sampler climate) {
                if (undecided) throw PredictionWorkDeferred.awaiting(0);
                try {
                    source.await();
                } catch (InterruptedException stopped) {
                    Thread.currentThread().interrupt();
                }
                return coldParts == PARTS || Math.floorMod(x << 2, PARTS << level) < coldParts << level ? cold : warm;
            }
        };
        var lookup = VanillaRegistries.createLookup();
        var settings = lookup.lookupOrThrow(Registries.NOISE_SETTINGS).getOrThrow(NoiseGeneratorSettings.OVERWORLD);
        var profile = new DimensionProfile(Level.OVERWORLD.location(), 42, -64, 384, "noise", "minecraft:overworld", 1);
        return new ClientTerrainSampler(42, profile, new NoiseBasedChunkGenerator(slow, settings),
                RandomState.create(settings.value(), lookup.lookupOrThrow(Registries.NOISE), 42), LevelHeightAccessor.create(-64, 384), 63) {
            @Override boolean snowAt(int index, BlockPos pos) { return !summer && super.snowAt(index, pos); }
        };
    }

    /** One crown over the whole tile. The columns west of coldParts are snowy plains. */
    private PredictionTile forest(int tileX, int axis, int coldParts) {
        var key = new PredictionTileKey(Level.OVERWORLD, tileX, 0, level);
        int span = PARTS << level, step = span / axis;
        var samples = new ClientColumnSample[(axis + 1) * (axis + 1)];
        Arrays.fill(samples, PredictionVoxelFixtures.sample(GROUND));
        var heights = new int[samples.length];
        Arrays.fill(heights, GROUND);
        var columns = new Column[axis * axis];
        for (int i = 0; i < columns.length; i++)
            columns[i] = new Column(List.of(new Run(-64, GROUND, Blocks.DIRT.defaultBlockState())),
                    i % axis * step < coldParts << level ? "minecraft:snowy_plains" : "minecraft:plains");
        var crown = new Box(0, 70, 0, span, CROWN, span, Blocks.OAK_LEAVES.defaultBlockState());
        var data = PredictionVoxelData.forVoxy(new Tile(key, tileX * span, 0, span, axis, step, columns, List.of(crown), 1024, true, 0));
        data.retainedSampleObjects = 1;
        return new PredictionTile(key, heights, heights, samples, data, new PredictionDepthBound(-64, CROWN), 0, 1, axis, step);
    }

    private PredictionTile restore(int tileX, int coldParts) throws Exception { return publish(forest(tileX, 8, coldParts), true); }

    private PredictionTile publish(PredictionTile tile, boolean stored) throws Exception {
        keys("desiredKeys").add(tile.key());
        var publish = PredictionTileManager.class.getDeclaredMethod("publishTile", PredictionTile.class,
                PredictionMemoryBudget.Reservation.class, long.class, long.class, boolean.class, boolean.class,
                boolean.class, PredictionRelief.class);
        publish.setAccessible(true);
        var reservation = budget.tryReserveRestore();
        assertNotNull(reservation);
        assertEquals(true, publish.invoke(manager, tile, reservation, ((AtomicLong) get(manager, "meshRevision")).get(), 0L,
                false, false, stored, PredictionRelief.of(tile)));
        reservation.completeBuild(tile.retainedHeapBytes(), 0, false);
        return tile;
    }

    private Set<PredictionTileKey> keys(String field) throws ReflectiveOperationException {
        return (Set<PredictionTileKey>) get(manager, field);
    }

    private void offer() throws Exception {
        var offer = PredictionTileManager.class.getDeclaredMethod("offerRestoredSnow");
        offer.setAccessible(true);
        offer.invoke(manager);
    }

    /** Offers snow work like the scheduler does, until the condition holds or ten seconds are over. */
    private void offerUntil(BooleanSupplier done) throws Exception {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!done.getAsBoolean() && System.nanoTime() - until < 0) {
            offer();
            Thread.sleep(5);
        }
    }

    private boolean idle() {
        try {
            synchronized (manager) { return !(boolean) get(manager, "snowScheduled"); }
        } catch (ReflectiveOperationException missing) {
            throw new AssertionError(missing);
        }
    }

    private boolean shown(PredictionTile tile) {
        synchronized (manager) { return tile.data().displayTerrain() != tile.data().voxyTile; }
    }

    private Set<PredictionTileKey> waiting() {
        try {
            synchronized (manager) { return Set.copyOf((Set<PredictionTileKey>) get(manager, "restoredSnow")); }
        } catch (ReflectiveOperationException missing) {
            throw new AssertionError(missing);
        }
    }

    private static boolean crownSnow(Tile shown, int part) {
        int x = part * shown.span() / PARTS, z = shown.span() / 2;
        return shown.features().stream().anyMatch(box -> box.state().is(Blocks.SNOW) && box.minY() == CROWN
                && box.minX() <= x && x < box.maxX() && box.minZ() <= z && z < box.maxZ());
    }

    private static boolean groundSnow(Tile shown, int part) {
        var top = shown.columns()[shown.axis() / 2 * shown.axis() + part * shown.axis() / PARTS].runs().getLast();
        return top.state().is(Blocks.SNOW) && top.bottom() == GROUND;
    }

    private static void assertColumnSnow(PredictionTile tile) {
        var shown = tile.data().displayTerrain();
        assertTrue(crownSnow(shown, 16) && groundSnow(shown, 16), "snowy side of " + tile.key());
        assertFalse(crownSnow(shown, 48) || groundSnow(shown, 48), "warm side of " + tile.key());
        assertFalse(crownSnow(tile.data().voxyTile, 16), "stored terrain keeps no weather");
    }

    @Test void aTileComesBackWithItsSnowWhileTheBiomeSourceIsStillBusy() throws Exception {
        var tile = restore(0, 32);
        assertColumnSnow(tile);
        assertEquals(Set.of(tile.key()), waiting(), "the exact climate has still to come");
        assertEquals(0, ((PredictionSurfaceQueue<?>) get(manager, "columnSnow")).size());
    }

    @Test void wideTilesGetTheirSnowAfterwardsWhileTheBiomeSourceIsStillBusy() throws Exception {
        level = WIDE;
        var tiles = new ArrayList<PredictionTile>();
        var keys = new HashSet<PredictionTileKey>();
        for (int x = 0; x < 3; x++) {
            tiles.add(restore(x, 32));
            assertFalse(shown(tiles.getLast()), "a wide tile must not hold up the view");
            keys.add(tiles.getLast().key());
        }
        offerUntil(() -> tiles.stream().allMatch(this::shown));
        tiles.forEach(PredictionRestoredSnowTest::assertColumnSnow);
        assertEquals(keys, waiting(), "the exact climate has still to come");

        // The true border lies further east than the columns can tell.
        coldParts = 44;
        source.countDown();
        offerUntil(() -> waiting().isEmpty());
        assertEquals(Set.of(), waiting());
        for (var tile : tiles) {
            var shown = tile.data().displayTerrain();
            assertTrue(crownSnow(shown, 16) && crownSnow(shown, 36), "exact crowns of " + tile.key());
            assertFalse(crownSnow(shown, 52), "warm crowns of " + tile.key());
        }
    }

    @Test void theExactClimateReplacesOnlySnowThatDiffers() throws Exception {
        var same = restore(0, PARTS);
        var first = same.data().displayTerrain();
        assertTrue(crownSnow(first, 16));
        source.countDown();
        offerUntil(() -> waiting().isEmpty());
        assertEquals(Set.of(), waiting());
        assertSame(first, same.data().displayTerrain(), "equal snow needs no new meshes");
    }

    @Test void theExactClimateTakesSnowAwayAfterTheSeasonChanged() throws Exception {
        var tile = restore(0, PARTS);
        assertTrue(crownSnow(tile.data().displayTerrain(), 16));
        summer = true;
        source.countDown();
        offerUntil(() -> waiting().isEmpty());
        assertEquals(Set.of(), waiting());
        assertSame(tile.data().voxyTile, tile.data().displayTerrain());
    }

    @Test void theLastViewComesBackBeforeTheSnowOfWideTilesUnlessThePlayerFliesAway() throws Exception {
        level = WIDE;
        var tile = restore(0, PARTS);
        set(manager, "rejoin", new PredictionRejoinOrder(1, 5, System.nanoTime()));
        keys("cachePending").add(new PredictionTileKey(Level.OVERWORLD, 9, 9, 0));
        offer();
        assertTrue(idle());
        assertFalse(shown(tile));
        // In flight tiles are read all the time, and the last view is no longer what the player looks at.
        set(get(manager, "flight"), "speed", 200.0);
        offerUntil(() -> shown(tile));
        assertTrue(crownSnow(tile.data().displayTerrain(), 16));
    }

    @Test void aTileBuiltAgainKeepsItsSnowWhileTheSourceIsUndecided() throws Exception {
        for (int level : new int[]{NARROW, WIDE}) {
            this.level = level;
            var tile = restore(0, 32);
            offerUntil(() -> shown(tile));
            assertColumnSnow(tile);
            undecided = true;
            var finer = publish(forest(0, 16, 32), false);
            assertSame(finer, ((Map<?, ?>) get(manager, "ready")).get(finer.key()));
            assertColumnSnow(finer);
            assertTrue(waiting().contains(finer.key()), "the exact climate has still to come");
            assertFalse(shown(publish(forest(5, 8, 32), false)), "a tile generated for the first time waits for the exact climate");
            undecided = false;
        }
    }

    @Test void aTileItsWorkerStillPublishesGetsNoSnowInBetween() throws Exception {
        level = WIDE;
        var tile = restore(0, PARTS);
        keys("pending").add(tile.key());
        offer();
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!idle() && !shown(tile) && System.nanoTime() - until < 0) Thread.sleep(5);
        assertFalse(shown(tile));
        keys("pending").remove(tile.key());
        offerUntil(() -> shown(tile));
        assertTrue(crownSnow(tile.data().displayTerrain(), 16));
    }
}
