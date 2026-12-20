package dev.xantha.vss.client.prediction;

import dev.xantha.vss.client.prediction.PredictionFarDecorations.PreviewState;
import dev.xantha.vss.client.prediction.PredictionFarDecorations.PreviewVersion;
import dev.xantha.vss.client.prediction.PredictionVoxySource.Tile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.function.LongPredicate;
import net.minecraft.core.BlockPos;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import static dev.xantha.vss.client.prediction.RealWorldReplay.*;
import static org.junit.jupiter.api.Assertions.*;

/** S29 terrain and seeded BWG templates. Each path starts with its own selection and projection caches. */
@EnabledIfSystemProperty(named = "replay.region", matches = ".+")
class PredictionPreviewRegionTest {
    private static final int REGION = 256;
    private static final int AREA = REGION * REGION;

    // The snowy hill chunk lies inside all three tiles. Exercise the packed negative x coordinate.
    private static final class Capture implements LongPredicate {
        boolean hit;

        @Override public boolean test(long chunk) {
            if (chunk != ((-1381L << 32) | 418L)) return false;
            hit = true;
            return true;
        }
    }

    @Test void s29PreviewSurvivesWorkerChangesAtRegionBoundaries() throws Exception {
        var replay = new RealWorldReplay();
        var regions = Path.of(System.getProperty("replay.region"));
        var registries = Path.of(System.getProperty("replay.registries"));
        var bwg = Path.of(System.getProperty("replay.bwg"));
        assertTrue(Files.isRegularFile(registries));
        replay.world = World.load(regions, AX0 - 128, AZ0 - 128, ASPAN + 129, ASPAN + 129);
        var trunks = trunkDensity(replay.world);
        // The live rectangle covers H and T, not the full parent. Retain
        // region-file terrain outside it and the measured density by biome.
        overlayCapture(replay.world, registries.resolveSibling("area-columns.tsv.gz"));
        replay.climates = climates(replay.world.biomes, registries, bwg, false);
        replay.sampler = sampler(replay.world, replay.climates);
        compare(replay, bwg, trunks, 4, -22, 6, 32);
        compare(replay, bwg, trunks, 2, -87, 26, 4);
        compare(replay, bwg, trunks, 3, -44, 13, 8);
    }

    private static void overlayCapture(World world, Path columns) throws Exception {
        var ids = new java.util.HashMap<String, Integer>();
        int count = 0;
        try (var in = new java.io.BufferedReader(new java.io.InputStreamReader(
                new java.util.zip.GZIPInputStream(Files.newInputStream(columns)), java.nio.charset.StandardCharsets.UTF_8))) {
            assertTrue(in.readLine().startsWith("x\tz\tsurfaceY\tfluidY"));
            for (String line; (line = in.readLine()) != null;) {
                var row = line.split("\t", 10);
                int x = Integer.parseInt(row[0]), z = Integer.parseInt(row[1]);
                if (!world.known(x,z)) continue;
                int i = world.at(x,z);
                world.ground[i] = Integer.parseInt(row[2]);
                world.fluidY[i] = Integer.parseInt(row[3]);
                world.fluid[i] = Byte.parseByte(row[4]);
                world.biome[i] = world.biomeId(row[6]);
                world.top[i] = ids.computeIfAbsent(row[7], id -> {
                    var tag = new net.minecraft.nbt.CompoundTag();
                    tag.putString("Name", id);
                    return world.stateId(tag);
                });
                count++;
            }
        }
        assertTrue(count > 0);
        System.out.println("REGION captured columns=" + count);
    }

    private static void compare(RealWorldReplay replay, Path bwg, Map<String, Double> trunks,
                                int lod, int tileX, int tileZ, int step) throws Exception {
        int span = 64 << lod, x = tileX * span, z = tileZ * span, axis = span / step;
        String label = "L" + lod + "(" + tileX + "," + tileZ + ") step=" + step;
        var halo = halo(replay.world, replay.climates, x, z, axis, step);
        var ground = display(halo, axis);
        var key = key(x, z, span);
        var base = PredictionVoxySource.build(key, halo, axis + 2, step, replay.sampler,
                PredictionVegetation.Tile.EMPTY, null, false);
        var reference = service(replay.sampler, replay.world, bwg, trunks, replay.palette);
        var mask = new Capture();
        long start = System.nanoTime();
        var raw = reference.preview(base, ground, null, true, mask, RealWorldReplay::yes);
        long nanos = System.nanoTime() - start;
        assertTrue(mask.hit);
        long anchors = woodyAnchors(reference);
        assertTrue(anchors > 0 && raw.templateFeatures() > 0);
        assertNotNull(raw.levels());
        var snow = PredictionSnowCover.preview(raw, ground, replay.sampler);
        int snowBlocks = 0;
        for (var box : snow.features()) {
            if (box.state().is(Blocks.SNOW))
                snowBlocks += (box.maxX() - box.minX()) * (box.maxZ() - box.minZ()) * (box.maxY() - box.minY());
        }
        int contactsX = contacts(raw, true), contactsZ = contacts(raw, false);
        if (lod == 4) {
            assertNotNull(raw.slope());
            assertTrue(contactsX > 0 && contactsZ > 0, "Expected leaves on both sides of region boundaries");
            assertTrue(snowBlocks > 0, "Expected snow above the canopy");
        }
        System.out.printf(Locale.ROOT, "REGION reference %s woody=%d fine=%d eight=%d sixteen=%d snowBlocks=%d"
                        + " leafContactsX=%d leafContactsZ=%d elapsedNanos=%d retainedBytes=%d%n", label, anchors, raw.features().size(),
                raw.levels().eight().size(), raw.levels().sixteen().size(), snowBlocks, contactsX, contactsZ, nanos, raw.bytes());

        for (int allowance : new int[]{1, 2, 4}) {
            String run = label + " allowance=" + allowance;
            var service = service(replay.sampler, replay.world, bwg, trunks, replay.palette);
            // Preserve an independent oracle even if a worker accidentally edits the input column array.
            var terrain = PredictionVoxySource.build(key, halo, axis + 2, step, replay.sampler,
                    PredictionVegetation.Tile.EMPTY, null, false);
            var samples = display(halo, axis);
            var actual = resume(service, terrain, samples, allowance, run);
            assertEquals(anchors, woodyAnchors(service), run + " seeded woody anchors");
            int shifted = sameTile(raw, actual, run + " raw");
            if (step > 16) assertTrue(shifted > 0, "Expected non-flat preview interpolation");
            var shown = PredictionSnowCover.preview(actual, samples, replay.sampler);
            sameTile(snow, shown, run + " snow");
            System.out.printf(Locale.ROOT, "REGION equal %s woody=%d shifted=%d displayBoxes=%d%n",
                    run, anchors, shifted, shown.boxCount());
        }
    }

    private static long woodyAnchors(PredictionFarDecorations service) {
        return ((Number) service.performanceSnapshot().get("woodyAnchors")).longValue();
    }

    private static Tile resume(PredictionFarDecorations service, Tile terrain, ClientColumnSample[] ground,
                               int allowance, String label) throws Exception {
        var version = new PreviewVersion(11L, 12L, 13L, 14);
        var captured = new Capture();
        PreviewState state = null;
        int remaining = terrain.span() * terrain.span();
        try (var workers = Executors.newThreadPerTaskExecutor(Thread.ofPlatform().name("preview-region-", 0).factory())) {
            for (int i = 1; remaining > 0; i++) {
                var input = state;
                var segment = workers.submit(() -> {
                    var worker = Thread.currentThread();
                    assertNull(PredictionFarDecoration.current());
                    // A resumed projection that retains an earlier scope will now fail its validity check.
                    var result = service.previewRegion(terrain, ground, null, true, captured,
                            () -> Thread.currentThread() == worker, version, input, AREA * allowance, Long.MAX_VALUE);
                    assertNull(PredictionFarDecoration.current());
                    return result;
                }).get();
                System.out.printf(Locale.ROOT, "REGION segment %s index=%d area=%d elapsedNanos=%d retainedBytes=%d done=%b%n",
                        label, i, segment.area(), segment.elapsedNanos(), segment.retainedBytes(), segment.tile() != null);
                assertEquals(Math.min(remaining, allowance * AREA), segment.area(), label);
                assertTrue(segment.elapsedNanos() > 0, label);
                remaining -= segment.area();
                if (remaining == 0) {
                    assertNull(segment.next(), label);
                    assertNotNull(segment.tile(), label);
                    assertTrue(captured.hit, label + " mask");
                    assertEquals(segment.tile().bytes(), segment.retainedBytes(), label);
                    return segment.tile();
                }
                assertNull(segment.tile(), label);
                state = segment.next();
                assertNotNull(state, label);
                assertTrue(segment.retainedBytes() > 0, label);
                assertEquals(0L, woodyAnchors(service), label + " premature anchor publication");
            }
        }
        throw new AssertionError("No tile for " + label);
    }

    private static int sameTile(Tile expected, Tile actual, String stage) {
        assertEquals(expected.key(), actual.key(), stage);
        assertEquals(expected.baseX(), actual.baseX(), stage);
        assertEquals(expected.baseZ(), actual.baseZ(), stage);
        assertEquals(expected.span(), actual.span(), stage);
        assertEquals(expected.step(), actual.step(), stage);
        assertEquals(expected.axis(), actual.axis(), stage);
        assertEquals(expected.surfaceComplete(), actual.surfaceComplete(), stage);
        assertEquals(expected.approximateDecorations(), actual.approximateDecorations(), stage);
        assertEquals(expected.decorationStep(), actual.decorationStep(), stage);
        assertEquals(expected.cityFeatures(), actual.cityFeatures(), stage);
        assertEquals(expected.templateFeatures(), actual.templateFeatures(), stage);
        assertArrayEquals(expected.columns(), actual.columns(), stage + " runs/biomes/sampled snow");
        ordered(expected.boxes(), actual.boxes(), stage + " fine");
        var a = expected.levels();
        var b = actual.levels();
        assertNotNull(b, stage);
        assertEquals(a.bottom(), b.bottom(), stage);
        assertEquals(a.top(), b.top(), stage);
        assertEquals(a.surface(), b.surface(), stage + " slope");
        ordered(a.eight(), b.eight(), stage + " eight");
        ordered(a.sixteen(), b.sixteen(), stage + " sixteen");

        int shifted = 0;
        for (int z = 0; z < expected.span(); z++) for (int x = 0; x < expected.span(); x++) {
            int i = z / expected.step() * expected.axis() + x / expected.step();
            int wx = expected.baseX() + x, wz = expected.baseZ() + z;
            int left = expected.previewOffset(expected.columns()[i], wx, wz, 1);
            int right = actual.previewOffset(actual.columns()[i], wx, wz, 1);
            if (left != right) fail(stage + " offset at " + wx + "," + wz + " expected " + left + " got " + right);
            if (left != 0) shifted++;
        }
        return shifted;
    }

    // Compare the ordered block extents and full states before and after snow, including buried layers.
    private static void ordered(PredictionVoxyBoxes expected, PredictionVoxyBoxes actual, String label) {
        assertEquals(expected.size(), actual.size(), label);
        for (int i = 0; i < expected.size(); i++) {
            var a = expected.get(i);
            var b = actual.get(i);
            if (!a.equals(b)) fail(label + " box " + i + " expected " + a + " got " + b);
        }
    }

    // Boxes are clipped to chunks. Count matching leaf positions across each internal region face.
    private static int contacts(Tile tile, boolean xAxis) {
        var before = new HashSet<Long>();
        var after = new HashSet<Long>();
        for (var box : tile.features()) {
            int start = xAxis ? box.minX() : box.minZ(), end = xAxis ? box.maxX() : box.maxZ();
            boolean low = start > 0 && start % REGION == 0;
            boolean high = end < tile.span() && end % REGION == 0;
            if ((!low && !high) || !box.state().is(BlockTags.LEAVES)) continue;
            int from = xAxis ? box.minZ() : box.minX(), to = xAxis ? box.maxZ() : box.maxX();
            for (int y = box.minY(); y < box.maxY(); y++) for (int u = from; u < to; u++) {
                if (low) after.add(BlockPos.asLong(start, y, u));
                if (high) before.add(BlockPos.asLong(end, y, u));
            }
        }
        before.retainAll(after);
        return before.size();
    }
}
