package dev.xantha.vss.client.prediction;

import com.google.gson.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.zip.GZIPOutputStream;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.*;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.*;
import dev.xantha.vss.networking.payloads.WorldgenProfileS2CPayload.DimensionProfile;

/** Explicit, bounded reference export; never called by ordinary prediction builds. */
public final class RustReferenceCapture {
    private static final Gson JSON = new GsonBuilder().disableHtmlEscaping().create();
    public static final int MAX_AREA_SIDE = 1024;
    static final String AREA_COLUMNS_HEADER = "x\tz\tsurfaceY\tfluidY\tfluid\tflags\tbiome\ttopBlock\tunderBlock\tdeepBlock"
            + "\tsnowAt\tpreviewY\tpreviewFluidY\tpreviewFluid\tpreviewFlags\tpreviewBiome\tpreviewTopBlock";
    private RustReferenceCapture() { }

    public static void capture(Path directory, DimensionProfile profile, byte[] generator, byte[] registries,
                               ClientTerrainSampler context, int originX, int originZ) throws Exception {
        capture(directory, profile, generator, registries, context, originX, originZ, null);
    }

    /** {@code area} is {x0,z0,x1,z1} from {@link #area(String)}, or null for the fixed 4x4 grids only. */
    public static void capture(Path directory, DimensionProfile profile, byte[] generator, byte[] registries,
                               ClientTerrainSampler context, int originX, int originZ, int[] area) throws Exception {
        try (var request = context.terrainRequest()) {
            captureInRequest(directory, profile, generator, registries, context, originX, originZ, area);
        }
    }

    /** Parses the debug area "x0,z0,x1,z1" (end exclusive); blank means off. */
    public static int[] area(String value) {
        if (value == null || value.isBlank()) return null;
        String[] parts = value.split(",", -1);
        if (parts.length != 4) throw new IllegalArgumentException("referenceCaptureArea must be x0,z0,x1,z1: " + value);
        int[] area = new int[4];
        for (int i = 0; i < 4; i++) area[i] = Integer.parseInt(parts[i].strip());
        long width = (long) area[2] - area[0], length = (long) area[3] - area[1];
        if (width < 1 || length < 1 || width > MAX_AREA_SIDE || length > MAX_AREA_SIDE)
            throw new IllegalArgumentException("referenceCaptureArea sides must be 1-" + MAX_AREA_SIDE + " blocks: " + value);
        return area;
    }

    private static void captureInRequest(Path directory, DimensionProfile profile, byte[] generator, byte[] registries,
                                         ClientTerrainSampler context, int originX, int originZ, int[] area) throws Exception {
        Files.createDirectories(directory);
        for (String color : List.of("grass", "foliage")) {
            Path target = directory.resolve(color + "-colormap.png");
            if (!Files.exists(target)) try (InputStream in = RustReferenceCapture.class.getResourceAsStream(
                    "/assets/minecraft/textures/colormap/" + color + ".png")) {
                write(target, Objects.requireNonNull(in).readAllBytes());
            }
        }
        write(directory.resolve("generator.json"), generator);
        write(directory.resolve("registries.json"), registries);
        // The native backend builds its block table from this exact document,
        // so a reference capture is only replayable if it ships the same one.
        // Without it the exported generator.json cannot be loaded by World::new
        // and no point-by-point comparison is possible.
        write(directory.resolve("block-definitions.json"),
                RustWorldgenDocument.blockDefinitions().toString().getBytes(StandardCharsets.UTF_8));
        JsonObject manifest = new JsonObject();
        manifest.addProperty("format", "vss-rust-reference-2");
        manifest.addProperty("minecraft", "1.21.1");
        manifest.addProperty("vssVersion", "0.3.1-neoforge-1.21.1");
        manifest.addProperty("seed", Long.toString(profile.seed()));
        manifest.addProperty("dimension", profile.dimension().toString());
        manifest.addProperty("fingerprint", Long.toString(profile.fingerprint()));
        manifest.addProperty("minY", profile.minY());
        manifest.addProperty("height", profile.height());
        manifest.addProperty("seaLevel", context.seaLevel());
        manifest.addProperty("source", "minecraft-java");
        manifest.addProperty("originX", originX);
        manifest.addProperty("originZ", originZ);
        manifest.addProperty("vegetationReference", "Minecraft placed features on VSS bounded predicted ground; not full generated chunks");
        manifest.addProperty("densityReference", "Minecraft router point evaluation; base-column runs separately include generator interpolation/aquifer");
        {
            JsonArray grids = new JsonArray();
            try (Writer columns = writer(directory.resolve("columns.jsonl.gz"));
                 Writer density = writer(directory.resolve("density.jsonl.gz"));
                 Writer noise = writer(directory.resolve("noise.jsonl.gz"));
                 Writer base = writer(directory.resolve("base-columns.jsonl.gz"))) {
                for (int spacing : new int[]{1, 16, 256, 4096}) {
                    checkCancelled();
                    int axis = 4;
                    JsonObject grid = new JsonObject();
                    grid.addProperty("axis", axis); grid.addProperty("spacing", spacing);
                    grids.add(grid);
                    ClientColumnSample[] resolved = new ClientColumnSample[axis * axis];
                    for (int i = 0; i < resolved.length; i++) {
                        checkCancelled();
                        resolved[i] = context.sampleSurface(originX + i % axis * spacing, originZ + i / axis * spacing);
                    }
                    for (int i = 0; i < resolved.length; i++) {
                        int x = originX + i % axis * spacing, z = originZ + i / axis * spacing;
                        ClientColumnSample sample = resolved[i];
                        JsonObject entry = point(x, sample.surfaceY(), z);
                        entry.addProperty("spacing", spacing); entry.addProperty("record", i);
                        entry.add("resolved", JSON.toJsonTree(sample));
                        entry.addProperty("topBlock", block(sample.topBlockIndex()));
                        entry.addProperty("underBlock", block(sample.underBlockIndex()));
                        entry.addProperty("deepBlock", block(sample.deepBlockIndex()));
                        var biome = context.noiseBiome(x >> 2, (sample.surfaceY() - 1) >> 2, z >> 2);
                        entry.addProperty("biome", biome.unwrapKey().map(k -> k.location().toString()).orElse("inline"));
                        entry.addProperty("grassRgb", biome.value().getGrassColor(x, z));
                        entry.addProperty("foliageRgb", biome.value().getFoliageColor());
                        entry.addProperty("waterRgb", biome.value().getWaterColor());
                        entry.addProperty("vssSurfaceRgb", context.surfaceColor(x, sample.surfaceY(), z));
                        entry.addProperty("vssFoliageRgb", context.foliageColor(x, sample.surfaceY(), z));
                        var heights = LevelHeightAccessor.create(profile.minY(), profile.height());
                        entry.addProperty("vanillaOceanFloorWg", context.generatorContext().getBaseHeight(x, z,
                                Heightmap.Types.OCEAN_FLOOR_WG, heights, context.randomStateContext()));
                        line(columns, entry);
                        if (i < 4) {
                            sampleDensity(density, noise, context, registries, x, z);
                            var column = context.generatorContext().getBaseColumn(x, z, heights, context.randomStateContext());
                            JsonObject baseEntry = point(x, 0, z);
                            JsonArray runs = new JsonArray();
                            int start = profile.minY(), end = start + profile.height();
                            while (start < end) {
                                var state = column.getBlock(start);
                                int next = start + 1;
                                while (next < end && column.getBlock(next).equals(state)) next++;
                                JsonArray run = new JsonArray(); run.add(start); run.add(next); run.add(state(state)); runs.add(run);
                                start = next;
                            }
                            baseEntry.add("runs", runs); line(base, baseEntry);
                        }
                    }
                }
            }
            manifest.add("grids", grids);
            JsonArray order = new JsonArray();
            Map<net.minecraft.world.level.levelgen.placement.PlacedFeature, String> featureNames = new IdentityHashMap<>();
            var generatorContext = context.generatorContext();
            var biomes = List.copyOf(generatorContext.getBiomeSource().possibleBiomes());
            for (var biome : biomes) for (var step : generatorContext.getBiomeGenerationSettings(biome).features())
                for (var feature : step) featureNames.put(feature.value(), feature.unwrapKey().map(k -> k.location().toString()).orElse("inline"));
            var steps = net.minecraft.world.level.biome.FeatureSorter.buildFeaturesPerStep(biomes,
                    b -> generatorContext.getBiomeGenerationSettings(b).features(), true);
            int decorationStep = GenerationStep.Decoration.VEGETAL_DECORATION.ordinal();
            if (steps.size() > decorationStep) for (var feature : steps.get(decorationStep).features()) order.add(featureNames.getOrDefault(feature, "inline"));
            write(directory.resolve("vegetation-feature-order.json"), JSON.toJson(order).getBytes(StandardCharsets.UTF_8));
            try (Writer features = writer(directory.resolve("vegetation.jsonl.gz"))) {
                var vegetation = new PredictionVegetation(context);
                for (int dz = 0; dz < 2; dz++) for (int dx = 0; dx < 2; dx++) {
                    checkCancelled();
                    int cx = Math.floorDiv(originX, 16) + dx, cz = Math.floorDiv(originZ, 16) + dz;
                    JsonObject entry = new JsonObject(); entry.addProperty("chunkX", cx); entry.addProperty("chunkZ", cz);
                    entry.add("blocks", blocks(vegetation.chunk(cx, cz))); line(features, entry);
                }
                manifest.addProperty("vegetationDiagnostics", vegetation.diagnostics());
            }
            exportPaletteAndTags(directory);
            try (Writer rng = writer(directory.resolve("random.jsonl.gz"))) {
                for (int index : new int[]{0, 1, 31, 127}) {
                    var random = new WorldgenRandom(new XoroshiroRandomSource(0));
                    long decoration = random.setDecorationSeed(profile.seed(), originX & ~15, originZ & ~15);
                    random.setFeatureSeed(decoration, index, GenerationStep.Decoration.VEGETAL_DECORATION.ordinal());
                    JsonObject entry = new JsonObject(); entry.addProperty("featureIndex", index);
                    entry.addProperty("decorationSeed", Long.toString(decoration));
                    JsonArray values = new JsonArray();
                    for (int i = 0; i < 32; i++) values.add(Long.toString(random.nextLong()));
                    entry.add("nextLongSequence", values); line(rng, entry);
                }
            }
            if (area != null) captureArea(directory, context, area, manifest);
            JsonObject hashes = new JsonObject();
            try (var files = Files.list(directory)) {
                for (Path file : files.filter(Files::isRegularFile).sorted().toList())
                    hashes.addProperty(file.getFileName().toString(), hash(Files.readAllBytes(file)));
            }
            manifest.add("sha256", hashes);
            manifest.addProperty("complete", true);
            write(directory.resolve("manifest.json"), JSON.toJson(manifest).getBytes(StandardCharsets.UTF_8));
        }
    }

    /**
     * Every column of the debug area through this capture's own sampler, and the stamp of every chunk
     * touching it. Live tiles over visited ground may use captured terrain instead of these samples.
     */
    private static void captureArea(Path directory, ClientTerrainSampler context, int[] area, JsonObject manifest) throws Exception {
        long started = System.nanoTime();
        JsonArray bounds = new JsonArray();
        for (int value : area) bounds.add(value);
        manifest.add("area", bounds);
        manifest.addProperty("areaFormat", "vss-area-1");
        manifest.addProperty("areaConventions", "bounds x0,z0,x1,z1 end exclusive; rows z-major; flags unsigned hex"
                + " (snow 0x1, ice 0x2, approximate 0x8000000, surfaceOnly 0x10000000, noSurface 0x20000000);"
                + " fluid 0 none, 1 water, 2 lava; fluidY equals surfaceY when dry, else sea level; biome sampled at surfaceY-1;"
                + " snowAt is the biome precipitation at the sampler's snow-check height, not the snow flag;"
                + " unindexed:N is a sampler-local index; vegetation rows are whole chunk stamps sorted x,z,y,"
                + " not clipped to the area; a failure row means unknown, not empty");
        manifest.addProperty("areaUsesCapturedTerrain", false);
        manifest.addProperty("areaWeatherVerified", false);
        try (Writer columns = writer(directory.resolve("area-columns.tsv.gz"))) {
            manifest.addProperty("areaColumns", writeAreaColumns(columns, context, area));
        }
        manifest.addProperty("areaColumnsMillis", (System.nanoTime() - started) / 1_000_000L);
        long stamped = System.nanoTime(), blocks = 0;
        int chunks = 0, failures = 0;
        var vegetation = new PredictionVegetation(context);
        try (Writer features = writer(directory.resolve("area-vegetation.jsonl.gz"))) {
            for (int cz = Math.floorDiv(area[1], 16); cz <= Math.floorDiv(area[3] - 1, 16); cz++)
                for (int cx = Math.floorDiv(area[0], 16); cx <= Math.floorDiv(area[2] - 1, 16); cx++) {
                    checkCancelled();
                    JsonObject entry = new JsonObject(); entry.addProperty("chunkX", cx); entry.addProperty("chunkZ", cz);
                    Map<BlockPos, BlockState> placed = null;
                    try {
                        placed = vegetation.chunk(cx, cz);
                    } catch (RuntimeException failure) {
                        if (cancelled(failure)) throw failure;
                        // One unsupported feature must not hide the rest of the area; the row records it.
                        entry.addProperty("failure", failure.toString());
                        failures++;
                    }
                    if (placed != null) {
                        entry.add("blocks", blocks(placed));
                        blocks += placed.size();
                    }
                    line(features, entry);
                    chunks++;
                }
        }
        manifest.addProperty("areaChunks", chunks);
        manifest.addProperty("areaChunkFailures", failures);
        manifest.addProperty("areaVegetationBlocks", blocks);
        manifest.addProperty("areaVegetationMillis", (System.nanoTime() - stamped) / 1_000_000L);
        manifest.addProperty("areaVegetationDiagnostics", vegetation.diagnostics());
        manifest.addProperty("areaSampleSource", "capture sampler; not the live captured-terrain or weather-verified path");
        manifest.addProperty("areaMillis", (System.nanoTime() - started) / 1_000_000L);
    }

    private static boolean cancelled(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause())
            if (cause instanceof java.util.concurrent.CancellationException || cause instanceof InterruptedException) return true;
        return Thread.currentThread().isInterrupted();
    }

    /** One row per block column, z-major from (x0,z0); returns the row count. */
    static long writeAreaColumns(Writer out, ClientTerrainSampler context, int[] area) throws IOException {
        var names = new HashMap<Integer, String>();
        out.write(AREA_COLUMNS_HEADER);
        out.write('\n');
        long rows = 0;
        var row = new StringBuilder(160);
        for (int z = area[1]; z < area[3]; z++) {
            checkCancelled();
            for (int x = area[0]; x < area[2]; x++) {
                ClientColumnSample sample = context.sampleSurface(x, z), preview = context.samplePreview(x, z);
                // Same height as the sampler's snow check: the water's top block when submerged.
                int snowY = sample.fluid() == 1 ? sample.fluidY() - 1 : sample.surfaceY();
                boolean snowAt = context.snowAt(sample.biomeIndex(), new BlockPos(x, snowY, z));
                row.setLength(0);
                row.append(x).append('\t').append(z).append('\t').append(sample.surfaceY()).append('\t')
                        .append(sample.fluidY()).append('\t').append(sample.fluid()).append('\t')
                        .append(Integer.toHexString(sample.flags())).append('\t').append(biomeName(context, names, sample.biomeIndex()))
                        .append('\t').append(block(sample.topBlockIndex())).append('\t').append(block(sample.underBlockIndex()))
                        .append('\t').append(block(sample.deepBlockIndex())).append('\t').append(snowAt ? 1 : 0).append('\t')
                        .append(preview.surfaceY()).append('\t').append(preview.fluidY()).append('\t').append(preview.fluid())
                        .append('\t').append(Integer.toHexString(preview.flags())).append('\t')
                        .append(biomeName(context, names, preview.biomeIndex())).append('\t')
                        .append(block(preview.topBlockIndex())).append('\n');
                out.append(row);
                rows++;
            }
        }
        return rows;
    }

    private static String biomeName(ClientTerrainSampler context, Map<Integer, String> names, int index) {
        String name = names.get(index);
        if (name == null) {
            var holder = index == ClientColumnSample.NO_BLOCK ? null : context.cacheBiomeHolder(index);
            var key = holder == null ? null : holder.unwrapKey().orElse(null);
            name = holder == null ? "unindexed:" + index : key == null ? "inline" : key.location().toString();
            names.put(index, name);
        }
        return name;
    }

    private static void sampleDensity(Writer density, Writer noises, ClientTerrainSampler context,
                                      byte[] registryBytes, int x, int z) throws Exception {
        var random = context.randomStateContext();
        var router = random.router();
        var registry = JsonParser.parseString(new String(registryBytes, StandardCharsets.UTF_8)).getAsJsonObject();
        for (int y = context.profile().minY(); y < context.profile().minY() + context.profile().height(); y += 32) {
            checkCancelled();
            var at = new DensityFunction.SinglePointContext(x, y, z);
            JsonObject entry = point(x, y, z);
            for (var component : NoiseRouter.class.getRecordComponents()) {
                DensityFunction function = (DensityFunction) component.getAccessor().invoke(router);
                entry.addProperty(component.getName(), Double.toHexString(function.compute(at)));
            }
            line(density, entry);
            if (y == context.profile().minY() || y == context.profile().minY() + 64) {
                JsonObject values = point(x, y, z);
                for (String name : registry.getAsJsonObject("noises").keySet()) {
                    var key = ResourceKey.create(Registries.NOISE, ResourceLocation.parse(name));
                    values.addProperty(name, Double.toHexString(random.getOrCreateNoise(key).getValue(x, y, z)));
                }
                line(noises, values);
            }
        }
    }

    private static void exportPaletteAndTags(Path dir) throws Exception {
        try (Writer palette = writer(dir.resolve("block-states.jsonl.gz"))) {
            for (Block block : BuiltInRegistries.BLOCK) for (BlockState state : block.getStateDefinition().getPossibleStates()) {
                JsonObject row = new JsonObject(); row.addProperty("runtimeId", Block.getId(state));
                row.addProperty("state", state(state)); line(palette, row);
            }
        }
        JsonObject tags = new JsonObject();
        BuiltInRegistries.BLOCK.getTags().forEach(pair -> {
            JsonArray values = new JsonArray();
            pair.getSecond().stream().map(h -> BuiltInRegistries.BLOCK.getKey(h.value()).toString()).sorted().forEach(values::add);
            tags.add(pair.getFirst().location().toString(), values);
        });
        write(dir.resolve("block-tags.json"), JSON.toJson(tags).getBytes(StandardCharsets.UTF_8));
    }

    static JsonArray blocks(Map<BlockPos, BlockState> blocks) {
        JsonArray values = new JsonArray();
        blocks.entrySet().stream().sorted(Comparator.comparingInt((Map.Entry<BlockPos, BlockState> e) -> e.getKey().getX())
                .thenComparingInt(e -> e.getKey().getZ()).thenComparingInt(e -> e.getKey().getY())).forEach(e -> {
                    JsonArray row = new JsonArray(); row.add(e.getKey().getX()); row.add(e.getKey().getY());
                    row.add(e.getKey().getZ()); row.add(state(e.getValue())); values.add(row);
                });
        return values;
    }
    static String state(BlockState value) { return net.minecraft.nbt.NbtUtils.writeBlockState(value).toString(); }
    private static String block(int id) { return id == ClientColumnSample.NO_BLOCK ? "unresolved" : BuiltInRegistries.BLOCK.getKey(BuiltInRegistries.BLOCK.byId(id)).toString(); }
    private static JsonObject point(int x, int y, int z) { JsonObject p = new JsonObject(); p.addProperty("x", x); p.addProperty("y", y); p.addProperty("z", z); return p; }
    static Writer writer(Path path) throws IOException { return new BufferedWriter(new OutputStreamWriter(new GZIPOutputStream(Files.newOutputStream(path, StandardOpenOption.CREATE_NEW)), StandardCharsets.UTF_8)); }
    static void line(Writer out, JsonElement value) throws IOException { out.write(JSON.toJson(value)); out.write('\n'); }
    private static void write(Path file, byte[] data) throws IOException { Files.write(file, data, StandardOpenOption.CREATE_NEW); }
    private static String hash(byte[] data) throws Exception { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data)); }
    private static void checkCancelled() { if (Thread.currentThread().isInterrupted()) throw new java.util.concurrent.CancellationException(); }
}
