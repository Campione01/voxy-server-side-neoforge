package dev.xantha.vss.networking.server.hints;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import net.minecraft.SharedConstants;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.IntTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.TagType;
import net.minecraft.nbt.visitors.CollectToTag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.chunk.storage.RegionFileVersion;

/** Background-only evidence for an occupied location. Never opens or owns a live RegionFile. */
final class FlightRegionRecord extends CollectToTag {
    private boolean invalid;

    @Override public ValueResult visitRootEntry(TagType<?> type) {
        return type == CompoundTag.TYPE ? super.visitRootEntry(type) : ValueResult.HALT;
    }

    @Override public EntryResult visitEntry(TagType<?> type, String name) {
        boolean valid;
        switch (name) {
            case "xPos", "zPos", "DataVersion" -> valid = type == IntTag.TYPE;
            case "Status" -> valid = type == StringTag.TYPE;
            case "below_zero_retrogen", "blending_data" -> valid = false;
            default -> { return EntryResult.SKIP; }
        }
        if (!valid || ((CompoundTag)getResult()).contains(name)) {
            invalid = true;
            return EntryResult.HALT;
        }
        return super.visitEntry(type, name);
    }

    static boolean unfinished(Path file, int x, int z, int index) {
        try (var channel = FileChannel.open(file)) {
            long address = (long)index * Integer.BYTES;
            int location = read(channel, address, Integer.BYTES).getInt();
            int sector = location >>> 8, sectors = location & 255;
            if (sector < 2 || sectors == 0) return false;
            long offset = (long)sector * FlightRegionCache.SECTOR_BYTES;
            var header = read(channel, offset, 5);
            int length = header.getInt();
            int codec = header.get();
            if (codec < 0 || length <= 1 || length > sectors * FlightRegionCache.SECTOR_BYTES - Integer.BYTES) return false;
            var version = RegionFileVersion.fromId(codec);
            if (version == null || version == RegionFileVersion.VERSION_CUSTOM) return false;
            byte[] bytes = read(channel, offset + 5, length - 1).array();
            var fields = new FlightRegionRecord();
            try (var in = new DataInputStream(version.wrap(new ByteArrayInputStream(bytes)))) {
                NbtIo.parse(in, fields, NbtAccounter.unlimitedHeap());
                if (fields.invalid || in.read() != -1) return false;
            }
            if (!(fields.getResult() instanceof CompoundTag tag) || tag.size() != 4
                    || tag.getInt("xPos") != x || tag.getInt("zPos") != z
                    || tag.getInt("DataVersion") != SharedConstants.getCurrentVersion().getDataVersion().getVersion()) return false;
            var key = ResourceLocation.tryParse(tag.getString("Status"));
            // ChunkStatus.byName returns EMPTY for unknown names.
            var status = key == null ? null : BuiltInRegistries.CHUNK_STATUS.getOptional(key).orElse(null);
            return status != null && status.isBefore(ChunkStatus.FULL)
                    && read(channel, address, Integer.BYTES).getInt() == location;
        } catch (IOException | RuntimeException unreadable) {
            // Invalid compression or NBT cannot authorize an air read.
            return false;
        }
    }

    private static ByteBuffer read(FileChannel channel, long offset, int length) throws IOException {
        var buffer = ByteBuffer.allocate(length);
        while (buffer.hasRemaining())
            if (channel.read(buffer, offset + buffer.position()) <= 0) throw new java.io.EOFException();
        return buffer.flip();
    }
}
