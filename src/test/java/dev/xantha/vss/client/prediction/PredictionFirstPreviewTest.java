package dev.xantha.vss.client.prediction;

import dev.xantha.vss.client.prediction.PredictionFarDecoration.*;
import dev.xantha.vss.client.prediction.PredictionTileManager.*;
import dev.xantha.vss.client.prediction.PredictionVoxySource.*;
import dev.xantha.vss.compat.VoxyPredictionBridge;
import dev.xantha.vss.networking.payloads.WorldgenProfileS2CPayload.DimensionProfile;
import java.util.*;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static dev.xantha.vss.client.prediction.PredictionCanopyTest.MAPPER;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class PredictionFirstPreviewTest {
    @BeforeAll static void prepare() { PredictionCanopyTest.bootstrap(); }

    static Tile terrain(int lod, Column[] columns) {
        int size = 64 << lod;
        var key = new PredictionTileKey(Level.OVERWORLD, Math.floorDiv(-22593, size), 7005 / size, lod);
        return new Tile(key, key.tileX() * size, key.tileZ() * size, size, 8, size / 8,
                columns, List.of(), 1024);
    }

    static PredictionVoxyWorkPreparation.Result rank(Tile base) {
        return rank(base, true, Set.of());
    }

    static PredictionVoxyWorkPreparation.Result rank(Tile base, boolean pending, Set<PredictionTileKey> ready) {
        var layout = VssLodLayout.of(32768, 6, true, false);
        var key = base.key();
        var sample = PredictionVoxelFixtures.sample(68);
        var samples = new ClientColumnSample[]{pending ? PredictionSurfaceRefinement.basic(sample) : sample};
        var tile = new PredictionTile(key, new int[0], new int[0], samples, PredictionVoxelData.forVoxy(base),
                new PredictionDepthBound(0, 90), 0, 1, base.axis(), base.step());
        var residents = new RenderSnapshot(Level.OVERWORLD, layout, Map.of(key, tile), Map.of());
        return PredictionVoxyWorkPreparation.build(new PredictionVoxyWorkPreparation.Input(
                layout, null, null, -22185.5, 300, 5823.5, 1000, -64, 320, 768, 0, 0,
                Set.of(key), Set.of(), ready, Set.of(), residents, Map.of(), 1024));
    }

    static ClientTerrainSampler sampler() {
        var sampler = mock(ClientTerrainSampler.class);
        when(sampler.profile()).thenReturn(new DimensionProfile(Level.OVERWORLD.location(),
                20261216L, -64, 384, "noise", "overworld", 1));
        when(sampler.decorationContext()).thenReturn(sampler);
        when(sampler.supportsFarDecorations()).thenReturn(true);
        when(sampler.cacheBiomes()).thenReturn(List.of("biomeswevegone:skyris_vale"));
        return sampler;
    }

    static PredictionFarDecorations service(ClientTerrainSampler sampler, Template tree, double rate)
            throws ReflectiveOperationException {
        var catalog = new PredictionFarDecoration(sampler, true, 8);
        catalog.biomeRules.put(0, List.of(new Rule(PredictionFarDecoration.stringHash("biomeswevegone:skyris_trees"),
                rate, List.of(new Choice(null, rate, List.of(tree))), true)));
        var service = new PredictionFarDecorations(sampler);
        var models = PredictionFarDecorations.class.getDeclaredField("models");
        models.setAccessible(true);
        models.set(service, catalog);
        return service;
    }

    @Test void bareParentsEnterThePreviewQueueWhileSurfaceRefinementIsPending() throws Exception {
        var columns = new Column[64];
        Arrays.fill(columns, new Column(List.of(new Run(0, 68, Blocks.GRASS_BLOCK.defaultBlockState()),
                new Run(68, 69, Blocks.SNOW.defaultBlockState())), "biomeswevegone:skyris_vale"));
        for (int lod : new int[]{4, 3, 2}) {
            var base = terrain(lod, columns);
            var ranked = rank(base);
            assertTrue(ranked.terrain().contains(base.key()));
            assertTrue(ranked.previews().contains(base.key()), "preview step " + base.step());
            assertFalse(PredictionFarPolicy.preview(base, -22185.5, 5823.5, 1024, true));
        }
        var spans = new ArrayList<Span>();
        for (int z = 0; z < 4; z++) for (int x = 0; x < 4; x++)
            spans.add(new Span(x, z, 10, 13, Blocks.CHERRY_LEAVES.defaultBlockState()));
        var tree = new Template(spans, 13, true, Set.of(new GroundCondition(s -> s.is(Blocks.GRASS_BLOCK), true)));
        var sampler = sampler();
        var base = terrain(2, columns);
        var preview = service(sampler, tree, 1.5).preview(base, null, true, p -> false, () -> true);
        assertTrue(preview.features().stream().anyMatch(b -> b.state().is(Blocks.CHERRY_LEAVES) && b.minY() == 78));
        assertFalse(preview.surfaceComplete());
        assertTrue(preview.approximateDecorations());
        assertFalse(PredictionFarPolicy.preview(preview, -22185.5, 5823.5, 1024, false));
        verify(sampler, never()).sampleDisplay(anyInt(), anyInt());
    }

    @Test void refinedWideParentsKeepTheirPreviewWhileChildrenGetExactPlacement() {
        var columns = new Column[64 * 64];
        Arrays.fill(columns, new Column(List.of(new Run(0, 68, Blocks.GRASS_BLOCK.defaultBlockState())), "minecraft:plains"));
        var crown = new Box(0, 72, 0, 4, 76, 4, Blocks.OAK_LEAVES.defaultBlockState());
        for (int lod : new int[]{4, 3, 2}) {
            var base = terrain(lod, columns);
            var key = base.key();
            boolean exact = lod == 2;
            for (boolean complete : new boolean[]{false, true}) {
                var refined = new Tile(key, base.baseX(), base.baseZ(), base.span(), 64, 1 << lod,
                        columns, List.of(crown), 1024, complete, 0, null, true);
                var ranked = rank(refined, false, complete ? Set.of(key) : Set.of());
                assertEquals(exact, ranked.surfaces().contains(key), "span " + base.span());
                assertEquals(exact && complete, ranked.promotions().contains(key));
                assertFalse(ranked.previews().contains(key));
            }
        }
    }

    @Test void coarseMeshShowsOneCrownLayerWithSnowGapsAndStableFaceReads() {
        var snow = Blocks.SNOW.defaultBlockState();
        var leaves = Blocks.CHERRY_LEAVES.defaultBlockState();
        var columns = new Column[64];
        Arrays.fill(columns, new Column(List.of(new Run(0, 68, Blocks.GRASS_BLOCK.defaultBlockState()),
                new Run(68, 69, snow)), "biomeswevegone:skyris_vale"));
        var boxes = new ArrayList<Box>();
        for (int z = 0; z < 256; z += 4) for (int x = 0; x < 128; x += 4)
            boxes.add(new Box(x, 78, z, x + 4, 86, z + 4, leaves));
        var key = new PredictionTileKey(Level.OVERWORLD, 0, 0, 2);
        var tile = new Tile(key, 0, 0, 256, 8, 32, columns, boxes, 1024, false, 0, null, true, 32, boxes.size());
        for (int lod : new int[]{5, 6}) {
            long pos = VoxyPredictionBridge.position(lod, 0, 0, 0);
            int y = 80 >> lod;
            long[] first;
            try (var source = new PredictionVoxySource()) {
                source.put(tile);
                var face = source.face(pos, MAPPER, 0);
                first = source.section(pos, MAPPER);
                assertEquals(first[y << 10], face[y << 5]);
                assertEquals(MAPPER.map(leaves, ""), first[y << 10] & (0xfffffL << 27));
                assertEquals(MAPPER.map(snow, ""), first[y << 10 | 192 >> lod] & (0xfffffL << 27));
                assertEquals(0, first[(y + 1) << 10] & (0xfffffL << 27));
            }
            try (var source = new PredictionVoxySource()) {
                source.put(tile);
                assertArrayEquals(first, source.section(pos, MAPPER));
            }
        }
    }
}
