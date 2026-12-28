package dev.xantha.vss.client.prediction;

import com.google.gson.JsonObject;
import dev.xantha.vss.common.worldgen.TerrainPredictionPlan;
import dev.xantha.vss.common.worldgen.WorldgenJson;

/** Publication-time diagnostics and algorithm isolation; no work on frame or sample paths. */
final class PredictionBackendSelection {
    /** Marks records of ReTerraForged worlds whose ground includes the erosion and whose chance forests grow. */
    static final String RTF_FEATURES = "rtf-features-r2:";
    static final String RTF_CLIMATE = "rtf-climate-r1:";
    /** Older records can use the sea bed biome or lack the provenance of painted bed patches. */
    static final String COMPAT_WORLDGEN = "worldgen-compat-r4:", STAGED_WORLDGEN = "staged-worldgen-r6:";
    private PredictionBackendSelection() { }
    static void bind(ClientTerrainSampler sampler, JsonObject generator, JsonObject registries) {
        if (sampler instanceof PredictionLodSampler) {
            sampler.bindPredictionBackend(sampler.predictionBackendDiagnostics(), cacheIdentity(climate(generator, sampler.predictionCacheNamespace())));
            return;
        }
        // The generator and registries take 100 to 700 ms per digest, and an adapter that hooks the
        // publication below asks for the same ones again. The LOD publication above must return directly.
        try (var digests = WorldgenJson.shareDigests()) {
            // The biome-chain adapter already canonicalizes both snapshots and must see
            // the exact host digest suffix when replacing them with its effective inputs.
            String override = sampler.terrainBackendOverride();
            if (generator != null && !generator.has("vss_biome_chain")
                    && (override == null || override.equals("terrablender")))
                registries = digests.registryView(registries);
            TerrainPredictionPlan plan = generator == null ? TerrainPredictionPlan.noise("vss:legacy", 1, false)
                    : TerrainPredictionPlan.read(generator);
            boolean cellTerrain = sampler instanceof PredictionSurfaceTerrainSampler surface && surface.usesNativeCells();
            String executor = cellTerrain ? "rust-cell" : sampler instanceof PredictionCacheSampler ? "cache" : sampler instanceof RustTerrainSampler ? "rust"
                    : sampler instanceof PredictionFlatTerrainSampler ? "constant-layers" : "java";
            String identity = null;
            // Select the effective namespace before hashing. A staged sampler can also carry
            // registry tags and a custom plan, both superseded by the declared surface stage.
            boolean explicitOverride = override != null && plan.kind() == TerrainPredictionPlan.Kind.UNAVAILABLE;
            var execution = generator == null ? null : PredictionExecutionPlan.resolve(generator, registries);
            boolean staged = execution != null && (execution.javaSurface() || generator.has("vss_original_stages"));
            boolean compat = !staged && ((registries != null && registries.has("registry_tags"))
                    || (generator != null && generator.has("vss_terrablender_end")));
            String prefix = null;
            if (staged) prefix = STAGED_WORLDGEN;
            else if (compat) prefix = COMPAT_WORLDGEN;
            else if (explicitOverride) prefix = override + ':';
            else if (generator != null && (plan.kind() == TerrainPredictionPlan.Kind.FLAT_LAYERS
                    || plan.kind() == TerrainPredictionPlan.Kind.NOISE_GRAPH && !plan.backend().equals("vss:noise_graph")))
                prefix = plan.backend() + ':' + plan.revision() + ':';
            if (prefix != null)
                identity = prefix + WorldgenJson.cacheSha256(compat && generator == null ? new JsonObject() : generator)
                        + ':' + WorldgenJson.sha256(compat && registries == null ? new JsonObject() : registries);
            if (!staged && generator != null && generator.has("vss_freeterraforged")
                    && generator.get("vss_freeterraforged").getAsBoolean())
                identity = "terrain-surface-context-r2:" + (identity == null ? "legacy" : identity);
            if (generator != null && generator.has("vss_freeterraforged_variant")
                    && generator.get("vss_freeterraforged_variant").getAsString()
                            .equals(dev.xantha.vss.common.worldgen.FreeTerraForgedVariant.LEGACY.namespace))
                identity = RTF_FEATURES + (identity == null ? "legacy" : identity);
            // Both early cache display and the initialized sampler must reject
            // previous epoch surfaces that were generated without the column pass.
            if (generator != null && generator.has(dev.xantha.vss.common.worldgen.FreeTerraForgedRuntime.FIELD))
                identity = "ftf-runtime-surface-r1:" + identity;
            if (!dev.xantha.vss.api.worldgen.DensityFunctionReplacements.empty())
                identity = "density-replacements-r1:" + dev.xantha.vss.api.worldgen.DensityFunctionReplacements.identity() + ':' + identity;
            // The old 16-block preview scan could permanently cache a lower terrain layer.
            // Early cache display and initialized samplers must select the same corrected records.
            if (generator != null && plan.kind() == TerrainPredictionPlan.Kind.NOISE_GRAPH)
                identity = "density-preview-height-r1:" + (identity == null ? "legacy" : identity);
            // Both early and live readers must skip old flooded and grass-only previews.
            if (generator != null && plan.kind() == TerrainPredictionPlan.Kind.NOISE_GRAPH)
                identity = "aquifer-material-r1:" + (identity == null ? "legacy" : identity);
            sampler.bindPredictionBackend("kind=" + (explicitOverride ? "BACKEND_OVERRIDE,snapshotKind=" + plan.kind() : plan.kind())
                    + ",backend=" + plan.backend() + (override == null ? "" : ",selectedBackend=" + override)
                    + ",revision=" + plan.revision() + ",executor=" + executor
                    + (cellTerrain ? ",terrain=rust-cell,surface=original-java,decoration=per-feature"
                            : execution == null ? "" : "," + execution.diagnostics())
                    + (plan.reason().isEmpty() ? "" : ",reason=" + plan.reason()), cacheIdentity(climate(generator, identity)));
        }
    }

    private static String climate(JsonObject generator, String identity) {
        return generator != null && generator.has(dev.xantha.vss.common.worldgen.LegacyRtfClimate.FIELD)
                ? RTF_CLIMATE + (identity == null ? "legacy" : identity) : identity;
    }

    private static String cacheIdentity(String backend) {
        // Old encoders could persist a valid but incorrect name after a registry remap.
        // Preserve those files, but never promote them into this corrected cache.
        return backend != null && backend.startsWith("session-block-mappings-r1:") ? backend
                : "session-block-mappings-r1:" + (backend == null ? "legacy" : backend);
    }
}
