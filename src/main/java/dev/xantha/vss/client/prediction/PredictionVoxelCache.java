package dev.xantha.vss.client.prediction;

import dev.xantha.vss.client.prediction.PredictionTileManager.PredictionTile;
import dev.xantha.vss.client.prediction.PredictionTileManager.PredictionTileKey;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.nio.ByteBuffer;
import java.util.regex.Pattern;
import dev.xantha.vss.common.VSSLogger;
import dev.xantha.vss.common.worldgen.WorldgenJson;
import java.util.*;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.block.state.BlockState;

/** Stable CPU voxel records. Renderer mappings, source proofs and GPU handles are session-local. */
final class PredictionVoxelCache {
    enum Mismatch { SETTINGS, WORLD, CATALOG, LAYOUT }

    /** An intact record of other settings, content or layout: a cold read, not a damaged cache. */
    static final class Incompatible extends IOException {
        final Mismatch mismatch;
        Incompatible(String message, Mismatch mismatch) { super(message); this.mismatch = mismatch; }
    }

    // Version 113 has the same terrain layout, but its previews and finished templates
    // predate the new surface selectors and Nether/End canopies.
    static final int VERSION = 114;
    static final int LEGACY_DECORATION_VERSION = 113;
    // Two layouts were written as 13. Only ours marks approximate records with negative city counts.
    static final int AMBIGUOUS_VERSION = 13;
    static boolean readable(int version) {
        return version == VERSION || version == LEGACY_DECORATION_VERSION || version == AMBIGUOUS_VERSION;
    }
    // Marks behind the template count of an approximate record.
    private static final int MARK_SLOPE = 1, MARK_FINISHED_TEMPLATES = 1 << 1, MARK_NO_LAYERS = 1 << 2;
    static final int STAGES = 4;
    static final int SURFACE_PREVIEW_VERSION = 1 << 21;
    // V13 voxel header only. Old weather evidence used the low spacing bit.
    // This is independent of the terrain/placement caches and the planting revision.
    static final int SPLIT_SAMPLE_FLAGS = 1 << 29;
    // Only stage 1/2 records embed preview planting decisions. Revision 1 used bit 27 alone.
    private static final int PLANTING_MASK = 3 << 27;
    // Version 113 first wrote revision 3, then 2. All four bit patterns have now been used.
    private static final int INITIAL_113_PLANTING = 3 << 27;
    private static final int PLANTING_VERSION = 2 << 27;
    // In 114 only the one-block preview scatters ground cover under snow.
    private static final int SNOW_PLANTING = INITIAL_113_PLANTING;
    static final int FEATURE_PAGE_SIZE = 4096, MAX_FEATURES = 2_097_152;
    private static final int MAX_STATES = 262_144, MAX_RUNS = 1_048_576;
    private static long tagGeneration = -1;
    private static byte[] tags;

    // Only built-in routes binding both full content digests can replace a transport fingerprint.
    private static final String DIGEST = "[0-9a-f]{64}";
    // Settings that change the sampled terrain, and the registry view the digest was taken of, follow the digests.
    private static final String OUTPUT_ROUTE = "(?:[|]prediction-detail-r1:(?:low|high|extreme))?(?:[|]prediction-supersample-r1)?"
            + "(?:[|]sparse-surface-r2:(?:t1|w1|b1|v[0-9]+d[0-9]+m[0-9]+(?:x[0-9a-f]+)?)"
            + "(?:,(?:t1|w1|b1|v[0-9]+d[0-9]+m[0-9]+(?:x[0-9a-f]+)?)){0,3})?"
            + "(?:[|]preview-height-r2:p1)?(?:[|]transition-preview-only-r1)?"
            + "(?:[|]far-height-sampling-r1:(?:precise_low_cost|corner|full))?"
            + "(?:[|]vss-rtf-terrain-identity-r[12])?";
    static final Pattern CONTENT_ROUTE = Pattern.compile(
            "session-block-mappings-r1:(?:" + PredictionBackendSelection.RTF_CLIMATE + ")?"
            + "(?:aquifer-material-r1:density-preview-height-r1:)?"
            + "(?:ftf-runtime-surface-r1:)?(?:" + PredictionBackendSelection.RTF_FEATURES + ")?(?:terrain-surface-context-r2:)?"
            + "(?:" + PredictionBackendSelection.COMPAT_WORLDGEN + "|" + PredictionBackendSelection.STAGED_WORLDGEN + ")(" + DIGEST + "):(" + DIGEST + ")"
            // Active biome chains repeat the effective generator and registry digests from the host route.
            + "(?:[|]vss-biome-chain-cache-128-r2:\\1:\\2"
            + "[|]vss-rtf-biome-chain-140-r1:java-point-fallback-r1:active:(" + DIGEST + "))?"
            + "(?:[|]effective-surface-v2-biome-zoom:(" + DIGEST + "))?" + OUTPUT_ROUTE);
    // PredictionLodContext.cacheIdentity ends every LOD source's namespace with the digests of its generator and registries.
    private static final Pattern LOD_ROUTE = Pattern.compile(
            "session-block-mappings-r1:.+:capture-palette-r2:.*:-?[0-9]+:[0-9]+:(" + DIGEST + "):(" + DIGEST + ")" + OUTPUT_ROUTE);
    private static final String[] PARTS = {"world", "generatorOrRouting", "registries", "blockTags"};
    private static final short STAMP = (short) 0x5653;
    private static final int PART_BYTES = 3;
    private static final Set<Object> WARNED = Collections.newSetFromMap(new WeakHashMap<>());
    private static final Set<PredictionDiskCache> RENUMBERED = Collections.newSetFromMap(new WeakHashMap<>());
    // First half of the 32-byte catalog field. The second half holds the feature numbering.
    private static final int TEMPLATE_BYTES = 16;

    static byte[] identity(ClientTerrainSampler sampler) {
        try {
            var p = sampler.profile();
            String namespace = sampler.predictionCacheNamespace();
            var route = (sampler instanceof PredictionLodSampler ? LOD_ROUTE : CONTENT_ROUTE)
                    .matcher(namespace == null ? "" : namespace);
            var fields = new com.google.gson.JsonArray();
            fields.add(p.seed()); fields.add(p.dimension().toString());
            fields.add(p.minY()); fields.add(p.height());
            fields.add(p.generatorType()); fields.add(p.generatorSettings()); fields.add(sampler.floatingTerrain());
            String generator = null;
            byte[] data = p.generatorData();
            if (data.length != 0) {
                boolean routed = route.matches();
                // Only the profile decoder can attest to the wire generator. Chain and surface
                // suffixes need additional fields from the parsed payload.
                boolean decoded = routed && sampler.decodedGeneratorHash != null
                        && sampler.terrainBackendOverride() == null && !(sampler instanceof PredictionLodSampler)
                        && route.group(3) == null && route.group(4) == null
                        && sampler.decodedGeneratorHash.equals(route.group(1)) && catalogBound(sampler);
                var snapshot = decoded ? null : generatorSnapshot(data, p.generatorCompression(), p.generatorRawSize());
                if (decoded || routed && snapshot.object() && contentBound(sampler, snapshot, route)) {
                    String registry = route.group(2);
                    var routing = new com.google.gson.JsonArray();
                    routing.add(sampler.terrainBackendOverride());
                    routing.add(namespace.substring(0, route.start(2)) + "<registries>"
                            + namespace.substring(route.end(2)).replace(":" + registry, ":<registries>"));
                    return stamp(WorldgenJson.bytes(fields), WorldgenJson.bytes(routing),
                            HexFormat.of().parseHex(registry), tagIdentity());
                }
                // Opaque backends may depend on the exact payload. FTF records bind runtime content.
                generator = snapshot.freeTerraForgedRuntime() ? snapshot.content() : snapshot.payload();
            }
            fields.add(namespace); fields.add(sampler.terrainBackendOverride());
            fields.add(generator); fields.add(p.fingerprint());
            var hash = MessageDigest.getInstance("SHA-256");
            hash.update(WorldgenJson.bytes(fields));
            hash.update(tagIdentity());
            return hash.digest();
        } catch (IOException | com.google.gson.JsonParseException invalid) {
            throw new IllegalArgumentException("Invalid generator cache identity", invalid);
        } catch (java.security.NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }

    /**
     * What an identity needs from a generator snapshot. It follows from the payload alone.
     * @param payload SHA-256 of the compressed bytes
     * @param content canonical digest of the JSON
     * @param surfaceRule digest of settings.surface_rule, or null without one
     */
    private record GeneratorSnapshot(String payload, int compression, int rawSizeBytes, String content, boolean object,
                                     boolean biomeChain, boolean freeTerraForgedRuntime, String surfaceRule) { }
    // The early cache, the final sampler and the manager ask for the same several MiB one after another.
    private static volatile GeneratorSnapshot lastGenerator;

    private static GeneratorSnapshot generatorSnapshot(byte[] data, int compression, int rawSizeBytes) throws IOException {
        String payload = PredictionCacheStorage.digest(data);
        var last = lastGenerator;
        if (last != null && last.payload().equals(payload) && last.compression() == compression
                && last.rawSizeBytes() == rawSizeBytes) return last;
        byte[] raw = dev.xantha.vss.common.processing.LodByteCompression.decompress(data, compression, rawSizeBytes,
                dev.xantha.vss.networking.payloads.WorldgenProfileS2CPayload.MAX_GENERATOR_RAW_BYTES);
        var json = com.google.gson.JsonParser.parseString(new String(raw, StandardCharsets.UTF_8));
        var root = json.isJsonObject() ? json.getAsJsonObject() : new com.google.gson.JsonObject();
        String surfaceRule = root.get("settings") instanceof com.google.gson.JsonObject settings
                && settings.has("surface_rule") ? WorldgenJson.sha256(settings.get("surface_rule")) : null;
        last = new GeneratorSnapshot(payload, compression, rawSizeBytes, WorldgenJson.cacheSha256(json), json.isJsonObject(),
                root.has("vss_biome_chain"), root.has("vss_freeterraforged_runtime"), surfaceRule);
        lastGenerator = last;
        return last;
    }

    private static boolean catalogBound(ClientTerrainSampler sampler) {
        // The separate catalog check covers modern templates, never the old inline format.
        var templates = sampler.decorationContext().structureTemplates();
        return templates == null || templates.size() == 0 || templates.has("_vss_catalog");
    }

    private static boolean contentBound(ClientTerrainSampler sampler, GeneratorSnapshot generator,
                                        java.util.regex.Matcher route) {
        String override = sampler.terrainBackendOverride();
        if (override != null && !override.equals("terrablender")) return false;
        if (!catalogBound(sampler)) return false;
        if (sampler instanceof PredictionLodSampler) return generator.content().equals(route.group(1));
        boolean chain = route.group(3) != null;
        if (chain != generator.biomeChain()) return false;
        String surface = route.group(4);
        if (surface != null && !surface.equals(generator.surfaceRule())) return false;
        // A chain replaces the wire generator with the canonical generator and its active replay digest.
        // Other host routes must still bind the actual generator.
        return chain || generator.content().equals(route.group(1));
    }

    // Keep the 32-byte field, including its offset in the retirement reader. Short
    // component prefixes are diagnostic only. The remaining 144 bits bind ALL full hashes.
    private static byte[] stamp(byte[]... inputs) throws java.security.NoSuchAlgorithmException {
        var result = ByteBuffer.allocate(32).putShort(STAMP);
        var component = MessageDigest.getInstance("SHA-256");
        var combined = MessageDigest.getInstance("SHA-256");
        combined.update("vss-voxel-content-v4".getBytes(StandardCharsets.UTF_8));
        for (byte[] input : inputs) {
            byte[] digest = component.digest(input);
            combined.update(digest);
            result.put(digest, 0, PART_BYTES);
        }
        return result.put(combined.digest(), 0, result.remaining()).array();
    }

    static String differences(byte[] stored, byte[] expected) {
        if (stored.length != 32 || expected.length != 32) return "truncated";
        if (Arrays.equals(stored,expected)) return "none";
        if (ByteBuffer.wrap(stored).getShort() != STAMP || ByteBuffer.wrap(expected).getShort() != STAMP)
            return "legacyOrUnbound";
        var differences = new StringJoiner("+");
        for (int i = 0; i < PARTS.length; i++) {
            int start = 2 + i * PART_BYTES, end = start + PART_BYTES;
            if (!Arrays.equals(stored,start,end,expected,start,end)) differences.add(PARTS[i]);
        }
        return differences.length() == 0 ? "combined" : differences.toString();
    }

    /**
     * Client: the catalog field of the records that contain plants. A change of the numbering alone can be told from one
     * of the templates, because only then does the terrain in a voxel record stay in use.
     * @param catalog SHA-256 of the template catalog in hex, or null without one
     * @param numbering SHA-256 of the server's feature numbering in hex, or null when the client sorts for itself
     * @return 64 hex digits: the catalog itself without a numbering. Null when there is neither
     */
    static String plantIdentity(String catalog, String numbering) {
        if (numbering == null) return catalog;
        int digits = 2 * TEMPLATE_BYTES;
        return (catalog == null ? "0".repeat(digits) : catalog.substring(0, digits)) + numbering.substring(0, 64 - digits);
    }

    private static byte[] templateHalf(byte[] catalog) {
        return catalog == null ? new byte[TEMPLATE_BYTES] : Arrays.copyOf(catalog, TEMPLATE_BYTES);
    }

    /** A server may number its features differently each time it starts, so this is no fault: one line for each opened cache. */
    private static void reportRenumbered(PredictionDiskCache disk, PredictionTileKey key) {
        synchronized (RENUMBERED) { if (!RENUMBERED.add(disk)) return; }
        VSSLogger.info("VSS keeps the saved distant terrain and plants it again, because the numbers of the server's features changed: dimension="
                + key.dimension().location());
    }

    private static void mismatch(PredictionDiskCache disk, PredictionTileKey key, String component) {
        var client = net.minecraft.client.Minecraft.getInstance();
        Object session = client == null ? null : client.getConnection();
        synchronized (WARNED) {
            if (!WARNED.add(session == null ? disk : session)) return;
        }
        VSSLogger.warn("VSS voxel identity mismatch: dimension=" + key.dimension().location()
                + ", component=" + component + ", tile=" + key.tileX() + "/" + key.tileZ() + "/" + key.lod());
    }

    private static synchronized byte[] tagIdentity() throws java.security.NoSuchAlgorithmException {
        long generation = PredictionVegetationTraits.generation();
        if (tags == null || generation != tagGeneration) {
            tags = currentTagIdentity();
            tagGeneration = generation;
        }
        return tags;
    }

    // Read the registry again on a tag packet. The generation cache still describes the old data.
    static byte[] currentTagIdentity() {
        try {
            var hash = MessageDigest.getInstance("SHA-256");
            // Sort names, never registry IDs. Stable across packet order and numeric ID changes.
            BuiltInRegistries.BLOCK.getTags().sorted(Comparator.comparing(p -> p.getFirst().location().toString()))
                    .forEach(pair -> {
                        hash.update(("#" + pair.getFirst().location()+"\n").getBytes(StandardCharsets.UTF_8));
                        pair.getSecond().stream().map(h -> BuiltInRegistries.BLOCK.getKey(h.value()).toString())
                                .sorted().forEach(name -> hash.update((name+"\n").getBytes(StandardCharsets.UTF_8)));
                    });
            return hash.digest();
        } catch (java.security.NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }

    /** Compare live immutable publications without serializing or retaining retired payloads. */
    static boolean sameContent(PredictionTile left,PredictionTile right) {
        if(left==null)return false;
        var a=left.data().voxyTile;var b=right.data().voxyTile;
        return a.axis()==b.axis() && a.span()==b.span() && a.surfaceComplete()==b.surfaceComplete()
                && left.data().completedTemplates == right.data().completedTemplates
                && a.cityFeatures()==b.cityFeatures() && left.depthBound().equals(right.depthBound())
                && (left.heights()==left.groundHeights())==(right.heights()==right.groundHeights())
                && Arrays.equals(left.heights(),right.heights()) && Arrays.equals(left.groundHeights(),right.groundHeights())
                && Arrays.equals(left.samples(),right.samples())
                && Arrays.equals(left.data().surfaceRefinement,right.data().surfaceRefinement)
                && Arrays.equals(a.columns(),b.columns())
                && a.approximateDecorations() == b.approximateDecorations()
                && a.templateFeatures() == b.templateFeatures() && a.decorationStep() == b.decorationStep()
                && Objects.equals(a.levels(), b.levels()) && a.boxes().equals(b.boxes());
    }

    static boolean validTemplates(PredictionVoxySource.Tile tile) {
        return tile.approximateDecorations() && tile.surfaceComplete() && tile.span() <= 1024
                // A terrain upgrade may retain the last fully placed crowns. Keep their
                // original step so a warm restore still schedules the finer replacement.
                && tile.decorationStep() >= tile.step() && tile.decorationStep() <= 128
                && Integer.bitCount(tile.decorationStep()) == 1 && tile.decorationStep() <= tile.span() && tile.cityFeatures() >= 0
                && validTemplatePartition(tile);
    }

    private static boolean validTemplatePartition(PredictionVoxySource.Tile tile) {
        int remaining = tile.features().size() - tile.cityFeatures();
        if (tile.templateFeatures() < 0 || tile.templateFeatures() > remaining) return false;
        if (tile.templateFeatures() == remaining) return true;
        if (!PredictionTemplateStructures.eligible(tile.span(), tile.decorationStep())) return false;
        // Only clipped, one-column structure runs may follow the scattered crowns.
        var boxes = tile.boxes();
        for (int i = tile.cityFeatures() + tile.templateFeatures(); i < boxes.size(); i++) {
            int x = boxes.coordinate(i, 0), z = boxes.coordinate(i, 2);
            if (x < 0 || z < 0 || x >= tile.span() || z >= tile.span()
                    || boxes.coordinate(i, 3) != x + 1 || boxes.coordinate(i, 5) != z + 1) return false;
        }
        return true;
    }

    // Steps 1 and 2 have just the main template layer. Keep their two empty
    // V13 reduction slots explicit; an absent coarse reduction is still unsafe.
    static boolean finePreview(PredictionVoxySource.Tile tile) {
        return tile.approximateDecorations() && tile.levels() == null
                && (tile.decorationStep() == 1 || tile.decorationStep() == 2)
                && tile.decorationStep() >= tile.step() && tile.templateFeatures() > 0
                && tile.boxCount() <= MAX_FEATURES;
    }

    private static boolean persistablePreview(PredictionVoxySource.Tile tile) {
        return finePreview(tile) || layered(tile);
    }

    private static boolean layered(PredictionVoxySource.Tile tile) {
        return tile.approximateDecorations() && tile.levels() != null && tile.span() <= 1024
                && tile.boxCount() <= MAX_FEATURES;
    }

    static PredictionTile persistable(PredictionTile tile, PredictionDecorationRange window) {
        return persistable(tile, window, () -> false);
    }

    /**
     * What a record of this tile holds.
     *
     * @param plantsSkipped some chunks were planted around, for blocks the next session may not have: finished templates
     *     are then saved as a preview, which that session shows and plants again. Only asked for a tile that would
     *     otherwise be saved as finished templates
     */
    static PredictionTile persistable(PredictionTile tile, PredictionDecorationRange window,
                                      java.util.function.BooleanSupplier plantsSkipped) {
        var data = tile.data();
        var voxels = data.voxyTile;
        boolean finished = data.completedTemplates && validTemplates(voxels) && voxels.boxCount() <= MAX_FEATURES;
        boolean preview = persistablePreview(voxels);
        if ((finished || preview) && window.contains(voxels.baseX(), voxels.baseZ(), voxels.span())
                && !PredictionDecorationRange.partial(voxels) && reproducibleSlope(voxels, tile.samples())) {
            if (finished && !plantsSkipped.getAsBoolean()) return tile;
            if (preview) {
                if (!finished && (!data.templatesOnly || !voxels.surfaceComplete())) return tile;
                // An uncertified template pass must run again, in either mode.
                var again = forStorage(tile, PredictionFarDecorations.asPreview(voxels));
                again.data().plantAgain = true;
                return again;
            }
        }
        if (!voxels.approximateDecorations() && (!(voxels.surfaceComplete() || voxels.hasVegetation())
                || window.contains(voxels.baseX(), voxels.baseZ(), voxels.span()))) return tile;

        // Structure hints belong to the terrain snapshot. Vegetation at the window edge
        // and unversioned approximations only describe this session's display.
        var structures = new PredictionVoxyBoxes.Builder();
        structures.addRange(voxels.features(), 0, voxels.cityFeatures());
        var terrain = new PredictionVoxySource.Tile(voxels.key(), voxels.baseX(), voxels.baseZ(),
                voxels.span(), voxels.axis(), voxels.step(), voxels.columns(), structures.build(),
                voxels.terrainBytes(), false, voxels.cityFeatures());
        return forStorage(tile, terrain);
    }

    // A downgraded record must not publish its digest on the original live tile.
    private static PredictionTile forStorage(PredictionTile tile, PredictionVoxySource.Tile terrain) {
        var data = tile.data();
        var payload = PredictionVoxelData.forVoxy(terrain);
        payload.hintedTerrain = data.hintedTerrain;
        payload.sparseTerrain = data.sparseTerrain;
        payload.surfaceRefinement = data.surfaceRefinement;
        payload.retainedSampleObjects = data.retainedSampleObjects;
        payload.retainedVolumeBytes = data.retainedVolumeBytes;
        return new PredictionTile(tile.key(), tile.heights(), tile.groundHeights(), tile.samples(),
                payload, tile.depthBound(), tile.generatedAtNanos(), tile.revision(), tile.cellAxis(),
                tile.spacingBlocks(), tile.scopeOnly());
    }

    // The reader rebuilds a saved slope from the saved samples.
    private static boolean reproducibleSlope(PredictionVoxySource.Tile voxels, ClientColumnSample[] samples) {
        var surface = voxels.slope();
        return surface == null || voxels.step() != voxels.decorationStep()
                || surface.derivedFrom(voxels.axis(), voxels.step(), samples);
    }

    static boolean improves(Data saved, PredictionTile resident) {
        if (resident == null) return true;
        if (saved.voxels().axis() != resident.cellAxis()) return saved.voxels().axis() > resident.cellAxis();
        return upgradeQuality(quality(saved), resident.data().voxyTile) > quality(resident);
    }

    /** Templates add no stage over exact plants, complete or partial, nor while far decorations are off. */
    static int upgradeQuality(int quality, PredictionVoxySource.Tile resident) {
        int stage = quality % STAGES;
        return (stage == 1 || stage == 2) && (!dev.xantha.vss.config.VSSClientConfig.CONFIG.predictionFarDecorations
                || resident != null && !resident.approximateDecorations() && resident.hasVegetation()) ? quality - stage : quality;
    }

    record Data(PredictionVoxySource.Tile voxels, int[] heights, int[] groundHeights,
                ClientColumnSample[] samples, PredictionDepthBound bounds, byte[] cacheIdentity,
                ClientColumnSample[] refinement, boolean completedTemplates) {
        Data(PredictionVoxySource.Tile voxels, int[] heights, int[] groundHeights, ClientColumnSample[] samples,
             PredictionDepthBound bounds, byte[] cacheIdentity, ClientColumnSample[] refinement) {
            this(voxels, heights, groundHeights, samples, bounds, cacheIdentity, refinement, false);
        }
        /**
         * Finished templates only prove a templates-only session. Mixed placement shows them until it has run, which
         * the restored tile keeps apart, because the mode of a session can begin after its first restores. Without
         * their coarse layers they are no such preview.
         */
        Data forMode(boolean templatesOnly) {
            return !completedTemplates || templatesOnly || persistablePreview(voxels) ? this : terrainOnly();
        }
        Data(PredictionVoxySource.Tile voxels,int[] heights,int[] groundHeights,ClientColumnSample[] samples,PredictionDepthBound bounds,byte[] cacheIdentity) {
            this(voxels,heights,groundHeights,samples,bounds,cacheIdentity,null);
        }
        Data(PredictionVoxySource.Tile voxels,int[] heights,int[] groundHeights,ClientColumnSample[] samples,PredictionDepthBound bounds) {
            this(voxels,heights,groundHeights,samples,bounds,null);
        }
        static Data snapshot(PredictionTile tile) {
            return new Data(tile.data().voxyTile, tile.heights().clone(),
                    tile.groundHeights() == tile.heights() ? null : tile.groundHeights().clone(),
                    tile.samples().clone(), tile.depthBound(), null,
                    tile.data().surfaceRefinement == null ? null : tile.data().surfaceRefinement.clone(),
                    tile.data().completedTemplates);
        }
        Data terrainOnly() {
            var base = voxels.withVegetation(PredictionVegetation.Tile.EMPTY, null, false);
            // Removing display boxes must not discard the freeze result.
            return new Data(base, heights, groundHeights, samples, bounds, null, refinement);
        }

        PredictionTile restore(long revision, boolean scopeOnly) {
            return restore(revision,scopeOnly,null);
        }
        PredictionTile restore(long revision, boolean scopeOnly, PredictionTile previous) {
            var old = previous == null ? null : previous.data().voxyTile;
            var result = voxels;
            if (voxels.approximateDecorations() && old != null && !old.approximateDecorations()
                    && (old.surfaceComplete() || old.hasVegetation())) {
                // A finer cached grid must never replace live exact plants, complete or partial, with templates.
                result = voxels.withVegetation(PredictionVegetation.Tile.EMPTY, null, false).retainFeatures(old);
            } else if (!voxels.approximateDecorations() || old != null && old.approximateDecorations()
                    && (old.surfaceComplete() && !voxels.surfaceComplete() || old.templatePriority() < voxels.templatePriority())) {
                result = voxels.retainFeatures(old);
            }
            var depth = result == voxels ? bounds : new PredictionDepthBound(
                    Math.min(bounds.minY(),previous.depthBound().minY()),
                    Math.max(bounds.maxY(),previous.depthBound().maxY()));
            var meshSamples = result == voxels ? samples :
                    PredictionSnowCover.withWeather(samples, result, PredictionVegetation.Tile.EMPTY, previous);
            var payload = PredictionVoxelData.forVoxy(result);
            if(result==voxels) {
                payload.cacheContentIdentity=cacheIdentity;
                payload.templatesOnly = payload.completedTemplates = completedTemplates;
            } else {
                // The saved grid is clean, but its retained plants may still depend on a hint. They come from another
                // ground, so finished templates lose their certificate.
                payload.hintedTerrain = previous.data().hintedTerrain;
                payload.templatesOnly = result.approximateDecorations() && previous.data().templatesOnly;
            }
            payload.surfaceRefinement = refinement;
            // Retained plants claim complete placement, but new grid points have no weather result.
            payload.weatherPending = result != voxels && result.surfaceComplete() && !result.approximateDecorations()
                    && (previous.data().weatherPending || weatherLost(meshSamples, result, previous));
            var progress = refinement == null ? new ClientColumnSample[0] : refinement;
            payload.retainedSampleObjects = PredictionSampleCompaction.compact(meshSamples,progress);
            payload.retainedVolumeBytes = PredictionSampleCompaction.volumeBytes(meshSamples,progress);
            return new PredictionTile(voxels.key(), heights, groundHeights == null ? heights : groundHeights,
                    meshSamples, payload, depth, System.nanoTime(), revision, voxels.axis(), voxels.step(), scopeOnly);
        }
    }

    /** Plants retained from a pending tile still wait for a complete placement to verify their weather. */
    static boolean weatherStillPending(PredictionVoxySource.Tile retained, PredictionTile previous) {
        return retained != null && previous != null && previous.data().weatherPending
                && retained.surfaceComplete() && !retained.approximateDecorations();
    }

    private static boolean weatherLost(ClientColumnSample[] samples, PredictionVoxySource.Tile tile, PredictionTile previous) {
        var old = previous.samples();
        int step = previous.spacingBlocks(), stride = previous.cellAxis() + 1, axis = tile.axis();
        if (old == null || step <= 0 || old.length != stride * stride || samples.length != (axis + 1) * (axis + 1)) return false;
        boolean decided = false;
        for (var sample : old) if (PredictionSnowCover.verified(sample)) { decided = true; break; }
        if (!decided) return false;
        for (int z = 0; z < axis; z++) for (int x = 0; x < axis; x++) {
            var sample = samples[z * (axis + 1) + x];
            if (sample == null || sample.captured() || sample.cityGround() || sample.hasFluid() || !sample.hasSurface()
                    || (sample.flags() & ClientColumnSample.FLAG_CAPTURE_MIP) != 0 || PredictionSnowCover.verified(sample)) continue;
            int dx = tile.baseX() + x * tile.step() - previous.baseBlockX();
            int dz = tile.baseZ() + z * tile.step() - previous.baseBlockZ();
            // Off the old grid, or on it but with a different height than the verified point.
            if (dx % step != 0 || dz % step != 0 || PredictionSnowCover.verified(old[dz / step * stride + dx / step])) return true;
        }
        return false;
    }

    static int quality(Data data) {
        return quality(data.voxels(),data.refinement() == null ? data.samples() : data.refinement());
    }
    /** What a read of this tile's record will find. */
    static int storedQuality(PredictionTile tile) {
        return quality(tile.data().voxyTile,tile.data().surfaceRefinement == null ? tile.samples() : tile.data().surfaceRefinement);
    }
    static int quality(PredictionTile tile) {
        int quality = storedQuality(tile);
        // Ranked as the finished tile it was made from. Else its new ground could not replace the record of that tile.
        return tile.data().plantAgain && quality % STAGES == 1 ? quality + 1 : quality;
    }
    private static int quality(PredictionVoxySource.Tile tile, ClientColumnSample[] progress) {
        int complete = 0;
        for (var sample : progress) if (sample != null && !sample.surfacePending()) complete++;
        // Finished publications release their halo. Compare them as a complete full grid,
        // otherwise a nearly finished saved halo could outrank the cropped final samples.
        if (!PredictionSurfaceRefinement.pending(progress)) complete=(tile.axis()+2)*(tile.axis()+2);
        return (tile.axis() * PredictionSurfaceRefinement.QUALITY_STRIDE + complete) * STAGES + stage(tile);
    }

    static int stage(PredictionVoxySource.Tile tile) {
        if (tile.approximateDecorations()) return tile.surfaceComplete() ? 2 : 1;
        return tile.surfaceComplete() ? 3 : 0;
    }

    private static int recordSettings(PredictionVoxySource.Tile tile, int settings) {
        int planting = tile.decorationStep() == 1 ? SNOW_PLANTING : PLANTING_VERSION;
        return settings | SPLIT_SAMPLE_FLAGS | (tile.approximateDecorations() ? planting : 0);
    }

    private static void validateSnapshot(Data data) throws IOException {
        var tile = data.voxels();
        if (data.completedTemplates() ? !validTemplates(tile) : tile.approximateDecorations() && !persistablePreview(tile))
            throw new IOException("Unversioned approximation");
    }

    static void write(DataOutputStream out, Data data, int settings, byte[] identity, byte[] catalog,
                      PredictionDiskCache disk) throws IOException {
        var tile = data.voxels();
        validateSnapshot(data);
        out.writeInt(tile.axis()); // The region index can probe this without decompressing the record.
        out.writeInt(recordSettings(tile, settings)); out.write(identity);
        out.writeBoolean(catalog != null); if (catalog != null) out.write(catalog);
        writeBody(out, data, disk);
    }

    /** Hash the canonical body while writing it once on the disk worker. */
    static void writeAndDigest(DataOutputStream out, Data data, int settings, byte[] identity, byte[] catalog,
                               PredictionDiskCache disk, PredictionVoxelData payload) throws IOException {
        var tile = data.voxels();
        validateSnapshot(data);
        out.writeInt(tile.axis()); out.writeInt(recordSettings(tile, settings)); out.write(identity);
        out.writeBoolean(catalog != null); if (catalog != null) out.write(catalog);
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            digest.update(ByteBuffer.allocate(41).putInt(tile.axis()).putInt(recordSettings(tile, 0)).array());
            var body = new DataOutputStream(new BufferedOutputStream(
                    new java.security.DigestOutputStream(out, digest), 32 * 1024));
            writeBody(body, data, disk);
            body.flush();
            payload.cacheContentIdentity = digest.digest();
        } catch (java.security.NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }

    private static void writeBody(DataOutputStream out, Data data, PredictionDiskCache disk) throws IOException {
        var tile = data.voxels();
        out.writeInt(tile.span()); out.writeBoolean(tile.surfaceComplete());
        out.writeInt(tile.approximateDecorations() ? ~tile.cityFeatures() : tile.cityFeatures());
        out.writeInt(data.bounds().minY()); out.writeInt(data.bounds().maxY());
        var states = new LinkedHashMap<BlockState, Integer>();
        var biomes = new LinkedHashMap<String, Integer>();
        for (var column : tile.columns()) {
            biomes.computeIfAbsent(column.biome(), ignored -> biomes.size());
            for (var run : column.runs()) states.computeIfAbsent(run.state(), ignored -> states.size());
        }
        var boxes=tile.boxes();
        for (int i=0;i<boxes.size();i++) states.computeIfAbsent(boxes.state(i), ignored -> states.size());
        var levels = tile.levels();
        if (tile.approximateDecorations() && levels != null) {
            for (var layer : List.of(levels.eight(), levels.sixteen()))
                for (int i = 0; i < layer.size(); i++) states.computeIfAbsent(layer.state(i), ignored -> states.size());
        }
        out.writeInt(states.size()); for (var state : states.keySet()) out.writeUTF(disk.encodeState(state));
        out.writeInt(biomes.size()); for (var biome : biomes.keySet()) out.writeUTF(biome);
        for (var column : tile.columns()) {
            out.writeInt(biomes.get(column.biome())); out.writeInt(column.runs().size());
            for (var run : column.runs()) {
                out.writeInt(run.bottom()); out.writeInt(run.top()); out.writeInt(states.get(run.state()));
            }
        }
        int features = count(boxes.size(), MAX_FEATURES);
        out.writeInt(features);
        for (int start=0;start<features;start+=FEATURE_PAGE_SIZE) {
            int end=Math.min(features,start+FEATURE_PAGE_SIZE);
            out.writeInt(end-start);
            for (int i=start;i<end;i++) {
                for(int a=0;a<6;a++)out.writeInt(boxes.coordinate(i,a));
                out.writeInt(states.get(boxes.state(i)));
            }
        }
        for (int y : data.heights()) out.writeInt(y);
        out.writeBoolean(data.groundHeights() != null);
        if (data.groundHeights() != null) for (int y : data.groundHeights()) out.writeInt(y);
        int sampleVersion = disk.mappings() != null ? 6
                : Arrays.stream(data.samples()).anyMatch(sample -> sample.volume() != null) ? 3 : 2;
        out.writeInt(sampleVersion);
        disk.encodeTerrain(out, new PredictionDiskCache.TerrainData(data.samples(), Long.MIN_VALUE, null, null, null));
        out.writeBoolean(data.refinement() != null);
        if (data.refinement() != null) {
            int grid = tile.axis() + 2;
            if (data.refinement().length != grid * grid) throw new IOException("voxel refinement grid invalid");
            int refinementVersion = disk.mappings() != null ? 6
                    : Arrays.stream(data.refinement()).anyMatch(sample -> sample.volume() != null) ? 3 : 2;
            out.writeInt(refinementVersion);
            disk.encodeTerrain(out,new PredictionDiskCache.TerrainData(data.refinement(),Long.MIN_VALUE,null,null,null));
        }
        if (tile.approximateDecorations()) {
            out.writeInt(tile.decorationStep());
            out.writeInt(tile.templateFeatures());
            int marks = data.completedTemplates() ? MARK_FINISHED_TEMPLATES : 0;
            if (levels == null) {
                out.writeByte(tile.decorationStep() < 4 ? marks : marks | MARK_NO_LAYERS);
                out.writeInt(0);
                out.writeInt(0);
                return;
            }
            // A retained preview from a coarser terrain grid no longer offsets this grid.
            boolean slope = levels.surface() != null && tile.step() == tile.decorationStep();
            out.writeByte(slope ? marks | MARK_SLOPE : marks);
            for (var layer : List.of(levels.eight(), levels.sixteen())) {
                out.writeInt(layer.size());
                for (int i = 0; i < layer.size(); i++) {
                    out.writeInt(layer.coordinate(i, 0));
                    out.writeInt(layer.coordinate(i, 1));
                    out.writeInt(layer.coordinate(i, 2));
                    out.writeInt(states.get(layer.state(i)));
                }
            }
        }
    }

    private static PredictionVoxyBoxes readLayer(PredictionRecordInput in, BlockState[] states, int span,
            int step, int remaining, int[] bounds) throws IOException {
        int size = count(in.readInt(), remaining);
        var boxes = new PredictionVoxyBoxes.Builder();
        for (int i = 0; i < size; i++) {
            int x = in.readInt(), y = in.readInt(), z = in.readInt();
            if (x < 0 || x > span - step || z < 0 || z > span - step
                    || y > Integer.MAX_VALUE - step || ((x | y | z) & (step - 1)) != 0)
                throw new IOException("Invalid preview cell");
            boxes.add(x, y, z, x + step, y + step, z + step, states[index(in.readInt(), states.length)]);
            bounds[0] = Math.min(bounds[0], y);
            bounds[1] = Math.max(bounds[1], y + step);
        }
        return boxes.build();
    }

    // The disk decoder is synchronous and shared by warmup, demand and upgrade
    // reads. Only a worker filling an empty wide key opts into two publications.
    private static final ThreadLocal<ReadStage> READING = new ThreadLocal<>();

    static ReadStage staged(PredictionTileKey key, java.util.function.Consumer<Data> terrain) {
        return new ReadStage(key,terrain);
    }

    // The interval peak retains short-lived staging activity between two
    // render-thread reports. The same worker releases its charge on every exit.
    static final class StageMemory {
        private int count,peakCount;
        private long bytes,peak;
        synchronized void add(long delta) {
            count+=delta>0?1:-1;
            bytes+=delta;
            if (bytes>peak) { peak=bytes; peakCount=count; }
        }
        synchronized String report() {
            String line=" staged="+count+"/"+bytes+" stagedPeak="+peakCount+"/"+peak;
            peak=bytes;
            peakCount=count;
            return line;
        }
    }

    static final class ReadStage implements AutoCloseable {
        final PredictionTileKey key;
        final java.util.function.Consumer<Data> terrain;
        private final ReadStage previous;
        private PredictionMemoryBudget budget;
        private PredictionMemoryBudget.Reservation scratch;
        private StageMemory memory;
        private long charge;
        ReadStage observe(StageMemory target) { memory=target; return this; }

        private ReadStage(PredictionTileKey key,java.util.function.Consumer<Data> terrain) {
            this.key=key;
            this.terrain=terrain;
            previous=READING.get();
            READING.set(this);
        }

        ReadStage budget(PredictionMemoryBudget budget) {
            this.budget=budget;
            return this;
        }

        private long[] reserve(int count) {
            if (budget!=null) {
                scratch=budget.tryReserve(16L + 8L*count);
                if (scratch==null) return null;
            }
            long[] runs=new long[count];
            if (memory!=null) {
                charge=16L+8L*count;
                memory.add(charge);
            }
            return runs;
        }

        @Override public void close() {
            if (previous==null) READING.remove(); else READING.set(previous);
            if (scratch!=null) scratch.close();
            if (charge!=0) { memory.add(-charge); charge=0; }
        }
    }

    // V13 puts the primary runs before the samples. Hold the checked fields in
    // one word per run until EOF verifies the entire record. No wire change.
    // x,z: 10 bits each, signed y: 14, extents minus one: 3x4, state: 18.
    private static void materialize(long[] runs,int count,BlockState[] states,PredictionVoxyBoxes.Builder boxes) {
        for (int i=0;i<count;i++) {
            long r=runs[i];
            int x=(int)r&1023, z=(int)(r>>>10)&1023, y=(int)(r<<30>>50);
            boxes.add(x,y,z,x+1+((int)(r>>>34)&15),y+1+((int)(r>>>38)&15),
                    z+1+((int)(r>>>42)&15),states[(int)(r>>>46)]);
        }
    }

    // The other layout of AMBIGUOUS_VERSION puts the template step and count between the city count
    // and the bounds, so its fifth word is the palette size. Here that word is text of the first palette name.
    private static boolean otherLayout(PredictionRecordInput in) throws IOException {
        int word = in.peekInt(4 * Integer.BYTES);
        return word >= 0 && word <= MAX_STATES;
    }

    /** The record must be the rest of the stream: the body is read ahead. */
    static Data read(DataInputStream stream, PredictionTileKey key, int settings, byte[] identity, byte[] catalog,
                     PredictionDiskCache disk, int version) throws IOException {
        int axis = count(stream.readInt(), 64);
        if (axis == 0 || (axis & (axis-1)) != 0) throw new IOException("voxel axis invalid");
        int header = stream.readInt();
        int planting = header & PLANTING_MASK;
        boolean legacyFlags = version == AMBIGUOUS_VERSION && (header & SPLIT_SAMPLE_FLAGS) == 0;
        int storedSettings = header & ~(PLANTING_MASK | SPLIT_SAMPLE_FLAGS);
        boolean legacyPreview = storedSettings != settings && (storedSettings | SURFACE_PREVIEW_VERSION) == settings;
        if (storedSettings != settings && !legacyPreview) {
            mismatch(disk, key, "settings");
            throw new Incompatible("voxel settings changed", Mismatch.SETTINGS);
        }
        byte[] storedIdentity = stream.readNBytes(32);
        if (!Arrays.equals(identity, storedIdentity)) {
            mismatch(disk, key, differences(storedIdentity, identity));
            throw new Incompatible("voxel world or tag identity changed", Mismatch.WORLD);
        }
        byte[] storedCatalog = stream.readBoolean() ? stream.readNBytes(32) : null;
        boolean renumbered = !Arrays.equals(catalog, storedCatalog);
        if (renumbered && !Arrays.equals(templateHalf(catalog), templateHalf(storedCatalog))) {
            mismatch(disk, key, "catalog");
            throw new Incompatible("voxel template catalog changed", Mismatch.CATALOG);
        }
        // Hash the canonical body while decoding it. Settings, world identity and catalog
        // are separate write namespaces. Keep the per-record planting revision in
        // the canonical prefix, exactly as write(..., 0, ...) would encode it.
        MessageDigest digest;
        try { digest = MessageDigest.getInstance("SHA-256"); }
        catch (java.security.NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
        digest.update(ByteBuffer.allocate(41).putInt(axis).putInt(planting | SPLIT_SAMPLE_FLAGS).array());
        var in = new PredictionRecordInput(stream, digest);
        int span = in.readInt(), expected = VssLodLayout.BASE_TILE_BLOCKS << key.lod();
        if (span != expected || span % axis != 0) throw new Incompatible("voxel layout changed", Mismatch.LAYOUT);
        boolean complete = in.readBoolean(); int cities = in.readInt();
        boolean approximate = readable(version) && cities < 0;
        if (legacyFlags && complete && !approximate && planting == 0 && otherLayout(in)) {
            mismatch(disk, key, "layout");
            throw new Incompatible("voxel layout changed", Mismatch.LAYOUT);
        }
        // Reopen both 113 planting revisions without accepting unknown flags on newer records.
        boolean oldPlanting = version == LEGACY_DECORATION_VERSION
                && (planting == INITIAL_113_PLANTING || planting == PLANTING_VERSION);
        boolean terrainOnly = approximate && (oldPlanting || legacyFlags && planting != PLANTING_VERSION);
        boolean snowPlanting = version == VERSION && approximate && axis == span && planting == SNOW_PLANTING;
        if (!terrainOnly && !snowPlanting && planting != (approximate ? PLANTING_VERSION : 0)) {
            mismatch(disk, key, "settings");
            throw new Incompatible("voxel settings changed", Mismatch.SETTINGS);
        }
        terrainOnly |= renumbered;
        if (approximate) cities = ~cities;
        var bounds = new PredictionDepthBound(in.readInt(), in.readInt());
        if (bounds.maxY() < bounds.minY()) throw new IOException("voxel bounds invalid");
        var states = new BlockState[count(in.readInt(), MAX_STATES)];
        for (int i=0;i<states.length;i++) states[i] = disk.decodeState(in.readUTF());
        var biomes = new String[count(in.readInt(), axis*axis)];
        for (int i=0;i<biomes.length;i++) {
            biomes[i] = in.readUTF();
            if (net.minecraft.resources.ResourceLocation.tryParse(biomes[i]) == null)
                throw new IOException("voxel biome name invalid");
        }
        var columns = new PredictionVoxySource.Column[axis*axis];
        var palette = new PredictionColumnDecoder(columns.length, states);
        int remainingRuns = MAX_RUNS;
        for (int i = 0; i < columns.length; i++) {
            String biome = biomes[index(in.readInt(), biomes.length)];
            int runs = count(in.readInt(), remainingRuns);
            remainingRuns -= runs;
            columns[i] = palette.read(in, biome, runs);
        }
        int features = count(in.readInt(), version >= 11 ? MAX_FEATURES : 262_144);
        if (cities < 0 || cities > features) throw new IOException("voxel feature range invalid");
        var boxes = new PredictionVoxyBoxes.Builder();
        var stage=approximate && span>256 && span<=1024 && features>cities ? READING.get() : null;
        long[] deferred=stage!=null && stage.key.equals(key) ? stage.reserve(features-cities) : null;
        for (int start=0;start<features;) {
            int page=version >= 11 ? count(in.readInt(),FEATURE_PAGE_SIZE) : features;
            if (page == 0 || page > features-start) throw new IOException("voxel feature page invalid");
            for (int i=0;i<page;i++) {
                int x=in.readInt(),y=in.readInt(),z=in.readInt(),ex=in.readInt(),ey=in.readInt(),ez=in.readInt();
                if (ex<=x || ey<=y || ez<=z) throw new IOException("voxel box invalid");
                int state=index(in.readInt(),states.length);
                if (deferred!=null && start+i>=cities) {
                    int dx=ex-x-1,dy=ey-y-1,dz=ez-z-1;
                    if ((x|z)>>>10==0 && y>=-8192 && y<8192 && (dx|dy|dz)>>>4==0) {
                        deferred[start+i-cities]=x | (long)z<<10 | (long)(y&16383)<<20
                                | (long)dx<<34 | (long)dy<<38 | (long)dz<<42 | (long)state<<46;
                        continue;
                    }
                    // General V13 runs can be larger than a template cell.
                    materialize(deferred,start+i-cities,states,boxes);
                    deferred=null;
                }
                boxes.add(x,y,z,ex,ey,ez,states[state]);
            }
            start+=page;
        }
        int size = (axis+1)*(axis+1);
        int[] heights = new int[size]; for (int i=0;i<size;i++) heights[i]=in.readInt();
        int[] ground = null;
        if (in.readBoolean()) { ground = new int[size]; for(int i=0;i<size;i++) ground[i]=in.readInt(); }
        int sampleVersion = in.readInt();
        if (sampleVersion != 2 && sampleVersion != 3 && sampleVersion != 6) throw new IOException("voxel sample version invalid");
        var samples = disk.decodeTerrain(in,sampleVersion,size).samples();
        // The palette shares materials, not ownership. Only split the columns marked by the city samples.
        if (cities > 0) {
            var marked = new IdentityHashMap<PredictionVoxySource.Column, PredictionVoxySource.Column>();
            for (int z = 0; z < axis; z++) for (int x = 0; x < axis; x++) {
                if ((samples[z * (axis + 1) + x].flags() & ClientColumnSample.FLAG_CITY_GROUND) == 0) continue;
                int i = z * axis + x;
                columns[i] = marked.computeIfAbsent(columns[i],
                        col -> new PredictionVoxySource.Column(col.runs(), col.biome(), col.sampledSnow(), true));
            }
        }
        ClientColumnSample[] refinement = null;
        if (version >= 12 && in.readBoolean()) {
            int refinementVersion = in.readInt();
            if (refinementVersion != 2 && refinementVersion != 3 && refinementVersion != 6)
                throw new IOException("voxel refinement version invalid");
            refinement = disk.decodeTerrain(in,refinementVersion,(axis+2)*(axis+2)).samples();
        }
        // Validate the cropped grid AND its refinement halo before any publication.
        if (legacyFlags) {
            terrainOnly |= stripLegacyWeather(samples, disk, key);
            if (refinement != null) terrainOnly |= stripLegacyWeather(refinement, disk, key);
        }
        // Only an unfinished staged surface can contain the old four-block height preview.
        if (legacyPreview && PredictionSurfaceRefinement.pending(refinement == null ? samples : refinement))
            throw new IOException("staged surface preview changed");
        // Decode all optional layers before constructing the tile and its feature index.
        int step = span / axis, preview = 1, templates = 0;
        boolean finished = false;
        PredictionFarProjection.Levels levels = null;
        if (approximate) {
            preview = in.readInt();
            if (!snowPlanting && preview == 1 && !terrainOnly) {
                for (var column : columns) {
                    if (PredictionPlantSupport.support(column, true) != null) {
                        terrainOnly = true;
                        break;
                    }
                }
            }
            templates = count(in.readInt(), features - cities);
            int marks = in.readUnsignedByte();
            boolean slope = (marks & MARK_SLOPE) != 0, bare = (marks & MARK_NO_LAYERS) != 0;
            finished = (marks & MARK_FINISHED_TEMPLATES) != 0;
            if ((marks & ~(MARK_SLOPE | MARK_FINISHED_TEMPLATES | MARK_NO_LAYERS)) != 0 || bare && (!finished || preview < 4))
                throw new IOException("Invalid preview marks");
            if (span > 1024 || preview < 1 || preview > 128 || (preview & (preview - 1)) != 0
                    || preview < step || slope && preview != step) throw new IOException("Invalid preview grid");
            int[] range = {Integer.MAX_VALUE, Integer.MIN_VALUE};
            var eight = readLayer(in, states, span, 8, MAX_FEATURES - features, range);
            var sixteen = readLayer(in, states, span, 16, MAX_FEATURES - features - eight.size(), range);
            if (preview < 4 || bare) {
                if (slope || templates == 0 && !finished || eight.size() != 0 || sixteen.size() != 0)
                    throw new IOException("Invalid fine preview");
            } else levels = new PredictionFarProjection.Levels(eight, sixteen, range[0], range[1],
                    slope ? new PredictionPreviewGround.Surface(axis, step, samples) : null);
        }
        if (!in.ended()) throw new IOException("voxel record has trailing data");
        if (renumbered) reportRenumbered(disk, key);
        if (terrainOnly) {
            // The plants that decided where snow lies are not kept.
            Arrays.asList(samples).replaceAll(PredictionSnowCover::terrainSample);
            if (refinement != null) Arrays.asList(refinement).replaceAll(PredictionSnowCover::terrainSample);
            // Keep the structure prefix, terrain and refinement progress. No staged
            // preview, placement proof or digest of the discarded body may escape.
            var structures = new PredictionVoxyBoxes.Builder();
            structures.addRange(boxes.build(), 0, cities);
            var base = new PredictionVoxySource.Tile(key, key.tileX()*span, key.tileZ()*span,
                    span, axis, step, columns, structures.build(), palette.bytes(), false, cities);
            return new Data(base, heights, ground, samples, bounds, null, refinement);
        }
        if (deferred!=null) {
            var structures=boxes.build();
            var base=new PredictionVoxySource.Tile(key,key.tileX()*span,key.tileZ()*span,span,axis,step,
                    columns,structures,palette.bytes(),false,cities);
            // Compaction during restore mutates sample arrays. Do not share them
            // with a published tile or give the intermediate tile the final digest.
            stage.terrain.accept(new Data(base,heights,ground,samples.clone(),bounds,null,
                    refinement==null?null:refinement.clone()));
            boxes=new PredictionVoxyBoxes.Builder();
            boxes.addAll(structures);
            materialize(deferred,deferred.length,states,boxes);
        }
        var tile = new PredictionVoxySource.Tile(key, key.tileX() * span, key.tileZ() * span, span, axis, step,
                columns, boxes.build(), palette.bytes(), complete, cities, null, approximate, preview, templates, levels);
        // Before the mark a record did not say whether exact placement also ran and found nothing. It is no proof of that.
        // Its identity stays that of its bytes: the mark alone is no reason to write it again.
        // Version 13 never wrote structure runs after crowns. Such a tail belongs to mixed placement.
        if (version == AMBIGUOUS_VERSION && complete && templates == features - cities && validTemplates(tile)) finished = true;
        if (finished && !validTemplates(tile)) throw new IOException("Invalid template partition or resolution");
        var data = new Data(tile,heights,ground,samples,bounds,null,refinement,finished);
        int canonicalSampleVersion = disk.mappings() != null ? 6
                : Arrays.stream(samples).anyMatch(sample -> sample.volume() != null) ? 3 : 2;
        // Version 10 and legacy numeric palettes need normalization once. Modern
        // records already contain the canonical bytes; no second object traversal.
        byte[] content = version >= 12 && sampleVersion == canonicalSampleVersion ? digest.digest()
                : contentIdentity(data, 0, new byte[32], null, disk);
        return new Data(tile,heights,ground,samples,bounds,content,refinement,finished);
    }

    private static boolean stripLegacyWeather(ClientColumnSample[] samples, PredictionDiskCache disk,
                                               PredictionTileKey key) throws IOException {
        boolean stripped = false;
        for (int i=0; i<samples.length; i++) {
            var sample = samples[i];
            if (sample == null) continue;
            boolean verified = PredictionSnowCover.verified(sample);
            // A freeze could set OR clear bit 21. On a profiled column neither
            // value tells us the original spacing; don't guess it from the LOD.
            if (sample.terrainHint() || verified && (sample.flags() & PredictionExteriorColumns.CHECKED) != 0) {
                mismatch(disk, key, "settings");
                throw new Incompatible("voxel settings changed", Mismatch.SETTINGS);
            }
            if (verified) {
                samples[i] = PredictionSnowCover.legacyTerrainSample(sample);
                stripped = true;
            }
        }
        return stripped;
    }

    private static int count(int value, int max) throws IOException {
        if (value<0 || value>max) throw new IOException("voxel count out of range"); return value;
    }
    static byte[] contentIdentity(Data data, int settings, byte[] identity, byte[] catalog,
                                  PredictionDiskCache disk) {
        try {
            var digest=MessageDigest.getInstance("SHA-256");
            try (var out=new DataOutputStream(new BufferedOutputStream(
                    new java.security.DigestOutputStream(OutputStream.nullOutputStream(),digest),32*1024))) {
                write(out,data,settings,identity,catalog,disk);
            }
            return digest.digest();
        } catch (IOException | java.security.NoSuchAlgorithmException failure) { throw new IllegalStateException(failure); }
    }
    private static int index(int value, int size) throws IOException {
        if (value<0 || value>=size) throw new IOException("voxel palette index out of range"); return value;
    }
    private PredictionVoxelCache() { }
}
