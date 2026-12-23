package dev.xantha.vss.client.prediction;

import dev.xantha.vss.common.worldgen.FreeTerraForgedVariant;
import net.minecraft.core.HolderGetter;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.synth.NormalNoise;

/**
 * The RandomState behind preview NoiseChunks. ReTerraForged waits for a terrain tile in the constructor of every
 * NoiseChunk whose state has a generator context, and a coarse preview must never wait for terrain.
 */
final class LegacyRtfPreviewState {
    private LegacyRtfPreviewState() { }

    /**
     * Returns state itself, or a state without context when RTF bound one to it. A preview asks its NoiseChunk for
     * preliminary heights and for wrapped rule functions, never for the router, so that state has vanilla's empty one.
     */
    static RandomState of(RandomState state, HolderGetter<NormalNoise.NoiseParameters> noises) {
        if (FreeTerraForgedCompat.variant(state) != FreeTerraForgedVariant.LEGACY) return state;
        try {
            var api = new FreeTerraForgedCompat.Api(state.getClass().getClassLoader(), FreeTerraForgedVariant.LEGACY);
            if (!api.legacyRtf || api.context.invoke(state) == null) return state;
        } catch (ReflectiveOperationException failure) {
            throw new IllegalStateException("RTF prediction state context is unavailable", failure);
        }
        if (noises == null) throw new IllegalStateException("RTF preview surfaces need the noise parameters of the registry snapshot");
        return RandomState.create(NoiseGeneratorSettings.dummy(), noises, 0L);
    }

    /**
     * True for RTF's own functions. They sample through the context of the state they came from, but the NoiseChunk of a
     * state without context would answer zero for them, also inside the functions RTF maps again when C2ME is present.
     */
    static boolean keepsItself(DensityFunction function) {
        return function.getClass().getName().startsWith(FreeTerraForgedVariant.LEGACY.packagePrefix);
    }
}
