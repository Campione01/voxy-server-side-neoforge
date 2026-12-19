package dev.xantha.vss.client.prediction;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.xantha.vss.common.VSSLogger;
import dev.xantha.vss.config.VSSClientConfig;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import net.minecraft.core.Holder;
import net.minecraft.core.QuartPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeResolver;
import net.minecraft.world.level.biome.BiomeSource;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.levelgen.DensityFunction;

/**
 * Debug-only report of the noise biome that client prediction resolves for the quart cell of each block in
 * biomeDiagnosticPoints, with a replay of the TerraBlender and Lithostitched layers. F3 shows Minecraft's zoomed
 * biome of a block, which near a border can come from a neighbouring quart. Blank config is off. It runs after the
 * sampler was handed over or the capture written; failures are logged and ignored.
 */
final class ClientWorldgenBiomeDiagnostics {
    static final int MAX_POINTS = 32;
    private static final String PREFIX = "VSS biome diagnostics: ";
    static final String INJECTOR = "dev.worldgen.lithostitched.impl.worldgen.biomeinjector.internal.InjectorBiomeSource";
    // Members of Lithostitched 1.8.1 (MIT) read reflectively; ClientWorldgenBiomeDiagnosticsTest checks them against the jar.
    static final String BASE_RESOLVER = "baseResolver", REGION_MANAGER = "regionManager", REGIONS_BY_BIOME = "regionsByBiome",
            REGIONS_BY_OUTPUTS = "regionsByOutputs", TOTAL_WEIGHT = "totalWeight", GET_REGION = "getRegion",
            GET_REGION_VALUE = "getRegionValue", DIRECT_DELEGATE = "directDelegate", INJECTORS_BY_TYPE = "injectorsByType";

    private ClientWorldgenBiomeDiagnostics() { }

    static boolean enabled() {
        VSSClientConfig config = VSSClientConfig.CONFIG;
        return config != null && config.biomeDiagnosticPoints != null && !config.biomeDiagnosticPoints.isBlank();
    }

    /** "x,y,z;x,y,z" in blocks; null when blank. */
    static int[][] points(String text) {
        if (text == null || text.isBlank()) return null;
        var result = new ArrayList<int[]>();
        for (String entry : text.split(";")) {
            if (entry.isBlank()) continue;
            String[] parts = entry.split(",", -1);
            if (parts.length != 3) throw new IllegalArgumentException("biomeDiagnosticPoints entry is not x,y,z: " + entry.trim());
            int[] point = new int[3];
            for (int i = 0; i < 3; i++) {
                try { point[i] = Integer.parseInt(parts[i].trim()); }
                catch (NumberFormatException invalid) {
                    throw new IllegalArgumentException("biomeDiagnosticPoints entry is not x,y,z: " + entry.trim(), invalid);
                }
            }
            result.add(point);
            if (result.size() > MAX_POINTS) throw new IllegalArgumentException("biomeDiagnosticPoints has more than " + MAX_POINTS + " points");
        }
        if (result.isEmpty()) throw new IllegalArgumentException("biomeDiagnosticPoints has no x,y,z entry");
        return result.toArray(int[][]::new);
    }

    static void seeded(String path, ClientWorldgenRegistries registries) {
        if (!enabled()) return;
        int seeded = registries.seededNoiseConfigs();
        // The pack filters worker-thread INFO. These lines are explicitly opt-in.
        VSSLogger.warn(PREFIX + "path=" + path + " lithostitchedFastNoise="
                + (seeded < 0 ? "UNSEEDED (FastNoise Lite default seed 1337)" : seeded == 0 ? "no-configs" : "bound configs=" + seeded));
    }

    static void sampler(String path, ClientTerrainSampler sampler, byte[] generatorJson) {
        if (!enabled()) return;
        JsonObject generatorRoot;
        try { generatorRoot = JsonParser.parseString(new String(generatorJson, StandardCharsets.UTF_8)).getAsJsonObject(); }
        catch (RuntimeException invalid) { generatorRoot = null; }
        sampler(path, sampler, generatorRoot);
    }

    static void sampler(String path, ClientTerrainSampler sampler, JsonObject generatorRoot) {
        if (!enabled() || sampler == null) return;
        try {
            for (String line : report(path, sampler, generatorRoot, points(VSSClientConfig.CONFIG.biomeDiagnosticPoints)))
                VSSLogger.warn(line);
        } catch (RuntimeException | LinkageError | AssertionError failure) {
            VSSLogger.warn(PREFIX + "path=" + path + " unavailable: " + failure);
        }
    }

    static List<String> report(String path, ClientTerrainSampler sampler, JsonObject generatorRoot, int[][] points) {
        var lines = new ArrayList<String>();
        // A native or add-on terrain sampler may own no biome source; its decoration context is the Java one.
        var decoration = sampler.decorationContext();
        ClientTerrainSampler java = decoration == null ? sampler : decoration;
        String head = PREFIX + "path=" + path + " dimension=" + sampler.profile().dimension()
                + " sampler=" + sampler.getClass().getSimpleName()
                + (java == sampler ? "" : " decoration=" + java.getClass().getSimpleName());
        BiomeSource source = java.biomeSourceContext();
        var state = java.randomStateContext();
        Climate.Sampler climate = state == null ? null : state.sampler();
        Object injector = source != null && source.getClass().getName().equals(INJECTOR) ? source : null;
        lines.add(head + " source=" + chain(source));
        TerrablenderUniqueness.Tree terrablender = null;
        if (generatorRoot != null && generatorRoot.has("vss_terrablender")) {
            JsonObject section = generatorRoot.getAsJsonObject("vss_terrablender");
            int size = section.get("region_size").getAsInt();
            var weighted = new ArrayList<TerrablenderUniqueness.Region>();
            var names = new StringBuilder();
            var regions = section.getAsJsonArray("regions");
            for (int index = 0; index < regions.size(); index++) {
                JsonObject entry = regions.get(index).getAsJsonObject();
                int weight = entry.has("weight") ? entry.get("weight").getAsInt() : 0;
                if (index > 0) names.append(", ");
                names.append(index).append(':').append(entry.has("name") ? entry.get("name").getAsString() : "?").append(" w=").append(weight);
                if (entry.has("base") && entry.get("base").getAsBoolean()) names.append(" base");
                if (entry.has("weighted") && entry.get("weighted").getAsBoolean())
                    weighted.add(new TerrablenderUniqueness.Region(index, weight));
            }
            lines.add(head + " terrablender regionSize=" + size + " regions=[" + names + "] tbIndexPreRedirect is TerraBlender's"
                    + " uniqueness index replayed from this snapshot with the dimension seed; ReTerraForged or an add-on may redirect it");
            if (!weighted.isEmpty()) terrablender = TerrablenderUniqueness.build(sampler.profile().seed(), size, weighted);
        }
        Map<Holder<Biome>, String> mappings = new LinkedHashMap<>();
        for (int[] point : points) {
            int qx = QuartPos.fromBlock(point[0]), qy = QuartPos.fromBlock(point[1]), qz = QuartPos.fromBlock(point[2]);
            var line = new StringBuilder(head).append(" x=").append(point[0]).append(" y=").append(point[1]).append(" z=").append(point[2])
                    .append(" quart=").append(qx).append(',').append(qy).append(',').append(qz);
            try {
                line.append(" biome=").append(id(sampler.noiseBiome(qx, qy, qz)));
                if (java != sampler) line.append(" decorationBiome=").append(id(java.noiseBiome(qx, qy, qz)));
                if (terrablender != null) line.append(" tbIndexPreRedirect=").append(terrablender.get(qx, qz));
                if (injector != null && ((Map<?, ?>) field(injector, INJECTORS_BY_TYPE)).isEmpty()) {
                    line.append(" lithostitched=inactive");
                } else if (injector != null && climate != null) {
                    Holder<Biome> base = ((BiomeResolver) field(injector, BASE_RESOLVER)).getNoiseBiome(qx, qy, qz, climate);
                    Object manager = field(injector, REGION_MANAGER);
                    // The injector evaluates regions at the quart corner, not at the requested block.
                    var context = new DensityFunction.SinglePointContext(QuartPos.toBlock(qx), QuartPos.toBlock(qy), QuartPos.toBlock(qz));
                    Object region = manager.getClass().getMethod(GET_REGION, DensityFunction.FunctionContext.class, Holder.class)
                            .invoke(manager, context, base);
                    Object value = manager.getClass().getMethod(GET_REGION_VALUE, DensityFunction.FunctionContext.class, Holder.class)
                            .invoke(manager, context, base);
                    line.append(" lithostitchedBase=").append(id(base)).append(" region=")
                            .append(((ResourceKey<?>) region).location()).append(" regionValue=").append(value);
                    if (!mappings.containsKey(base)) mappings.put(base, mapping(manager, base));
                }
            } catch (java.lang.reflect.InvocationTargetException failure) {
                line.append(" error=").append(failure.getCause());
            } catch (ReflectiveOperationException | RuntimeException failure) {
                line.append(" error=").append(failure);
            }
            lines.add(line.toString());
        }
        for (var entry : mappings.entrySet())
            lines.add(head + " lithostitchedRegions base=" + id(entry.getKey()) + ' ' + entry.getValue());
        return lines;
    }

    private static String chain(BiomeSource source) {
        var text = new StringBuilder();
        Object current = source;
        for (int depth = 0; current != null && depth < 6; depth++) {
            if (depth > 0) text.append(" > ");
            text.append(current.getClass().getName());
            if (!current.getClass().getName().equals(INJECTOR)) break;
            try { current = current.getClass().getMethod(DIRECT_DELEGATE).invoke(current); }
            catch (ReflectiveOperationException | RuntimeException failure) { text.append(" > ?"); break; }
        }
        return current == null && text.isEmpty() ? "none" : text.toString();
    }

    /**
     * Lithostitched RegionManager ranges for one base biome: regionValue v = (int) (clamp(d) * total + 1) selects the
     * range containing v; the last range also holds total + 1, reached at d = 1.
     */
    @SuppressWarnings("unchecked")
    static String mapping(Object manager, Holder<Biome> base) {
        try {
            Object regions = ((Map<Object, Object>) field(manager, REGIONS_BY_BIOME)).get(base);
            if (regions == null) return "none";
            Method outputs = regions.getClass().getDeclaredMethod(REGIONS_BY_OUTPUTS);
            Method total = regions.getClass().getDeclaredMethod(TOTAL_WEIGHT);
            outputs.setAccessible(true);
            total.setAccessible(true);
            var starts = (NavigableMap<Integer, ResourceKey<?>>) outputs.invoke(regions);
            int weight = (int) total.invoke(regions);
            var text = new StringBuilder("total=").append(weight).append(" [");
            for (var entry : starts.entrySet()) {
                Integer next = starts.higherKey(entry.getKey());
                if (text.charAt(text.length() - 1) != '[') text.append(", ");
                text.append(entry.getKey()).append('-').append(next == null ? weight + 1 : next - 1).append(' ').append(entry.getValue().location());
            }
            return text.append(']').toString();
        } catch (ReflectiveOperationException | RuntimeException failure) {
            return "unavailable: " + failure;
        }
    }

    private static Object field(Object owner, String name) throws ReflectiveOperationException {
        for (Class<?> type = owner.getClass(); type != null; type = type.getSuperclass()) {
            try {
                Field field = type.getDeclaredField(name);
                field.setAccessible(true);
                return field.get(owner);
            } catch (NoSuchFieldException next) { }
        }
        throw new NoSuchFieldException(name);
    }

    private static String id(Holder<Biome> biome) {
        if (biome == null) return "null";
        return biome.unwrapKey().map(key -> key.location().toString()).orElse("unregistered");
    }
}
