package dev.xantha.vss.client.prediction;

import com.google.gson.JsonObject;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.DeflaterOutputStream;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.LongArrayTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.StringTag;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

/** The replay's own inputs and metric, on one synthetic Anvil chunk at the replay origin. */
class RealWorldReplayTest {
    static final int CX = RealWorldReplay.FX0 >> 4, CZ = RealWorldReplay.FZ0 >> 4;
    // Seven entries: 3 bits would do, Anvil block states still use at least 4.
    static final String[] PALETTE = {"minecraft:air", "minecraft:stone", "minecraft:grass_block", "minecraft:snow",
            "biomeswevegone:skyris_leaves", "biomeswevegone:red_maple_leaves", "biomeswevegone:fir_log"};

    /** Section y=4: stone at 64, grass at 65, ground snow for x<8, a tree at (12,12) with snow on its crown. */
    static int block(int x, int y, int z) {
        if (y == 64) return 1;
        if (y == 65) return 2;
        if (x == 12 && z == 12 && y >= 66 && y <= 68) return 6;
        if (y == 69 && Math.abs(x - 12) <= 1 && Math.abs(z - 12) <= 1) return x == 11 ? 5 : 4;
        if (y == 70 && Math.abs(x - 12) <= 1 && Math.abs(z - 12) <= 1) return 3;
        if (y == 66 && x < 8) return 3;
        return 0;
    }

    static Path region(Path dir) throws Exception {
        var palette = new ListTag();
        for (String name : PALETTE) {
            var entry = new CompoundTag();
            entry.putString("Name", name);
            if (name.equals("minecraft:snow")) {
                var properties = new CompoundTag();
                properties.putString("layers", "1");
                entry.put("Properties", properties);
            }
            palette.add(entry);
        }
        long[] data = new long[256];
        for (int i = 0; i < 4096; i++) {
            int x = i & 15, z = i >> 4 & 15, y = 64 + (i >> 8);
            data[i / 16] |= (long) block(x, y, z) << (i % 16 * 4);
        }
        var states = new CompoundTag();
        states.put("palette", palette);
        states.put("data", new LongArrayTag(data));
        var biomes = new CompoundTag();
        var names = new ListTag();
        names.add(StringTag.valueOf("minecraft:snowy_plains"));
        biomes.put("palette", names);
        var section = new CompoundTag();
        section.putByte("Y", (byte) 4);
        section.put("block_states", states);
        section.put("biomes", biomes);
        var sections = new ListTag();
        sections.add(section);
        var chunk = new CompoundTag();
        chunk.putString("Status", "minecraft:full");
        chunk.put("sections", sections);
        var compressed = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(new DeflaterOutputStream(compressed))) { NbtIo.write(chunk, out); }
        byte[] body = compressed.toByteArray();
        int sectors = (body.length + 5 + 4095) / 4096;
        var file = ByteBuffer.allocate(8192 + sectors * 4096);
        file.putInt(((CZ & 31) * 32 + (CX & 31)) * 4, 2 << 8 | sectors);
        file.position(8192);
        file.putInt(body.length + 1).put((byte) 2).put(body);
        Path path = dir.resolve("r." + (CX >> 5) + "." + (CZ >> 5) + ".mca");
        Files.write(path, file.array());
        return path;
    }

    static RealWorldReplay replay(Path dir) throws Exception {
        PredictionCanopyTest.bootstrap();
        region(dir);
        var replay = new RealWorldReplay();
        replay.world = RealWorldReplay.World.load(dir, RealWorldReplay.FX0, RealWorldReplay.FZ0, 64, 64);
        var cold = new JsonObject();
        cold.addProperty("temperature", 0F);
        replay.climates = new Biome[]{RealWorldReplay.climate(cold)};
        replay.sampler = RealWorldReplay.sampler(replay.world, replay.climates);
        replay.placementSnow = true;
        return replay;
    }

    @Test void readsPackedPaletteGroundSnowAndCarrierColours(@TempDir Path dir) throws Exception {
        var world = replay(dir).world;
        int x = RealWorldReplay.FX0, z = RealWorldReplay.FZ0;
        assertEquals(1, world.chunks);
        assertEquals(66, world.ground[world.at(x + 3, z + 9)]);
        assertTrue(world.state(world.top[world.at(x + 3, z + 9)]).is(Blocks.GRASS_BLOCK));
        assertTrue(world.groundSnow[world.at(x + 7, z)]);
        assertFalse(world.groundSnow[world.at(x + 8, z)]);
        assertEquals("minecraft:snowy_plains", world.biomes.get(world.biome[world.at(x + 15, z + 15)]));
        assertEquals(RealWorldReplay.PINK, RealWorldReplay.classify(world.blockAbove(x + 12, 69, z + 12)));
        assertEquals(RealWorldReplay.RED, RealWorldReplay.classify(world.blockAbove(x + 11, 69, z + 12)));
        assertEquals(RealWorldReplay.DARK, RealWorldReplay.classify(world.blockAbove(x + 12, 67, z + 12)));
        assertEquals("biomeswevegone:fir_log", world.nameAbove(x + 12, 66, z + 12));
        assertTrue(world.unknown.isEmpty(), world.unknown.toString());
    }

    /** The snow layer on the crown hides it from the top class; the crown class still sees six pink and three red. */
    @Test void truthTableCountsSnowCappedCrownsInBothSnowForms(@TempDir Path dir) throws Exception {
        var replay = replay(dir);
        var area = new RealWorldReplay.Area("Q", RealWorldReplay.FX0, RealWorldReplay.FZ0,
                RealWorldReplay.FX0 + 16, RealWorldReplay.FZ0 + 16);
        for (boolean feature : new boolean[]{false, true}) {
            RealWorldReplay.Lod truth;
            try (var source = new PredictionVoxySource()) {
                source.put(RealWorldReplay.truthTile(replay.world, RealWorldReplay.FX0, RealWorldReplay.FZ0, feature));
                truth = RealWorldReplay.read(source, 1);
            }
            String[] row = RealWorldReplay.truthRow("t", feature ? "feature" : "run", area, truth).split("\t");
            assertEquals("256", row[4], String.join(" ", row));
            assertEquals("137", row[5], String.join(" ", row));
            assertEquals("0", row[6], String.join(" ", row));
            assertEquals("9", row[11], String.join(" ", row));
            assertEquals("6", row[12], String.join(" ", row));
            assertEquals("3", row[14], String.join(" ", row));
        }
    }

    /** Truth/before/after per cell: pink lost to air, red gained, pink recoloured blue, and one cell without truth. */
    @Test void transitionCountsLossesAgainstTruthPerCell() {
        int none = Integer.MIN_VALUE;
        var truth = new RealWorldReplay.Lod(1, 4, 1, new int[]{RealWorldReplay.PINK, RealWorldReplay.RED, RealWorldReplay.PINK,
                RealWorldReplay.AIR}, new int[]{70, 70, 70, none}, new int[4], 0);
        var before = new RealWorldReplay.Lod(1, 4, 1, new int[]{RealWorldReplay.PINK, RealWorldReplay.AIR, RealWorldReplay.PINK,
                RealWorldReplay.SNOW}, new int[]{70, none, 70, 66}, new int[4], 0);
        var after = new RealWorldReplay.Lod(1, 4, 1, new int[]{RealWorldReplay.AIR, RealWorldReplay.RED, RealWorldReplay.BLUE,
                RealWorldReplay.AIR}, new int[]{none, 70, 70, none}, new int[4], 0);
        var area = new RealWorldReplay.Area("Q", RealWorldReplay.FX0, RealWorldReplay.FZ0,
                RealWorldReplay.FX0 + 16, RealWorldReplay.FZ0 + 16);
        assertEquals("t\tP1p\tP1c\tQ\t1\t3\t3\t2\t1\t0\t1",
                RealWorldReplay.transition("t", "P1p", "P1c", area, truth, before, after));
    }

    /** Relative tolerance, the two-sigma floor for small expected counts, the never-zero rule and the one-sided wall check. */
    @Test void acceptanceUsesRelativeToleranceSamplingFloorAndNeverZero() {
        var area = new RealWorldReplay.Area("Q", RealWorldReplay.FX0, RealWorldReplay.FZ0,
                RealWorldReplay.FX0 + 16, RealWorldReplay.FZ0 + 16);
        java.util.function.BiFunction<Integer, double[], String> pass = (count, p) -> {
            String[] row = RealWorldReplay.acceptance("v", "truth", area, 4, "m", p[0], count, 1000, p[1], p[2] != 0, p[3] != 0)
                    .split("	");
            return row[row.length - 1];
        };
        assertEquals("PASS", pass.apply(460, new double[]{.4, .15, 0, 0}));
        assertEquals("FAIL", pass.apply(461, new double[]{.4, .15, 0, 0}));
        assertEquals("PASS", pass.apply(340, new double[]{.4, .15, 0, 0}));
        assertEquals("FAIL", pass.apply(339, new double[]{.4, .15, 0, 0}));
        // Five expected cells: two standard deviations (4.47) exceed 35% of five.
        assertEquals("PASS", pass.apply(9, new double[]{.005, .35, 1, 0}));
        assertEquals("FAIL", pass.apply(10, new double[]{.005, .35, 1, 0}));
        // Three expected cells may not vanish, although three is within the sampling floor.
        assertEquals("PASS", pass.apply(0, new double[]{.003, .35, 0, 0}));
        assertEquals("FAIL", pass.apply(0, new double[]{.003, .35, 1, 0}));
        assertEquals("PASS", pass.apply(0, new double[]{.0015, .35, 1, 0}));
        // Walls only fail upwards.
        assertEquals("PASS", pass.apply(100, new double[]{.4, .15, 0, 1}));
        assertEquals("FAIL", pass.apply(461, new double[]{.4, .15, 0, 1}));
        var lod = new RealWorldReplay.Lod(1, 2, 1, new int[]{RealWorldReplay.SNOW, RealWorldReplay.LEAF},
                new int[]{70, 71}, new int[2], 0);
        var snowless = new boolean[RealWorldReplay.FSPAN * RealWorldReplay.FSPAN];
        snowless[0] = snowless[1] = true;
        int[] count = RealWorldReplay.shareCounts(area, lod, snowless);
        assertEquals(2, count[0]);
        assertEquals(1, count[1 + RealWorldReplay.SNOW]);
        assertEquals(1, RealWorldReplay.leaf(count));
        assertTrue(RealWorldReplay.falseSnow("v", "truth", area, 1, count).endsWith("0.5000	-	0.0	1	0.01	FAIL"));
        snowless[0] = false;
        count = RealWorldReplay.shareCounts(area, lod, snowless);
        assertTrue(RealWorldReplay.falseSnow("v", "truth", area, 1, count).endsWith("0.0000	-	0.0	0	0.01	PASS"));
    }

    @Test void farExcessSeparatesNewLeafPositionsFromLostOnes() {
        PredictionCanopyTest.bootstrap();
        var area = new RealWorldReplay.Area("T", RealWorldReplay.FX0, RealWorldReplay.FZ0,
                RealWorldReplay.FX0 + 32, RealWorldReplay.FZ0 + 8);
        var truth = new RealWorldReplay.Lod(8, 4, 1, new int[]{RealWorldReplay.LEAF, RealWorldReplay.SNOW,
                RealWorldReplay.GRASS, RealWorldReplay.LEAF}, new int[4], new int[4], 1);
        var fc = new RealWorldReplay.Lod(8, 4, 1, new int[]{RealWorldReplay.GROUND, RealWorldReplay.BLUE,
                RealWorldReplay.LEAF, RealWorldReplay.LEAF}, new int[4], new int[4], 1);
        var row = RealWorldReplay.metrics("test", "FC", area, truth, fc);
        assertTrue(row.endsWith("\t1\t2\t1"), row);
    }

    @Test void liveStampDoesNotCertifyDryWeather(@TempDir Path dir) throws Exception {
        String previous = System.setProperty("replay.liveWeather", "true");
        try {
            var replay = replay(dir);
            replay.placementSnow = false;
            var stage = new RealWorldReplay.Stage("F0", 64, 64, "exact");
            var p = replay.compose(stage, RealWorldReplay.FX0, RealWorldReplay.FZ0);
            assertFalse(PredictionSnowCover.verified(p.samples()[0]));
            assertTrue(p.display().columns()[0].runs().getLast().state().is(Blocks.SNOW));
            assertTrue(p.display().features().stream().anyMatch(b -> b.minY() == 70 && b.state().is(Blocks.SNOW)));
            replay.placementSnow = true;
            var fallback = replay.placementForReplay(RealWorldReplay.FX0, RealWorldReplay.FZ0, 64, true);
            assertFalse(fallback.weatherVerified(RealWorldReplay.FX0, RealWorldReplay.FZ0));
        } finally {
            if (previous == null) System.clearProperty("replay.liveWeather");
            else System.setProperty("replay.liveWeather", previous);
        }
    }

    @Test void metricSeparatesVerifiedWeatherFromSamplerSnow(@TempDir Path dir) throws Exception {
        var replay = replay(dir);
        var area = new RealWorldReplay.Area("Q", RealWorldReplay.FX0, RealWorldReplay.FZ0,
                RealWorldReplay.FX0 + 16, RealWorldReplay.FZ0 + 16);
        RealWorldReplay.Lod truth;
        try (var source = new PredictionVoxySource()) {
            source.put(RealWorldReplay.truthTile(replay.world, RealWorldReplay.FX0, RealWorldReplay.FZ0));
            truth = RealWorldReplay.read(source, 1);
        }
        String self = RealWorldReplay.metrics("t", "truth", area, truth, truth);
        assertEquals("100.0", self.split("\t")[8], self);
        assertEquals(128 + 9, Integer.parseInt(self.split("\t")[5]), self);
        RealWorldReplay.Lod exact, bare;
        try (var source = new PredictionVoxySource()) {
            source.put(replay.compose(new RealWorldReplay.Stage("F0", 64, 64, "exact"),
                    RealWorldReplay.FX0, RealWorldReplay.FZ0).display());
            exact = RealWorldReplay.read(source, 1);
        }
        try (var source = new PredictionVoxySource()) {
            source.put(replay.compose(new RealWorldReplay.Stage("T", 64, 64, "terrain"),
                    RealWorldReplay.FX0, RealWorldReplay.FZ0).display());
            bare = RealWorldReplay.read(source, 1);
        }
        // Verified dry ground drops the sampler's snow; the unverified terrain keeps it on every cold column.
        String formal = RealWorldReplay.metrics("t", "F0", area, truth, exact);
        assertEquals("100.0", formal.split("\t")[8], formal);
        String terrain = RealWorldReplay.metrics("t", "T", area, truth, bare);
        assertEquals("100.0", terrain.split("\t")[9], terrain);
        assertEquals("53.5", terrain.split("\t")[10], terrain);
        // Truth to bare terrain loses the 119 correct non-snow tops; the reverse regains them and loses 119 snow tops.
        assertEquals("t\tF0\tT\tQ\t1\t256\t119\t119\t0\t0\t0",
                RealWorldReplay.transition("t", "F0", "T", area, truth, truth, bare));
        assertEquals("t\tT\tF0\tQ\t1\t256\t119\t0\t119\t119\t0",
                RealWorldReplay.transition("t", "T", "F0", area, truth, bare, truth));
    }
}
