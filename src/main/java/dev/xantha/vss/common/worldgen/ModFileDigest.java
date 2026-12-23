package dev.xantha.vss.common.worldgen;

import dev.xantha.vss.common.VSSLogger;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import net.neoforged.neoforgespi.language.IModInfo;

/** Tells apart two builds of a mod that carry the same version number. */
public final class ModFileDigest {
    /** Each file is read once: the classes a running game loaded do not change with it. Empty for an unreadable file. */
    private static final Map<Path, Optional<String>> KNOWN = new ConcurrentHashMap<>();

    private ModFileDigest() { }

    /**
     * Either side, any thread. The SHA-256 of the file this mod was loaded from, in lower case hex. Null, with one warning, if
     * the mod has no file that can be read, as in a development run that loads folders of classes.
     */
    public static String sha256(IModInfo mod) {
        Path path = mod.getOwningFile().getFile().getFilePath();
        return KNOWN.computeIfAbsent(path, file -> read(mod, file)).orElse(null);
    }

    private static Optional<String> read(IModInfo mod, Path file) {
        var digest = StructureTemplateDigest.digest();
        try (var input = Files.newInputStream(file)) {
            byte[] buffer = new byte[64 * 1024];
            for (int count; (count = input.read(buffer)) != -1; ) digest.update(buffer, 0, count);
        } catch (IOException | RuntimeException failure) {
            VSSLogger.warn("VSS knows " + mod.getModId() + " only by its version " + mod.getVersion() + ", because " + file
                    + " cannot be read (" + failure + "). Another build with this version keeps the old prediction cache.");
            return Optional.empty();
        }
        return Optional.of(HexFormat.of().formatHex(digest.digest()));
    }
}
