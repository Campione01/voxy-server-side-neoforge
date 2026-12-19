package dev.xantha.vss.client.prediction;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.xantha.vss.config.VSSClientConfig;
import dev.xantha.vss.networking.payloads.WorldgenProfileS2CPayload.DimensionProfile;
import java.util.List;
import java.util.Optional;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.Biome;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class ClientWorldgenBiomeDiagnosticsTest {
    private VSSClientConfig saved;

    @BeforeAll static void bootstrap() { ClientTerrainSamplerTest.bootstrapMinecraft(); }
    @BeforeEach void defaults() {
        saved = VSSClientConfig.CONFIG;
        VSSClientConfig.CONFIG = new VSSClientConfig();
    }
    @AfterEach void restore() { VSSClientConfig.CONFIG = saved; }

    @Test
    void pointsAreBlockTriplesAndBlankIsOff() {
        assertEquals("", VSSClientConfig.CONFIG.biomeDiagnosticPoints);
        assertFalse(ClientWorldgenBiomeDiagnostics.enabled());
        assertNull(ClientWorldgenBiomeDiagnostics.points(" "));
        assertArrayEquals(new int[][]{{-22000, 120, 6700}, {4, -64, -5}},
                ClientWorldgenBiomeDiagnostics.points(" -22000,120, 6700 ; 4 ,-64,-5;"));
        for (String bad : List.of("1,2", "1,2,3,4", "a,2,3", ";", "1,,3"))
            assertThrows(IllegalArgumentException.class, () -> ClientWorldgenBiomeDiagnostics.points(bad), bad);
        String many = "0,0,0;".repeat(ClientWorldgenBiomeDiagnostics.MAX_POINTS);
        assertEquals(ClientWorldgenBiomeDiagnostics.MAX_POINTS, ClientWorldgenBiomeDiagnostics.points(many).length);
        assertThrows(IllegalArgumentException.class, () -> ClientWorldgenBiomeDiagnostics.points(many + "1,1,1"));
    }

    @Test
    void defaultConfigNeverTouchesTheSampler() {
        var sampler = mock(ClientTerrainSampler.class);
        ClientWorldgenBiomeDiagnostics.sampler("live", sampler, new JsonObject());
        ClientWorldgenBiomeDiagnostics.sampler("capture", sampler, "{}".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        verifyNoInteractions(sampler);
    }

    @Test
    @SuppressWarnings("unchecked")
    void reportsTheSampledBiomeAndTheTerraBlenderRegionAtTheQuartOfEachBlock() {
        long seed = 20261216L;
        var sampler = mock(ClientTerrainSampler.class);
        when(sampler.profile()).thenReturn(new DimensionProfile(Level.OVERWORLD.location(), seed, -64, 384,
                "noise", "minecraft:overworld", 1));
        Holder<Biome> taiga = mock(Holder.class);
        when(taiga.unwrapKey()).thenReturn(Optional.of(ResourceKey.create(Registries.BIOME, ResourceLocation.parse("minecraft:taiga"))));
        when(sampler.noiseBiome(anyInt(), anyInt(), anyInt())).thenReturn(taiga);
        var section = new JsonObject();
        section.addProperty("region_size", 3);
        var regions = new JsonArray();
        String[] names = {"minecraft:overworld", "regions_unexplored:region_0", "biomeswevegone:region_0"};
        int[] weights = {10, 6, 8};
        for (int i = 0; i < names.length; i++) {
            var entry = new JsonObject();
            entry.addProperty("name", names[i]);
            entry.addProperty("weight", weights[i]);
            entry.addProperty("base", i == 0);
            entry.addProperty("weighted", true);
            regions.add(entry);
        }
        section.add("regions", regions);
        var generator = new JsonObject();
        generator.add("vss_terrablender", section);
        int[][] points = new int[ClientWorldgenBiomeDiagnostics.MAX_POINTS][];
        for (int i = 0; i < points.length; i++) points[i] = new int[]{-22352 + i * 9973, 64 + i, 5821 - i * 7919};

        var lines = ClientWorldgenBiomeDiagnostics.report("capture", sampler, generator, points);

        assertEquals(2 + points.length, lines.size(), String.join("\n", lines));
        assertTrue(lines.get(0).contains("path=capture dimension=minecraft:overworld"), lines.get(0));
        assertTrue(lines.get(0).endsWith(" source=none"), lines.get(0));
        assertTrue(lines.get(1).contains("regions=[0:minecraft:overworld w=10 base, 1:regions_unexplored:region_0 w=6, "
                + "2:biomeswevegone:region_0 w=8]"), lines.get(1));
        var tree = TerrablenderUniqueness.build(seed, 3, List.of(new TerrablenderUniqueness.Region(0, 10),
                new TerrablenderUniqueness.Region(1, 6), new TerrablenderUniqueness.Region(2, 8)));
        for (int i = 0; i < points.length; i++) {
            int[] p = points[i];
            String line = lines.get(2 + i);
            int qx = Math.floorDiv(p[0], 4), qy = Math.floorDiv(p[1], 4), qz = Math.floorDiv(p[2], 4);
            assertTrue(line.contains(" x=" + p[0] + " y=" + p[1] + " z=" + p[2] + " quart=" + qx + ',' + qy + ',' + qz
                    + " biome=minecraft:taiga "), line);
            assertTrue(line.endsWith(" tbIndexPreRedirect=" + tree.get(qx, qz)), line);
            verify(sampler).noiseBiome(Math.floorDiv(p[0], 4), Math.floorDiv(p[1], 4), Math.floorDiv(p[2], 4));
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void aSamplerWithoutBiomeSourceReportsItsDecorationContext() {
        var published = mock(ClientTerrainSampler.class);
        var decoration = mock(ClientTerrainSampler.class);
        when(published.profile()).thenReturn(new DimensionProfile(Level.OVERWORLD.location(), 1, -64, 384,
                "noise", "minecraft:overworld", 1));
        when(published.decorationContext()).thenReturn(decoration);
        Holder<Biome> boreal = mock(Holder.class);
        when(boreal.unwrapKey()).thenReturn(Optional.of(ResourceKey.create(Registries.BIOME,
                ResourceLocation.parse("regions_unexplored:boreal_taiga"))));
        when(decoration.noiseBiome(-5502, 30, 1675)).thenReturn(boreal);

        var lines = ClientWorldgenBiomeDiagnostics.report("live", published, null, new int[][]{{-22006, 120, 6700}});

        assertEquals(2, lines.size(), String.join("\n", lines));
        assertTrue(lines.get(0).contains(" decoration="), lines.get(0));
        assertTrue(lines.get(1).endsWith(" x=-22006 y=120 z=6700 quart=-5502,30,1675 biome=null decorationBiome=regions_unexplored:boreal_taiga"), lines.get(1));
        verify(decoration).biomeSourceContext();
        verify(published, never()).biomeSourceContext();
    }

    private static final class FakeRegionManager { final java.util.Map<Object, Object> regionsByBiome = new java.util.HashMap<>(); }
    private record FakeBiomeRegions(java.util.TreeMap<Integer, ResourceKey<?>> regionsByOutputs, int totalWeight) { }

    @Test
    @SuppressWarnings("unchecked")
    void lithostitchedMappingListsTheValueRangeOfEveryRegion() {
        // The server's taiga regions in the measured world (weights from the registry snapshot). Value 271 is d = 1.
        var starts = new java.util.TreeMap<Integer, ResourceKey<?>>();
        int start = 1;
        for (var region : List.of("regions_unexplored:boreal_taigas=75", "lithostitched:overworld=100",
                "regions_unexplored:pine_and_redwood_taigas=75", "natures_spirit:terra_ferax=4", "natures_spirit:terra_flava=4",
                "natures_spirit:terra_laeta=4", "natures_spirit:terra_mater=4", "natures_spirit:terra_solaris=4")) {
            String[] parts = region.split("=");
            starts.put(start, ResourceKey.create(ResourceKey.createRegistryKey(ResourceLocation.parse("lithostitched:region")),
                    ResourceLocation.parse(parts[0])));
            start += Integer.parseInt(parts[1]);
        }
        Holder<Biome> taiga = mock(Holder.class);
        Holder<Biome> desert = mock(Holder.class);
        var manager = new FakeRegionManager();
        manager.regionsByBiome.put(taiga, new FakeBiomeRegions(starts, start - 1));
        assertEquals("total=270 [1-75 regions_unexplored:boreal_taigas, 76-175 lithostitched:overworld, "
                        + "176-250 regions_unexplored:pine_and_redwood_taigas, 251-254 natures_spirit:terra_ferax, "
                        + "255-258 natures_spirit:terra_flava, 259-262 natures_spirit:terra_laeta, 263-266 natures_spirit:terra_mater, "
                        + "267-271 natures_spirit:terra_solaris]",
                ClientWorldgenBiomeDiagnostics.mapping(manager, taiga));
        assertEquals("none", ClientWorldgenBiomeDiagnostics.mapping(manager, desert));
        assertTrue(ClientWorldgenBiomeDiagnostics.mapping(new Object(), taiga).startsWith("unavailable: "));
    }

    @Test
    @org.junit.jupiter.api.condition.EnabledIfSystemProperty(named = "vss.lithostitchedJar", matches = ".+")
    void theReportReadsMembersThatTheInstalledLithostitchedHas() throws Exception {
        // Load without initialising: the mod's static registries may be created once per JVM only.
        try (var loader = new java.net.URLClassLoader(new java.net.URL[]{
                java.nio.file.Path.of(System.getProperty("vss.lithostitchedJar")).toUri().toURL()}, getClass().getClassLoader())) {
            var injector = Class.forName(ClientWorldgenBiomeDiagnostics.INJECTOR, false, loader);
            assertEquals(net.minecraft.world.level.biome.BiomeResolver.class, injector.getField(ClientWorldgenBiomeDiagnostics.BASE_RESOLVER).getType());
            assertEquals(net.minecraft.world.level.biome.BiomeSource.class, injector.getMethod(ClientWorldgenBiomeDiagnostics.DIRECT_DELEGATE).getReturnType());
            assertTrue(java.util.Map.class.isAssignableFrom(injector.getDeclaredField(ClientWorldgenBiomeDiagnostics.INJECTORS_BY_TYPE).getType()));
            var manager = injector.getDeclaredField(ClientWorldgenBiomeDiagnostics.REGION_MANAGER).getType();
            var context = net.minecraft.world.level.levelgen.DensityFunction.FunctionContext.class;
            assertEquals(ResourceKey.class, manager.getMethod(ClientWorldgenBiomeDiagnostics.GET_REGION, context, Holder.class).getReturnType());
            assertEquals(int.class, manager.getMethod(ClientWorldgenBiomeDiagnostics.GET_REGION_VALUE, context, Holder.class).getReturnType());
            assertTrue(java.util.Map.class.isAssignableFrom(manager.getDeclaredField(ClientWorldgenBiomeDiagnostics.REGIONS_BY_BIOME).getType()));
            var regions = Class.forName(manager.getName() + "$BiomeRegions", false, loader);
            assertTrue(java.util.NavigableMap.class.isAssignableFrom(regions.getDeclaredMethod(ClientWorldgenBiomeDiagnostics.REGIONS_BY_OUTPUTS).getReturnType()));
            assertEquals(int.class, regions.getDeclaredMethod(ClientWorldgenBiomeDiagnostics.TOTAL_WEIGHT).getReturnType());
        }
    }
}
