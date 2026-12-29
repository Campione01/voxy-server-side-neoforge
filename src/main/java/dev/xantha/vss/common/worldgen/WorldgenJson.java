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

    /** bytes(value).length, counted without building the string or its byte array. */
    public static long length(JsonElement value) {
        var counter = new Utf8Counter();
        try (var writer = new JsonWriter(counter)) {
            writer.setSerializeNulls(true);
            write(writer, value);
        } catch (IOException impossible) { throw new UncheckedIOException(impossible); }
        return counter.finish();
    }

    /**
     * UTF-8 length as String.getBytes(UTF_8) gives it: a surrogate pair is four bytes, a lone surrogate becomes one '?'.
     * A pair may arrive split over two writes, so a high surrogate waits for the next char.
     */
    private static final class Utf8Counter extends Writer {
        private long bytes;
        private boolean pendingHigh;

        @Override public void write(int c) { count((char) c); }
        @Override public void write(char[] buffer, int offset, int length) { for (int i = 0; i < length; i++) count(buffer[offset + i]); }
        @Override public void write(String text, int offset, int length) { for (int i = 0; i < length; i++) count(text.charAt(offset + i)); }
        @Override public void flush() { }
        @Override public void close() { }

        private void count(char c) {
            if (pendingHigh) {
                pendingHigh = false;
                if (Character.isLowSurrogate(c)) { bytes += 4; return; }
                bytes += 1;
            }
            if (Character.isHighSurrogate(c)) pendingHigh = true;
            else if (Character.isLowSurrogate(c) || c < 0x80) bytes += 1;
            else if (c < 0x800) bytes += 2;
            else bytes += 3;
        }

        long finish() {
            if (pendingHigh) { pendingHigh = false; bytes += 1; }
            return bytes;
        }
    }

    private static final ThreadLocal<SharedDigests> SHARED = new ThreadLocal<>();

    /**
     * Until it is closed, this thread hashes each tree instance once in {@link #sha256} and once in
     * {@link #cacheSha256}. Open it only around work that leaves those trees unchanged. A nested one joins the outer one.
     */
    public static SharedDigests shareDigests() { return new SharedDigests(SHARED.get()); }

    public static final class SharedDigests implements AutoCloseable {
        private final Map<JsonElement, String> exact, cache;
        private final Map<JsonObject, JsonObject> registryViews;
        private final SharedDigests outer;

        private SharedDigests(SharedDigests outer) {
            this.outer = outer;
            exact = outer == null ? new IdentityHashMap<>() : outer.exact;
            cache = outer == null ? new IdentityHashMap<>() : outer.cache;
            registryViews = outer == null ? new IdentityHashMap<>() : outer.registryViews;
            SHARED.set(this);
        }
        public JsonObject registryView(JsonObject registries) {
            return registryViews.computeIfAbsent(registries, WorldgenRegistryTags::cacheView);
        }
        @Override public void close() {
            if (outer == null) SHARED.remove(); else SHARED.set(outer);
        }
    }

    /** A decoder can reuse the digest already computed for this exact tree during publication. */
    public static String knownCacheSha256(JsonElement value) {
        var shared = SHARED.get();
        return shared == null ? null : shared.cache.get(value);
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
        var root=BiolithCacheIdentity.project(value.getAsJsonObject());
        if (root.has(WorldgenFeatureSteps.FIELD)) {
            var terrain=new JsonObject();
            for (var entry:root.entrySet())
                if (!entry.getKey().equals(WorldgenFeatureSteps.FIELD)) terrain.add(entry.getKey(),entry.getValue());
            root=terrain;
        }
        var runtime=root.get("vss_freeterraforged_runtime");
        if (runtime == null || !runtime.isJsonObject()) return sha256(root);
        var epoch=runtime.getAsJsonObject();
        if (!epoch.has("schema") || epoch.get("schema").getAsInt()!=1) return sha256(root);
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
            var object = value.getAsJsonObject();
            // Large climate snapshots repeat the same small, already sorted objects thousands of times.
            String previous = null;
            for (String key : object.keySet()) {
                if (previous != null && previous.compareTo(key) > 0) {
                    String[] keys = object.keySet().toArray(String[]::new);
                    java.util.Arrays.sort(keys);
                    for (String sorted : keys) { writer.name(sorted); write(writer, object.get(sorted)); }
                    writer.endObject();
                    return;
                }
                previous = key;
            }
            for (var entry : object.entrySet()) {
                writer.name(entry.getKey()); write(writer, entry.getValue());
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
