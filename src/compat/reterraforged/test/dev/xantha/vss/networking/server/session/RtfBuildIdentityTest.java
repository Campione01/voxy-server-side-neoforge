package dev.xantha.vss.networking.server.session;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.serialization.Codec;
import com.mojang.serialization.Lifecycle;
import dev.xantha.vss.common.processing.LodByteCompression;
import dev.xantha.vss.common.worldgen.DensityFunctionReferences;
import dev.xantha.vss.common.worldgen.WorldgenJson;
import dev.xantha.vss.common.worldgen.WorldgenRegistryDependencies;
import dev.xantha.vss.testutil.TerrainPredictionFixtures;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import net.minecraft.core.MappedRegistry;
import net.minecraft.core.RegistrationInfo;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.resources.RegistryDataLoader;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.ModList;
import net.neoforged.neoforgespi.language.IModInfo;
import org.apache.maven.artifact.versioning.DefaultArtifactVersion;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The far view kept on disk belongs to the ReTerraForged file that drew it, not only to its version number. */
class RtfBuildIdentityTest {
    private static final String RTF = "reterraforged", VERSION = "0.0.9";

    @TempDir Path mods;

    @BeforeAll static void bootstrap() { TerrainPredictionFixtures.bootstrap(); }

    private Path file(String name, int... content) throws Exception {
        byte[] bytes = new byte[content.length];
        for (int i = 0; i < bytes.length; i++) bytes[i] = (byte) content[i];
        return Files.write(mods.resolve(name), bytes);
    }

    /** The generator root of an Overworld from a server that loaded ReTerraForged from this file. */
    private static JsonObject root(Path file) throws Exception {
        var registries = new ArrayList<Registry<?>>();
        TerrainPredictionFixtures.access().registries().forEach(entry -> registries.add(entry.value()));
        var codecs = new ArrayList<RegistryDataLoader.RegistryData<?>>();
        for (String path : List.of("worldgen/preset", "worldgen/noise")) {
            var key = ResourceKey.<String>createRegistryKey(ResourceLocation.fromNamespaceAndPath(RTF, path));
            var registry = new MappedRegistry<String>(key, Lifecycle.stable());
            registry.register(ResourceKey.create(key, ResourceLocation.fromNamespaceAndPath(RTF, "preset")), path, RegistrationInfo.BUILT_IN);
            registries.add(registry.freeze());
            codecs.add(new RegistryDataLoader.RegistryData<>(key, Codec.STRING, false));
        }
        var access = new RegistryAccess.ImmutableRegistryAccess(registries);

        var info = mock(IModInfo.class, RETURNS_DEEP_STUBS);
        when(info.getVersion()).thenReturn(new DefaultArtifactVersion(VERSION));
        when(info.getOwningFile().getFile().getFilePath()).thenReturn(file);
        var container = mock(ModContainer.class);
        when(container.getModInfo()).thenReturn(info);
        var loaded = mock(ModList.class);
        when(loaded.isLoaded(RTF)).thenReturn(true);
        doReturn(Optional.of(container)).when(loaded).getModContainerById(RTF);
        try (var list = mockStatic(ModList.class)) {
            list.when(ModList::get).thenReturn(loaded);
            var noise = new TerrainGeneratorSnapshotTest.NoiseAlias();
            var encoded = WorldgenCodecSnapshot.encodeGenerator(new NoiseBasedChunkGenerator(noise.getBiomeSource(), noise.generatorSettings()),
                    access, new DensityFunctionReferences(), new WorldgenRegistryDependencies(access, codecs));
            var root = JsonParser.parseString(new String(LodByteCompression.decompress(encoded.bytes(), encoded.compression(),
                    encoded.rawSize(), 8 * 1024 * 1024), StandardCharsets.UTF_8)).getAsJsonObject();
            assertEquals(VERSION, root.get("vss_freeterraforged_release").getAsString());
            assertFalse(root.has("vss_unsupported_reason"));
            return root;
        }
    }

    @Test void anotherBuildOfTheSameVersionDoesNotReadTheOldFarView() throws Exception {
        String identity = WorldgenJson.cacheSha256(root(file("reterraforged-0.0.9.jar", 1, 2, 3)));
        assertNotEquals(identity, WorldgenJson.cacheSha256(root(file("reterraforged-0.0.9-next.jar", 1, 2, 4))));
        assertEquals(identity, WorldgenJson.cacheSha256(root(file("renamed.jar", 1, 2, 3))), "the same build under another name");
    }

    /** A development run loads folders of classes. They have no hash, and the world is predicted all the same. */
    @Test void aModWithoutAFileOfItsOwnIsKnownByItsVersion() throws Exception {
        String version = WorldgenJson.cacheSha256(root(mods));
        assertEquals(version, WorldgenJson.cacheSha256(root(Files.createDirectory(mods.resolve("classes")))));
        assertNotEquals(version, WorldgenJson.cacheSha256(root(file("reterraforged-0.0.9.jar", 1, 2, 3))));
    }
}
