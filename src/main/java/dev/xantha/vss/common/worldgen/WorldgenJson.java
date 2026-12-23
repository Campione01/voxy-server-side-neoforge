package dev.xantha.vss.common.worldgen;

import com.google.gson.*;
import com.google.gson.stream.JsonWriter;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.IdentityHashMap;
import java.util.Map;

/** Stable object order for persisted worldgen identities; array order is semantic. */
public final class WorldgenJson {
    public static byte[] bytes(JsonElement value) {
        var text = new StringWriter();
        try (var writer = new JsonWriter(text)) {
            writer.setSerializeNulls(true);
            write(writer, value);
        } catch (IOException impossible) { throw new UncheckedIOException(impossible); }
        return text.toString().getBytes(StandardCharsets.UTF_8);
    }

    private static final ThreadLocal<SharedDigests> SHARED = new ThreadLocal<>();

    /**
     * Until it is closed, this thread hashes each tree instance once in {@link #sha256} and once in
     * {@link #cacheSha256}. Open it only around work that leaves those trees unchanged. A nested one joins the outer one.
     */
    public static SharedDigests shareDigests() { return new SharedDigests(SHARED.get()); }

    public static final class SharedDigests implements AutoCloseable {
        private final Map<JsonElement, String> exact, cache;
        private final SharedDigests outer;

        private SharedDigests(SharedDigests outer) {
            this.outer = outer;
            exact = outer == null ? new IdentityHashMap<>() : outer.exact;
            cache = outer == null ? new IdentityHashMap<>() : outer.cache;
            SHARED.set(this);
        }
        @Override public void close() {
            if (outer == null) SHARED.remove(); else SHARED.set(outer);
        }
    }

    /** Hash the same canonical bytes without retaining another full snapshot string. */
    public static String sha256(JsonElement value) {
        var shared = SHARED.get();
        String known = shared == null ? null : shared.exact.get(value);
        if (known != null) return known;
        String digest = digest(value);
        if (shared != null) shared.exact.put(value, digest);
        return digest;
    }

    private static String digest(JsonElement value) {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            try (var writer = new JsonWriter(new BufferedWriter(new OutputStreamWriter(
                    new DigestOutputStream(OutputStream.nullOutputStream(), digest), StandardCharsets.UTF_8)))) {
                writer.setSerializeNulls(true);
                write(writer, value);
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (IOException impossible) {
            throw new UncheckedIOException(impossible);
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    /**
     * Runtime reconstruction retains paths/epochs; persistent cache identity compares their content.
     * The server's feature order can change every time it starts and never touches terrain, so it does not count here:
     * the cached records that contain plants carry its identity themselves.
     */
    public static String cacheSha256(JsonElement value) {
        var shared = SHARED.get();
        String known = shared == null ? null : shared.cache.get(value);
        if (known != null) return known;
        String digest = cacheDigest(value);
        if (shared != null) shared.cache.put(value, digest);
        return digest;
    }

    private static String cacheDigest(JsonElement value) {
        if (value == null || !value.isJsonObject()) return sha256(value == null ? JsonNull.INSTANCE : value);
        var root=value.getAsJsonObject();
        if (root.has(WorldgenFeatureSteps.FIELD)) {
            var terrain=new JsonObject();
            for (var entry:root.entrySet())
                if (!entry.getKey().equals(WorldgenFeatureSteps.FIELD)) terrain.add(entry.getKey(),entry.getValue());
            value=root=terrain;
        }
        var runtime=root.get("vss_freeterraforged_runtime");
        if (runtime == null || !runtime.isJsonObject()) return sha256(value);
        var epoch=runtime.getAsJsonObject();
        if (!epoch.has("schema") || epoch.get("schema").getAsInt()!=1) return sha256(value);
        var stable=root.deepCopy();
        epoch=stable.getAsJsonObject("vss_freeterraforged_runtime");
        if (epoch.has("tag_fingerprint")) epoch.remove("tag_sequence");
        var replacement=epoch.get("biome_replacement");
        if (replacement != null && replacement.isJsonObject()) {
            var config=replacement.getAsJsonObject();
            if (config.has("fingerprint") && config.has("content")) {
                config.remove("path");config.remove("revision");
            }
        }
        // FTF resource_fingerprint includes upstream revision/pack provenance. Preserve it:
        // the current snapshot cannot independently prove that all external resources match.
        return sha256(stable);
    }

    private static void write(JsonWriter writer, JsonElement value) throws IOException {
        if (value.isJsonObject()) {
            writer.beginObject();
            for (String key : value.getAsJsonObject().keySet().stream().sorted().toList()) {
                writer.name(key);write(writer,value.getAsJsonObject().get(key));
            }
            writer.endObject();
        } else if (value.isJsonArray()) {
            writer.beginArray();for(var child:value.getAsJsonArray())write(writer,child);writer.endArray();
        } else if (value.isJsonNull()) writer.nullValue();
        else {
            var primitive=value.getAsJsonPrimitive();
            if(primitive.isBoolean())writer.value(primitive.getAsBoolean());
            else if(primitive.isNumber())writer.value(primitive.getAsNumber());
            else writer.value(primitive.getAsString());
        }
    }
    private WorldgenJson() { }
}
