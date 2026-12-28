package dev.xantha.vss.client.prediction;

import com.mojang.serialization.MapCodec;
import java.util.stream.Stream;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.RegistryAccess;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeManager;
import net.minecraft.world.level.biome.BiomeSource;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.feature.ConfiguredFeature;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;
import dev.xantha.vss.networking.payloads.WorldgenProfileS2CPayload.DimensionProfile;

/** Ensures density and biome queries can see FreeTerraForged's filtered tiles. */
final class FreeTerraForgedTerrainSampler extends ClientTerrainSampler implements AutoCloseable {
    @Override boolean supportsFarDecorations() { return !interiorTerrain(); }
    private final FreeTerraForgedSamples sparseSamples;
    private final FreeTerraForgedCells cells;
    private final FreeTerraForgedNativeCells nativeCells;
    private final AutoCloseable runtimeOwner;
    /** The mod's own context of this world; null where its terrain is not active. */
    private final Object terrainContext;
    private final FreeTerraForgedWater water;
    /** Null where previews show no water of the generator's own above the sea. */
    private final LegacyRtfDecidedCells previewCells;
    /** Null where the generator has no hook of its own that refuses a feature's place. */
    private final LegacyRtfFeatureGuard featureGuard;
    /** Null where the generator has no forests of its own for distant planting. */
    private final LegacyRtfForests forests;
    /** Null where the temperature alone decides the ice on the generator's own water. */
    private final LegacyRtfIce ownIce;
    private final BiomeManager blockBiomes = new BiomeManager(this::noiseBiome, BiomeManager.obfuscateSeed(profile().seed()));
    private final FreeTerraForgedSurfaceRules previewRules;
    private final FreeTerraForgedSamples exactSamples = new FreeTerraForgedSamples(32768);
    // Neighbouring tiles and their refinement grids revisit these small, surface-only samples.
    private final FreeTerraForgedSamples previewSamples = new FreeTerraForgedSamples(32768);
    private volatile FreeTerraForgedExterior exterior;
    private LegacyRtfErosion erosion;
    /** Set after the rule, which every planting and surface worker then reads without the lock. */
    private volatile boolean erosionBound;
    private final boolean decidesLater;
    /** What {@link #provisional} answers with. Guarded by this, like the flag below. */
    private ClientTerrainSampler provisional;
    private boolean provisionalPending;
    private volatile boolean closed;

    FreeTerraForgedTerrainSampler(DimensionProfile profile, NoiseBasedChunkGenerator generator,
            RandomState randomState, LevelHeightAccessor heights,
            ClientWorldgenRegistries registries, RegistryAccess clientRegistries) {
        this(profile, generator, randomState, heights, registries, clientRegistries, null);
    }

    FreeTerraForgedTerrainSampler(DimensionProfile profile, NoiseBasedChunkGenerator generator,
            RandomState randomState, LevelHeightAccessor heights,
            ClientWorldgenRegistries registries, RegistryAccess clientRegistries, AutoCloseable runtimeOwner) {
        super(profile.seed(), profile, generator, randomState, heights,
                generator.generatorSettings().value().seaLevel(), registries, clientRegistries);
        try {
            var api = new FreeTerraForgedCompat.Api(randomState.getClass().getClassLoader(),
                    FreeTerraForgedCompat.variant(randomState));
            Object context = api.context.invoke(randomState);
            terrainContext = context;
            cells = context == null ? null : new FreeTerraForgedCells(context);
            decidesLater = context != null && FreeTerraForgedCompat.decidesLater(context);
            nativeCells = FreeTerraForgedNativeCells.create(context, cells);
            sparseSamples = cells != null && cells.supportsSparsePreview() ? new FreeTerraForgedSamples(32768) : null;
            this.runtimeOwner = runtimeOwner;
            water = context == null ? null : new FreeTerraForgedWater(context);
            previewCells = water != null && water.hydrology() ? LegacyRtfDecidedCells.of(context) : null;
            featureGuard = context == null ? null : LegacyRtfFeatureGuard.of(context);
            forests = context == null ? null : LegacyRtfForests.of(this, context);
            previewRules = context != null && api.variant == dev.xantha.vss.common.worldgen.FreeTerraForgedVariant.ULTRA
                    ? new FreeTerraForgedSurfaceRules(context) : null;
            ownIce = context == null ? null : LegacyRtfIce.of(context, water, previewCells);
            if (context != null) api.biomeSource(randomState, new StoredBiomes());
            dev.xantha.vss.common.VSSLogger.info("VSS FreeTerraForged adapter ready: dimension="
                    + profile.dimension() + ", filteredTerrain=" + (cells != null)
                    + ", sparsePreview=" + (sparseSamples != null)
                    + ", storage=" + (cells == null ? "inactive" : cells.tiled() ? "tile" : "chunk"));
        } catch (ReflectiveOperationException failure) {
            throw new IllegalStateException("FreeTerraForged filtered tile API unavailable", failure);
        }
    }

    /**
     * Has a thread of its own build what {@link #provisional} returns, if this generator decides terrain as time goes on. That
     * takes as long as building this sampler did, so nobody waits for it. This sampler closes the result.
     */
    void prepareProvisional(java.util.function.Supplier<ClientTerrainSampler> factory) {
        synchronized (this) {
            if (!decidesLater || closed || provisionalPending || provisional != null) return;
            provisionalPending = true;
        }
        var thread = new Thread(() -> buildProvisional(factory), "vss-provisional-terrain");
        thread.setDaemon(true);
        thread.setPriority(Thread.NORM_PRIORITY - 1);
        thread.start();
    }

    private void buildProvisional(java.util.function.Supplier<ClientTerrainSampler> factory) {
        ClientTerrainSampler built = null;
        try {
            built = factory.get();
        } catch (RuntimeException | Error failure) {
            dev.xantha.vss.common.VSSLogger.warn("Predicted terrain of " + profile().dimension() + " stays empty where ReTerraForged has "
                    + "not decided its rivers and lakes: its sampler without them could not be built", failure);
        }
        synchronized (this) {
            provisionalPending = false;
            if (!closed) {
                provisional = built;
                return;
            }
        }
        if (built != null) built.close();
    }

    @Override synchronized ClientTerrainSampler provisional() {
        if (closed) throw new java.util.concurrent.CancellationException();
        if (provisionalPending) throw new PredictionWorkDeferred();
        return provisional;
    }

    @Override boolean decided(int minX, int minZ, int maxX, int maxZ) {
        return previewCells == null || previewCells.decided(minX, minZ, maxX, maxZ);
    }
    @Override FreeTerraForgedNativeCells nativeCells() { return nativeCells; }

    private Object prepare(int blockX, int blockZ) {
        return cells == null || FreeTerraForgedDensity.coarse() ? null : cells.cellAt(blockX, blockZ);
    }

    /**
     * The generator's own cell of a block column as its finished terrain has it, with slope and sediment, also while a preview is
     * sampled. For compatibility mods that answer questions about finished ground. May wait for the terrain of that place or put
     * the caller off. Any prediction worker may call this.
     *
     * @return only valid until this thread's next question about a cell, and not to be changed; null where the generator has no cells
     */
    Object finishedCell(int blockX, int blockZ) {
        return cells == null ? null : FreeTerraForgedDensity.coarse(false, () -> cells.cellAt(blockX, blockZ));
    }

    /** The biomes the biome stage stores. RTF reads them around the chunk whose water it places, to decide its ice. */
    private final class StoredBiomes extends BiomeSource {
        @Override protected MapCodec<? extends BiomeSource> codec() { return MapCodec.unit(this); }
        @Override protected Stream<Holder<Biome>> collectPossibleBiomes() { return biomeSourceContext().possibleBiomes().stream(); }
        /** RTF's climate reads every cell from its terrain tile. So does this sampler, which also remembers its answers. */
        @Override public Holder<Biome> getNoiseBiome(int x, int y, int z, Climate.Sampler climate) { return noiseBiome(x, y, z); }
    }

    private synchronized FreeTerraForgedExterior exterior() {
        if (closed) throw new java.util.concurrent.CancellationException();
        if (exterior == null) exterior = new FreeTerraForgedExterior(generatorContext(), randomStateContext(),
                LevelHeightAccessor.create(profile().minY(), profile().height()));
        return exterior;
    }

    @Override boolean[] exteriorFootprint(int x, int z, int step, int bottom, int top,
            java.util.function.BooleanSupplier valid) {
        return exteriorFootprints(new int[]{x}, new int[]{z}, step, new int[]{bottom}, new int[]{top}, 1, valid)[0];
    }

    @Override boolean[][] exteriorFootprints(int[] xs, int[] zs, int step, int[] bottoms, int[] tops, int count,
            java.util.function.BooleanSupplier valid) {
        return FreeTerraForgedDensity.coarse(false, () -> exterior().sample(xs, zs, step, bottoms, tops, count, valid));
    }

    @Override SamplingScope exteriorRequest() { return exterior().request(); }

    @Override SamplingScope terrainRequest() {
        var surface = super.terrainRequest();
        if (cells == null) return surface;
        var region = cells.request();
        return () -> { try { region.close(); } finally { surface.close(); } };
    }

    @Override ClientColumnSample retainAfterCapture(ClientColumnSample sample) {
        // Captures, area mips and city summaries belong to mutable inputs. Seed-only
        // surfaces and their sampled occupancy remain valid within this sampler.
        // Enrichment still visits new cliffs and floods from retained overhangs.
        return sample == null || sample.captured() || !sample.reusableFor(false)
                || sample.floating() || PredictionExteriorColumns.interiorVolume(sample)
                ? null : sample;
    }

    private final java.util.concurrent.atomic.LongAdder surfaceRuleNanos = new java.util.concurrent.atomic.LongAdder();

    @Override java.util.Map<String, ?> samplingPerformance() {
        return java.util.Map.of("ftf", java.util.Map.of(
                "sparse", sparseSamples == null ? java.util.Map.of() : sparseSamples.performanceSnapshot(),
                "exact", exactSamples.performanceSnapshot(), "preview", previewSamples.performanceSnapshot(),
                "filteredStorage", cells == null ? java.util.Map.of() : cells.performanceSnapshot(),
                "taskChunks", cells == null ? java.util.Map.of() : cells.requestPerformance(),
                "columnSurfaceRuleNanos", surfaceRuleNanos.sum()));
    }

    @Override String densityCompilerDiagnostics() {
        var active = exterior;
        return super.densityCompilerDiagnostics() + ",ftfExterior={" + (active == null ? "state=idle" : active.diagnostics()) + "}"
                + ",ftfSamples={" + exactSamples.diagnostics() + "},ftfPreviews={" + previewSamples.diagnostics() + "}"
                + ",ftfRegions={" + (cells == null ? "state=idle" : cells.diagnostics()) + "}";
    }

    @Override public int surfaceY(int x, int z) { prepare(x, z); return super.surfaceY(x, z); }
    @Override public int groundY(int x, int z) { prepare(x, z); return super.groundY(x, z); }
    @Override Holder<Biome> noiseBiome(int x, int y, int z) {
        if (cells != null && !FreeTerraForgedDensity.coarse()) cells.load(x << 2, z << 2);
        return super.noiseBiome(x, y, z);
    }

    @Override public ClientColumnSample sampleForLod(int x, int z, int stepBlocks) {
        return sampleSurface(x, z);
    }

    @Override ClientColumnSample sampleDisplay(int x, int z) { return samplePreview(x, z); }

    @Override public ClientColumnSample sampleSurface(int x, int z) {
        return exactSamples.get(x, z, () -> FreeTerraForgedDensity.coarse(false, () -> super.sampleSurface(x, z)));
    }

    @Override int previewSurfaceY(int x, int z) {
        // Normal previews retain filtered geometry. Only the gated sparse grid bypasses this method.
        return FreeTerraForgedDensity.coarse(false, () -> {
            int bed = previewGullyY(prepare(x, z));
            return bed == Integer.MIN_VALUE ? super.previewSurfaceY(x, z) : bed;
        });
    }

    /** The dry cut in a cell already read for this column, or no override for the density height. */
    int previewGullyY(Object cell) {
        if (cell == null) return Integer.MIN_VALUE;
        try {
            int bed = water.rillGroundY(cell);
            return bed > seaLevel() && water.surfaceY(cell) == Integer.MIN_VALUE ? bed : Integer.MIN_VALUE;
        } catch (ReflectiveOperationException failure) {
            throw new IllegalStateException("FreeTerraForged preview gully sampling failed", failure);
        }
    }

    @Override public ClientColumnSample samplePreview(int x, int z) {
        return previewSamples.get(x, z, () -> FreeTerraForgedDensity.coarse(true, () -> previewRules == null
                ? withOwnIce(super.samplePreview(x,z), x, z) : previewRules.preview(() -> super.samplePreview(x,z))));
    }

    private ClientColumnSample distantPreview(int x, int z) {
        // Reuse a finished filtered answer, but never wait for a filtered region to be generated.
        var filtered = previewSamples.cached(x, z);
        return filtered != null ? filtered : sparseSamples.get(x, z,
                () -> FreeTerraForgedDensity.coarse(true, () -> sampleSparsePreview(x, z)));
    }

    @Override boolean supportsLodGrid() { return true; }

    @Override boolean sampleLodGridRequest(int x, int z, int step, int size, ClientColumnSample[] target,
                                          boolean preview, java.util.function.BooleanSupplier valid) {
        sampleLodGrid(x, z, step, size, size, target, 0, size, preview, valid);
        return true;
    }

    @Override boolean sampleLodGrid(int x, int z, int step, int width, int height,
            ClientColumnSample[] target, int offset, int stride, boolean preview) {
        return sampleLodGrid(x, z, step, width, height, target, offset, stride, preview, () -> true);
    }

    boolean sampleLodGrid(int x, int z, int step, int width, int height,
            ClientColumnSample[] target, int offset, int stride, boolean preview,
            java.util.function.BooleanSupplier valid) {
        var origin = sparseSamples == null ? null : PredictionGridRequest.sparseOrigin(preview, step, valid);
        FreeTerraForgedGrid.Query query = preview ? this::samplePreview : this::sampleSurface;
        return FreeTerraForgedGrid.sample(x, z, step, width, height, target, offset, stride, () -> {
            if (closed || Thread.currentThread().isInterrupted()) throw new java.util.concurrent.CancellationException();
            return valid.getAsBoolean();
        }, query, origin, this::distantPreview);
    }

    @Override Holder<Biome> noiseBiomeForLod(int x, int y, int z, boolean preview) {
        return FreeTerraForgedDensity.coarse(preview, () -> super.noiseBiomeForLod(x, y, z, preview));
    }
    @Override int surfaceColorForLod(int x,int y,int z,boolean preview) {
        return FreeTerraForgedDensity.coarse(preview, () -> super.surfaceColorForLod(x,y,z,preview));
    }
    @Override int foliageColorForLod(int x,int y,int z,boolean preview) {
        return FreeTerraForgedDensity.coarse(preview, () -> super.foliageColorForLod(x,y,z,preview));
    }
    @Override int waterTintForLod(int x,int y,int z,boolean preview) {
        return FreeTerraForgedDensity.coarse(preview, () -> super.waterTintForLod(x,y,z,preview));
    }

    /**
     * A column whose density ends at groundY and whose sea, if any, ends at fluidY, with the generator's own water up to waterY;
     * null where that water does not show. A narrow rill replaces both. A dry cut has two equal faces at the bed.
     * Its neighbours, and the slope its surface rules read
     * through the terrain function, keep the density's ground: in RTF's chunk the rill's water stands there, not its bed.
     */
    private WaterColumn waterColumn(Object cell, int waterY, int groundY, int fluidY) throws ReflectiveOperationException {
        int rillY = water.rillGroundY(cell);
        if (waterY == Integer.MIN_VALUE) return rillY > seaLevel() ? new WaterColumn(rillY, rillY) : null;
        if (rillY != Integer.MIN_VALUE) return new WaterColumn(rillY, waterY);
        return waterY > groundY && waterY > fluidY ? new WaterColumn(groundY, waterY) : null;
    }

    @Override WaterColumn previewWater(int x, int z, int groundY, int fluidY) {
        Object cell = previewCells == null ? null : previewCells.cellAt(x, z);
        if (cell == null) return null;
        try {
            int waterY = water.surfaceY(cell);
            // The preview has already read the dry floor. A non-null answer here would always add water.
            return waterY == Integer.MIN_VALUE ? null
                    : waterColumn(cell, Math.min(profile().minY() + profile().height(), waterY), groundY, fluidY);
        } catch (ReflectiveOperationException failure) {
            throw new IllegalStateException("FreeTerraForged preview water sampling failed", failure);
        }
    }

    @Override boolean refusesFeature(ConfiguredFeature<?, ?> feature, BlockPos origin) {
        return featureGuard != null && featureGuard.refuses(feature, origin);
    }

    @Override PredictionOwnForests ownForests() { return forests; }

    @Override boolean decidesIce(int blockX, int blockZ) {
        Object cell = ownIce == null ? null : prepare(blockX, blockZ);
        return cell != null && ownIce.decides(cell);
    }

    /** A resolved sample has ice wherever the temperature allows it. On RTF's own water RTF's rule has the last word. */
    private ClientColumnSample withOwnIce(ClientColumnSample sample, int x, int z) {
        if (ownIce == null || !sample.ice()) return sample;
        boolean coarse = FreeTerraForgedDensity.coarse();
        if (coarse && previewCells == null) return sample;
        var top = new BlockPos(x, sample.fluidY() - 1, z);
        var exposed = coarse ? previewBiome(x, sample.fluidY(), z) : blockBiomes.getBiome(top.above());
        // The cell last: RTF clears it once its tile leaves the cache, and the biome's own cells can push it out.
        Object cell = coarse ? previewCells.cellAt(x, z) : prepare(x, z);
        return cell != null && ownIce.keepsLiquid(cell, exposed.value(), top)
                ? sample.withFlags(sample.flags() & ~(ClientColumnSample.FLAG_SNOW | ClientColumnSample.FLAG_ICE)) : sample;
    }

    private LegacyRtfErosion erosion() {
        if (!erosionBound) synchronized (this) {
            if (!erosionBound) {
                // Without cells the generator is not RTF's: the feature is in the biome lists of every dimension.
                erosion = cells == null ? null : LegacyRtfErosion.of(generatorContext(), terrainContext);
                erosionBound = true;
            }
        }
        return erosion;
    }

    @Override void finishGround(ProtoChunk chunk, BiomeManager biomes) {
        var decorator = erosion();
        if (decorator != null) decorator.apply(this, chunk, biomes);
    }

    @Override boolean finishesGround(PlacedFeature feature) { return LegacyRtfErosion.covers(feature); }

    @Override boolean finishesSoil() {
        var decorator = erosion();
        return decorator == null ? super.finishesSoil() : decorator.changesSoil();
    }

    @Override BlockState finishedSoil(BlockPos top, BlockState soil, Holder<Biome> biome, GroundHeights heights) {
        var decorator = erosion();
        return decorator == null ? super.finishedSoil(top, soil, biome, heights) : decorator.soil(top, soil, biome, heights);
    }

    @Override ClientColumnSample resolveSurface(ClientColumnSample sample, int x, int z, TerrainFunction terrain) {
        if (water != null && !FreeTerraForgedDensity.coarse()) {
            try {
                Object cell = prepare(x, z);
                int waterY = cell == null ? Integer.MIN_VALUE : Math.min(
                        profile().minY() + profile().height(), water.surfaceY(cell));
                var column = cell == null ? null : waterColumn(cell, waterY, sample.surfaceY(), sample.fluidY());
                if (column != null) {
                    int flags = sample.flags() & ~(ClientColumnSample.FLAG_SNOW | ClientColumnSample.FLAG_ICE);
                    // A dry gully has a bed but no water. Never subtract one from the no-water sentinel.
                    boolean wet = waterY != Integer.MIN_VALUE;
                    if (wet && noiseBiome(x >> 2, (waterY - 1) >> 2, z >> 2).value().coldEnoughToSnow(
                            new BlockPos(x, waterY - 1, z))) {
                        flags |= ClientColumnSample.FLAG_SNOW | ClientColumnSample.FLAG_ICE;
                    }
                    sample = new ClientColumnSample(column.groundY(), column.waterY(), sample.biomeIndex(), sample.topBlockIndex(),
                            sample.structureIndex(), sample.treeKind(), sample.treeDensity(), sample.treeHeight(), wet ? 1 : 0, flags,
                            sample.groundFeatureKind(), sample.underBlockIndex(), sample.deepBlockIndex(),
                            sample.surfaceBottom(), sample.lowerTop(), sample.lowerBottom(), sample.spanFloor());
                }
            } catch (RuntimeException | Error failure) { throw failure; }
            catch (Throwable failure) { throw new IllegalStateException("FreeTerraForged surface water sampling failed", failure); }
        }
        long started = System.nanoTime();
        try { return withOwnIce(super.resolveSurface(sample, x, z, terrain), x, z); }
        finally { surfaceRuleNanos.add(System.nanoTime() - started); }
    }

    @Override public void close() {
        ClientTerrainSampler companion;
        synchronized (this) {
            closed = true;
            companion = provisional;
            provisional = null;
            if (nativeCells != null) nativeCells.close();
            exactSamples.close(); previewSamples.close();
            if (sparseSamples != null) sparseSamples.close();
            if (exterior != null) exterior.close();
        }
        try (companion) {
            if (runtimeOwner != null) runtimeOwner.close();
            else if (cells != null) cells.close();
        }
        catch (Exception failure) {
            dev.xantha.vss.common.VSSLogger.warn("Could not release FreeTerraForged prediction tile cache", failure);
        }
        finally { super.close(); }
    }
}
