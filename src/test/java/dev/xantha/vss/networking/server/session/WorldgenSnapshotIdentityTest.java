package dev.xantha.vss.networking.server.session;
import static org.junit.jupiter.api.Assertions.*;
import com.google.gson.*;
import dev.xantha.vss.common.worldgen.*;
import org.junit.jupiter.api.Test;

class WorldgenSnapshotIdentityTest {
    @Test void registryWorkersPreserveTagOrderAndChangesToOtherSections() throws Exception {
        var root = JsonParser.parseString("""
                {"registry_tags":{"minecraft:worldgen/biome":{"test:tag":["test:a","test:b"]}},
                 "biomes":{"test:a":{"features":[[],["test:one","test:two"]]}},
                 "custom_registries":{"test:name":[null,true,2.0]}}
                """).getAsJsonObject();
        var compress = WorldgenCodecSnapshot.class.getDeclaredMethod("compress", JsonObject.class);
        compress.setAccessible(true);
        var first = WorldgenCodecSnapshot.compressRegistries(root);
        var reference = (WorldgenCodecSnapshot.Encoded) compress.invoke(null, root);
        assertEquals(reference.compression(), first.compression());
        assertEquals(reference.rawSize(), first.rawSize());
        assertArrayEquals(reference.bytes(), first.bytes());

        var members = root.getAsJsonObject("registry_tags").getAsJsonObject("minecraft:worldgen/biome")
                .getAsJsonArray("test:tag");
        members.add(members.remove(0));
        var reordered = WorldgenCodecSnapshot.compressRegistries(root);
        assertFalse(java.util.Arrays.equals(first.bytes(), reordered.bytes()));
        root.getAsJsonObject("biomes").getAsJsonObject("test:a").getAsJsonArray("features").remove(1);
        var changed = WorldgenCodecSnapshot.compressRegistries(root);
        assertFalse(java.util.Arrays.equals(reordered.bytes(), changed.bytes()));
        assertArrayEquals(((WorldgenCodecSnapshot.Encoded) compress.invoke(null, root)).bytes(), changed.bytes());
    }

    @Test void reorderedObjectsKeepDensityReferencesAndCompressedProfileBytes() throws Exception {
        var a=JsonParser.parseString("{\"noise_router\":{\"final_density\":{\"type\":\"minecraft:add\",\"argument1\":{\"type\":\"minecraft:noise\",\"noise\":\"minecraft:offset\",\"xz_scale\":1,\"y_scale\":0},\"argument2\":1}},\"list\":[1,2]}").getAsJsonObject();
        var b=JsonParser.parseString("{\"list\":[1,2],\"noise_router\":{\"final_density\":{\"argument2\":1,\"argument1\":{\"y_scale\":0,\"xz_scale\":1,\"noise\":\"minecraft:offset\",\"type\":\"minecraft:noise\"},\"type\":\"minecraft:add\"}}}").getAsJsonObject();
        assertEquals(a,b);assertArrayEquals(WorldgenJson.bytes(a),WorldgenJson.bytes(b));
        var left=new DensityFunctionReferences();var right=new DensityFunctionReferences();
        assertEquals(left.settings(a),right.settings(b));assertEquals(left.definitions(),right.definitions());
        var compress=WorldgenCodecSnapshot.class.getDeclaredMethod("compress",JsonObject.class);compress.setAccessible(true);
        var x=(WorldgenCodecSnapshot.Encoded)compress.invoke(null,a);var y=(WorldgenCodecSnapshot.Encoded)compress.invoke(null,b);
        assertArrayEquals(x.bytes(),y.bytes(),"cache fingerprints must survive registry insertion order changes");
        b.getAsJsonArray("list").set(0,new JsonPrimitive(2));
        assertFalse(java.util.Arrays.equals(WorldgenJson.bytes(a),WorldgenJson.bytes(b)),"ordered data remains part of the identity");
    }
    @Test void structureBiomeSetOrderCannotChangeProfileIdentity() {
        var a=WorldgenCodecSnapshot.sortedStructureBiomeIds(java.util.stream.Stream.of("minecraft:plains","minecraft:desert"));
        var b=WorldgenCodecSnapshot.sortedStructureBiomeIds(java.util.stream.Stream.of("minecraft:desert","minecraft:plains"));
        assertArrayEquals(WorldgenJson.bytes(a),WorldgenJson.bytes(b));
    }
}
