package dev.xantha.vss.client.prediction;

import com.sun.management.ThreadMXBean;
import dev.xantha.vss.client.prediction.PredictionTileManager.PredictionTileKey;
import dev.xantha.vss.client.prediction.PredictionVoxySource.*;
import dev.xantha.vss.compat.VoxyPredictionBridge;
import java.lang.management.ManagementFactory;
import java.util.*;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

/** One cold bottom face and one section per level, with the same exact
 * column boxes in each version. The face must run first to avoid a
 * section-cache hit. Report publication separately from mesh worker time. */
@EnabledIfSystemProperty(named = "canopy.bench", matches = ".+")
class PredictionCanopyMeshBenchmark {
    private final ThreadMXBean bean = (ThreadMXBean) ManagementFactory.getThreadMXBean();
    private final String version = System.getProperty("canopy.bench");
    private static int height(int x, int z) {
        return 20 + ((x >> 5) + (z >> 6)) % 80;
    }

    private static Tile forest(int tx, int tz) {
        int x0 = tx * 256, z0 = tz * 256;
        var columns = new Column[64 * 64];
        var boxes = new ArrayList<Box>();
        var log = Blocks.OAK_LOG.defaultBlockState();
        var pink = Blocks.CHERRY_LEAVES.defaultBlockState();
        var blue = Blocks.SPRUCE_LEAVES.defaultBlockState();
        var grass = Blocks.GRASS_BLOCK.defaultBlockState();
        for (int z = 0; z < 256; z += 4) for (int x = 0; x < 256; x += 4)
            columns[z * 16 + x / 4] = new Column(List.of(new Run(0, height(x0+x, z0+z), grass)), "minecraft:forest");
        for (int z = 8; z < 256; z += 16) for (int x = 8; x < 256; x += 16) {
            int y = height(x0+x, z0+z);
            var leaf = ((x + 2*z + x0 + z0) >> 4) % 5 == 0 ? blue : pink;
            boxes.add(new Box(x, y, z, x+1, y+13, z+1, log));
            for (int dz = -3; dz <= 3; dz++) for (int dx = -3; dx <= 3; dx++) {
                int d = dx*dx + dz*dz;
                if (d == 0 || d > 12) continue;
                boxes.add(new Box(x+dx, y+10, z+dz, x+dx+1, y+16-d/4, z+dz+1, leaf));
            }
        }
        return new Tile(new PredictionTileKey(Level.OVERWORLD, tx, tz, 2), x0, z0, 256, 64, 4,
                columns, boxes, 256L + 4L * columns.length, true, 0);
    }

    @Test void measure() {
        PredictionCanopyTest.bootstrap();
        long thread = Thread.currentThread().threadId();
        if (!bean.isThreadAllocatedMemoryEnabled()) bean.setThreadAllocatedMemoryEnabled(true);
        try (var source = new PredictionVoxySource()) {
            long bytes = bean.getThreadAllocatedBytes(thread), start = System.nanoTime();
            int boxes = 0;
            for (int tz = 0; tz < 8; tz++) for (int tx = 0; tx < 8; tx++) {
                var tile = forest(tx, tz);
                boxes += tile.features().size();
                source.put(tile);
            }
            long elapsed = System.nanoTime() - start;
            long allocated = bean.getThreadAllocatedBytes(thread) - bytes;
            System.out.printf(Locale.ROOT, "PREP %s boxes=%d ms=%.3f bytes=%d%n",version,boxes,elapsed/1e6,allocated);
            for (int level : new int[]{5, 6}) {
                long pos = VoxyPredictionBridge.position(level, 0, 0, 0);
                for (boolean face : new boolean[]{true, false}) {
                    bytes = bean.getThreadAllocatedBytes(thread);
                    start = System.nanoTime();
                    long[] data = face ? source.face(pos, PredictionCanopyTest.MAPPER, 2)
                            : source.section(pos, PredictionCanopyTest.MAPPER);
                    elapsed = System.nanoTime() - start;
                    allocated = bean.getThreadAllocatedBytes(thread) - bytes;
                    System.out.printf(Locale.ROOT, "BENCH %s lod=%d %s ms=%.3f bytes=%d cells=%d%n",
                            version,level,face?"Y-face":"section",elapsed/1e6,allocated,data.length);
                }
            }
        }
    }
}
