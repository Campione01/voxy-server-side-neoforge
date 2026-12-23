package dev.xantha.vss.client.prediction;

import dev.xantha.vss.common.VSSLogger;
import dev.xantha.vss.common.worldgen.FreeTerraForgedVariant;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CancellationException;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeManager;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.levelgen.GenerationStep;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.WorldgenRandom;
import net.minecraft.world.level.levelgen.XoroshiroRandomSource;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;

/**
 * RTF's erosion decorator, run on the chunks of the surface stage. It strips steep and high ground to rock, coarse dirt and
 * gravel, one column at a time, and running it again on its own result changes that result. So it belongs to the sampled
 * ground, once, and not to decoration, which also stands on captured ground of the real world.
 */
final class LegacyRtfErosion {
    private static final String FEATURE = FreeTerraForgedVariant.LEGACY.worldgenClass("feature.ErodeFeature");
    private static final int STEP = GenerationStep.Decoration.RAW_GENERATION.ordinal();

    private final List<PlacedFeature> features;
    /** The biomes that have the features; null when every biome of the generator has, as RTF's own preset makes it. */
    private final Set<Holder<Biome>> carriers;
    private final Holder<Biome> anyBiome;
    private volatile boolean failed;

    private LegacyRtfErosion(List<PlacedFeature> features, Set<Holder<Biome>> carriers, Holder<Biome> anyBiome) {
        this.features = features;
        this.carriers = carriers;
        this.anyBiome = anyBiome;
    }

    /** RTF places it without a modifier: once in a chunk, for all of its columns. */
    static boolean covers(PlacedFeature feature) {
        return feature.placement().isEmpty() && feature.feature().value().feature().getClass().getName().equals(FEATURE);
    }

    /** Null where no biome of the generator is eroded. */
    static LegacyRtfErosion of(NoiseBasedChunkGenerator generator) {
        var features = new LinkedHashSet<PlacedFeature>();
        var carriers = new HashSet<Holder<Biome>>();
        var possible = generator.getBiomeSource().possibleBiomes();
        for (var biome : possible) {
            var steps = generator.getBiomeGenerationSettings(biome).features();
            if (steps.size() <= STEP) continue;
            for (var feature : steps.get(STEP)) if (covers(feature.value())) {
                features.add(feature.value());
                carriers.add(biome);
            }
        }
        return features.isEmpty() ? null : new LegacyRtfErosion(List.copyOf(features),
                carriers.size() == possible.size() ? null : Set.copyOf(carriers), possible.iterator().next());
    }

    /** Erodes the filled columns of a chunk whose surface rules are done. Columns without a block stay empty. */
    void apply(ClientTerrainSampler context, ProtoChunk chunk, BiomeManager biomes) {
        var pos = chunk.getPos();
        if (failed || SharedConstants.debugVoidTerrain(pos) || !eroded(context, chunk)) return;
        var level = new FreeTerraForgedSurfaceStage.ColumnLevel(context, chunk, biomes) {
            // RTF asks for the biome of all 256 columns. A chunk made for a few of them must not sample the others.
            @Override public Holder<Biome> getBiome(BlockPos at) {
                return chunk.getHeight(Heightmap.Types.WORLD_SURFACE_WG, at.getX(), at.getZ()) < chunk.getMinBuildHeight()
                        ? anyBiome : super.getBiome(at);
            }
        };
        var origin = new BlockPos(pos.getMinBlockX(), chunk.getMinBuildHeight(), pos.getMinBlockZ());
        try {
            for (var feature : features) PredictionConfiguredFeaturePlacement.place(feature.feature().value(), level,
                    context.generatorContext(), new WorldgenRandom(new XoroshiroRandomSource(0L)), origin);
        } catch (PredictionWorkDeferred | PredictionBiomeCache.LookupFailure | CancellationException waiting) {
            throw waiting;
        } catch (RuntimeException | LinkageError failure) {
            // Losing the erosion must not cost the chunk its surface.
            failed = true;
            VSSLogger.warn("Predicted slopes keep their soil: ReTerraForged's erosion failed in chunk " + pos, failure);
        }
    }

    /** The game asks the biomes of the surrounding nine chunks; a chunk made for a few columns has none to ask. */
    private boolean eroded(ClientTerrainSampler context, ProtoChunk chunk) {
        return carriers == null || carriers.contains(context.noiseBiome(chunk.getPos().getMiddleBlockX() >> 2,
                context.generatorContext().getSeaLevel() >> 2, chunk.getPos().getMiddleBlockZ() >> 2));
    }
}
