package dev.xantha.vss.client.prediction;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.xantha.vss.common.processing.LodByteCompression;
import dev.xantha.vss.config.VSSClientConfig;
import dev.xantha.vss.networking.payloads.WorldgenProfileS2CPayload;
import dev.xantha.vss.networking.payloads.WorldgenProfileS2CPayload.DimensionProfile;
import dev.xantha.vss.testutil.TerrainPredictionFixtures;
import java.io.ByteArrayInputStream;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.zip.GZIPInputStream;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

/** The debug capture area: blank stays off, bounds are end exclusive, every column is written once. */
class RustReferenceCaptureAreaTest {
    @Test void captureSamplesTheInstalledSurfaceAndKeepsTheWireSnapshot(@TempDir Path directory) throws Exception {
        TerrainPredictionFixtures.bootstrap();
        var fixtures = Path.of("tools/rust/vss-native-core/tests/fixtures/worldgen");
        var generator = JsonParser.parseString(Files.readString(fixtures.resolve("overworld.json"))).getAsJsonObject();
        var snapshot = TerrainPredictionFixtures.emptyRegistries();
        for (String field : List.of("noises", "density_functions")) snapshot.add(field, generator.remove(field));
        var plains = JsonParser.parseString(Files.readString(fixtures.resolve("biomes.json")))
                .getAsJsonObject().getAsJsonObject("minecraft:plains");
        plains.add("carvers", new JsonObject());
        plains.add("features", new com.google.gson.JsonArray());
        snapshot.getAsJsonObject("biomes").add("minecraft:plains", plains);
        byte[] registries = snapshot.toString().getBytes(StandardCharsets.UTF_8);
        generator.add("biome_source", JsonParser.parseString("""
                {"type":"minecraft:fixed","biome":"minecraft:plains"}"""));
        var settings = generator.getAsJsonObject("settings");
        settings.add("surface_rule", JsonParser.parseString("""
                {"type":"minecraft:block","result_state":{"Name":"minecraft:grass_block"}}"""));
        var extension = JsonParser.parseString("""
                {"schema":1,"surface_rule":{"type":"minecraft:block","result_state":{"Name":"minecraft:podzol"}}}""");
        generator.add("vss_effective_surface", extension);
        byte[] raw = generator.toString().getBytes(StandardCharsets.UTF_8);
        var wire = new DimensionProfile(Level.OVERWORLD.location(), 42L, -64, 384, "noise", "minecraft:overworld",
                123L, 0, raw.length, raw);
        var payload = new WorldgenProfileS2CPayload(WorldgenProfileS2CPayload.FORMAT_VERSION, 42L, 1L,
                0, registries.length, registries, List.of(wire));

        // The client already validated the extension and published a separate compressed dimension snapshot.
        settings.add("surface_rule", generator.remove("vss_effective_surface").getAsJsonObject().get("surface_rule"));
        generator.addProperty("vss_effective_surface_applied", "effective-surface-v2-biome-zoom");
        var accepted = LodByteCompression.compressForNetwork(generator.toString().getBytes(StandardCharsets.UTF_8), false);
        var live = new DimensionProfile(wire.dimension(), wire.seed(), wire.minY(), wire.height(), wire.generatorType(),
                wire.generatorSettings(), wire.fingerprint(), accepted.method(), accepted.originalLength(), accepted.bytes());
        var manager = mock(PredictionTileManager.class);
        when(manager.sampler()).thenReturn(new ClientTerrainSampler(live.seed(), live));
        var minecraft = mock(Minecraft.class, RETURNS_DEEP_STUBS);
        minecraft.level = mock(ClientLevel.class);
        minecraft.player = mock(LocalPlayer.class);
        when(minecraft.level.dimension()).thenReturn(Level.OVERWORLD);
        when(minecraft.getConnection().registryAccess()).thenReturn(TerrainPredictionFixtures.access().freeze());
        when(minecraft.getResourceManager().open(any())).thenAnswer(call -> new ByteArrayInputStream(new byte[0]));
        String previous = VSSClientConfig.CONFIG.referenceCaptureArea;
        try (var client = mockStatic(Minecraft.class);
             var state = mockStatic(ClientPredictionState.class);
             var storage = mockStatic(PredictionCacheStorage.class)) {
            client.when(Minecraft::getInstance).thenReturn(minecraft);
            state.when(ClientPredictionState::referenceProfile).thenReturn(payload);
            state.when(() -> ClientPredictionState.acceptanceManager(Level.OVERWORLD)).thenReturn(manager);
            storage.when(PredictionCacheStorage::current).thenReturn(new PredictionCacheStorage(directory.resolve("cache"), null));
            VSSClientConfig.CONFIG.referenceCaptureArea = "0,0,1,1";
            Path capture = RustReferenceExport.start().get();
            assertArrayEquals(raw, Files.readAllBytes(capture.resolve("generator.json")));
            try (var rows = new GZIPInputStream(Files.newInputStream(capture.resolve("area-columns.tsv.gz")))) {
                var row = new String(rows.readAllBytes(), StandardCharsets.UTF_8).lines().skip(1).findFirst().orElseThrow().split("\t");
                assertEquals(List.of("minecraft:podzol", "minecraft:podzol"), List.of(row[7], row[16]),
                        "topBlock and previewTopBlock must use the installed surface");
            }
        } finally {
            VSSClientConfig.CONFIG.referenceCaptureArea = previous;
        }
    }

    @Test void areaIsOffWhenBlankAndRejectsMalformedOrOversizedBounds() {
        assertNull(RustReferenceCapture.area(null));
        assertNull(RustReferenceCapture.area(""));
        assertNull(RustReferenceCapture.area("  "));
        assertArrayEquals(new int[]{-22500, 6600, -21970, 7100}, RustReferenceCapture.area("-22500, 6600,-21970 ,7100"));
        assertArrayEquals(new int[]{-1024, 0, 0, 1024}, RustReferenceCapture.area("-1024,0,0,1024"));
        for (String bad : new String[]{"1,2,3", "1,2,3,4,5", "0,0,1,1,", "0,0,1,1,,,", ",0,0,1,1", "a,0,1,1", "5,0,5,10",
                "0,7,10,7", "10,0,0,10", "0,0,1025,10", "0,0,10,1025", "-2147483648,0,2147483647,1", "2147483647,0,-2147483648,1"})
            assertThrows(IllegalArgumentException.class, () -> RustReferenceCapture.area(bad), bad);
    }

    /** x = 0 is submerged: its precipitation is read at the water's top block (y 62), like the sampler's snow flag. */
    @Test void areaColumnsCoverEveryBlockOnceAcrossNegativeCoordinates() throws Exception {
        TerrainPredictionFixtures.bootstrap();
        int snow = BuiltInRegistries.BLOCK.getId(Blocks.SNOW);
        int dirt = BuiltInRegistries.BLOCK.getId(Blocks.DIRT), stone = BuiltInRegistries.BLOCK.getId(Blocks.STONE);
        var sampler = mock(ClientTerrainSampler.class);
        when(sampler.sampleSurface(anyInt(), anyInt())).thenAnswer(call -> {
            int x = call.getArgument(0), z = call.getArgument(1), y = 100 + x + 10 * z;
            boolean water = x == 0;
            return new ClientColumnSample(y, water ? 63 : y, 5, ClientColumnSample.NO_BLOCK, 0, 0, 0, 0, water ? 1 : 0,
                    water ? ClientColumnSample.FLAG_SNOW | ClientColumnSample.FLAG_ICE : 0, 0, dirt, stone, 0, 0, 0, 0);
        });
        when(sampler.samplePreview(anyInt(), anyInt())).thenAnswer(call -> new ClientColumnSample(
                90 + (int) call.getArgument(0) - (int) call.getArgument(1), 63, ClientColumnSample.NO_BLOCK, snow, 0, 0, 0, 0, 0,
                ClientColumnSample.FLAG_APPROXIMATE, 0, 0, 0, 0, 0, 0, 0));
        when(sampler.snowAt(anyInt(), any())).thenAnswer(call -> (int) call.getArgument(0) == 5
                && ((BlockPos) call.getArgument(1)).getY() == 62);
        var out = new StringWriter();
        assertEquals(12, RustReferenceCapture.writeAreaColumns(out, sampler, new int[]{-3, -2, 1, 1}));
        String[] lines = out.toString().split("\n");
        assertEquals(13, lines.length);
        assertEquals("x\tz\tsurfaceY\tfluidY\tfluid\tflags\tbiome\ttopBlock\tunderBlock\tdeepBlock\tsnowAt\tpreviewY"
                + "\tpreviewFluidY\tpreviewFluid\tpreviewFlags\tpreviewBiome\tpreviewTopBlock", lines[0]);
        assertEquals("-3\t-2\t77\t77\t0\t0\tunindexed:5\tunresolved\tminecraft:dirt\tminecraft:stone\t0\t89\t63\t0"
                + "\t8000000\tunindexed:65535\tminecraft:snow", lines[1]);
        assertEquals("0\t0\t100\t63\t1\t3\tunindexed:5\tunresolved\tminecraft:dirt\tminecraft:stone\t1\t90\t63\t0"
                + "\t8000000\tunindexed:65535\tminecraft:snow", lines[12]);
        for (int i = 1; i < lines.length; i++) {
            String[] row = lines[i].split("\t");
            int x = -3 + (i - 1) % 4, z = -2 + (i - 1) / 4;
            assertEquals(17, row.length, lines[i]);
            assertEquals(x + "\t" + z, row[0] + "\t" + row[1], "z-major order at row " + i);
            assertEquals(Integer.toString(100 + x + 10 * z), row[2], lines[i]);
            assertEquals(Integer.toString(90 + x - z), row[11], lines[i]);
            assertEquals(x == 0 ? "1" : "0", row[10], lines[i]);
        }
    }
}
