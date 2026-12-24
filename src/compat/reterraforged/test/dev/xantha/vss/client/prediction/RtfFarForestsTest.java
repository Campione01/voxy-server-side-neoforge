package dev.xantha.vss.client.prediction;

import static org.junit.jupiter.api.Assertions.*;

import dev.xantha.vss.client.prediction.RtfDecoratorsTest.Scene.Region;
import dev.xantha.vss.client.prediction.RtfDecoratorsTest.Scene.World;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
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
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.levelgen.GenerationStep;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.feature.TreeFeature;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

/** ReTerraForged's own forests in template-only distant tiles against the forests the game grows, with -PvssReTerraForgedJar. */
@EnabledIfSystemProperty(named = "vss.reTerraForgedJar", matches = ".+")
class RtfFarForestsTest {
    @BeforeAll static void applyRtfsMixins() throws Exception { RtfPreviewNoiseTest.applyRtfsMixins(); }

    @Test void birchForest() throws Exception { RtfPreviewNoiseTest.inGame(Scene.class, "birch", false); }
    @Test void firForest() throws Exception { RtfPreviewNoiseTest.inGame(Scene.class, "fir", false); }
    @Test void redwoodForest() throws Exception { RtfPreviewNoiseTest.inGame(Scene.class, "redwood", false); }
    /** RTF puts its firs into the grove too, where they find snow below them and hardly ever grow. */
    @Test void snowyGrove() throws Exception { RtfPreviewNoiseTest.inGame(Scene.class, "grove", false); }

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
        private static final Change SNOW = new Change(Biomes.GROVE, List.of(), "trees_grove", "fir_trees");
        private static final Change FIR = new Change(Biomes.WINDSWEPT_FOREST, List.of("shrubs/taiga_scrub_bush"), "trees_windswept_forest", "fir_trees");
        private static final Change REDWOOD = new Change(Biomes.OLD_GROWTH_PINE_TAIGA, List.of(), "trees_old_growth_pine_taiga", "redwood_trees");

        /** One tree: where it stands, what it is made of and how high it is. Only RTF's bushes are as low as two blocks. */
        record Tree(BlockPos root, String kind, int height) {
            boolean bush() { return height <= 2; }
        }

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
            private final Map<Long, Integer> tops = new HashMap<>();

            Land(World world, ChunkPos corner, int size) {
                server = Region.server(world);
                var around = ChunkPos.rangeClosed(new ChunkPos(corner.x - 3, corner.z - 3), new ChunkPos(corner.x + size + 2, corner.z + size + 2)).toList();
                around.forEach(pos -> chunks.put(pos.toLong(), RtfDecoratorsTest.Scene.chunk(world, pos)));
                new Region(server, chunks, corner).fill(world, pos -> outside(pos, corner, size) <= 2);
                for (var pos : around) if (outside(pos, corner, size) <= 0) for (int i = 0; i < 256; i++) {
                    int x = pos.getMinBlockX() + (i & 15), z = pos.getMinBlockZ() + (i >> 4);
                    tops.put(BlockPos.asLong(x, 0, z), chunks.get(pos.toLong()).getHeight(Heightmap.Types.WORLD_SURFACE_WG, x, z));
                }
                var order = new ArrayList<>(around.stream().filter(pos -> outside(pos, corner, size) <= 1).toList());
                Collections.shuffle(order, new Random(42));
                for (var at : order) {
                    var plot = new Plot(at, world.server());
                    world.generator().applyBiomeDecoration(plot, chunks.get(at.toLong()), plot.structures);
                    plot.end();
                    if (outside(at, corner, size) == 0) trees.addAll(plot.grown);
                }
            }

            /** Whether the finished ground at a tree's column is anything it roots in. */
            boolean carries(Tree tree) {
                var ground = ground(tree.root);
                return TreeFeature.isDirt(ground) || tree.bush() && ground.is(BlockTags.BASE_STONE_OVERWORLD);
            }

            private BlockState ground(BlockPos at) {
                var pos = new BlockPos(at.getX(), tops.get(BlockPos.asLong(at.getX(), 0, at.getZ())), at.getZ());
                return chunks.get(ChunkPos.asLong(pos)).getBlockState(pos);
            }

            /** RTF 0.0.8 answers that it placed no bush where one stands now. Distant templates leave out what a feature denies. */
            boolean admits(World world, PlacedFeature bush) {
                for (var top : tops.entrySet()) {
                    var pos = new BlockPos(BlockPos.getX(top.getKey()), top.getValue() + 1, BlockPos.getZ(top.getKey()));
                    var region = new Region(server, chunks, new ChunkPos(pos));
                    if (!TreeFeature.isDirt(ground(pos)) || !region.getBlockState(pos).isAir()) continue;
                    boolean admitted = bush.feature().value().place(region, world.generator(), RandomSource.create(0), pos);
                    assertFalse(region.written.isEmpty(), "no bush at " + pos);
                    return admitted;
                }
                return fail("no ground for a bush");
            }

            private static int outside(ChunkPos pos, ChunkPos corner, int size) {
                return Math.max(Math.max(corner.x - pos.x, pos.x - corner.x - size + 1), Math.max(corner.z - pos.z, pos.z - corner.z - size + 1));
            }

            /** RTF's template trees ask for the server's templates, then for the ground below their root, and then write. Its bushes start with the trunk. */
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
                    if (root == null && state.is(BlockTags.LOGS)) root = pos.immutable();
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

        /** A distant tile as the player sees it: the blocks between samples, and whether its ground is finished yet. */
        private record View(int step, boolean finished) { }

        /** The trees that a template-only tile plants on the land, from ground as the tile pipeline samples it. */
        private static List<Tree> far(World world, ChunkPos corner, View view) throws Exception {
            var terrain = new PredictionSurfaceTerrainSampler(world.sampler());
            int step = view.step, span = SIZE * 16, axis = span / step, grid = axis + 2;
            int tileX = Math.floorDiv(corner.getMinBlockX(), span), tileZ = Math.floorDiv(corner.getMinBlockZ(), span), x = tileX * span, z = tileZ * span;
            assertEquals(corner, new ChunkPos(x >> 4, z >> 4));
            var samples = new ClientColumnSample[grid * grid];
            assertTrue(terrain.sampleLodGridRequest(x - step, z - step, step, grid, samples, true, () -> true));
            if (view.finished) PredictionSurfaceRefinement.completeGrid(terrain, x, z, step, grid, samples, () -> true);
            var tile = PredictionVoxySource.build(new PredictionTileManager.PredictionTileKey(Level.OVERWORLD, tileX, tileZ, 0), samples, grid, step,
                    terrain, PredictionVegetation.Tile.EMPTY, null, false);
            var ground = new ClientColumnSample[(axis + 1) * (axis + 1)];
            for (int dz = 0; dz <= axis; dz++) System.arraycopy(samples, (dz + 1) * grid + 1, ground, dz * (axis + 1), axis + 1);
            var before = terrainTiles(world, corner);
            var catalog = new PredictionFarDecoration(terrain, true, 8);
            catalog.initialize(() -> true);
            var session = catalog.session();
            var result = new ArrayList<Tree>();
            try (var scope = session.enter(() -> true, chunk -> false, tile)) {
                if (step > 16) session.usePreviewGround(ground);
                else session.useResidentAnchors(ground);
                for (var tree : session.generate(x, z, span, Math.min(step, 16), true).anchors()) {
                    var root = new BlockPos(tree.x(), tree.y(), tree.z());
                    if (tree.model().woody() && Land.outside(new ChunkPos(root), corner, SIZE) == 0)
                        result.add(new Tree(root, kind(tree.model().spans().stream().map(PredictionFarDecoration.Span::state)), tree.model().height()));
                }
            }
            var started = terrainTiles(world, corner);
            started.removeAll(before);
            assertEquals(Set.of(), started, "planting made RTF generate terrain");
            return result;
        }

        /** The chunks in and around the land whose terrain tile RTF has at hand. */
        private static Set<ChunkPos> terrainTiles(World world, ChunkPos corner) throws Exception {
            Object cache = world.context().getClass().getField("cache").get(world.context());
            var present = cache.getClass().getMethod("provideAtChunkIfPresent", int.class, int.class);
            var result = new HashSet<ChunkPos>();
            for (var pos : ChunkPos.rangeClosed(new ChunkPos(corner.x - SIZE, corner.z - SIZE), new ChunkPos(corner.x + 2 * SIZE - 1, corner.z + 2 * SIZE - 1)).toList())
                if (present.invoke(cache, pos.x, pos.z) != null) result.add(pos);
            return result;
        }

        /** Lands of SIZE chunks without water, or with a shore. */
        private static List<ChunkPos> lands(World world, boolean shore, int count) {
            var result = new ArrayList<ChunkPos>();
            for (int i = 0; result.size() < count; i++) {
                assertTrue(i < 800, "no such land");
                var corner = new ChunkPos((i % 20 * 3 - 20) * SIZE, i / 20 * 4 * SIZE);
                int wet = 0;
                for (int dx = 0; dx < SIZE; dx++) for (int dz = 0; dz < SIZE; dz++)
                    if (world.sampler().surfaceY(corner.getBlockX(dx * 16 + 8), corner.getBlockZ(dz * 16 + 8)) <= RtfDecoratorsTest.Scene.SEA) wet++;
                if (shore ? wet * 4 > SIZE * SIZE && wet * 2 < SIZE * SIZE : wet == 0) result.add(corner);
            }
            return result;
        }

        private static final int SIZE = 8, DRY_LANDS = 4, SHORES = 1;
        private static final View NEAR = new View(8, true), FAR = new View(32, true), FIRST = new View(16, false);

        /** The game's forest on some lands, and the same lands in every view. */
        private record Forest(List<Tree> grown, Map<View, List<Tree>> planted, Map<View, Integer> onBareGround) {
            static Forest of(Change change) throws Exception {
                var world = RtfDecoratorsTest.Scene.open(change.biome, change::of);
                var corners = new ArrayList<>(lands(world, false, DRY_LANDS));
                corners.addAll(lands(world, true, SHORES));
                var bush = world.generator().getBiomeSource().possibleBiomes().iterator().next().value().getGenerationSettings().features().get(VEGETATION)
                        .stream().filter(plant -> Change.name(plant).startsWith("shrubs/")).findFirst();
                var forest = new Forest(new ArrayList<>(), new HashMap<>(), new HashMap<>());
                for (var corner : corners) {
                    // Unfinished ground first, before anything finishes the chunks below it.
                    var views = new HashMap<View, List<Tree>>();
                    for (var view : List.of(FIRST, FAR, NEAR)) views.put(view, far(world, corner, view));
                    var land = new Land(world, corner, SIZE);
                    boolean bushes = bush.isPresent() && land.admits(world, bush.get().value());
                    land.trees.stream().filter(tree -> bushes || !tree.bush()).forEach(forest.grown::add);
                    views.forEach((view, trees) -> {
                        forest.planted.computeIfAbsent(view, key -> new ArrayList<>()).addAll(trees);
                        forest.onBareGround.merge(view, (int) trees.stream().filter(tree -> !land.carries(tree)).count(), Integer::sum);
                    });
                }
                return forest;
            }

            /** Kinds, density and heights in every view as the game grows them, and no tree on ground that it strips or floods. */
            void check() {
                assertTrue(grown.size() >= 200, "too few trees to compare: " + grown.size());
                planted.forEach((view, trees) -> {
                    String seen = view + " has " + trees.size() + " trees " + kinds(trees) + ", " + onBareGround.get(view) + " on bare ground; the game has "
                            + grown.size() + " " + kinds(grown);
                    // Crowns and plants that reach in from a neighbouring chunk are not replayed, so a few trees more find room.
                    assertEquals(1, (double) trees.size() / grown.size(), .15, seen);
                    // Which trees there are is up to the jar's templates.
                    for (var kind : kinds(Stream.concat(grown.stream(), trees.stream()).toList()).keySet()) {
                        double game = (double) kinds(grown).getOrDefault(kind, 0) / grown.size(), far = (double) kinds(trees).getOrDefault(kind, 0) / trees.size();
                        assertEquals(game, far, game == 0 || far == 0 ? .01 : .05, kind + ": " + seen);
                    }
                    assertEquals(height(grown), height(trees), 3, seen);
                    // Between samples a slope or a shore can lie that the tile itself does not show.
                    int allowed = view.finished && view.step <= 16 ? 0 : view.step > 16 ? 7 : 3;
                    assertTrue(onBareGround.get(view) * 100 <= trees.size() * allowed, seen);
                });
                for (boolean bushes : new boolean[]{false, true}) {
                    var game = grown.stream().filter(tree -> tree.bush() == bushes).toList();
                    var same = new HashSet<>(game);
                    same.retainAll(planted.get(NEAR));
                    assertTrue(same.size() * 4 >= game.size() * 3, "of " + game.size() + (bushes ? " bushes" : " trees")
                            + " on finished ground, only the same " + same.size());
                }
            }

            private static double height(List<Tree> trees) { return trees.stream().mapToInt(tree -> tree.root.getY()).average().orElseThrow(); }
        }

        static void birch() throws Exception { Forest.of(BIRCH).check(); }
        static void fir() throws Exception { Forest.of(FIR).check(); }
        static void redwood() throws Exception { Forest.of(REDWOOD).check(); }
        static void grove() throws Exception {
            var forest = Forest.of(SNOW);
            int chunks = (DRY_LANDS + SHORES) * SIZE * SIZE;
            // The same firs grow about one to a chunk where they find soil.
            for (var trees : Stream.concat(Stream.of(forest.grown), forest.planted.values().stream()).toList())
                assertTrue(trees.size() * 10 <= chunks, trees.size() + " trees in " + chunks + " chunks");
        }
    }
}
