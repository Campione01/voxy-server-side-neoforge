package dev.xantha.vss.client.prediction;

import com.google.gson.JsonParser;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;

/** Retires superseded prediction backends in the current local dimension and seed. */
final class PredictionBackendRetirement {
    private static final Pattern BACKEND = Pattern.compile("backend-[0-9a-f]{64}");
    private static final String RETIRED = ".retired-";
    private static final String MARKER = "world.json";

    private PredictionBackendRetirement() {}

    private record World(long seed, String dimension, long fingerprint, int minY, int height) {}

    static void sweep(Path active, BooleanSupplier current) throws IOException {
        if (!current.getAsBoolean() || !BACKEND.matcher(active.getFileName().toString()).matches()) return;
        World world = readWorld(active);
        if (world == null) return;
        // Take the listing before any moves so this open only reclaims previously retired directories.
        List<Path> siblings;
        try (var paths = Files.list(active.getParent())) {
            siblings = paths.toList();
        }
        IOException firstFailure = null;
        for (Path path : siblings) {
            if (!current.getAsBoolean()) return;
            if (active.equals(path)) continue;
            String name = path.getFileName().toString();
            boolean retired = name.startsWith(RETIRED);
            if (!BACKEND.matcher(retired ? name.substring(RETIRED.length()) : name).matches()) continue;
            try {
                if (!world.equals(readWorld(path))) continue;
                if (retired) {
                    reclaim(path, path.resolve(MARKER), current);
                } else {
                    Path target = path.resolveSibling(RETIRED + name);
                    PredictionCacheStorage.moveUnusedBackend(path, target, current);
                }
            } catch (IOException failure) {
                if (firstFailure == null) firstFailure = failure;
            }
        }
        if (firstFailure != null) throw firstFailure;
    }

    private static World readWorld(Path backend) throws IOException {
        Path marker = backend.resolve(MARKER);
        if (!Files.isDirectory(backend, LinkOption.NOFOLLOW_LINKS) || !backend.toRealPath().equals(backend)
                || !Files.isRegularFile(marker, LinkOption.NOFOLLOW_LINKS) || !marker.toRealPath().equals(marker)
                || Files.size(marker) > 1024 * 1024)
            return null;
        try (var input = Files.newBufferedReader(marker)) {
            var json = JsonParser.parseReader(input).getAsJsonObject();
            if (json.get("version").getAsInt() != 1) return null;
            return new World(json.get("seed").getAsLong(), json.get("dimension").getAsString(),
                    json.get("fingerprint").getAsLong(), json.get("min_y").getAsInt(), json.get("height").getAsInt());
        } catch (NoSuchFileException | RuntimeException unavailable) {
            return null;
        }
    }

    private static void reclaim(Path path, Path marker, BooleanSupplier current) throws IOException {
        if (!current.getAsBoolean()) return;
        var attrs = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!path.toRealPath().equals(path) || attrs.isSymbolicLink() || attrs.isOther())
            throw new IOException("Unsupported retired prediction cache member: " + path);
        if (attrs.isDirectory()) {
            try (var children = Files.newDirectoryStream(path)) {
                for (Path child : children) {
                    if (!current.getAsBoolean()) return;
                    if (!child.equals(marker)) reclaim(child, marker, current);
                }
            }
            // Keep the owning marker until all cache records are gone, so an interrupted pass can resume.
            if (current.getAsBoolean() && marker.getParent().equals(path)) Files.deleteIfExists(marker);
        }
        if (current.getAsBoolean()) Files.delete(path);
    }
}
