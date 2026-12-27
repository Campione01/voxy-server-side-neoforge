package dev.xantha.vss.client;

import dev.xantha.vss.common.VSSConstants;
import dev.xantha.vss.config.VSSServerConfig;

enum SingleplayerGenerationRadiusSlider {
    SINGLEPLAYER,
    MULTIPLAYER;

    private static final int[] CHUNKS = {
            VSSConstants.NEAR_PRELOAD_RADIUS_CHUNKS, 24, 32, 40, 48, 56, 64,
            80, 96, 112, 128,
            160, 192, 224, 256,
            320, 384, 448, 512,
            640, 768, 896, 1024,
            1280, 1536, 1792, VSSServerConfig.MAX_LOD_DISTANCE_CHUNKS
    };
    static final int MAX_INDEX = CHUNKS.length - 1;

    static int chunks(int index) {
        return CHUNKS[index];
    }

    int configuredIndex(VSSServerConfig config) {
        int radiusChunks = this == MULTIPLAYER
                ? config.multiplayerGenerationRadiusChunks
                : config.singleplayerGenerationRadiusChunks;
        for (int i = 0; i < MAX_INDEX; i++) {
            if (radiusChunks <= (CHUNKS[i] + CHUNKS[i + 1]) / 2) {
                return i;
            }
        }
        return MAX_INDEX;
    }

    void apply(VSSServerConfig config, int index) {
        // An unchanged slider must preserve exact values entered outside Sodium.
        if (index == configuredIndex(config)) {
            return;
        }
        if (this == MULTIPLAYER) {
            config.multiplayerGenerationRadiusChunks = chunks(index);
        } else {
            config.singleplayerGenerationRadiusChunks = chunks(index);
        }
    }
}
