package dev.xantha.vss.client.prediction;

import static org.junit.jupiter.api.Assertions.*;
import dev.xantha.vss.client.prediction.PredictionFarProjection.FineCell;
import java.util.Random;
import org.junit.jupiter.api.Test;

class PredictionFarProjectionTest {
    @Test void copyingStencilKeepsSecondaryMasksIndependent() {
        var source = new FineCell();
        source.merge(5, 1L);
        source.merge(0, 2L);
        var target = new FineCell();
        target.overlay(source);
        target.merge(0, Long.MIN_VALUE | 3L);
        assertEquals(2L, source.otherMasks.get(0));
        assertEquals(Long.MIN_VALUE | 2L, target.otherMasks.get(0));
        assertEquals(1L, target.firstMask);
        assertEquals(5, target.singleState(1L));
        assertEquals(0, target.singleState(2L));
    }

    @Test void hiddenLogsKeepSupportWithoutDisplacingLeaves() {
        var target = new FineCell();
        target.add(1, false, 0, 0, 0, 2);
        var source = new FineCell();
        source.add(2, true, 0, 0, 0, 1);
        source.add(3, true, 0, 0, 0, 2);
        target.overlay(source);
        target.overlay(source);
        assertEquals(2, target.logState);
        assertEquals(1L, target.logs);
        assertEquals(3L, target.otherLogs.get(3));
        assertEquals(1, target.firstState);
        assertEquals(3L, target.firstMask);
        assertNull(target.otherMasks);
        target.log(3, 4L);
        assertEquals(3L, source.otherLogs.get(3));
    }

    @Test void overlappingStencilsMatchFirstOwnerPerVoxel() {
        var random = new Random(421);
        var target = new FineCell();
        long[] expected = new long[9];
        long taken = 0;
        for (int round = 0; round < 32; round++) {
            var source = new FineCell();
            for (int i = 0; i < 12; i++) {
                int state = random.nextInt(expected.length);
                long bit = 1L << random.nextInt(64);
                source.merge(state, bit);
                if ((taken & bit) == 0) expected[state] |= bit;
                taken |= bit;
            }
            target.overlay(source);
            assertEquals(taken, target.occupied);
            for (int state = 0; state < expected.length; state++) {
                long actual = state == target.firstState ? target.firstMask
                        : target.otherMasks == null ? 0L : target.otherMasks.get(state);
                assertEquals(expected[state], actual);
            }
        }
    }
}
