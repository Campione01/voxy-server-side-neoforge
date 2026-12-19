package dev.xantha.vss.client.prediction;

import static org.junit.jupiter.api.Assertions.*;

import dev.xantha.vss.networking.payloads.WorldgenProfileS2CPayload.DimensionProfile;
import dev.xantha.vss.testutil.TerrainPredictionFixtures;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Vec3i;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.blockpredicates.BlockPredicate;
import net.minecraft.world.level.levelgen.placement.BlockPredicateFilter;
import net.minecraft.world.level.levelgen.placement.HeightmapPlacement;
import net.minecraft.world.level.levelgen.placement.PlacementContext;
import net.minecraft.world.level.levelgen.placement.PlacementModifier;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Over walked terrain the stamp level answers ground queries from the captured real column, as real generation saw it:
 * Regions Unexplored's pine groups test the block under the sapling (peat podzol in the real world), and the sampler's
 * predicted surface (grass) can fail that predicate even after capture. Columns without a capture keep the
 * sampler's answer.
 */
class PredictionCapturedGroundTest {
    private static final long SEED = 20261216L;
    private static final int X = 5, Z = 7, OTHER_X = 6;
    private static ClientTerrainSampler sampler;
    private static int predictedY;

    @BeforeAll
    static void sampler() {
        TerrainPredictionFixtures.bootstrap();
        var access = TerrainPredictionFixtures.access();
        var generator = TerrainPredictionFixtures.noise();
        var settings = generator.generatorSettings().value();
        var random = RandomState.create(settings, access.lookupOrThrow(Registries.NOISE), SEED);
        var profile = new DimensionProfile(Level.OVERWORLD.location(), SEED, -64, 384, "noise", "minecraft:overworld", 1);
        sampler = new ClientTerrainSampler(SEED, profile, generator, random, LevelHeightAccessor.create(-64, 384),
                settings.seaLevel(), null, access);
        predictedY = sampler.sampleSurface(X, Z).surfaceY();
    }

    private static ClientTerrainSampler staged() {
        return new ClientTerrainSampler(SEED, sampler.profile()) {
            @Override boolean basicInteriorTerrain() { return false; }
            @Override boolean interiorTerrain() { return true; }
            @Override boolean stagedSurface() { return true; }
            @Override ClientColumnSample sampleInterior(int x, int z) {
                return PredictionColumnVolume.sample(-64, 384, y -> y < 80 ? id(Blocks.STONE) : -1, block -> 0).asSample();
            }
        };
    }

    @Test
    void stagedOverworldAnchorUsesCapturedSoilAndHeight() {
        var ground = captured(84, Blocks.PODZOL, ClientColumnSample.FLAG_SNOW);
        var level = new PredictionDecorationLevel(staged(), sampler, TerrainPredictionFixtures.access(), 0, 0,
                null, (x, z) -> x == X && z == Z ? ground : null);
        assertEquals(84, level.getHeight(Heightmap.Types.OCEAN_FLOOR, X, Z));
        assertEquals(List.of(new BlockPos(X, 84, Z)), anchors(level, X, Blocks.PODZOL));
        assertEquals(80, level.getHeight(Heightmap.Types.OCEAN_FLOOR, OTHER_X, Z));
        assertTrue(level.getBlockState(new BlockPos(X, 70, Z)).is(Blocks.STONE));
    }

    @Test
    void workerGroundIsScopedToOneSamplerAndDoesNotLeakIntoExports() {
        var owner = staged();
        var captures = new PredictionCapturedTerrain(null);
        var columns = new ClientColumnSample[256];
        java.util.Arrays.fill(columns, captured(81, Blocks.DIRT, 0));
        columns[Z * 16 + X] = captured(84, Blocks.PODZOL, ClientColumnSample.FLAG_SNOW);
        assertTrue(captures.put(-1, -2, columns));
        var access = TerrainPredictionFixtures.access();
        var point = new BlockPos(X - 16, 83, Z - 32);
        try (var scope = new PredictionDecorationLevel.GroundScope(owner, captures)) {
            var level = new PredictionDecorationLevel(owner, sampler, access, -1, -2, null);
            assertEquals(84, level.getHeight(Heightmap.Types.OCEAN_FLOOR, point.getX(), point.getZ()));
            assertTrue(level.getBlockState(point).is(Blocks.PODZOL));
            assertTrue(level.getBlockState(point.east().below(3)).is(Blocks.DIRT));
            assertTrue(new PredictionDecorationLevel(staged(), sampler, access, -1, -2, null)
                    .getBlockState(point).isAir(), "a different sampler must not inherit the capture");
            level.setBlock(point, Blocks.STONE.defaultBlockState(), 0);
            assertTrue(level.getBlockState(point).is(Blocks.STONE), "placed edits remain authoritative");
        }
        assertTrue(new PredictionDecorationLevel(owner, sampler, access, -1, -2, null)
                .getBlockState(point).isAir(), "worker reuse must not affect sampler-only capture");
    }

    @Test
    @SuppressWarnings("unchecked")
    void surfaceWorkerBindsTheManagersExactCapture() throws Exception {
        var answer = new java.util.concurrent.CompletableFuture<List<BlockPos>>();
        var worker = new ClientTerrainSampler(SEED, sampler.profile()) {
            @Override SamplingScope terrainRequest() {
                var level = new PredictionDecorationLevel(this, sampler, TerrainPredictionFixtures.access(), 0, 0, null);
                answer.complete(anchors(level, X, Blocks.PODZOL));
                throw new java.util.concurrent.CancellationException("stop after the anchor query");
            }
        };
        var key = new PredictionTileManager.PredictionTileKey(Level.OVERWORLD, 0, 0, 0);
        try (var manager = new PredictionTileManager(Level.OVERWORLD, worker,
                new PredictionMemoryBudget(512L * PredictionMemoryBudget.MIB, 0, () -> Long.MAX_VALUE, System::nanoTime, 1),
                null, PredictionCpuBudget.fixed(1))) {
            var captures = (PredictionCapturedTerrain) PredictionPlanningTestSupport.get(manager, "capturedTerrain");
            var columns = new ClientColumnSample[256];
            java.util.Arrays.fill(columns, captured(81, Blocks.DIRT, 0));
            columns[Z * 16 + X] = captured(84, Blocks.PODZOL, 0);
            captures.put(0, 0, columns);
            PredictionPlanningTestSupport.set(manager, "unifiedVoxy", true);
            for (var name : List.of("desiredKeys", "surfaceDesired", "voxyDetailTargets"))
                ((java.util.Set<Object>) PredictionPlanningTestSupport.get(manager, name)).add(key);
            ((java.util.Map<Object, Object>) PredictionPlanningTestSupport.get(manager, "ready"))
                    .put(key, PredictionVoxelCacheTest.tile(key, 64, false));
            var enqueue = PredictionTileManager.class.getDeclaredMethod("enqueue",
                    PredictionTileManager.PredictionTileKey.class, int.class, int.class, boolean.class, boolean.class);
            enqueue.setAccessible(true);
            assertEquals("QUEUED", enqueue.invoke(manager, key, 0, 0, true, false).toString());
            assertEquals(List.of(new BlockPos(X, 84, Z)), answer.get(10, java.util.concurrent.TimeUnit.SECONDS));
        }
    }

    private static int id(Block block) { return BuiltInRegistries.BLOCK.getId(block); }

    private static ClientColumnSample captured(int surfaceY, Block top, int flags) {
        return new ClientColumnSample(surfaceY, surfaceY, 0, id(top), 0, 0, 0, 0, 0,
                ClientColumnSample.FLAG_CAPTURED | flags, 0, id(Blocks.DIRT), id(Blocks.STONE),
                ClientColumnSample.NO_SPAN, ClientColumnSample.NO_SPAN, ClientColumnSample.NO_SPAN,
                ClientColumnSample.NO_SPAN);
    }

    private static PredictionDecorationLevel level(ClientColumnSample walked) {
        PredictionDecorationLevel.CapturedGround ground = (x, z) -> x == X && z == Z ? walked : null;
        return new PredictionDecorationLevel(sampler, sampler, TerrainPredictionFixtures.access(), 0, 0, null, ground);
    }

    private static PredictionDecorationLevel predicted() {
        return new PredictionDecorationLevel(sampler, sampler, TerrainPredictionFixtures.access(), 0, 0, null, null);
    }

    /** A sapling-style anchor: the ocean-floor heightmap, then a block test one below. */
    private static List<BlockPos> anchors(PredictionDecorationLevel level, int x, Block below) {
        var context = new PlacementContext(level, TerrainPredictionFixtures.noise(), Optional.empty());
        var random = RandomSource.create(1L);
        Stream<BlockPos> positions = Stream.of(new BlockPos(x, -64, Z));
        for (PlacementModifier modifier : List.of(HeightmapPlacement.onHeightmap(Heightmap.Types.OCEAN_FLOOR),
                BlockPredicateFilter.forPredicate(BlockPredicate.matchesBlocks(new Vec3i(0, -1, 0), below))))
            positions = positions.flatMap(pos -> modifier.getPositions(context, random, pos));
        return positions.toList();
    }

    @Test
    void capturedColumnsAnswerGroundAndHeight() {
        int walkedY = predictedY + 3;
        var level = level(captured(walkedY, Blocks.PODZOL, 0));
        assertEquals(Blocks.PODZOL, level.getBlockState(new BlockPos(X, walkedY - 1, Z)).getBlock());
        assertEquals(Blocks.DIRT, level.getBlockState(new BlockPos(X, walkedY - 2, Z)).getBlock());
        assertTrue(level.getBlockState(new BlockPos(X, walkedY, Z)).isAir());
        assertEquals(walkedY, level.getHeight(Heightmap.Types.OCEAN_FLOOR, X, Z));
        assertEquals(walkedY, level.getHeight(Heightmap.Types.WORLD_SURFACE_WG, X, Z));
    }

    @Test
    void treeAnchorsOverWalkedGroundSeeTheRealBlock() {
        int walkedY = predictedY + 3;
        assertNotEquals(Blocks.PODZOL, predicted().getBlockState(new BlockPos(X, predictedY - 1, Z)).getBlock(),
                "the fixture's predicted surface is not podzol");
        assertEquals(List.of(), anchors(predicted(), X, Blocks.PODZOL));
        assertEquals(List.of(new BlockPos(X, walkedY, Z)), anchors(level(captured(walkedY, Blocks.PODZOL, 0)), X, Blocks.PODZOL));
    }

    @Test
    void columnsWithoutACaptureKeepTheSamplerSurface() {
        var walked = level(captured(predictedY + 3, Blocks.PODZOL, 0));
        var plain = predicted();
        int y = plain.getHeight(Heightmap.Types.OCEAN_FLOOR, OTHER_X, Z);
        assertEquals(y, walked.getHeight(Heightmap.Types.OCEAN_FLOOR, OTHER_X, Z));
        for (int dy = -3; dy <= 1; dy++)
            assertEquals(plain.getBlockState(new BlockPos(OTHER_X, y + dy, Z)),
                    walked.getBlockState(new BlockPos(OTHER_X, y + dy, Z)), "dy " + dy);
    }

    @Test
    void snowOnWalkedGroundDoesNotReplaceTheGroundBlock() {
        // Real generation places vegetation before any snow; the capture records snow as a flag over the ground block.
        int walkedY = predictedY + 2;
        var level = level(captured(walkedY, Blocks.PODZOL, ClientColumnSample.FLAG_SNOW));
        assertEquals(Blocks.PODZOL, level.getBlockState(new BlockPos(X, walkedY - 1, Z)).getBlock());
    }

    @Test
    void areaSummariesOfCapturesAreNotGround() {
        var mip = level(captured(predictedY + 3, Blocks.PODZOL, ClientColumnSample.FLAG_CAPTURE_MIP));
        assertEquals(predicted().getHeight(Heightmap.Types.OCEAN_FLOOR, X, Z), mip.getHeight(Heightmap.Types.OCEAN_FLOOR, X, Z));
        assertNotEquals(Blocks.PODZOL, mip.getBlockState(new BlockPos(X, predictedY - 1, Z)).getBlock());
    }
}
