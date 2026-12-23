package dev.xantha.vss.networking.server.storage;

import java.io.BufferedOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.IdentityHashMap;
import java.util.Map;
import net.minecraft.core.IdMap;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;

/**
 * Identifies the numeric ids inside encoded column bodies: block states and biomes. Both depend on the installed mods and
 * datapacks, so a stored body can only be decoded while this value is unchanged.
 */
final class ColumnRegistryIdentity {
    private ColumnRegistryIdentity() {
    }

    static long of(RegistryAccess registries) {
        return of(BuiltInRegistries.BLOCK, Block.BLOCK_STATE_REGISTRY, registries.registryOrThrow(Registries.BIOME));
    }

    /** Works per block, not per state: a block's states follow from its properties and their values, in order. */
    static long of(Iterable<Block> blocks, IdMap<BlockState> stateIds, Registry<Biome> biomes) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            Map<Property<?>, byte[]> properties = new IdentityHashMap<>();
            try (var out = new DataOutputStream(new BufferedOutputStream(
                    new DigestOutputStream(OutputStream.nullOutputStream(), digest), 8192))) {
                out.writeInt(stateIds.size());
                for (Block block : blocks) {
                    var definition = block.getStateDefinition();
                    var states = definition.getPossibleStates();
                    out.writeUTF(BuiltInRegistries.BLOCK.getKey(block).toString());
                    out.writeInt(states.size());
                    out.writeInt(stateIds.getId(states.getFirst()));
                    out.writeInt(stateIds.getId(states.getLast()));
                    out.writeInt(definition.getProperties().size());
                    for (Property<?> property : definition.getProperties()) {
                        byte[] description = properties.computeIfAbsent(property, ColumnRegistryIdentity::describe);
                        out.writeInt(description.length);
                        out.write(description);
                    }
                }
                out.writeInt(biomes.size());
                for (Biome biome : biomes) {
                    out.writeUTF(String.valueOf(biomes.getKey(biome)));
                    out.writeInt(biomes.getId(biome));
                }
            }
            return ByteBuffer.wrap(digest.digest()).getLong();
        } catch (NoSuchAlgorithmException | IOException impossible) {
            throw new IllegalStateException("Cannot identify the block state and biome ids", impossible);
        }
    }

    private static <T extends Comparable<T>> byte[] describe(Property<T> property) {
        StringBuilder text = new StringBuilder(property.getName());
        for (T value : property.getPossibleValues()) text.append('\n').append(property.getName(value));
        return text.toString().getBytes(StandardCharsets.UTF_8);
    }
}
