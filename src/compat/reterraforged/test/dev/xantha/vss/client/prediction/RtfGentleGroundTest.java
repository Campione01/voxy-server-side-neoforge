package dev.xantha.vss.client.prediction;

import static org.junit.jupiter.api.Assertions.*;

import java.util.stream.Stream;
import net.minecraft.world.level.biome.Biomes;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

/** The heights of a grid against the slopes of ReTerraForged's finished terrain, with -PvssReTerraForgedJar. */
@EnabledIfSystemProperty(named = "vss.reTerraForgedJar", matches = ".+")
class RtfGentleGroundTest {
    @BeforeAll static void applyRtfsMixins() throws Exception { RtfPreviewNoiseTest.applyRtfsMixins(); }

    @Test void gridsSkipMostGroundAndLittleOfTheSteep() throws Exception { RtfPreviewNoiseTest.inGame(Scene.class, "slopes", false); }

    static final class Scene {
        private static final int AXIS = 16, GRID = AXIS + 2;
        /** RTF's own limit for snow on high ground, as its cells count slopes. */
        private static final float STEEP = 0.45F;

        static void slopes() throws Exception {
            var world = RtfDecoratorsTest.Scene.open(Biomes.SNOWY_PLAINS, (biome, rtf) -> Stream.of());
            var sampler = (FreeTerraForgedTerrainSampler) world.sampler();
            for (int step = 1; step <= 32; step *= 2) {
                int land = 0, gentle = 0, steep = 0, missed = 0;
                for (int area = 0; area < 12; area++) {
                    int baseX = (area % 4 * 23 - 40) * 64, baseZ = (area / 4 * 29 + 5) * 64;
                    var samples = new ClientColumnSample[GRID * GRID];
                    for (int i = 0; i < samples.length; i++)
                        samples[i] = PredictionVoxelFixtures.sample(sampler.surfaceY(baseX + i % GRID * step, baseZ + i / GRID * step));
                    for (int z = 1; z <= AXIS; z++) for (int x = 1; x <= AXIS; x++) {
                        int i = z * GRID + x;
                        if (samples[i].surfaceY() <= RtfDecoratorsTest.Scene.SEA) continue;
                        Object cell = sampler.finishedCell(baseX + x * step, baseZ + z * step);
                        boolean slope = cell.getClass().getField("gradient").getFloat(cell) > STEEP;
                        boolean skipped = PredictionGentleGround.at(samples, GRID, step, i);
                        land++;
                        if (skipped) gentle++;
                        if (slope) steep++;
                        if (slope && skipped) missed++;
                    }
                }
                System.out.println("step " + step + ": land " + land + ", gentle " + gentle + ", steep " + steep + ", missed " + missed);
                assertTrue(steep > 0 && gentle > 0, "step " + step);
                if (step <= 4) assertTrue(missed * 20 <= steep, "step " + step + " misses " + missed + " of " + steep);
            }
        }
    }
}
