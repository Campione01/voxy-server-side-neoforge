package dev.xantha.vss.client.prediction;

import static org.junit.jupiter.api.Assertions.*;

import dev.xantha.vss.client.prediction.RtfDecoratorsTest.Scene.Region;
import dev.xantha.vss.client.prediction.RtfDecoratorsTest.Scene.World;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.stream.Stream;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.levelgen.GenerationStep;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

/** ReTerraForged's own forests in template-only distant tiles against the forests the game grows, with -PvssReTerraForgedJar. */
@EnabledIfSystemProperty(named = "vss.reTerraForgedJar", matches = ".+")
class RtfFarForestsTest {
    @BeforeAll static void applyRtfsMixins() throws Exception { RtfPreviewNoiseTest.applyRtfsMixins(); }

    @Test void probe1() throws Exception { RtfPreviewNoiseTest.inGame(Scene.class, "probe1", false); }
    @Test void probe3() throws Exception { RtfPreviewNoiseTest.inGame(Scene.class, "probe3", false); }
    @Test void probe5() throws Exception { RtfPreviewNoiseTest.inGame(Scene.class, "probe5", false); }
    @Test void probe7() throws Exception { RtfPreviewNoiseTest.inGame(Scene.class, "probe7", false); }

    static final class Scene {
        private static final int VEGETATION = GenerationStep.Decoration.VEGETAL_DECORATION.ordinal();

        /** A biome's vanilla vegetation as RTF's biome modifiers change it: features put first, and one replaced by another. */
        private record Change(ResourceKey<Biome> biome, List<String> first, String replaced, String forest) {
            Stream<Holder<PlacedFeature>> of(Biome biome, Function<String, Holder<PlacedFeature>> rtf) {
                var own = biome.getGenerationSettings().features().get(VEGETATION);
                assertTrue(own.stream().anyMatch(this::replaces), "vanilla has no " + replaced);
                return Stream.concat(first.stream().map(rtf), own.stream().filter(plant -> !UNSUPPORTED.contains(name(plant)))
                        .map(plant -> replaces(plant) ? rtf.apply(forest) : plant));
            }
            private boolean replaces(Holder<PlacedFeature> plant) { return name(plant).equals(replaced); }
            private static String name(Holder<PlacedFeature> plant) { return plant.unwrapKey().orElseThrow().location().getPath(); }
            /** Rare plants whose survival tests need NeoForge's fluid types or a light engine, which these registries do not have. */
            private static final List<String> UNSUPPORTED = List.of("patch_sugar_cane", "brown_mushroom_normal", "red_mushroom_normal",
                    "brown_mushroom_taiga", "red_mushroom_taiga", "brown_mushroom_old_growth", "red_mushroom_old_growth");
        }
        private static final Change BIRCH = new Change(Biomes.BIRCH_FOREST, List.of("birch_forest_grass", "shrubs/plains_bush"), "trees_birch", "birch_trees");
        private static final Change FIR = new Change(Biomes.GROVE, List.of(), "trees_grove", "fir_trees");
        private static final Change WIND = new Change(Biomes.WINDSWEPT_FOREST, List.of("shrubs/taiga_scrub_bush"), "trees_windswept_forest", "fir_trees");
        private static final Change REDWOOD = new Change(Biomes.OLD_GROWTH_PINE_TAIGA, List.of(), "trees_old_growth_pine_taiga", "redwood_trees");

        /** One tree: where it stands, what it is made of and how high it is. */
        record Tree(BlockPos root, String kind, int height) { }

        private static String kind(Stream<BlockState> blocks) {
            var names = new TreeSet<String>();
            blocks.filter(state -> state.is(BlockTags.LOGS) || state.is(BlockTags.LEAVES))
                    .forEach(state -> names.add(BuiltInRegistries.BLOCK.getKey(state.getBlock()).getPath()));
            return String.join("+", names);
        }

        /** Chunks the game generates and decorates one after another, in an order players could cause. */
        private static final class Land {
            private final Map<Long, ProtoChunk> chunks = new HashMap<>();
            private final List<Tree> trees = new ArrayList<>();
            private final ServerLevel server;
            final Map<Long, Integer> tops = new HashMap<>();
            String soil(long at) {
                int x = BlockPos.getX(at), z = BlockPos.getZ(at), y = tops.get(at);
                var chunk = chunks.get(ChunkPos.asLong(x >> 4, z >> 4));
                return BuiltInRegistries.BLOCK.getKey(chunk.getBlockState(new BlockPos(x, y, z)).getBlock()).getPath() + "<"
                        + BuiltInRegistries.BLOCK.getKey(chunk.getBlockState(new BlockPos(x, y + 1, z)).getBlock()).getPath();
            }

            Land(World world, ChunkPos corner, int size, boolean alone) {
                server = Region.server(world);
                var around = ChunkPos.rangeClosed(new ChunkPos(corner.x - 3, corner.z - 3), new ChunkPos(corner.x + size + 2, corner.z + size + 2)).toList();
                around.forEach(pos -> chunks.put(pos.toLong(), RtfDecoratorsTest.Scene.chunk(world, pos)));
                new Region(server, chunks, corner).fill(world, pos -> outside(pos, corner, size) <= 2);
                for (var pos : around) if (outside(pos, corner, size) <= 0) for (int i = 0; i < 256; i++) {
                    int x = pos.getMinBlockX() + (i & 15), z = pos.getMinBlockZ() + (i >> 4), y = chunks.get(pos.toLong()).getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.WORLD_SURFACE_WG, x, z);
                    tops.put(BlockPos.asLong(x, 0, z), y);
                }
                var order = new ArrayList<>(around.stream().filter(pos -> outside(pos, corner, size) <= 1).toList());
                Collections.shuffle(order, new Random(42));
                for (var at : order) {
                    var plot = new Plot(at, world.server());
                    world.generator().applyBiomeDecoration(plot, chunks.get(at.toLong()), plot.structures);
                    plot.end();
                    if (alone) plot.written.keySet().forEach(pos -> chunks.get(ChunkPos.asLong(pos)).setBlockState(pos, Blocks.AIR.defaultBlockState(), false));
                    if (outside(at, corner, size) == 0) trees.addAll(plot.grown);
                }
            }

            private static int outside(ChunkPos pos, ChunkPos corner, int size) {
                return Math.max(Math.max(corner.x - pos.x, pos.x - corner.x - size + 1), Math.max(corner.z - pos.z, pos.z - corner.z - size + 1));
            }

            /** RTF's template trees ask for the server's templates, then for the ground below their root, and then write. */
            private final class Plot extends Region {
                private final MinecraftServer templates;
                private final List<Tree> grown = new ArrayList<>();
                private boolean asked;
                private BlockPos root;
                private final Map<BlockPos, BlockState> tree = new HashMap<>();
                private boolean ready;
                Plot(ChunkPos at, MinecraftServer templates) { super(server, chunks, at); this.templates = templates; ready = true; }
                void end() {
                    if (!tree.isEmpty()) grown.add(new Tree(root, kind(tree.values().stream()),
                            tree.keySet().stream().mapToInt(BlockPos::getY).max().orElseThrow() + 1 - root.getY()));
                    tree.clear();
                    root = null;
                    asked = false;
                }
                @Override public MinecraftServer getServer() { if (ready) { end(); asked = true; } return templates; }
                @Override public void setCurrentlyGenerating(java.util.function.Supplier<String> feature) { if (ready) end(); super.setCurrentlyGenerating(feature); }
                @Override public BlockState getBlockState(BlockPos pos) {
                    if (ready && asked) { root = pos.above().immutable(); asked = false; }
                    return super.getBlockState(pos);
                }
                @Override public boolean setBlock(BlockPos pos, BlockState state, int flags, int depth) {
                    if (root != null) tree.put(pos.immutable(), state);
                    return super.setBlock(pos, state, flags, depth);
                }
            }
        }

        private static Map<String, Integer> kinds(List<Tree> trees) {
            var result = new TreeMap<String, Integer>();
            for (var tree : trees) result.merge(tree.kind + " " + tree.height, 1, Integer::sum);
            return result;
        }

        static void probe0() throws Exception { probe(BIRCH, false); }
        static void probe1() throws Exception { probe(BIRCH, true); }
        static void probe2() throws Exception { probe(FIR, false); }
        static void probe3() throws Exception { probe(FIR, true); }
        static void probe4() throws Exception { probe(WIND, false); }
        static void probe5() throws Exception { probe(WIND, true); }
        static void probe6() throws Exception { probe(REDWOOD, false); }
        static void probe7() throws Exception { probe(REDWOOD, true); }
        /** The trees a distant tile of this step plants on the land, from ground as the tile pipeline samples it. */
        private static List<Tree> far(World world, ChunkPos corner, int size, int step, boolean refined) {
            var terrain = new PredictionSurfaceTerrainSampler(world.sampler());
            int span = Math.max(size * 16, step * 8), axis = span / step, grid = axis + 2;
            int tileX = Math.floorDiv(corner.getMinBlockX(), span), tileZ = Math.floorDiv(corner.getMinBlockZ(), span), x = tileX * span, z = tileZ * span;
            var samples = new ClientColumnSample[grid * grid];
            assertTrue(terrain.sampleLodGridRequest(x - step, z - step, step, grid, samples, !refined, () -> true));
            if (refined) PredictionSurfaceRefinement.completeGrid(terrain, x, z, step, grid, samples, () -> true);
            var tile = PredictionVoxySource.build(new PredictionTileManager.PredictionTileKey(net.minecraft.world.level.Level.OVERWORLD, tileX, tileZ, 0), samples, grid, step,
                    terrain, PredictionVegetation.Tile.EMPTY, null, false);
            var ground = new ClientColumnSample[(axis + 1) * (axis + 1)];
            for (int dz = 0; dz <= axis; dz++) System.arraycopy(samples, (dz + 1) * grid + 1, ground, dz * (axis + 1), axis + 1);
            var catalog = new PredictionFarDecoration(terrain, true, 8);
            catalog.initialize(() -> true);
            var session = catalog.session();
            var result = new ArrayList<Tree>();
            try (var scope = session.enter(() -> true, chunk -> false, tile)) {
                if (step > 16) session.usePreviewGround(ground);
                else session.useResidentAnchors(ground);
                long start = System.nanoTime();
                for (var tree : session.generate(x, z, span, Math.min(step, 16), true).anchors()) {
                    if (tree.model().woody() && Land.outside(new ChunkPos(new BlockPos(tree.x(), 0, tree.z())), corner, size) == 0)
                        result.add(new Tree(new BlockPos(tree.x(), tree.y(), tree.z()), kind(tree.model().spans().stream().map(PredictionFarDecoration.Span::state)), tree.model().height()));
                }
                System.out.println("PROBE   step " + step + " refined " + refined + " trees " + result.size() + " " + kinds(result) + " ms " + (System.nanoTime() - start) / 1000000);
            }
            return result;
        }

        static void probe(Change change, boolean grass) throws Exception {
            var world = RtfDecoratorsTest.Scene.open(change.biome, grass ? change::of : (biome, rtf) -> Stream.of(rtf.apply(change.forest)));
            int found = 0, size = 8;
            var forests = world.sampler().ownForests();
            for (var feature : world.generator().getBiomeSource().possibleBiomes().iterator().next().value().getGenerationSettings().features().get(VEGETATION).stream()
                    .map(Holder::value).filter(forests::covers).toList()) {
                var options = forests.options(feature.feature().value());
                System.out.println("PROBE options " + options.size());
                for (var option : options) {
                    var models = forests.models(option.feature().feature().value());
                    System.out.println("PROBE option " + option.share() + " " + option.feature().placement() + " " + (models == null ? "not own" : models.size()));
                    if (models != null) for (var model : models) {
                        var level = new PredictionTemplateStampLevel(5, world.sampler(), Blocks.GRASS_BLOCK.defaultBlockState(), true) {
                            @Override public Holder<Biome> getBiome(BlockPos p) { return world.sampler().cacheBiomeHolder(0); }
                        };
                        try { System.out.println("PROBE model " + PredictionConfiguredFeaturePlacement.place(model, level, world.generator(), net.minecraft.util.RandomSource.create(5), new BlockPos(0, 64, 0)) + " " + level.placed().size()
                                + " " + level.placed().keySet().stream().mapToInt(BlockPos::getY).summaryStatistics()); }
                        catch (RuntimeException failure) { failure.printStackTrace(System.out); }
                    }
                }
            }
            for (int i = 0; i < 400 && found < 3; i++) {
                var corner = new ChunkPos((i % 20 * 3 - 20) * size, (i / 20 * 4) * size);
                int low = Integer.MAX_VALUE, high = 0;
                for (int dx = 0; dx <= size * 16; dx += 16) for (int dz = 0; dz <= size * 16; dz += 16) {
                    int y = world.sampler().surfaceY(corner.getMinBlockX() + dx, corner.getMinBlockZ() + dz);
                    low = Math.min(low, y);
                    high = Math.max(high, y);
                }
                if (low <= RtfDecoratorsTest.Scene.SEA + 1) continue;
                found++;
                var land = new Land(world, corner, size, false);
                System.out.println("PROBE " + change.biome.location().getPath() + " " + corner + " heights " + low + ".." + high + " SERVER " + land.trees.size() + " " + kinds(land.trees));
                for (int step : new int[]{32, 16, 8, 4, 1}) for (boolean refined : new boolean[]{false, true}) {
                    var trees = far(world, corner, size, step, refined);
                    var there = new java.util.HashSet<Long>();
                    land.trees.forEach(tree -> there.add(BlockPos.asLong(tree.root.getX(), 0, tree.root.getZ())));
                    var here = new java.util.HashSet<Long>();
                    trees.forEach(tree -> here.add(BlockPos.asLong(tree.root.getX(), 0, tree.root.getZ())));
                    var extra = new TreeMap<String, Integer>();
                    here.stream().filter(at -> !there.contains(at)).forEach(at -> extra.merge(land.soil(at), 1, Integer::sum));
                    var missing = new TreeMap<String, Integer>();
                    there.stream().filter(at -> !here.contains(at)).forEach(at -> missing.merge(land.soil(at), 1, Integer::sum));
                    System.out.println("PROBE   extra " + extra + " missing " + missing);
                }
            }
        }
    }
}
