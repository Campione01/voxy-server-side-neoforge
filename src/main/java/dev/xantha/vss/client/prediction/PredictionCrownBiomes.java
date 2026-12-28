package dev.xantha.vss.client.prediction;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.IntSupplier;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeManager;

/**
 * Biomes the snow on tree crowns has asked for. A distant tile asks for about a hundred thousand quarts, and every
 * publication of the same ground asks again: far more than PredictionBiomeCache holds. Biomes are kept and never the
 * weather, because a mod may change a biome's temperature at any time.
 */
final class PredictionCrownBiomes {
    private static final int REGION_BITS = 5, LEVEL_BITS = 9, BIOME_BITS = 12;
    private static final int SIDE_MASK = (1 << REGION_BITS) - 1, BIOME_MASK = (1 << BIOME_BITS) - 1;
    static final long CAPACITY_BYTES = 32L << 20;

    private final LinkedHashMap<Long, Answers> regions = new LinkedHashMap<>(16, .75f, true);
    private final IdentityHashMap<Holder<Biome>, Integer> numbers = new IdentityHashMap<>();
    @SuppressWarnings("unchecked") private volatile Holder<Biome>[] biomes = (Holder<Biome>[]) new Holder<?>[0];
    private long bytes;
    private final LongAdder hits = new LongAdder(), loads = new LongAdder();
    private final IntSupplier tileChanges;

    PredictionCrownBiomes(IntSupplier tileChanges) { this.tileChanges = tileChanges; }

    /** One tile's lookups on one thread. Closing it keeps the new answers, also when the tile expired half way. */
    static Pass open(ClientTerrainSampler sampler) {
        var context = sampler.decorationContext();
        if (context == null || context.biomeSourceContext() == null) return new Pass(null, null);
        return new Pass(context, context.crownBiomes());
    }

    /** Lookups that never ask the source: every crown has the biome of the ground column it stands over. */
    static Pass ofColumns() { return new Pass(null, null); }

    private synchronized Answers region(long key, int changes) {
        var answers = regions.get(key);
        return answers != null && answers.changes == changes ? answers : null;
    }

    /** Number of a biome in this store, or -1 when there is no room for another one. */
    private synchronized int number(Holder<Biome> biome) {
        Integer known = numbers.get(biome);
        if (known != null) return known;
        var all = biomes;
        if (all.length > BIOME_MASK) return -1;
        all = java.util.Arrays.copyOf(all, all.length + 1);
        all[all.length - 1] = biome;
        biomes = all;
        numbers.put(biome, all.length - 1);
        return all.length - 1;
    }

    private synchronized void keep(long key, Answers origin, Answers answers) {
        if (tileChanges != null && answers.changes != tileChanges.getAsInt()) return;
        var now = regions.get(key);
        // Another worker published this ground meanwhile. Both asked the same source.
        if (now != null && now != origin && now.changes == answers.changes) answers.addAll(now);
        regions.put(key, answers);
        bytes += answers.bytes() - (now == null ? 0 : now.bytes());
        for (var oldest = regions.entrySet().iterator(); bytes > CAPACITY_BYTES && oldest.hasNext();) {
            bytes -= oldest.next().getValue().bytes();
            oldest.remove();
        }
    }

    synchronized String diagnostics() {
        return "crownHits=" + hits.sum() + ",crownLoads=" + loads.sum() + ",crownRegions=" + regions.size()
                + ",crownBytes=" + bytes;
    }

    static final class Pass implements BiomeManager.NoiseBiomeSource, AutoCloseable {
        private final ClientTerrainSampler context;
        private final PredictionCrownBiomes store;
        private final BiomeManager manager;
        private final int lowest;
        private final Long2ObjectOpenHashMap<Region> touched = new Long2ObjectOpenHashMap<>();
        private final IdentityHashMap<Holder<Biome>, Integer> indices = new IdentityHashMap<>();
        private Region region;
        private int changes;
        private Holder<Biome> last;
        private Integer lastIndex;
        private long hits, loads;

        private Pass(ClientTerrainSampler context, PredictionCrownBiomes store) {
            this.context = context;
            this.store = store;
            // Match PredictionDecorationLevel.getBiome at the snow position. The
            // seeded block lookup may choose another quart on a 3D biome boundary.
            manager = context == null ? null
                    : new BiomeManager(this, BiomeManager.obfuscateSeed(context.profile().seed()));
            lowest = context == null ? 0 : (context.profile().minY() >> 2) - 1;
        }

        /**
         * Index of the biome that decides the weather in this block, -1 when the palette lacks it.
         * @param palette index of each biome name; the same one for the whole pass
         * @param column name to use where the source has no named biome
         */
        int index(BlockPos pos, Map<String, Integer> palette, String column) {
            var biome = manager == null ? null : manager.getBiome(pos);
            if (biome == null) return palette.getOrDefault(column, -1);
            if (biome != last) {
                lastIndex = indices.computeIfAbsent(biome, b -> b.unwrapKey()
                        .map(key -> palette.getOrDefault(key.location().toString(), -1)).orElse(null));
                last = biome;
            }
            return lastIndex == null ? palette.getOrDefault(column, -1) : lastIndex;
        }

        @Override public Holder<Biome> getNoiseBiome(int x, int y, int z) {
            int level = y - lowest;
            if (store == null || level < 0 || level >= 1 << LEVEL_BITS) return ask(x, y, z);
            if (store.tileChanges != null) {
                int current = store.tileChanges.getAsInt();
                if (current != changes) {
                    changes = current;
                    touched.clear();
                    region = null;
                }
            }
            long key = (long) (x >> REGION_BITS) << 32 | (z >> REGION_BITS) & 0xffffffffL;
            var here = region;
            if (here == null || here.key != key) {
                here = touched.get(key);
                if (here == null) touched.put(key, here = new Region(key, store.region(key, changes)));
                region = here;
            }
            int cell = (level << REGION_BITS | z & SIDE_MASK) << REGION_BITS | x & SIDE_MASK;
            int known = here.answers == null ? -1 : here.answers.get(cell);
            if (known >= 0) { hits++; return store.biomes[known]; }
            var biome = ask(x, y, z);
            int number = biome == null ? -1 : store.number(biome);
            if (number >= 0) here.put(cell, number, changes);
            return biome;
        }

        private Holder<Biome> ask(int x, int y, int z) {
            PredictionSnowCover.check();
            loads++;
            var biome = context.noiseBiome(x, y, z);
            // The tile may have expired while its source was working. Its weather is not read any more then.
            PredictionSnowCover.check();
            return biome;
        }

        @Override public void close() {
            if (store == null) return;
            store.hits.add(hits);
            store.loads.add(loads);
            for (var each : touched.values())
                if (each.answers != each.origin) store.keep(each.key, each.origin, each.answers);
        }
    }

    /** One pass's view of a region: the published answers until it has one of its own to add. */
    private static final class Region {
        final long key;
        final Answers origin;
        Answers answers;

        Region(long key, Answers origin) {
            this.key = key;
            this.origin = origin;
            answers = origin;
        }

        void put(int cell, int number, int changes) {
            if (answers == origin) answers = origin == null ? new Answers(changes) : new Answers(origin);
            answers.put(cell, number);
        }
    }

    /** Open table of answers, never written once published. The sign bit marks a used slot. */
    private static final class Answers {
        final int changes;
        private int[] slots;
        private int size;

        Answers(int changes) { this.changes = changes; slots = new int[192]; }
        Answers(Answers from) { changes = from.changes; slots = from.slots.clone(); size = from.size; }

        long bytes() { return 144L + 4L * slots.length; }

        private static int slot(int cell, int length) {
            return (int) ((cell * 0x9E3779B1L & 0xffffffffL) * length >>> 32);
        }

        int get(int cell) {
            var slots = this.slots;
            for (int at = slot(cell, slots.length); slots[at] != 0; at = at + 1 == slots.length ? 0 : at + 1)
                if ((slots[at] & Integer.MAX_VALUE) >>> BIOME_BITS == cell) return slots[at] & BIOME_MASK;
            return -1;
        }

        void put(int cell, int number) {
            if ((size + 1) * 4L > slots.length * 3L) {
                var old = slots;
                slots = new int[old.length + (old.length >> 1)];
                size = 0;
                for (int slot : old) if (slot != 0) insert(slot);
            }
            insert(Integer.MIN_VALUE | cell << BIOME_BITS | number);
        }

        void addAll(Answers other) {
            for (int slot : other.slots)
                if (slot != 0 && get((slot & Integer.MAX_VALUE) >>> BIOME_BITS) < 0)
                    put((slot & Integer.MAX_VALUE) >>> BIOME_BITS, slot & BIOME_MASK);
        }

        private void insert(int entry) {
            int at = slot((entry & Integer.MAX_VALUE) >>> BIOME_BITS, slots.length);
            while (slots[at] != 0) at = at + 1 == slots.length ? 0 : at + 1;
            slots[at] = entry;
            size++;
        }
    }
}
