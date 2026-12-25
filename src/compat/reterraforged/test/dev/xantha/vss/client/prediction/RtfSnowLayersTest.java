package dev.xantha.vss.client.prediction;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import dev.xantha.vss.client.prediction.PredictionTileManager.PredictionTileKey;
import dev.xantha.vss.client.prediction.PredictionVoxySource.Box;
import dev.xantha.vss.client.prediction.PredictionVoxySource.Tile;
import dev.xantha.vss.client.prediction.RtfDecoratorsTest.Scene.Region;
import dev.xantha.vss.client.prediction.RtfDecoratorsTest.Scene.World;
import dev.xantha.vss.compat.VoxyPredictionBridge;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Stream;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.SnowLayerBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.levelgen.feature.ConfiguredFeature;
import net.minecraft.world.level.levelgen.feature.Feature;
import net.minecraft.world.level.levelgen.feature.configurations.NoneFeatureConfiguration;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

/**
 * The snow of a chunk as ReTerraForged raises it and as the finest distant terrain shows it, with -PvssReTerraForgedJar and the
 * classes of the prediction add-on on the class path, whose hook answers for ReTerraForged.
 */
@EnabledIfSystemProperty(named = "vss.reTerraForgedJar", matches = ".+")
@EnabledIf("addonPresent")
class RtfSnowLayersTest {
    private static final String ADDON = "com/localcompat/vssrtfcompat/";
    static final String HOOK = """
            {"required": true, "package": "com.localcompat.vssrtfcompat.mixin", "compatibilityLevel": "JAVA_21",
             "client": ["FinishedCellsMixin", "phased.SnowDepthMixin", "CheapPreviewSamplerMixin", "ExactPreviewCellMixin",
                        "DecorationGeneratorAccess", "phased.BareGroundMixin"],
             "injectors": {"defaultRequire": 1}}""";

    static boolean hooked() { return present("mixin/phased/SnowDepthMixin"); }

    static boolean addonPresent() { return present("phased/PhasedSnowDepth"); }

    private static boolean present(String type) { return RtfSnowLayersTest.class.getClassLoader().getResource(ADDON + type + ".class") != null; }

    @BeforeAll static void applyRtfsMixins() throws Exception { RtfPreviewNoiseTest.applyRtfsMixins(); }

    @Test void distantSnowHasTheLayersThatRtfLays() throws Exception { RtfPreviewNoiseTest.inGame(Scene.class, "layers", false); }

    @Test void distantSnowLeavesTheSlopesThatRtfBares() throws Exception { RtfPreviewNoiseTest.inGame(Scene.class, "naturalSnow", false); }

    /** The pack's own worlds: a new world whose surface erodes, in which snow stays on steep ground and that ground stays as it is. */
    @Test void distantSnowStaysOnSteepSlopesWhereRtfLeavesIt() throws Exception { RtfPreviewNoiseTest.inGame(Scene.class, "steepSnow", false); }

    @Test void aWorldWithoutTheOptionIsShownAsBefore() throws Exception { RtfPreviewNoiseTest.inGame(Scene.class, "off", false); }

    static final class Scene {
        private static final String RTF = "raccoonman.reterraforged.";
        private static final int AXIS = 64, GRID = AXIS + 2, SEA = RtfDecoratorsTest.Scene.SEA;
        private static final VoxyPredictionBridge.Mapper MAPPER = (state, biome) -> (long) Block.getId(state) << 27;

        /** A column is steep where the next one stands this many blocks higher or lower. */
        private static final int STEEP_BLOCKS = 2;

        static void layers() throws Exception { compare(world(true, false, false), world(true, false, false), 0, 0, 120); }

        static void naturalSnow() throws Exception { compare(world(true, true, true), world(true, true, true), 16, 0, 40); }

        static void steepSnow() throws Exception {
            var built = compare(world(true, true, false), world(true, true, false), 0, 40, 40);
            var grounds = new TreeSet<String>();
            for (var shown : built.values()) grounds.add(shown.ground);
            assertEquals(Set.of(Blocks.GRASS_BLOCK.defaultBlockState().toString()), grounds, "the ground is the one of the surface rules");
        }

        static void off() throws Exception {
            var world = world(false, false, false);
            assertNull(world.sampler().snowDepth());
            var at = new ChunkPos(-4 * 170 + 1, 4 * 5 + 2);
            var samples = samples(new PredictionSurfaceTerrainSampler(world.sampler()), (at.x >> 2) * AXIS, (at.z >> 2) * AXIS, GRID, 1);
            for (var sample : samples) assertEquals(sample.withoutSnowDepth(), sample);
        }

        /** Snowy land with RTF's firs. The pack's values: 8 layers, waves of 3, 40 blocks wide, up to 50 degrees. */
        private static World world(boolean layers, boolean newWorld, boolean naturalSnow) throws Exception {
            var world = RtfDecoratorsTest.Scene.open(Biomes.SNOWY_PLAINS, (biome, rtf) -> Stream.of(rtf.apply("fir_trees"),
                    Holder.direct(new PlacedFeature(Holder.direct(new ConfiguredFeature<>(Feature.FREEZE_TOP_LAYER, NoneFeatureConfiguration.INSTANCE)), List.of()))));
            var presetOf = world.context().getClass().getField("preset");
            Object preset = presetOf.get(world.context());
            if (newWorld) preset = preset.getClass().getMethod("forNewWorld").invoke(preset);
            Object miscellaneous = preset.getClass().getMethod("miscellaneous").invoke(preset);
            miscellaneous.getClass().getField("naturalSnowDecorator").setBoolean(miscellaneous, naturalSnow);
            miscellaneous.getClass().getField("smoothLayerDecorator").setBoolean(miscellaneous, false);
            miscellaneous.getClass().getField("snowLayers").set(miscellaneous, Class.forName(RTF + "data.worldgen.preset.settings.SnowLayerSettings")
                    .getConstructor(boolean.class, int.class, int.class, int.class, int.class).newInstance(layers, 8, 3, 40, 50));
            presetOf.set(world.context(), preset);
            return world;
        }

        /** The steep columns of a chunk, numbered like those of {@link #shown}. */
        private static Set<Integer> steep(World world, ChunkPos at) {
            var steep = new TreeSet<Integer>();
            for (int column = 0; column < 256; column++) {
                int x = at.getBlockX(column & 15), z = at.getBlockZ(column >> 4), y = world.sampler().surfaceY(x, z);
                if (Math.abs(world.sampler().surfaceY(x + 1, z) - y) >= STEEP_BLOCKS || Math.abs(world.sampler().surfaceY(x, z + 1) - y) >= STEEP_BLOCKS) steep.add(column);
            }
            return steep;
        }

        /**
         * The first chunk of a coarse walk with trees, enough deep snow and enough slopes that lost theirs, away from the edge of its tile.
         *
         * @param distant the same world, in which no terrain tile is ever computed
         * @param leastBared how many columns have to lose their snow, or 0 where none may
         * @param leastSteep how many columns have to stand on steep ground and to hold snow both before and after RTF raised it
         * @return the columns of that chunk as RTF's surface step leaves them, before trees turn some of their ground to dirt
         */
        private static Map<Integer, Shown> compare(World world, World distant, int leastBared, int leastSteep, int leastDeep) throws Exception {
            var raise = Class.forName(RTF + "world.worldgen.feature.SnowLayers").getMethod("raise", WorldGenLevel.class, ChunkAccess.class);
            var walked = new TreeMap<String, String>();
            for (int i = 0; i < 160; i++) {
                var at = new ChunkPos((i % 16 * 23 - 170) * 4 + 1, (i / 16 * 29 + 5) * 4 + 2);
                int low = Integer.MAX_VALUE, high = Integer.MIN_VALUE;
                for (int dx = 0; dx < 16; dx += 5) for (int dz = 0; dz < 16; dz += 5) {
                    int y = world.sampler().surfaceY(at.getMinBlockX() + dx, at.getMinBlockZ() + dz);
                    low = Math.min(low, y);
                    high = Math.max(high, y);
                }
                if (low <= SEA + 1 || high - low < (leastBared + leastSteep > 0 ? 14 : 5)) continue;
                var steep = steep(world, at);
                if (steep.size() < leastSteep) continue;
                var region = Region.generate(world, at);
                var built = shown(at, (x, y, z) -> region.center().getBlockState(new BlockPos(x, y, z)), world);
                world.generator().applyBiomeDecoration(region, region.center(), region.structures);
                var frozen = shown(at, (x, y, z) -> region.center().getBlockState(new BlockPos(x, y, z)), world);
                raise.invoke(null, region, region.center());
                var real = shown(at, (x, y, z) -> region.center().getBlockState(new BlockPos(x, y, z)), world);
                int deep = 0, bared = 0, bare = 0, steepKept = 0;
                for (var entry : real.entrySet()) {
                    int layers = entry.getValue().layers;
                    if (layers > 0 && frozen.get(entry.getKey()).layers > 0 && steep.contains(entry.getKey())) steepKept++;
                    if (layers > 1) deep++;
                    if (layers == 0) bare++;
                    if (layers == 0 && frozen.get(entry.getKey()).layers == 1) bared++;
                }
                walked.put(at.toString(), deep + " deep, " + bared + " bared, " + bare + " bare, " + steep.size() + " steep, " + steepKept + " of them keep snow");
                if (leastBared == 0) assertEquals(0, bared, "RTF takes no snow away in this world, chunk " + at);
                if (deep < leastDeep || bared < leastBared || steepKept < leastSteep || bare - bared < 4) continue;
                assertEquals(real, predicted(world, at), "chunk " + at + ": " + walked.get(at.toString()));
                for (int step = 1; step <= 8; step *= 2) slides(world, distant, at, step, frozen, real);
                System.out.println("RTF snow " + at + ": " + walked.get(at.toString()) + ", layers " + spread(real));
                return built;
            }
            return fail("no such chunk, but " + walked);
        }

        /**
         * Every sample of the chunk on a grid of this step knows whether RTF took its snow, and there has to be one with snow.
         * A preview may err: its counts are printed for diagnosis and prove nothing.
         */
        private static void slides(World world, World distant, ChunkPos at, int step, Map<Integer, Shown> frozen, Map<Integer, Shown> real) throws Exception {
            int baseX = at.getMinBlockX(), baseZ = at.getMinBlockZ(), grid = 16 / step + 2;
            var finished = samples(new PredictionSurfaceTerrainSampler(world.sampler()), baseX, baseZ, grid, step);
            var previews = previews(distant.sampler(), baseX, baseZ, grid, step);
            int asked = 0, slid = 0, previewed = 0, alike = 0;
            for (int z = 0; z < 16; z += step) for (int x = 0; x < 16; x += step) {
                if (frozen.get(z * 16 + x).layers == 0) continue;
                boolean gone = real.get(z * 16 + x).layers == 0;
                int i = (z / step + 1) * grid + x / step + 1;
                assertEquals(gone, finished[i].snowSlides(), "step " + step + " column " + x + ", " + z);
                asked++;
                if (gone) slid++;
                if (previews[i].snowSlides()) previewed++;
                if (previews[i].snowSlides() == gone) alike++;
            }
            assertTrue(asked > 0, "step " + step + ": no sample of chunk " + at + " has snow to ask about");
            System.out.println("RTF slides, step " + step + ": " + slid + " of " + asked + " checked; diagnostic only, not checked: previews "
                    + previewed + ", alike " + alike);
        }

        private interface Blocks3 { BlockState at(int x, int y, int z); }

        /** The snow on a column's ground, 0 for none, and the block of the ground where nothing else stands on it. */
        private record Shown(int layers, String ground) { }

        private static Map<Integer, Shown> shown(ChunkPos at, Blocks3 blocks, World world) {
            var result = new TreeMap<Integer, Shown>();
            for (int column = 0; column < 256; column++) {
                int x = at.getBlockX(column & 15), z = at.getBlockZ(column >> 4), y = world.sampler().surfaceY(x, z);
                var above = blocks.at(x, y, z);
                int layers = above.getOptionalValue(SnowLayerBlock.LAYERS).orElse(0);
                result.put(column, new Shown(layers, layers > 0 || above.isAir() ? blocks.at(x, y - 1, z).toString() : ""));
            }
            return result;
        }

        private static Map<Integer, Integer> spread(Map<Integer, Shown> columns) {
            var result = new TreeMap<Integer, Integer>();
            columns.values().forEach(shown -> result.merge(shown.layers, 1, Integer::sum));
            return result;
        }

        private static PredictionTileKey key(ChunkPos at) { return new PredictionTileKey(Level.OVERWORLD, at.x >> 2, at.z >> 2, 0); }

        private static ClientColumnSample[] samples(ClientTerrainSampler terrain, int baseX, int baseZ, int grid, int step) {
            var samples = new ClientColumnSample[grid * grid];
            for (int i = 0; i < samples.length; i++) samples[i] = terrain.sample(baseX + (i % grid - 1) * step, baseZ + (i / grid - 1) * step);
            terrain.resolveBiomeIndices(samples, grid, baseX, baseZ, step);
            terrain.finishWater(samples, grid, baseX, baseZ, step);
            terrain.finishSnow(samples, grid, baseX, baseZ, step);
            return samples;
        }

        /** The first grid of a place, sampled as the add-on lets the tile manager do it. */
        private static ClientColumnSample[] previews(ClientTerrainSampler sampler, int baseX, int baseZ, int grid, int step) throws Exception {
            var scope = Class.forName("com.localcompat.vssrtfcompat.CheapPreview");
            var heights = Class.forName("com.localcompat.vssrtfcompat.PreviewGrid");
            var samples = new ClientColumnSample[grid * grid];
            scope.getMethod("enter").invoke(null);
            heights.getMethod("open", int.class, int.class, int.class, int.class, ClientColumnSample[].class).invoke(null, baseX, baseZ, step, grid, samples);
            try (var request = sampler.terrainRequest()) {
                assertTrue(sampler.sampleLodGridRequest(baseX - step, baseZ - step, step, grid, samples, true, () -> true));
            } finally {
                heights.getMethod("close").invoke(null);
                scope.getMethod("exit").invoke(null);
            }
            sampler.finishSnow(samples, grid, baseX, baseZ, step);
            return samples;
        }

        /** The compared chunk of the tile that holds it. As in the region, no other chunk of the tile has been decorated. */
        private static Map<Integer, Shown> predicted(World world, ChunkPos at) {
            var terrain = new PredictionSurfaceTerrainSampler(world.sampler());
            var samples = samples(terrain, (at.x >> 2) * AXIS, (at.z >> 2) * AXIS, GRID, 1);
            var key = key(at);
            var raw = PredictionVoxySource.build(key, samples, GRID, 1, terrain, PredictionVegetation.Tile.EMPTY, null, true);
            var placed = new PredictionVegetation(terrain).chunk(at.x, at.z);
            var boxes = new ArrayList<Box>();
            placed.forEach((pos, state) -> {
                int x = pos.getX() - raw.baseX(), z = pos.getZ() - raw.baseZ();
                if (x >= 0 && z >= 0 && x < AXIS && z < AXIS) boxes.add(new Box(x, pos.getY(), z, x + 1, pos.getY() + 1, z + 1, state));
            });
            var decoration = mock(PredictionVegetation.Tile.class);
            when(decoration.blocks()).thenReturn(placed);
            when(decoration.weatherVerified(anyInt(), anyInt())).thenAnswer(call ->
                    (int) call.getArgument(0) >> 4 == at.x && (int) call.getArgument(1) >> 4 == at.z);
            var kept = new ClientColumnSample[(AXIS + 1) * (AXIS + 1)];
            for (int z = 0; z <= AXIS; z++) System.arraycopy(samples, (z + 1) * GRID + 1, kept, z * (AXIS + 1), AXIS + 1);
            var tile = new Tile(key, raw.baseX(), raw.baseZ(), AXIS, AXIS, 1, raw.columns(), boxes, raw.terrainBytes(), true, 0);
            try (var source = new PredictionVoxySource()) {
                source.put(PredictionSnowCover.preview(tile, PredictionSnowCover.withWeather(kept, tile, decoration, null), terrain));
                return shown(at, (x, y, z) -> {
                    var section = source.section(VoxyPredictionBridge.position(0, x >> 5, y >> 5, z >> 5), MAPPER);
                    return section == null ? Blocks.AIR.defaultBlockState()
                            : Block.stateById((int) (section[(y & 31) << 10 | (z & 31) << 5 | x & 31] >>> 27 & 0xfffff));
                }, world);
            }
        }
    }
}
