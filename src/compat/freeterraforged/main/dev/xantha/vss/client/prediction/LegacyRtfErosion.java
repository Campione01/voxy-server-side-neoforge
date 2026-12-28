package dev.xantha.vss.client.prediction;

import dev.xantha.vss.common.VSSLogger;
import dev.xantha.vss.common.worldgen.FreeTerraForgedVariant;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodType;
import java.lang.invoke.WrongMethodTypeException;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CancellationException;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.tags.TagKey;
import net.minecraft.world.level.biome.BiomeManager;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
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
    private final Slopes slopes;
    private volatile boolean failed;

    private LegacyRtfErosion(List<PlacedFeature> features, Set<Holder<Biome>> carriers, Holder<Biome> anyBiome, Slopes slopes) {
        this.features = features;
        this.carriers = carriers;
        this.anyBiome = anyBiome;
        this.slopes = slopes;
    }

    /** RTF places it without a modifier: once in a chunk, for all of its columns. */
    static boolean covers(PlacedFeature feature) {
        return feature.placement().isEmpty() && feature.feature().value().feature().getClass().getName().equals(FEATURE);
    }

    /** Null where no biome of the generator is eroded. context is RTF's, for the same world. */
    static LegacyRtfErosion of(NoiseBasedChunkGenerator generator, Object context) {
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
                carriers.size() == possible.size() ? null : Set.copyOf(carriers), possible.iterator().next(),
                Slopes.of(context, features.getFirst().feature().value().config(), generator));
    }

    /** Whether {@link #soil} knows RTF's rule and can answer with another block. */
    boolean changesSoil() { return slopes != null; }

    /**
     * What the erosion leaves of the top block of a column without a chunk, by its height and its slope. The scree it lays on
     * some steep columns depends on RTF's terrain tile and stays out.
     */
    BlockState soil(BlockPos top, BlockState soil, Holder<Biome> biome, ClientTerrainSampler.GroundHeights heights) {
        if (slopes == null || carriers != null && !carriers.contains(biome) || biome.is(Biomes.DESERT)
                || biome.is(Biomes.BADLANDS) || biome.is(Biomes.WOODED_BADLANDS)) return soil;
        return slopes.soil(top, soil, heights);
    }

    /** RTF's choice of the top block, on cells that hold no more than the height and the slope it asks for. */
    private static final class Slopes {
        private final Object config, noise, steepness;
        private final TagKey<Block> erodible;
        private final BlockState stone;
        private final int lowest;
        private final float unit;
        private final Class<?> tileType;
        private final MethodHandle cell, height, slope, material;

        /** Null where RTF changed one of the types; planted trees then also stand on slopes that it strips. */
        static Slopes of(Object context, Object config, NoiseBasedChunkGenerator generator) {
            try { return new Slopes(context, config, generator); }
            catch (ReflectiveOperationException | WrongMethodTypeException | ClassCastException | IllegalArgumentException changed) {
                VSSLogger.warn("Distant trees can stand on slopes that ReTerraForged strips to rock: " + changed);
                return null;
            }
        }

        @SuppressWarnings("unchecked")
        private Slopes(Object context, Object config, NoiseBasedChunkGenerator generator) throws ReflectiveOperationException {
            this.config = config;
            stone = generator.generatorSettings().value().defaultBlock();
            lowest = generator.getSeaLevel() - 1;
            var types = new LegacyRtfForests.Types(context.getClass().getClassLoader());
            erodible = (TagKey<Block>) types.load("tags.RTFBlockTags").getField("ERODIBLE").get(null);
            Object tiles = context.getClass().getField("generator").get(context);
            Object heightmap = tiles.getClass().getMethod("getHeightmap").invoke(tiles);
            Object climate = heightmap.getClass().getMethod("climate").invoke(heightmap);
            Object levels = heightmap.getClass().getMethod("levels").invoke(heightmap);
            unit = levels.getClass().getField("unit").getFloat(levels);
            noise = types.of("noise.module.Noises").getMethod("white", int.class, int.class)
                    .invoke(null, climate.getClass().getMethod("randomSeed").invoke(climate), 1);
            var filters = tiles.getClass().getDeclaredField("filters");
            filters.setAccessible(true);
            var steep = types.of("WorldFilters").getDeclaredField("steepness");
            steep.setAccessible(true);
            steepness = steep.get(filters.get(tiles));
            tileType = types.of("densityfunction.tile.filter.Filterable");
            var cellType = types.of("cell.Cell");
            cell = types.create(cellType);
            height = types.lookup(cellType).findSetter(cellType, "height", float.class).asType(MethodType.methodType(void.class, Object.class, float.class));
            slope = types.method(steepness.getClass(), "visit", void.class, tileType, cellType, int.class, int.class);
            material = types.method(types.of("feature.ErodeFeature"), "getMaterial", BlockState.class,
                    types.of("feature.ErodeFeature$Config"), types.of("noise.module.Noise"), cellType, BlockPos.MutableBlockPos.class,
                    BlockState.class, BlockState.class);
        }

        BlockState soil(BlockPos top, BlockState soil, ClientTerrainSampler.GroundHeights heights) {
            if (top.getY() < lowest || !soil.is(erodible)) return soil;
            try {
                Object column = (Object) cell.invokeExact(), near = (Object) cell.invokeExact();
                double ground = heights.at(top.getX(), top.getZ());
                // The heights end one block above the top block, which is where RTF's heights end.
                float own = (float) ((Double.isNaN(ground) ? top.getY() : ground - 1) * unit);
                height.invokeExact(column, own);
                InvocationHandler around = (proxy, method, at) -> {
                    if (!method.getName().equals("getCellRaw")) throw new UnsupportedOperationException(method.toString());
                    double other = heights.at((int) at[0], (int) at[1]);
                    height.invokeExact(near, Double.isNaN(other) || Double.isNaN(ground) ? own : (float) ((other - 1) * unit));
                    return near;
                };
                slope.invokeExact(steepness, Proxy.newProxyInstance(tileType.getClassLoader(), new Class<?>[]{tileType}, around),
                        column, top.getX(), top.getZ());
                return (BlockState) material.invokeExact(config, noise, column, top.mutable(), soil, stone);
            } catch (Throwable failure) { throw LegacyRtfForests.failed("slopes", failure); }
        }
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
            PredictionWorkDeferred.rethrowSignal(failure);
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
