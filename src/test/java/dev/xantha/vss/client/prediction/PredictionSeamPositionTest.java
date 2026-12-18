package dev.xantha.vss.client.prediction;

import static dev.xantha.vss.client.prediction.PredictionPlanningTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

import dev.xantha.vss.client.prediction.PredictionTileManager.*;
import dev.xantha.vss.networking.payloads.WorldgenProfileS2CPayload.DimensionProfile;
import java.lang.reflect.Method;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import net.minecraft.world.level.Level;
import org.junit.jupiter.api.*;

@SuppressWarnings("unchecked")
class PredictionSeamPositionTest {
    @BeforeAll static void bootstrap() { ClientTerrainSamplerTest.bootstrapMinecraft(); }

    private static boolean intersects(VssLodLayout layout, PredictionTileKey key, int chunkX, int chunkZ) {
        return PredictionWorkOrder.intersectsSeam(key, layout, chunkX * 16.0 + 8, chunkZ * 16.0 + 8, 128);
    }

    /**
     * A worker that evaluates the seam predicate while the camera crosses a chunk corner
     * must see the old or the new centre, never the X of one and the Z of the other.
     */
    @Test void workersNeverSeeAMixedSeamCentre() throws Exception {
        var profile = new DimensionProfile(Level.OVERWORLD.location(), 42, -64, 384, "noise", "minecraft:overworld", 123);
        var sampler = new ClientTerrainSampler(42, profile) {
            @Override boolean stagedSurface() { return true; }
        };
        try (var m = new PredictionTileManager(Level.OVERWORLD, sampler,
                new PredictionMemoryBudget(512L * PredictionMemoryBudget.MIB, 0, () -> Long.MAX_VALUE, System::nanoTime, 1),
                null, PredictionCpuBudget.fixed(8))) {
            set(m, "workView", PredictionWorkView.of(8, 80, 8, 0, 0, 1, 70, 1.6));
            var key = new PredictionTileKey(Level.OVERWORLD, 0, 0, 0);
            ((Set<PredictionTileKey>) get(m, "surfaceDesired")).add(key);
            set(m, "viewBands", Map.of(key, 0));
            // A diagonal step whose two mixed centres both miss the tile.
            int[] found = null;
            for (int a = -12; a <= 12 && found == null; a++)
                for (int b = -12; b <= 12 && found == null; b++)
                    if (a != b && intersects(m.layout(), key, a, b) && intersects(m.layout(), key, b, a)
                            && !intersects(m.layout(), key, b, b) && !intersects(m.layout(), key, a, a))
                        found = new int[]{a, b};
            assertNotNull(found, "no diagonal step with two invalid mixed centres");
            int a = found[0], b = found[1];

            Method update = PredictionTileManager.class.getDeclaredMethod("updateSeam", int.class, int.class, int.class);
            update.setAccessible(true);
            Method target = PredictionTileManager.class.getDeclaredMethod("seamTarget", PredictionTileKey.class);
            target.setAccessible(true);
            update.invoke(m, a, b, 128);
            assertTrue((boolean) target.invoke(m, key));

            var stop = new AtomicBoolean();
            var failure = new AtomicLong();
            var writer = new Thread(() -> {
                try {
                    for (long i = 0; !stop.get(); i++) {
                        if ((i & 1) == 0) update.invoke(m, b, a, 128); else update.invoke(m, a, b, 128);
                    }
                } catch (ReflectiveOperationException e) { failure.set(-1); }
            }, "seam-writer");
            writer.setDaemon(true);
            writer.start();
            long rejected = 0, checks = 0, deadline = System.nanoTime() + 2_000_000_000L;
            try {
                while (System.nanoTime() < deadline && rejected == 0) {
                    for (int i = 0; i < 10_000; i++) {
                        checks++;
                        if (!(boolean) target.invoke(m, key)) rejected++;
                    }
                }
            } finally {
                stop.set(true);
                writer.join(5_000);
            }
            assertEquals(0, failure.get());
            assertEquals(0, rejected, "seamTarget rejected a tile that both real centres accept, after " + checks + " checks");
        }
    }
}
