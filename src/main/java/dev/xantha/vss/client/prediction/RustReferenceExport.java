package dev.xantha.vss.client.prediction;

import com.google.gson.JsonParser;
import dev.xantha.vss.common.processing.LodByteCompression;
import dev.xantha.vss.networking.payloads.WorldgenProfileS2CPayload;
import dev.xantha.vss.networking.payloads.WorldgenProfileS2CPayload.DimensionProfile;
import java.io.IOException;
import java.nio.file.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import net.minecraft.client.Minecraft;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.resources.ResourceLocation;

/** User-triggered export of the current world's reproducible inputs and native reference outputs. */
public final class RustReferenceExport {
    private static final AtomicBoolean RUNNING = new AtomicBoolean();
    private RustReferenceExport() { }

    public static CompletableFuture<Path> start() {
        Minecraft minecraft = Minecraft.getInstance();
        var payload = ClientPredictionState.referenceProfile();
        var storage = PredictionCacheStorage.current();
        if (payload == null || storage == null || minecraft.level == null || minecraft.player == null || minecraft.getConnection() == null)
            return CompletableFuture.failedFuture(new IllegalStateException("World generation profile is not ready"));
        var dimension = minecraft.level.dimension().location();
        var selected = payload.dimensions().stream().filter(p -> p.dimension().equals(dimension)).findFirst();
        if (selected.isEmpty()) return CompletableFuture.failedFuture(new IllegalStateException("No profile for current dimension"));
        var profile = selected.get();
        // Session decoding can validate and replace the generator before publishing the sampler.
        // Snapshot only its immutable profile here. The export worker must never borrow a live sampler.
        var manager = ClientPredictionState.acceptanceManager(profile.levelKey());
        var installed = manager == null ? profile : manager.sampler().profile();
        var samplingProfile = installed.dimension().equals(dimension) && installed.seed() == profile.seed()
                && installed.fingerprint() == profile.fingerprint() && installed.generatorRawSize() > 0
                ? installed : profile;
        String areaText = dev.xantha.vss.config.VSSClientConfig.CONFIG.referenceCaptureArea;
        final int[] area;
        if (areaText == null || areaText.isBlank()) area = null;
        else try { area = RustReferenceCapture.area(areaText); }
        catch (IllegalArgumentException invalid) { return CompletableFuture.failedFuture(invalid); }
        if (!RUNNING.compareAndSet(false, true)) return CompletableFuture.failedFuture(new IllegalStateException("A reference capture is already running"));
        var access = minecraft.getConnection().registryAccess();
        int x = minecraft.player.getBlockX() - 2, z = minecraft.player.getBlockZ() - 2;
        var colors = new java.util.HashMap<String, byte[]>();
        try {
            for (String name : java.util.List.of("grass", "foliage")) {
                try (var in = minecraft.getResourceManager().open(ResourceLocation.withDefaultNamespace("textures/colormap/" + name + ".png"))) {
                    colors.put(name + "-colormap.png", in.readAllBytes());
                }
            }
        } catch (Exception failure) { RUNNING.set(false); return CompletableFuture.failedFuture(failure); }
        return CompletableFuture.supplyAsync(() -> {
            try {
                Path root = storage.base().resolveSibling("rust-reference");
                Files.createDirectories(root);
                Path output = Files.createTempDirectory(root, "capture-");
                for (var entry : colors.entrySet()) Files.write(output.resolve(entry.getKey()), entry.getValue(), StandardOpenOption.CREATE_NEW);
                FriendlyByteBuf encoded = new FriendlyByteBuf(io.netty.buffer.Unpooled.buffer());
                try {
                    WorldgenProfileS2CPayload.encode(payload, encoded);
                    byte[] bytes = new byte[encoded.readableBytes()]; encoded.readBytes(bytes);
                    Files.write(output.resolve("worldgen-profile.bin"), bytes, StandardOpenOption.CREATE_NEW);
                } finally { encoded.release(); }
                byte[] registries = LodByteCompression.decompress(payload.registries(), payload.registriesCompression(),
                        payload.registriesRawSize(), WorldgenProfileS2CPayload.MAX_REGISTRIES_RAW_BYTES);
                byte[] generator = generatorBytes(profile);
                byte[] samplingGenerator = samplingProfile == profile ? generator : generatorBytes(samplingProfile);
                var snapshot = JsonParser.parseString(new String(registries, java.nio.charset.StandardCharsets.UTF_8)).getAsJsonObject();
                var decoded = ClientWorldgenRegistries.decodeForWorld(snapshot, access, payload.seed());
                try (var context = ClientWorldgenProfileDecoder.decodeJavaSampler(samplingProfile, samplingGenerator, decoded, access)) {
                    ClientWorldgenBiomeDiagnostics.seeded("capture", decoded);
                    RustReferenceCapture.capture(output, profile, generator, registries, context, x, z, area);
                    ClientWorldgenBiomeDiagnostics.sampler("capture", context, samplingGenerator);
                }
                return output;
            } catch (Exception failure) { throw new CompletionException(failure); }
            finally { RUNNING.set(false); }
        }, task -> {
            Thread thread = new Thread(task, "vss-rust-reference");
            thread.setDaemon(true); thread.setPriority(Thread.MIN_PRIORITY); thread.start();
        });
    }

    private static byte[] generatorBytes(DimensionProfile profile) throws IOException {
        return LodByteCompression.decompress(profile.generatorData(), profile.generatorCompression(),
                profile.generatorRawSize(), WorldgenProfileS2CPayload.MAX_GENERATOR_RAW_BYTES);
    }
}
