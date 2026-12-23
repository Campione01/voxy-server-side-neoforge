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

    @Test void probe0() throws Exception { RtfPreviewNoiseTest.inGame(Scene.class, "probe0", false); }
    @Test void probe1() throws Exception { RtfPreviewNoiseTest.inGame(Scene.class, "probe1", false); }
    @Test void probe2() throws Exception { RtfPreviewNoiseTest.inGame(Scene.class, "probe2", false); }
    @Test void probe3() throws Exception { RtfPreviewNoiseTest.inGame(Scene.class, "probe3", false); }
    @Test void probe4() throws Exception { RtfPreviewNoiseTest.inGame(Scene.class, "probe4", false); }
    @Test void probe5() throws Exception { RtfPreviewNoiseTest.inGame(Scene.class, "probe5", false); }
    @Test void probe6() throws Exception { RtfPreviewNoiseTest.inGame(Scene.class, "probe6", false); }
    @Test void probe7() throws Exception { RtfPreviewNoiseTest.inGame(Scene.class, "probe7", false); }

    static final class Scene {
        private static final int VEGETATION = GenerationStep.Decoration.VEGETAL_DECORATION.ordinal();

        /** A biome's vanilla vegetation as RTF's biome modifiers change it: features put first, and one replaced by another. */
        private record Change(ResourceKey<Biome> biome, List<String> first, String replaced, String forest) {
            Stream<Holder<PlacedFeature>> of(Biome biome, Function<String, Holder<PlacedFeature>> rtf) {
                var own = biome.getGenerationSettings().features().get(VEGETATION);
                assertTrue(own.stream().anyMatch(this::replaces), "vanilla has no " + replaced);
                return Stream.concat(first.stream().map(rtf), own.stream().map(plant -> replaces(plant) ? rtf.apply(forest) : plant));
            }
            private boolean replaces(Holder<PlacedFeature> plant) { return plant.unwrapKey().orElseThrow().location().getPath().equals(replaced); }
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

            Land(World world, ChunkPos corner, int size) {
                server = Region.server(world);
                ChunkPos.rangeClosed(corner, new ChunkPos(corner.x + size - 1, corner.z + size - 1)).forEach(pos -> { });
                var around = ChunkPos.rangeClosed(new ChunkPos(corner.x - 3, corner.z - 3), new ChunkPos(corner.x + size + 2, corner.z + size + 2)).toList();
                around.forEach(pos -> chunks.put(pos.toLong(), RtfDecoratorsTest.Scene.chunk(world, pos)));
                new Region(server, chunks, corner).fill(world, pos -> outside(pos, corner, size) <= 2);
                var order = new ArrayList<>(around.stream().filter(pos -> outside(pos, corner, size) <= 1).toList());
                Collections.shuffle(order, new Random(42));
                for (var at : order) {
                    var plot = new Plot(at, world.server());
                    world.generator().applyBiomeDecoration(plot, chunks.get(at.toLong()), plot.structures);
                    plot.end();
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
        static void probe(Change BIRCH, boolean grass) throws Exception {
            var world = RtfDecoratorsTest.Scene.open(BIRCH.biome, grass ? BIRCH::of : (biome, rtf) -> Stream.of(rtf.apply(BIRCH.forest)));
            for (int i = 0; i < 3; i++) {
                var corner = new ChunkPos(i % 3 * 230 - 170, i / 3 * 290 + 5);
                var heights = new ArrayList<Integer>();
                for (int dx = 0; dx < 96; dx += 12) for (int dz = 0; dz < 96; dz += 12) heights.add(world.sampler().surfaceY(corner.getMinBlockX() + dx, corner.getMinBlockZ() + dz));
                Collections.sort(heights);
                long start = System.nanoTime();
                var land = new Land(world, corner, 6);
                System.out.println("PROBE " + BIRCH.biome.location().getPath() + " grass=" + grass + " " + corner + " heights " + heights.get(0) + ".." + heights.get(heights.size() / 2) + ".." + heights.get(heights.size() - 1)
                        + " trees " + land.trees.size() + " " + kinds(land.trees) + " ms " + (System.nanoTime() - start) / 1000000);
            }
        }
    }
}
