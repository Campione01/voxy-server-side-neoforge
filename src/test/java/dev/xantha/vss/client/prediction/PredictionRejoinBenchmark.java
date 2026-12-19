package dev.xantha.vss.client.prediction;

import com.google.gson.JsonParser;
import dev.xantha.vss.client.prediction.PredictionTileManager.PredictionTileKey;
import java.io.*;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.*;
import java.util.function.Consumer;
import java.util.zip.InflaterInputStream;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

/** One pass over captured, length-prefixed V13 records. Arguments: input snapshot, output TSV. */
public final class PredictionRejoinBenchmark {
    private static final VssLodLayout LAYOUT=VssLodLayout.of(32768,6,true,false);
    private static final PredictionWorkView VIEW=PredictionWorkView.of(-22185.5,300,6619.2,
            0,-.5,Math.sqrt(.75),70,16.0/9);

    public static void main(String[] args) throws Throwable {
        if (args.length != 2) throw new IllegalArgumentException("snapshot.bin output.tsv");
        AlgorithmBootstrap.bootstrapMinecraft();
        // The baseline classpath predates staged decoding.
        MethodHandle stage = Boolean.getBoolean("c19.staged") ? MethodHandles.lookup().unreflect(
                PredictionVoxelCache.class.getDeclaredMethod("staged", PredictionTileKey.class, Consumer.class)) : null;
        Path output = Path.of(args[1]);
        var mappings = new PredictionCacheMappings(List.of(), List.of(), List.of());
        localIds(mappings, "biomeIds");
        localIds(mappings.blocks, "ids");
        try (var file = new RandomAccessFile(args[0], "r");
             var disk = new PredictionDiskCache(output.resolveSibling(output.getFileName() + ".cache"), 0, mappings);
             var out = Files.newBufferedWriter(output, StandardOpenOption.CREATE_NEW)) {
            int count = file.readInt();
            long palette = file.readLong();
            file.seek(palette);
            primeStates(file, disk);
            file.seek(12);
            out.write("x\tz\tlod\taxis\tstage\tpreview\twide\tbytes\tns\tterrainNs\tband\tdistance2\n");
            int published = 0;
            for (int i = 0; i < count; i++) {
                int size = file.readInt();
                if (size <= 0 || size > PredictionRegionStorage.MAX_RECORD_BYTES) throw new IOException("record size");
                byte[] header = new byte[105], payload = new byte[size];
                file.readFully(header);
                file.readFully(payload);
                if (measure(disk, ByteBuffer.wrap(header), payload, stage, out)) published++;
            }
            if (file.getFilePointer() != palette) throw new IOException("snapshot boundary");
            System.out.println("rows=" + count + " staged=" + (stage != null) + " callbacks=" + published);
        }
    }

    private static boolean measure(PredictionDiskCache disk, ByteBuffer header, byte[] payload,
                                   MethodHandle stage, Writer out) throws Throwable {
        int x = header.getInt(20), z = header.getInt(24), lod = header.getInt(28);
        var key = new PredictionTileKey(Level.OVERWORLD, x, z, lod);
        boolean wide = (VssLodLayout.BASE_TILE_BLOCKS << lod) > 256;
        byte[] identity = Arrays.copyOfRange(header.array(), 40, 72);
        byte[] catalog = header.get(72) == 0 ? null : Arrays.copyOfRange(header.array(), 73, 105);
        long[] callback = {0};
        Consumer<PredictionVoxelCache.Data> terrain = data -> callback[0] = System.nanoTime();
        PredictionVoxelCache.Data data;
        long start, elapsed;
        try (AutoCloseable ignored = wide && stage != null ? (AutoCloseable) stage.invoke(key, terrain) : null) {
            start = System.nanoTime();
            try (var in = new DataInputStream(new BufferedInputStream(
                    new InflaterInputStream(new ByteArrayInputStream(payload)), 32 * 1024))) {
                if (in.readInt() != 0x56535044 || in.readInt() != 13 || in.readLong() != header.getLong(8)
                        || in.readInt() != 4 || in.readInt() != x || in.readInt() != z || in.readInt() != lod)
                    throw new IOException("record key mismatch " + key);
                data = PredictionVoxelCache.read(in, key, header.getInt(36), identity, catalog, disk, 13);
                if (in.read() != -1) throw new IOException("trailing data " + key);
            }
            elapsed = System.nanoTime() - start;
        }
        int qualityStage = PredictionVoxelCache.stage(data.voxels());
        long terrainNs = callback[0] == 0 ? 0 : callback[0] - start;
        out.write(x + "\t" + z + "\t" + lod + "\t" + data.voxels().axis() + "\t" + qualityStage
                + "\t" + (qualityStage == 1 ? 1 : 0) + "\t" + (wide ? 1 : 0) + "\t" + payload.length
                + "\t" + elapsed + "\t" + terrainNs
                + "\t" + VIEW.band(key,LAYOUT,null,-64,384)
                + "\t" + PredictionWorkOrder.distanceSquared(key,LAYOUT,-22185.5,6619.2) + "\n");
        return callback[0] != 0;
    }

    // The headless registry lacks modded blocks and biomes. Keep each distinct name distinct.
    @SuppressWarnings("unchecked")
    private static void localIds(Object owner, String field) throws ReflectiveOperationException {
        var f = owner.getClass().getDeclaredField(field);
        f.setAccessible(true);
        var ids = (Map<String, Integer>) f.get(owner);
        f.set(owner, new HashMap<String, Integer>(ids) {
            private int next = ids.values().stream().mapToInt(Integer::intValue).max().orElse(-1) + 1;
            @Override public Integer get(Object key) {
                Integer id = super.get(key);
                if (id == null) put((String) key, id = next++);
                return id;
            }
        });
    }

    // Prime both runs equally. Preserve state identity in column deduplication without loading mods.
    @SuppressWarnings("unchecked")
    private static void primeStates(DataInput in, PredictionDiskCache disk) throws Exception {
        var f = PredictionDiskCache.class.getDeclaredField("decodedStates");
        f.setAccessible(true);
        var cache = (Map<String, BlockState>) f.get(disk);
        var missing = new ArrayList<String>();
        int count = in.readInt();
        for (int i = 0; i < count; i++) {
            String json = in.readUTF();
            String name = JsonParser.parseString(json).getAsJsonObject().get("Name").getAsString();
            if (name.startsWith("minecraft:")) disk.decodeState(json);
            else missing.add(json);
        }
        var vanilla = new HashSet<>(cache.values());
        var replacements = Blocks.REDSTONE_WIRE.getStateDefinition().getPossibleStates().stream()
                .filter(state -> !vanilla.contains(state)).iterator();
        for (String json : missing) cache.put(json, replacements.next());
        System.out.println("states=" + count + " surrogateStates=" + missing.size());
    }
}
