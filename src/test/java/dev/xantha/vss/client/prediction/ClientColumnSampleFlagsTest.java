package dev.xantha.vss.client.prediction;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.util.Map;
import net.minecraft.world.level.Level;
import org.junit.jupiter.api.Test;

class ClientColumnSampleFlagsTest {
    private static int mask(Class<?> owner, String name) throws ReflectiveOperationException {
        var field = owner.getDeclaredField(name);
        field.setAccessible(true);
        return field.getInt(null);
    }

    @Test void sampleFlagsAndProfileSpacingAreDisjoint() throws ReflectiveOperationException {
        int used = mask(PredictionExteriorColumns.class, "SPACING_MASK");
        assertEquals(2, Integer.bitCount(used));
        for (int bit : new int[]{PredictionExteriorColumns.CHECKED, PredictionWallEvidence.CHECKED,
                PredictionWallEvidence.CAPTURED_OCCUPANCY, mask(PredictionSnowCover.class, "WEATHER_VERIFIED"),
                mask(PredictionSnowCover.class, "WEATHER_DIFFERS")}) {
            assertEquals(1, Integer.bitCount(bit));
            assertEquals(0, used & bit, "overlapping evidence bit " + Integer.numberOfTrailingZeros(bit));
            used |= bit;
        }
        for (var field : ClientColumnSample.class.getDeclaredFields()) {
            if (!field.getName().startsWith("FLAG_")) continue;
            int bit = mask(ClientColumnSample.class, field.getName());
            assertEquals(1, Integer.bitCount(bit), field.getName());
            assertEquals(0, used & bit, field.getName());
            used |= bit;
        }
    }

    @Test void weatherRoundTripPreservesHintsAndAllProfileSpacings() throws ReflectiveOperationException {
        PredictionCanopyTest.bootstrap();
        int differs = mask(PredictionSnowCover.class, "WEATHER_DIFFERS");
        var dry = mock(PredictionVegetation.Tile.class);
        when(dry.weatherVerified(0, 0)).thenReturn(true);
        when(dry.blocks()).thenReturn(Map.of());
        var key = new PredictionTileManager.PredictionTileKey(Level.OVERWORLD, 0, 0, 0);
        for (int step : new int[]{1, 2, 4}) {
            var raw = PredictionVoxelFixtures.flat(key, 1, step, 64).voxyTile;
            for (boolean hint : new boolean[]{false, true}) for (boolean snow : new boolean[]{false, true}) {
                int flags = ClientColumnSample.FLAG_SURFACE_ONLY | (snow ? ClientColumnSample.FLAG_SNOW : 0)
                        | (hint ? ClientColumnSample.FLAG_TERRAIN_HINT | ClientColumnSample.FLAG_APPROXIMATE : 0);
                int none = ClientColumnSample.NO_SPAN;
                var sample = new ClientColumnSample(64, 64, 0, 0, 0, 0, 0, 0, 0, flags, 0, 0, 0, none, none, none, none);
                var original = PredictionExteriorColumns.withProfile(sample, null, 32, step);
                assertFalse(PredictionSnowCover.verified(original));
                var grid = new ClientColumnSample[]{original, null, null, null};
                var checked = PredictionSnowCover.withWeather(grid, raw, dry, null)[0];
                assertTrue(PredictionSnowCover.verified(checked));
                assertEquals(snow, (checked.flags() & differs) != 0, "dry placement differs only from predicted snow");
                assertEquals(hint, checked.terrainHint());
                assertEquals(step, PredictionExteriorColumns.spacing(checked));
                assertEquals(original, PredictionSnowCover.terrainSample(checked));
            }
        }
    }
}
