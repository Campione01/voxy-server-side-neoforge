package dev.xantha.vss.client.prediction;

import static dev.xantha.vss.client.prediction.PredictionTeleportSchedulingTest.*;
import static org.junit.jupiter.api.Assertions.*;

import dev.xantha.vss.api.VoxelColumnData;
import dev.xantha.vss.client.prediction.PredictionFarDecoration.*;
import dev.xantha.vss.client.prediction.PredictionTileManager.PredictionTile;
import dev.xantha.vss.client.prediction.PredictionTileManager.PredictionTileKey;
import dev.xantha.vss.config.VSSClientConfig;
import java.util.AbstractList;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.LongAdder;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** A strip of real terrain brings a finished tile its ground and its templates in one publication. */
class PredictionStripPlantsTest {
    private final VSSClientConfig saved = VSSClientConfig.CONFIG;
    private PredictionTileManager manager;
    private PredictionTileKey key;

    @BeforeAll static void bootstrap() { PredictionCanopyTest.bootstrap(); }

    @AfterEach void restore() throws Exception { close(); }

    private void close() throws Exception {
        try { if (manager != null) manager.close(); }
        finally {
            manager = null;
            VSSClientConfig.CONFIG = saved;
            PredictionCacheTestFiles.awaitBackgroundClose();
        }
    }

    private static final class Plain extends ClientTerrainSampler {
        Plain() { super(PredictionTeleportLoadingTest.PROFILE.seed(), PredictionTeleportLoadingTest.PROFILE); }
        @Override public ClientColumnSample sampleForLod(int x, int z, int step) { return PredictionVoxelFixtures.sample(64); }
        @Override public ClientColumnSample sampleSurface(int x, int z) { return sampleForLod(x, z, 1); }
        @Override public ClientColumnSample samplePreview(int x, int z, int step) { return sampleForLod(x, z, step); }
        @Override ClientColumnSample sampleDisplay(int x, int z) { return sampleForLod(x, z, 1); }
        @Override List<String> cacheBiomes() { return List.of("minecraft:taiga"); }
        @Override boolean supportsFarDecorations() { return true; }
        @Override boolean stagedSurface() { return false; }
        @Override boolean snowAt(int biome, BlockPos pos) { return pos.getY() >= 70; }
    }

    private static PredictionFarDecorations trees(ClientTerrainSampler sampler) throws Exception {
        var catalog = new PredictionFarDecoration(sampler, true, 8);
        var spans = new ArrayList<Span>();
        spans.add(new Span(0, 0, 0, 6, Blocks.SPRUCE_LOG.defaultBlockState()));
        for (int z = -2; z <= 2; z++) for (int x = -2; x <= 2; x++)
            spans.add(new Span(x, z, 6, 8, Blocks.SPRUCE_LEAVES.defaultBlockState()));
        var tree = new Template(spans, 8, true, Set.of());
        catalog.biomeRules.put(0, List.of(new Rule(123, 6, List.of(new Choice(null, 6, List.of(tree))), true)));
        var service = new PredictionFarDecorations(sampler);
        set(service, "models", catalog);
        return service;
    }

    /** The near window lies far from the tile, so every plant is a template. */
    private void open(int lod, boolean templatesOnly) throws Exception {
        VSSClientConfig.CONFIG = new VSSClientConfig();
        VSSClientConfig.CONFIG.predictionDecorations = true;
        VSSClientConfig.CONFIG.predictionFarDecorations = true;
        key = key(2, lod);
        var sampler = new Plain();
        manager = new PredictionTileManager(Level.OVERWORLD, sampler, new PredictionMemoryBudget(
                1024L*PredictionMemoryBudget.MIB, 0, () -> Long.MAX_VALUE, System::nanoTime, 1), null, PredictionCpuBudget.fixed(1));
        set(manager, "farDecorations", trees(sampler));
        set(manager, "unifiedVoxy", true);
        set(manager, "nearPreload", new PredictionNearPreload(200, 200, 16));
        set(manager, "decorationRange", new PredictionDecorationRange(true, 8192, 8, 8));
        set(manager, "loadingDisplayProgress", new PredictionLoadingProgress(10, 9, 0, 0));
        set(manager, "surfaceDesired", Set.of(key));
        keys(manager, "desiredKeys").add(key);
        keys(manager, "voxyDetailTargets").add(key);
        assertEquals(true, invoke(manager, "templatesOnly"));
        residents(manager).put(key, finished(templatesOnly));
        keys(manager, "surfaceReady").add(key);
    }

    /** Old plants stand on it which no pass over this ground would give. */
    private PredictionTile finished(boolean templatesOnly) {
        int span = 64 << key.lod(), step = span/64;
        var samples = new ClientColumnSample[65*65];
        Arrays.fill(samples, PredictionVoxelFixtures.sample(64));
        var heights = new int[samples.length];
        Arrays.fill(heights, 64);
        var column = new PredictionVoxySource.Column(List.of(new PredictionVoxySource.Run(-64, 63,
                Blocks.STONE.defaultBlockState()), new PredictionVoxySource.Run(63, 64,
                Blocks.GRASS_BLOCK.defaultBlockState())), "minecraft:taiga");
        var columns = new PredictionVoxySource.Column[64*64];
        Arrays.fill(columns, column);
        var data = PredictionVoxelData.forVoxy(new PredictionVoxySource.Tile(key, 2*span, 0, span, 64, step, columns,
                List.of(new PredictionVoxySource.Box(4, 64, 4, 8, 90, 8, Blocks.OAK_LEAVES.defaultBlockState())),
                1024, true, 0, null, true, step, 1, null));
        data.templatesOnly = templatesOnly;
        return new PredictionTile(key, heights, heights, samples, data, new PredictionDepthBound(-64, 90), 0, 1, 64, step);
    }

    /** One column of real ground, one block lower than the prediction. */
    private void arrive(int chunkX) throws Exception {
        var section = ClientCaptureExtractorTest.section();
        for (int z = 0; z < 16; z++) for (int x = 0; x < 16; x++) for (int y = 0; y < 15; y++)
            section.setBlockState(x, y, z, Blocks.GRAVEL.defaultBlockState());
        assertTrue(manager.captureExactColumn(chunkX, 0, new VoxelColumnData(new VoxelColumnData.SectionData[]{
                new VoxelColumnData.SectionData(3, section, null, null)}, 1, true)));
        long deadline = System.nanoTime()+TimeUnit.SECONDS.toNanos(10);
        while (!((Set<?>) get(manager, "pendingCaptures")).isEmpty() && System.nanoTime() < deadline) {
            manager.serviceCaptures();
            Thread.sleep(2);
        }
        assertTrue(keys(manager, "dirtyTiles").contains(key));
    }

    private long publications() throws Exception { return ((LongAdder) manager.metrics.publishedTileCount).sum(); }

    /** The strip is over: its last column came long enough ago. */
    private void quiet() throws Exception {
        var refresh = (PredictionCaptureRefresh) get(manager, "captureRefresh");
        synchronized (manager) {
            refresh.settled(key);
            refresh.arrived(key, System.nanoTime()-PredictionCaptureRefresh.STRIP_QUIET_NANOS);
        }
    }

    /** Offers the tile to both lanes, as the scheduler does, until it needs nothing more. */
    private PredictionTile settle() throws Exception {
        long deadline = System.nanoTime()+TimeUnit.SECONDS.toNanos(20);
        while (System.nanoTime() < deadline) {
            synchronized (manager) {
                if (!keys(manager, "dirtyTiles").contains(key) && keys(manager, "surfaceReady").contains(key)
                        && manager.pendingCount() == 0) break;
                invoke(manager, "enqueue", key, 0, 0, !keys(manager, "dirtyTiles").contains(key), false);
            }
            Thread.sleep(2);
        }
        var tile = residents(manager).get(key);
        assertTrue(keys(manager, "surfaceReady").contains(key), manager.surfaceDiagnostics());
        assertFalse(keys(manager, "dirtyTiles").contains(key));
        assertEquals(0, manager.failedTileCount());
        return tile;
    }

    private static List<?> content(PredictionTile tile) {
        var data = tile.data();
        var voxels = data.voxyTile;
        return Arrays.asList(Arrays.asList(voxels.columns()), voxels.features(), voxels.cityFeatures(),
                voxels.templateFeatures(), voxels.surfaceComplete(), voxels.approximateDecorations(), voxels.decorationStep(),
                voxels.levels(), Arrays.asList(tile.samples()), Arrays.toString(tile.heights()),
                Arrays.toString(tile.groundHeights()), tile.depthBound(), tile.cellAxis(), tile.spacingBlocks(),
                tile.scopeOnly(), data.templatesOnly, data.plantsFollow, data.weatherPending, data.hintedTerrain,
                data.displayTerrain().features(), Arrays.asList(data.displayTerrain().columns()));
    }

    @ParameterizedTest @ValueSource(ints = {0, 2})
    void groundAndTemplatesComeTogetherAsTwoPassesWouldLeaveThem(int lod) throws Exception {
        int chunk = 8 << lod;
        open(lod, true);
        arrive(chunk); arrive(chunk+1);
        quiet();
        var once = settle();
        assertEquals(1, publications());
        var voxels = once.data().voxyTile;
        assertTrue(voxels.surfaceComplete() && once.data().templatesOnly);
        assertTrue(voxels.features().stream().anyMatch(box -> box.state().is(Blocks.SPRUCE_LOG)));
        assertTrue(voxels.features().stream().noneMatch(box -> box.state().is(Blocks.OAK_LEAVES)), "its old plants");
        assertTrue(once.samples()[0].captured() && !once.samples()[64].captured());
        // A tile that had mixed plants gets its ground first.
        close();
        open(lod, false);
        arrive(chunk); arrive(chunk+1);
        quiet();
        var twice = settle();
        assertEquals(2, publications());
        assertEquals(content(twice), content(once));
    }

    @Test void theStripPublishesNewTreesBeforeItsDelayedBuilding() throws Exception {
        open(2, true);
        // Offer the two turns explicitly so the dispatch thread cannot start the second during inspection.
        ((PredictionDispatch<?>)get(manager,"dispatch")).close();
        var service = manager.farDecorations();
        var structures = org.mockito.Mockito.mock(PredictionTemplateStructures.class);
        set(structures,"structureBlocks",new LongAdder());
        var building = PredictionVegetation.Tile.of(java.util.Map.of(new BlockPos(520,80,8),
                Blocks.BRICKS.defaultBlockState()),512,0,256,1,1);
        org.mockito.Mockito.when(structures.tile(org.mockito.Mockito.any(),org.mockito.Mockito.any(),org.mockito.Mockito.any()))
                .thenThrow(PredictionWorkDeferred.awaiting(0)).thenReturn(building);
        set(service,"structures",structures);
        arrive(32);
        quiet();
        assertEquals("QUEUED",invoke(manager,"enqueue",key,0,0,false,false).toString());
        long until = System.nanoTime()+TimeUnit.SECONDS.toNanos(20);
        while (manager.pendingCount()!=0 && System.nanoTime()<until) Thread.sleep(2);
        var first = residents(manager).get(key);
        org.mockito.Mockito.verify(structures).tile(org.mockito.Mockito.any(),org.mockito.Mockito.any(),org.mockito.Mockito.any());
        assertEquals(1,publications());
        assertNotNull(first.data().structures);
        assertFalse(first.data().completedTemplates);
        assertTrue(first.data().voxyTile.features().stream().anyMatch(b -> b.state().is(Blocks.SPRUCE_LOG)));
        var counter = (LongAdder)get(service,"woodyAnchors");
        long anchors = counter.sum();
        assertTrue(anchors > 0);
        var complete = settle();
        assertEquals(2,publications());
        assertTrue(complete.data().completedTemplates);
        assertTrue(complete.data().voxyTile.features().getLast().state().is(Blocks.BRICKS));
        assertEquals(anchors,counter.sum());
        assertSame(first.data().voxyTile.levels(),complete.data().voxyTile.levels());
    }

    @Test void theGroundIsPublishedWhenItsTemplatesFail() throws Exception {
        open(0, true);
        var failures = new LongAdder();
        ((PredictionFarDecoration) get(get(manager, "farDecorations"), "models")).biomeRules.put(0, new AbstractList<>() {
            @Override public Rule get(int index) {
                failures.increment();
                throw new PredictionBiomeCache.LookupFailure(0, 64, 0, new IllegalStateException("no such biome"));
            }
            @Override public int size() { return 1; }
        });
        arrive(8); arrive(9);
        quiet();
        long deadline = System.nanoTime()+TimeUnit.SECONDS.toNanos(20);
        while (failures.sum() == 0 && System.nanoTime() < deadline) {
            invoke(manager, "enqueue", key, 0, 0, false, false);
            Thread.sleep(2);
        }
        while (manager.pendingCount() != 0 && System.nanoTime() < deadline) Thread.sleep(2);
        // Each further failure is one of the surface lane, which tries the plants alone.
        assertEquals(1, failures.sum() - manager.failedTileCount(), "the first failure came with the ground");
        assertFalse(keys(manager, "dirtyTiles").contains(key));
        assertEquals(1, publications());
        var tile = residents(manager).get(key);
        assertTrue(tile.samples()[0].captured() && !tile.samples()[64].captured());
        assertFalse(tile.data().voxyTile.surfaceComplete(), "its plants are still to come");
    }

    @Test void anEditShowsItsGroundBeforeThePlants() throws Exception {
        open(0, true);
        arrive(8);
        manager.invalidate(8, 0);
        TimeUnit.NANOSECONDS.sleep(PredictionCaptureRefresh.QUIET_NANOS);
        settle();
        assertEquals(2, publications());
    }

    @Test void aWideTileShowsItsGroundBeforeThePlants() throws Exception {
        open(3, true);
        arrive(64);
        quiet();
        settle();
        assertEquals(2, publications());
    }
}
