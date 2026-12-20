package dev.xantha.vss.client.prediction;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;

class PredictionSurfacePlanTest {
    @Test void flattensNestedSequencesInOrderWithoutLiftingGuardedResults() {
        var root = JsonParser.parseString("""
                {"vss_effective_surface_applied":true,"settings":{"surface_rule":{"type":"minecraft:sequence","sequence":[
                  {"type":"minecraft:sequence","sequence":[
                    {"type":"minecraft:condition","if_true":{"type":"minecraft:above_preliminary_surface"},
                     "then_run":{"type":"minecraft:sequence","sequence":[
                       {"type":"minecraft:block","result_state":{"Name":"minecraft:grass_block"}}]}},
                    {"type":"minecraft:sequence","sequence":[
                      {"type":"minecraft:block","result_state":{"Name":"minecraft:dirt"}}]}]},
                  {"type":"minecraft:block","result_state":{"Name":"minecraft:stone"}}]}}}
                """).getAsJsonObject();
        var original = root.deepCopy().getAsJsonObject("settings");
        var outer = original.getAsJsonObject("surface_rule").getAsJsonArray("sequence");
        var inner = outer.get(0).getAsJsonObject().getAsJsonArray("sequence");
        var result = PredictionSurfacePlan.settings(root).getAsJsonObject()
                .getAsJsonObject("surface_rule").getAsJsonArray("sequence");
        assertEquals(java.util.List.of(inner.get(0),
                inner.get(1).getAsJsonObject().getAsJsonArray("sequence").get(0), outer.get(1)), result.asList());
        assertEquals(original, root.get("settings"));
    }

    @Test void skipsOnlyTheRunWhoseEveryResultNeedsALocalBiome() {
        var root = JsonParser.parseString("""
                {"settings":{"surface_rule":{"type":"minecraft:sequence","sequence":[]}}}
                """).getAsJsonObject();
        var settings = root.getAsJsonObject("settings");
        var steps = settings.getAsJsonObject("surface_rule").getAsJsonArray("sequence");
        for (String name : new String[]{"taiga", "savanna", "desert", "forest"}) {
            steps.add(JsonParser.parseString("""
                    {"type":"minecraft:condition","if_true":{"type":"minecraft:above_preliminary_surface"},
                     "then_run":{"type":"minecraft:condition","if_true":{"type":"minecraft:biome","biome_is":["minecraft:%s"]},
                     "then_run":{"type":"minecraft:block","result_state":{"Name":"minecraft:dirt"}}}}
                    """.formatted(name)));
        }
        steps.add(JsonParser.parseString("""
                {"type":"minecraft:condition","if_true":{"type":"minecraft:not","invert":{"type":"minecraft:biome",
                 "biome_is":["minecraft:forest"]}},"then_run":{"type":"minecraft:block","result_state":{"Name":"minecraft:stone"}}}
                """));
        assertSame(settings, PredictionSurfacePlan.settings(root));
        root.addProperty("vss_effective_surface_applied", "effective-surface-v2-biome-zoom");
        var input = root.deepCopy();
        var result = PredictionSurfacePlan.settings(root).getAsJsonObject().getAsJsonObject("surface_rule").getAsJsonArray("sequence");
        assertEquals(input, root);
        assertEquals(2, result.size());
        var run = result.get(0).getAsJsonObject();
        assertEquals(JsonParser.parseString("""
                ["minecraft:taiga","minecraft:savanna","minecraft:desert","minecraft:forest"]
                """), run.getAsJsonObject("if_true").get("biome_is"));
        assertEquals(steps.asList().subList(0, 4), run.getAsJsonObject("then_run").getAsJsonArray("sequence").asList());
        assertEquals(steps.get(4), result.get(1));
    }
}
