package dev.xantha.vss.client;

import static org.junit.jupiter.api.Assertions.assertEquals;

import dev.xantha.vss.config.VSSServerConfig;
import org.junit.jupiter.api.Test;

class SingleplayerGenerationRadiusSliderTest {
    @Test
    void defaultAndEverySliderStepRoundTripInChunks() {
        var config = new VSSServerConfig();
        assertEquals(2048, config.singleplayerGenerationRadiusChunks);
        assertEquals(SingleplayerGenerationRadiusSlider.MAX_INDEX,
                SingleplayerGenerationRadiusSlider.configuredIndex(config));

        int expected = 16;
        for (int index = 0; index <= SingleplayerGenerationRadiusSlider.MAX_INDEX; index++) {
            assertEquals(expected, SingleplayerGenerationRadiusSlider.chunks(index));
            SingleplayerGenerationRadiusSlider.apply(config, index);
            assertEquals(expected, config.singleplayerGenerationRadiusChunks);
            assertEquals(index, SingleplayerGenerationRadiusSlider.configuredIndex(config));
            expected += Math.max(8, Integer.highestOneBit(expected) / 4);
        }
        assertEquals(2048, config.singleplayerGenerationRadiusChunks);
    }

    @Test
    void nearestTickOnlyReplacesAnExactValueWhenTheSliderMoves() {
        var config = new VSSServerConfig();
        config.singleplayerGenerationRadiusChunks = 47;
        int index = SingleplayerGenerationRadiusSlider.configuredIndex(config);
        assertEquals(48, SingleplayerGenerationRadiusSlider.chunks(index));
        SingleplayerGenerationRadiusSlider.apply(config, index);
        assertEquals(47, config.singleplayerGenerationRadiusChunks);
        SingleplayerGenerationRadiusSlider.apply(config, index + 1);
        assertEquals(56, config.singleplayerGenerationRadiusChunks);

        config.singleplayerGenerationRadiusChunks = 1920;
        int midpoint = SingleplayerGenerationRadiusSlider.configuredIndex(config);
        assertEquals(1792, SingleplayerGenerationRadiusSlider.chunks(midpoint));
        SingleplayerGenerationRadiusSlider.apply(config, midpoint);
        assertEquals(1920, config.singleplayerGenerationRadiusChunks);
        config.singleplayerGenerationRadiusChunks = 1921;
        assertEquals(SingleplayerGenerationRadiusSlider.MAX_INDEX,
                SingleplayerGenerationRadiusSlider.configuredIndex(config));
        SingleplayerGenerationRadiusSlider.apply(config, SingleplayerGenerationRadiusSlider.MAX_INDEX);
        assertEquals(1921, config.singleplayerGenerationRadiusChunks);
    }
}
