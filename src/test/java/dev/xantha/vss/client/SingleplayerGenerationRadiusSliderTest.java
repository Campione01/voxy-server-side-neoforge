package dev.xantha.vss.client;

import static dev.xantha.vss.client.SingleplayerGenerationRadiusSlider.MULTIPLAYER;
import static dev.xantha.vss.client.SingleplayerGenerationRadiusSlider.SINGLEPLAYER;
import static org.junit.jupiter.api.Assertions.assertEquals;

import dev.xantha.vss.config.VSSServerConfig;
import org.junit.jupiter.api.Test;

class SingleplayerGenerationRadiusSliderTest {
    @Test
    void defaultAndEverySliderStepRoundTripInChunks() {
        var config = new VSSServerConfig();
        assertEquals(2048, config.singleplayerGenerationRadiusChunks);
        assertEquals(SingleplayerGenerationRadiusSlider.MAX_INDEX, SINGLEPLAYER.configuredIndex(config));
        assertEquals(16, config.multiplayerGenerationRadiusChunks);
        assertEquals(0, MULTIPLAYER.configuredIndex(config));

        int expected = 16;
        for (int index = 0; index <= SingleplayerGenerationRadiusSlider.MAX_INDEX; index++) {
            assertEquals(expected, SingleplayerGenerationRadiusSlider.chunks(index));
            SINGLEPLAYER.apply(config, index);
            assertEquals(expected, config.singleplayerGenerationRadiusChunks);
            assertEquals(index, SINGLEPLAYER.configuredIndex(config));
            MULTIPLAYER.apply(config, index);
            assertEquals(expected, config.multiplayerGenerationRadiusChunks);
            assertEquals(index, MULTIPLAYER.configuredIndex(config));
            expected += Math.max(8, Integer.highestOneBit(expected) / 4);
        }
        assertEquals(2048, config.singleplayerGenerationRadiusChunks);
        assertEquals(2048, config.multiplayerGenerationRadiusChunks);
    }

    @Test
    void nearestTickOnlyReplacesAnExactValueWhenTheSliderMoves() {
        var config = new VSSServerConfig();
        config.singleplayerGenerationRadiusChunks = 47;
        int index = SINGLEPLAYER.configuredIndex(config);
        assertEquals(48, SingleplayerGenerationRadiusSlider.chunks(index));
        SINGLEPLAYER.apply(config, index);
        assertEquals(47, config.singleplayerGenerationRadiusChunks);
        SINGLEPLAYER.apply(config, index + 1);
        assertEquals(56, config.singleplayerGenerationRadiusChunks);
        assertEquals(16, config.multiplayerGenerationRadiusChunks);

        config.singleplayerGenerationRadiusChunks = 1920;
        int midpoint = SINGLEPLAYER.configuredIndex(config);
        assertEquals(1792, SingleplayerGenerationRadiusSlider.chunks(midpoint));
        SINGLEPLAYER.apply(config, midpoint);
        assertEquals(1920, config.singleplayerGenerationRadiusChunks);
        config.singleplayerGenerationRadiusChunks = 1921;
        assertEquals(SingleplayerGenerationRadiusSlider.MAX_INDEX, SINGLEPLAYER.configuredIndex(config));
        SINGLEPLAYER.apply(config, SingleplayerGenerationRadiusSlider.MAX_INDEX);
        assertEquals(1921, config.singleplayerGenerationRadiusChunks);
    }

    @Test
    void eachSliderPreservesTheOtherExactRadiusWhenMoved() {
        var config = new VSSServerConfig();
        config.singleplayerGenerationRadiusChunks = 47;
        config.multiplayerGenerationRadiusChunks = 65;
        int owner = SINGLEPLAYER.configuredIndex(config);
        int guest = MULTIPLAYER.configuredIndex(config);
        assertEquals(64, SingleplayerGenerationRadiusSlider.chunks(guest));

        SINGLEPLAYER.apply(config, owner);
        MULTIPLAYER.apply(config, guest);
        assertEquals(47, config.singleplayerGenerationRadiusChunks);
        assertEquals(65, config.multiplayerGenerationRadiusChunks);

        SINGLEPLAYER.apply(config, owner + 1);
        MULTIPLAYER.apply(config, guest);
        assertEquals(56, config.singleplayerGenerationRadiusChunks);
        assertEquals(65, config.multiplayerGenerationRadiusChunks);

        config.singleplayerGenerationRadiusChunks = 47;
        MULTIPLAYER.apply(config, guest + 1);
        SINGLEPLAYER.apply(config, owner);
        assertEquals(47, config.singleplayerGenerationRadiusChunks);
        assertEquals(80, config.multiplayerGenerationRadiusChunks);
    }
}
