package dev.xantha.vss.client.prediction;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.util.LinkedHashSet;
import java.util.Set;

/** Build a private evaluation tree. The transmitted rules and the sampler profile stay unchanged. */
final class PredictionSurfacePlan {
    private PredictionSurfacePlan() {}

    static JsonElement settings(JsonObject generator) {
        JsonElement input = generator.get("settings");
        if (!generator.has("vss_effective_surface_applied")) return input;
        JsonObject local = new JsonObject();
        for (var entry : input.getAsJsonObject().entrySet()) local.add(entry.getKey(), entry.getValue());
        JsonObject tree = local.getAsJsonObject("surface_rule").deepCopy();
        plan(tree);
        local.add("surface_rule", tree);
        return local;
    }

    private static String type(JsonObject node) {
        return node.has("type") ? node.get("type").getAsString() : "";
    }

    private static void plan(JsonObject rule) {
        switch (type(rule)) {
            case "terrablender:merged" -> {
                if (rule.has("base")) plan(rule.getAsJsonObject("base"));
                if (rule.get("sources") instanceof JsonObject sources)
                    for (var source : sources.entrySet()) plan(source.getValue().getAsJsonObject());
            }
            case "minecraft:condition" -> {
                JsonObject child = rule.getAsJsonObject("then_run");
                plan(child);
                // The two-way conjunction tests its children in order, with short circuit.
                // Keep the same order without dispatching a list iterator for each stone block.
                JsonObject test = rule.getAsJsonObject("if_true");
                if (type(test).equals("lithostitched:all_of")) {
                    JsonArray parts = test.getAsJsonArray("conditions");
                    if (parts.size() == 2) {
                        rule.add("if_true", parts.get(0));
                        rule.add("then_run", conditional(parts.get(1), child));
                    }
                }
            }
            case "minecraft:sequence" -> {
                JsonArray children = rule.getAsJsonArray("sequence");
                for (var child : children) plan(child.getAsJsonObject());
                JsonArray planned = new JsonArray();
                int start = 0;
                while (children.size() - start >= 4) {
                    var names = new LinkedHashSet<String>();
                    int end = start;
                    while (end < children.size()) {
                        var keys = new LinkedHashSet<String>();
                        if (!requiresBiome(children.get(end).getAsJsonObject(), keys)) break;
                        names.addAll(keys);
                        end++;
                    }
                    if (end - start < 4) {
                        while (start < end) append(planned, children.get(start++));
                        if (start < children.size()) append(planned, children.get(start++));
                        continue;
                    }
                    // A miss skips this run only. A hit still executes every original guard in order.
                    JsonArray run = new JsonArray();
                    while (start < end) append(run, children.get(start++));
                    var sequence = new JsonObject();
                    sequence.addProperty("type", "minecraft:sequence");
                    sequence.add("sequence", run);
                    var biome = new JsonObject();
                    biome.addProperty("type", "minecraft:biome");
                    JsonArray ids = new JsonArray();
                    for (String name : names) ids.add(name);
                    biome.add("biome_is", ids);
                    planned.add(conditional(biome, sequence));
                }
                while (start < children.size()) append(planned, children.get(start++));
                rule.add("sequence", planned);
            }
        }
    }

    // Both sequences return the first non-null result. Splice only direct children, after
    // planning their biome guards, so no branch moves across a test or namespace boundary.
    private static void append(JsonArray sequence, JsonElement child) {
        JsonObject node = child.getAsJsonObject();
        if (type(node).equals("minecraft:sequence")) sequence.addAll(node.getAsJsonArray("sequence"));
        else sequence.add(child);
    }

    // Every path to a result must pass a positive biome test at this exact (x,y,z).
    // Never infer membership through negation, tags, or an unknown condition.
    private static boolean requiresBiome(JsonObject rule, Set<String> names) {
        if (type(rule).equals("minecraft:sequence")) {
            var children = rule.getAsJsonArray("sequence");
            for (var child : children) if (!requiresBiome(child.getAsJsonObject(), names)) return false;
            return !children.isEmpty();
        }
        if (!type(rule).equals("minecraft:condition")) return false;
        var test = rule.getAsJsonObject("if_true");
        if (type(test).equals("minecraft:biome")) {
            for (var key : test.getAsJsonArray("biome_is")) names.add(key.getAsString());
            return !names.isEmpty();
        }
        return local(test) && requiresBiome(rule.getAsJsonObject("then_run"), names);
    }

    private static boolean local(JsonObject test) {
        return switch (type(test)) {
            case "minecraft:above_preliminary_surface", "minecraft:stone_depth", "minecraft:water",
                    "minecraft:y_above", "natures_spirit:slope" -> true;
            case "minecraft:not" -> local(test.getAsJsonObject("invert"));
            default -> false;
        };
    }

    private static JsonObject conditional(JsonElement test, JsonObject child) {
        var result = new JsonObject();
        result.addProperty("type", "minecraft:condition");
        result.add("if_true", test);
        result.add("then_run", child);
        return result;
    }
}
