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
    private static final int SPAN = 64, GROUND = 64, CROWN = 76;
    private final CountDownLatch source = new CountDownLatch(1);
    private final PredictionMemoryBudget budget = new PredictionMemoryBudget(1024L * PredictionMemoryBudget.MIB, 0,
            () -> Long.MAX_VALUE, System::nanoTime, 2);
    /** Blocks from the west edge of each tile up to which the source is cold. */
    private volatile int coldBlocks = SPAN;
    private volatile boolean summer;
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
                try {
                    source.await();
                } catch (InterruptedException stopped) {
                    Thread.currentThread().interrupt();
                }
                return coldBlocks == SPAN || Math.floorMod(x << 2, SPAN) < coldBlocks ? cold : warm;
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

    /** One crown over the whole tile. The columns west of coldBlocks are snowy plains. */
    private static PredictionTile forest(int tileX, int coldBlocks) {
        var key = new PredictionTileKey(Level.OVERWORLD, tileX, 0, 0);
        int axis = 8, step = SPAN / axis;
        var samples = new ClientColumnSample[(axis + 1) * (axis + 1)];
        Arrays.fill(samples, PredictionVoxelFixtures.sample(GROUND));
        var heights = new int[samples.length];
        Arrays.fill(heights, GROUND);
        var columns = new Column[axis * axis];
        for (int i = 0; i < columns.length; i++)
            columns[i] = new Column(List.of(new Run(-64, GROUND, Blocks.DIRT.defaultBlockState())),
                    i % axis * step < coldBlocks ? "minecraft:snowy_plains" : "minecraft:plains");
        var crown = new Box(0, 70, 0, SPAN, CROWN, SPAN, Blocks.OAK_LEAVES.defaultBlockState());
        var data = PredictionVoxelData.forVoxy(new Tile(key, tileX * SPAN, 0, SPAN, axis, step, columns, List.of(crown), 1024, true, 0));
        data.retainedSampleObjects = 1;
        return new PredictionTile(key, heights, heights, samples, data, new PredictionDepthBound(-64, CROWN), 0, 1, axis, step);
    }

    private PredictionTile restore(int tileX, int coldBlocks) throws Exception {
        var tile = forest(tileX, coldBlocks);
        ((Set<PredictionTileKey>) get(manager, "desiredKeys")).add(tile.key());
        var publish = PredictionTileManager.class.getDeclaredMethod("publishTile", PredictionTile.class,
                PredictionMemoryBudget.Reservation.class, long.class, long.class, boolean.class, boolean.class,
                boolean.class, PredictionRelief.class);
        publish.setAccessible(true);
        var reservation = budget.tryReserveRestore();
        assertNotNull(reservation);
        assertEquals(true, publish.invoke(manager, tile, reservation, ((AtomicLong) get(manager, "meshRevision")).get(), 0L,
                false, false, true, PredictionRelief.of(tile)));
        reservation.completeBuild(tile.retainedHeapBytes(), 0, false);
        return tile;
    }

    /** Offers snow work like the scheduler does, until the condition holds or ten seconds are over. */
    private void offerUntil(BooleanSupplier done) throws Exception {
        var offer = PredictionTileManager.class.getDeclaredMethod("offerRestoredSnow");
        offer.setAccessible(true);
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!done.getAsBoolean() && System.nanoTime() - until < 0) {
            offer.invoke(manager);
            Thread.sleep(5);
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

    private static boolean crownSnow(Tile shown, int x) {
        return shown.features().stream().anyMatch(box -> box.state().is(Blocks.SNOW) && box.minY() == CROWN
                && box.minX() <= x && x < box.maxX() && box.minZ() <= 32 && 32 < box.maxZ());
    }

    private static boolean groundSnow(Tile shown, int x) {
        var top = shown.columns()[4 * shown.axis() + x / shown.step()].runs().getLast();
        return top.state().is(Blocks.SNOW) && top.bottom() == GROUND;
    }

    @Test void snowReturnsWhileTheBiomeSourceIsStillBusy() throws Exception {
        var tiles = new ArrayList<PredictionTile>();
        var keys = new HashSet<PredictionTileKey>();
        for (int x = 0; x < 6; x++) {
            tiles.add(restore(x, 32));
            keys.add(tiles.getLast().key());
        }
        offerUntil(() -> tiles.stream().allMatch(this::shown));
        for (var tile : tiles) {
            var shown = tile.data().displayTerrain();
            assertTrue(crownSnow(shown, 16) && groundSnow(shown, 16), "snowy side of " + tile.key());
            assertFalse(crownSnow(shown, 48) || groundSnow(shown, 48), "warm side of " + tile.key());
            assertFalse(crownSnow(tile.data().voxyTile, 16), "stored terrain keeps no weather");
        }
        assertEquals(keys, waiting(), "the exact climate has still to come");

        // The true border lies further east than the columns can tell.
        coldBlocks = 44;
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
        var same = restore(0, SPAN);
        offerUntil(() -> shown(same));
        var first = same.data().displayTerrain();
        assertTrue(crownSnow(first, 16));
        source.countDown();
        offerUntil(() -> waiting().isEmpty());
        assertEquals(Set.of(), waiting());
        assertSame(first, same.data().displayTerrain(), "equal snow needs no new meshes");
    }

    @Test void theExactClimateTakesSnowAwayAfterTheSeasonChanged() throws Exception {
        var tile = restore(0, SPAN);
        offerUntil(() -> shown(tile));
        assertTrue(crownSnow(tile.data().displayTerrain(), 16));
        summer = true;
        source.countDown();
        offerUntil(() -> waiting().isEmpty());
        assertEquals(Set.of(), waiting());
        assertSame(tile.data().voxyTile, tile.data().displayTerrain());
    }

    @Test void theLastViewComesBackBeforeItsSnow() throws Exception {
        var tile = restore(0, SPAN);
        var other = new PredictionTileKey(Level.OVERWORLD, 9, 9, 0);
        var restoring = (Set<PredictionTileKey>) get(manager, "cachePending");
        set(manager, "rejoin", new PredictionRejoinOrder(1, 5, System.nanoTime()));
        restoring.add(other);
        var offer = PredictionTileManager.class.getDeclaredMethod("offerRestoredSnow");
        offer.setAccessible(true);
        offer.invoke(manager);
        assertEquals(false, get(manager, "snowScheduled"));
        assertFalse(shown(tile));
        restoring.remove(other);
        offerUntil(() -> shown(tile));
        assertTrue(crownSnow(tile.data().displayTerrain(), 16));
    }
}
