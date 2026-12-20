package dev.xantha.vss.client.prediction;

import static dev.xantha.vss.client.prediction.ConfluenceTaigaReplay.*;
import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonObject;
import com.mojang.serialization.Codec;
import com.mojang.serialization.JsonOps;
import com.mojang.serialization.MapCodec;
import java.util.BitSet;
import java.util.List;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.levelgen.feature.ConfiguredFeature;
import net.minecraft.world.level.levelgen.feature.Feature;
import net.minecraft.world.level.levelgen.feature.configurations.RandomFeatureConfiguration;
import net.minecraft.world.level.levelgen.feature.configurations.TreeConfiguration;
import net.minecraft.world.level.levelgen.feature.featuresize.FeatureSize;
import net.minecraft.world.level.levelgen.feature.foliageplacers.FoliagePlacer;
import net.minecraft.world.level.levelgen.feature.stateproviders.BlockStateProvider;
import net.minecraft.world.level.levelgen.feature.trunkplacers.TrunkPlacer;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;

/** S29 selector only. Both passes use the same captured H and its available source-chunk halo. */
final class ConfluenceTaigaS29 {
    private static final int STEP = 4, AXIS = 64, SPAN = AXIS * STEP;
    private static final int CX = -1381, CZ = 418;
    private static final List<String> SPECIES = List.of("confluence:pine_tree", "natures_spirit:small_larch_tree",
            "natures_spirit:fir_tree", "minecraft:spruce");

    static ConfiguredFeature<?, ?> natureTree(ClassLoader loader, String id, JsonObject configured,
                                              JsonObject checked) throws Exception {
        boolean larch = id.equals(SPECIES.get(1));
        assertTrue(larch || id.equals(SPECIES.get(2)), id);
        String species = larch ? "larch" : "fir";
        var config = configured.getAsJsonObject("config");
        var placer = config.getAsJsonObject("foliage_placer");
        assertEquals("minecraft:tree", configured.get("type").getAsString());
        assertEquals("natures_spirit:" + species + "_foliage_placer", placer.get("type").getAsString());
        var type = loader.loadClass("net.hibiscus.natures_spirit.world.foliage_placer."
                + (larch ? "Larch" : "Fir") + "FoliagePlacer").asSubclass(FoliagePlacer.class);
        var field = java.util.Arrays.stream(type.getDeclaredFields())
                .filter(f -> java.lang.reflect.Modifier.isStatic(f.getModifiers())
                        && (MapCodec.class.isAssignableFrom(f.getType()) || Codec.class.isAssignableFrom(f.getType())))
                .findFirst().orElseThrow();
        field.setAccessible(true);
        Object value = field.get(null);
        Codec<?> codec = value instanceof MapCodec<?> map ? map.codec() : (Codec<?>) value;
        var foliage = type.cast(codec.parse(JsonOps.INSTANCE, placer).getOrThrow());
        // Keep distinct vanilla block carriers without bootstrapping the mod's block registry.
        // The actual external foliage class and its radius, offset and trunk-height providers run unchanged.
        var sapling = checked.getAsJsonArray("placement").get(0).getAsJsonObject()
                .getAsJsonObject("predicate").getAsJsonObject("state");
        assertEquals("natures_spirit:" + species + "_sapling", sapling.get("Name").getAsString());
        sapling.addProperty("Name", "minecraft:spruce_sapling");
        assertTrue(config.getAsJsonArray("decorators").isEmpty());
        assertFalse(config.has("root_placer"));
        var builder = new TreeConfiguration.TreeConfigurationBuilder(
                BlockStateProvider.simple(larch ? Blocks.BIRCH_LOG : Blocks.DARK_OAK_LOG),
                TrunkPlacer.CODEC.parse(JsonOps.INSTANCE, config.get("trunk_placer")).getOrThrow(),
                BlockStateProvider.simple(larch ? Blocks.BIRCH_LEAVES : Blocks.DARK_OAK_LEAVES),
                foliage, FeatureSize.CODEC.parse(JsonOps.INSTANCE, config.get("minimum_size")).getOrThrow())
                .dirt(BlockStateProvider.CODEC.parse(JsonOps.INSTANCE, config.get("dirt_provider")).getOrThrow());
        if (config.get("ignore_vines").getAsBoolean()) builder.ignoreVines();
        if (config.get("force_dirt").getAsBoolean()) builder.forceDirt();
        System.out.printf("S29 %s foliage=%s parameters=%s%n", id, foliage.getClass().getName(), placer);
        return new ConfiguredFeature<>(Feature.TREE, builder.build());
    }

    static void run(boolean before, PlacedFeature trees, ClientTerrainSampler sampler, Ground ground) throws Exception {
        String label = before ? "baseline" : "candidate";
        var vegetation = new PredictionVegetation(sampler, null, true);
        // First source, before any neighbours or prior failures. A rolled-back transaction leaves
        // no tree here; freeze is the only other feature with a nonzero placement count.
        var centre = vegetation.chunk(CX, CZ);
        var first = vegetation.performanceSnapshot();
        long logs = centre.values().stream().filter(s -> s.is(BlockTags.LOGS)).count();
        long leaves = centre.values().stream().filter(s -> s.is(BlockTags.LEAVES)).count();
        System.out.printf("S29 H %s source=(%d,%d) logs=%d leaves=%d failures=%s details=%s%n",
                label, CX, CZ, logs, leaves, first.get("failedFeatures"), first.get("featureFailureDetails"));
        int special = 0;
        for (int cz = CZ0; cz <= CZ1; cz++) for (int cx = CX0; cx <= CX1; cx++) {
            if (!ground.captured(cx, cz)) continue;
            var blocks = cx == CX && cz == CZ ? centre : vegetation.chunk(cx, cz);
            for (var state : blocks.values()) if (state.is(Blocks.CHERRY_LEAVES)) special++;
        }
        var stats = vegetation.performanceSnapshot();
        System.out.printf("S29 H %s specialPineLeaves=%d %s%n", label, special, vegetation.diagnostics());
        var service = new PredictionFarDecorations(sampler);
        int previewTrees = 0, formalTrees = 0;
        for (int z = Math.floorDiv(Z0, SPAN) * SPAN; z < Z1; z += SPAN) {
            for (int x = Math.floorDiv(X0, SPAN) * SPAN; x < X1; x += SPAN) {
                var halo = new ClientColumnSample[(AXIS + 2) * (AXIS + 2)];
                for (int j = 0; j < AXIS + 2; j++) for (int i = 0; i < AXIS + 2; i++)
                    halo[j * (AXIS + 2) + i] = ground.at(x + (i - 1) * STEP, z + (j - 1) * STEP);
                var display = RealWorldReplay.display(halo, AXIS);
                var base = PredictionVoxySource.build(RealWorldReplay.key(x, z, SPAN), halo, AXIS + 2, STEP,
                        sampler, PredictionVegetation.Tile.EMPTY, null, false);
                var preview = service.preview(base, display, null, true, k -> false, () -> true);
                previewTrees += tile(label, "preview", PredictionSnowCover.preview(preview, display, sampler), ground);
                var plants = vegetation.cachedDisplayForRendering(x, z, SPAN, STEP, k -> false);
                var formal = base.withVegetation(plants, null, true);
                var samples = PredictionSnowCover.withWeather(display, formal, plants, null);
                formalTrees += tile(label, "formal", PredictionSnowCover.preview(formal, samples, sampler), ground);
            }
        }
        System.out.printf("S29 H %s previewTrees=%d formalTrees=%d%n", label, previewTrees, formalTrees);

        // Inspect the very catalog used by the preview. No second capture or hand-made templates.
        var field = PredictionFarDecorations.class.getDeclaredField("models");
        field.setAccessible(true);
        var catalog = (PredictionFarDecoration) field.get(service);
        var choices = catalog.parsed.getOrDefault(trees, List.of());
        var config = (RandomFeatureConfiguration) trees.feature().value().config();
        System.out.printf("S29 H %s replaced=%s choices=%d attempts=%d failures=%d%n", label,
                catalog.replaced.contains(trees), choices.size(), catalog.templateAttempts, catalog.templateFailures);
        for (int i = 0; i < SPECIES.size(); i++) {
            var child = i == 3 ? config.defaultFeature : config.features.get(i).feature;
            var feature = child.value().feature().value();
            var models = catalog.templates.getOrDefault(feature, List.of());
            long woody = models.stream().filter(PredictionFarDecoration.Template::woody).count();
            System.out.printf("S29 H %s child=%s featureClass=%s templates=%d woody=%d%n", label, SPECIES.get(i),
                    feature.feature().getClass().getName(), models.size(), woody);
        }
        // Same positive assertions against the unwoven baseline and the candidate, after all measurements.
        assertAll(
                () -> assertEquals(1L, first.get("generatedChunks")),
                () -> assertEquals(0L, first.get("failedFeatures"), "source (-1381,418) must commit"),
                () -> assertTrue(logs > 0 && leaves > 0, "source (-1381,418) must retain trees"),
                () -> assertEquals((long) ground.chunks, stats.get("generatedChunks")),
                () -> assertEquals(0L, stats.get("failedFeatures"), "no failed H selector transactions"),
                () -> assertEquals(0, stats.get("unsupportedFeatures")),
                () -> assertTrue(catalog.replaced.contains(trees), "trees_taiga must be active in preview"),
                () -> assertEquals(4, choices.size(), "all four selector branches must survive"),
                () -> assertEquals(1, catalog.biomeRules.get(0).size(), "one nonzero taiga rule"));
        assertTrue(special > 0, "Confluence's special placement must execute on the captured hill");
        var pine = choices.getFirst().models();
        assertEquals(4, pine.size());
        assertEquals(1, pine.stream().filter(model -> model.spans().stream()
                .anyMatch(span -> span.state().is(Blocks.OAK_LOG))).count(),
                "the first three seeds alone only capture the original pine");
        assertTrue(previewTrees > 0 && formalTrees > 0, "both passes must publish trees in H");
        for (int i = 0; i < SPECIES.size(); i++) {
            var child = i == 3 ? config.defaultFeature : config.features.get(i).feature;
            var choice = choices.get(i);
            assertSame(child.value().feature().value(), choice.feature(), SPECIES.get(i));
            assertTrue(choice.weight() > 0, SPECIES.get(i));
            assertTrue(choice.models().stream().anyMatch(model -> model.woody()
                    && model.spans().stream().anyMatch(span -> span.state().is(BlockTags.LOGS))
                    && model.spans().stream().anyMatch(span -> span.state().is(BlockTags.LEAVES))), SPECIES.get(i));
        }
    }

    // Count the same physical unit in both passes: distinct H columns with a log at planting height.
    // Bytes include terrain, feature indexes and all retained projection levels of this bounded tile.
    private static int tile(String label, String pass, PredictionVoxySource.Tile tile, Ground ground) {
        var roots = new BitSet(SPAN * SPAN);
        int pine = 0, larch = 0, fir = 0, spruceOrPine = 0;
        for (var box : tile.features()) {
            if (!box.state().is(BlockTags.LOGS)) continue;
            for (int z = box.minZ(); z < box.maxZ(); z++) for (int x = box.minX(); x < box.maxX(); x++) {
                int wx = tile.baseX() + x, wz = tile.baseZ() + z;
                if (!hill(wx, wz) || roots.get(z * SPAN + x)) continue;
                int y = ground.at(wx, wz).surfaceY();
                if (y < box.minY() || y >= box.maxY()) continue;
                roots.set(z * SPAN + x);
                if (box.state().is(Blocks.OAK_LOG)) pine++;
                else if (box.state().is(Blocks.BIRCH_LOG)) larch++;
                else if (box.state().is(Blocks.DARK_OAK_LOG)) fir++;
                else spruceOrPine++;
            }
        }
        System.out.printf("S29 H %s pass=%s tile=(%d,%d) span=%d step=%d trees=%d specialPine=%d larch=%d "
                        + "fir=%d spruceOrVanillaPine=%d boxes=%d baseBoxes=%d estimatedResidentBytes=%d "
                        + "boxBytes=%d indexBytes=%d%n",
                label, pass, tile.key().tileX(), tile.key().tileZ(), SPAN, STEP, roots.cardinality(), pine, larch,
                fir, spruceOrPine, tile.boxCount(), tile.features().size(), tile.bytes(), tile.boxBytes(), tile.indexBytes());
        return roots.cardinality();
    }
}
