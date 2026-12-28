package dev.xantha.vss.client.prediction;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import it.unimi.dsi.fastutil.ints.Int2LongOpenHashMap;
import static java.lang.invoke.MethodType.methodType;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import net.minecraft.world.level.block.state.BlockState;
import java.util.ArrayList;
import java.util.Arrays;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.shorts.ShortArrayList;
import net.minecraft.world.level.block.Blocks;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongPredicate;
import java.util.function.Supplier;
import net.minecraft.core.BlockPos;
import net.minecraft.tags.BlockTags;

/** Chunk-local fine occupancy weights shared by aligned prediction LODs. */
final class PredictionFarProjection {
    private static final int CHUNK = 16;
    private static final int FINE = 4;
    private static final long CACHE_BYTES = 8L << 20;
    private final PredictionSharedCache<TemplateKey, Geometry> templates =
            new PredictionSharedCache<>(512, CACHE_BYTES, Geometry::bytes);
    private final PredictionSharedCache<OccupancyKey, Occupancy> resolved =
            new PredictionSharedCache<>(4096, CACHE_BYTES, Occupancy::bytes);
    private final PredictionSharedCache<ReductionKey, PredictionVoxyBoxes> reductions =
            new PredictionSharedCache<>(4096, CACHE_BYTES, PredictionVoxyBoxes::bytes);
    private final AtomicLong ids = new AtomicLong();
    private final PredictionSharedCache<Phase, Stencil> stencils =
            new PredictionSharedCache<>(2048, CACHE_BYTES, Stencil::bytes);
    // A collision can only cause early admission or eviction. Cache lookup still compares every placement.
    private final java.util.concurrent.atomic.AtomicIntegerArray seen = new java.util.concurrent.atomic.AtomicIntegerArray(65536);
    private final java.util.concurrent.atomic.LongAdder bypasses = new java.util.concurrent.atomic.LongAdder();

    private boolean repeated(int hash) {
        int mixed = hash * 0x9e3779b9;
        int slot = mixed >>> 16;
        int tag = (mixed & 65535) + 1;
        return seen.get(slot) == tag || seen.getAndSet(slot, tag) == tag;
    }

    private record TemplateKey(PredictionFarDecoration.Template template, int rotation) {
        @Override public boolean equals(Object other) {
            return other instanceof TemplateKey k && template == k.template && rotation == k.rotation;
        }
        @Override public int hashCode() {
            return System.identityHashCode(template) * 31 + rotation;
        }
    }

    /** Sort by horizontal column once, preserving source order within a column. */
    private static final class Geometry {
        final PredictionFarDecoration.Span[] spans;
        final int[] logIndices;
        final int[] logs;
        final int[] stateIds;
        final boolean[] wood;
        final int minX, minZ, maxX, maxZ;

        Geometry(List<PredictionFarDecoration.Span> source) {
            spans = source.toArray(PredictionFarDecoration.Span[]::new);
            Arrays.sort(spans, Comparator.comparingInt(PredictionFarDecoration.Span::z)
                    .thenComparingInt(PredictionFarDecoration.Span::x));
            int x0 = Integer.MAX_VALUE, z0 = Integer.MAX_VALUE;
            int x1 = Integer.MIN_VALUE, z1 = Integer.MIN_VALUE;
            var groundLogs = new it.unimi.dsi.fastutil.ints.IntArrayList();
            logIndices = new int[spans.length];
            stateIds = new int[spans.length];
            wood = new boolean[spans.length];
            Arrays.fill(logIndices, -1);
            for (int i = 0; i < spans.length; i++) {
                var s = spans[i];
                stateIds[i] = net.minecraft.world.level.block.Block.getId(s.state());
                wood[i] = s.state().is(BlockTags.LOGS);
                x0 = Math.min(x0, s.x());
                x1 = Math.max(x1, s.x());
                z0 = Math.min(z0, s.z());
                z1 = Math.max(z1, s.z());
                if (s.bottom() == 0 && wood[i]) {
                    logIndices[i] = groundLogs.size();
                    groundLogs.add(i);
                }
            }
            logs = groundLogs.toIntArray();
            minX = x0; minZ = z0; maxX = x1; maxZ = z1;
        }

        int start(int z) {
            int low = 0, high = spans.length;
            while (low < high) {
                int middle = (low + high) >>> 1;
                if (spans[middle].z() < z) low = middle + 1;
                else high = middle;
            }
            return low;
        }

        long bytes() { return 96L + spans.length * 64L + logs.length * 4L; }
    }

    /** Exact placement identity after live capture, range and ground checks. */
    private record Placement(TemplateKey template, int x, int y, int z, int[] extensions) {
        @Override public boolean equals(Object other) {
            return other instanceof Placement p && template.equals(p.template) && x == p.x && y == p.y
                    && z == p.z && Arrays.equals(extensions, p.extensions);
        }
        @Override public int hashCode() {
            int hash = ((template.hashCode() * 31 + x) * 31 + y) * 31 + z;
            return hash * 31 + Arrays.hashCode(extensions);
        }
        long bytes() { return 80L + (extensions == null ? 0 : 16L + extensions.length * 4L); }
    }

    private record OccupancyKey(List<Placement> placements) { }
    private record Occupancy(long id, Long2ObjectOpenHashMap<FineCell> cells, long spans, long bytes) { }

    // Keep the second state alone until a third occurs. Replay the first
    // insertion into the same map so collisions, growth and ties are unchanged.
    static final class Masks {
        private final int second;
        private long mask;
        private Spill spill;

        Masks(int second, long mask) {
            this.second = second;
            this.mask = mask;
        }

        // Read the map's occupied slots in fast-iterator order, without
        // allocating an iterator and entry for each small palette.
        private static final class Spill extends Int2LongOpenHashMap {
            Spill() { super(2); }
            int previous(int end) {
                while (--end >= 0 && key[end] == 0) { }
                return end;
            }
            int first() { return containsNullKey ? n : previous(n); }
            int state(int i) { return key[i]; }
            long bits(int i) { return value[i]; }
        }

        long get(int state) {
            return spill != null ? spill.get(state) : state == second ? mask : 0;
        }

        // Wood support can overlap, even though ownership masks are disjoint.
        void add(int state, long bits) {
            if (spill == null) {
                if (state == second) {
                    mask |= bits;
                    return;
                }
                spill = new Spill();
                spill.put(second, mask);
            }
            spill.put(state, spill.get(state) | bits);
        }

        int size() { return spill == null ? 1 : spill.size(); }
        int first() { return spill == null ? 0 : spill.first(); }
        int previous(int end) { return spill == null ? -1 : spill.previous(end); }
        int state(int slot) { return spill == null ? second : spill.state(slot); }
        long bits(int slot) { return spill == null ? mask : spill.bits(slot); }

        Masks copy() {
            var copy = new Masks(second, mask);
            if (spill != null) copy.spill = (Spill)spill.clone();
            return copy;
        }
    }

    /** A 4x4x4 cell has exactly 64 fine positions. Store ownership per material
     * so both coarsening and finer subdivision use the original voxel union. */
    static class FineCell {
        long occupied;
        long logs;
        int logState;
        Masks otherLogs;
        int firstState;
        long firstMask;
        Masks otherMasks;
        private boolean borrowed;

        void reset() {
            occupied = logs = firstMask = 0;
            otherLogs = null;
            otherMasks = null;
            borrowed = false;
        }

        void add(int state, boolean wood, int x, int z, int bottom, int top) {
            int bit = (z * FINE + x) * FINE + bottom;
            long mask = ((1L << (top - bottom)) - 1) << bit;
            if (wood) log(state, mask);
            merge(state, mask);
        }

        void overlay(FineCell source) {
            // Even fully hidden wood contributes support without changing voxel ownership.
            if (source.logs != 0) log(source.logState, source.logs);
            var wood = source.otherLogs;
            if (wood != null) for (int i = wood.first(); i >= 0; i = wood.previous(i))
                log(wood.state(i), wood.bits(i));
            if ((source.occupied & ~occupied) == 0) return;
            if (occupied == 0) {
                occupied = source.occupied;
                firstState = source.firstState;
                firstMask = source.firstMask;
                // Stencil fragments are immutable after publication. Detach only
                // when another placement adds to the secondary palette.
                if (source.otherMasks != null) {
                    borrowed = source instanceof Fragment;
                    otherMasks = borrowed ? source.otherMasks : source.otherMasks.copy();
                }
                return;
            }
            merge(source.firstState, source.firstMask);
            if (source.otherMasks == null || (source.occupied & ~occupied) == 0) return;
            var masks = source.otherMasks;
            for (int i = masks.first(); i >= 0; i = masks.previous(i))
                merge(masks.state(i), masks.bits(i));
        }

        // Keep support even when an earlier overlapping leaf owns the same bit.
        void log(int state, long mask) {
            // Adjacent subdivisions may contain different species or branch axes.
            if (logs == 0) logState = state;
            if (state == logState) logs |= mask;
            else if (otherLogs == null) otherLogs = new Masks(state, mask);
            else otherLogs.add(state, mask);
        }

        void merge(int state, long mask) {
            mask &= ~occupied;
            if (mask == 0) return;
            if (occupied == 0) firstState = state;
            if (state == firstState) firstMask |= mask;
            else if (otherMasks == null) otherMasks = new Masks(state, mask);
            else {
                if (borrowed) {
                    otherMasks = otherMasks.copy();
                    borrowed = false;
                }
                otherMasks.add(state, mask);
            }
            occupied |= mask;
        }

        private static int layers(long mask, int offset) {
            mask |= mask >>> 32;
            mask |= mask >>> 16;
            mask |= mask >>> 8;
            mask |= mask >>> 4;
            int bits = (int)mask & 15;
            return offset < 0 ? bits >>> -offset : bits << offset;
        }

        int logFootprint() {
            long bits = logs;
            var wood = otherLogs;
            if (wood != null) for (int i = wood.first(); i >= 0; i = wood.previous(i)) bits |= wood.bits(i);
            return footprint(bits);
        }

        private static int footprint(long bits) {
            // Collapse the four Y bits of each column before extracting X/Z.
            bits |= bits >>> 2;
            bits |= bits >>> 1;
            return (int)Long.compress(bits, 0x1111111111111111L);
        }

        void vote(PredictionFarDecoration.MaterialVotes votes, long mask, int offset, int patch) {
            if ((logs & mask) != 0) votes.log(logState, layers(logs & mask, offset), patch, footprint(logs & mask));
            var support = otherLogs;
            if (support != null) for (int i = support.first(); i >= 0; i = support.previous(i)) {
                long wood = support.bits(i) & mask;
                if (wood != 0) votes.log(support.state(i), layers(wood, offset), patch, footprint(wood));
            }
            long bits = firstMask & mask;
            votes.addStateWeight(firstState, Long.bitCount(bits), layers(bits, offset), patch, footprint(bits));
            var masks = otherMasks;
            if (masks != null) for (int i = masks.first(); i >= 0; i = masks.previous(i)) {
                bits = masks.bits(i) & mask;
                votes.addStateWeight(masks.state(i), Long.bitCount(bits), layers(bits, offset), patch, footprint(bits));
            }
        }

        int singleState(long bit) {
            if ((firstMask & bit) != 0) return firstState;
            var masks = otherMasks;
            for (int i = masks.first(); i >= 0; i = masks.previous(i))
                if ((masks.bits(i) & bit) != 0) return masks.state(i);
            throw new IllegalStateException("Missing occupied state");
        }

        long bytes() {
            return 80L + (otherMasks == null ? 0 : 96L + otherMasks.size() * 16L)
                    + (otherLogs == null ? 0 : 96L + otherLogs.size() * 16L);
        }
    }

    private static long[] subdivisionMasks(int step) {
        int axis = FINE / step;
        var masks = new long[axis * axis * axis];
        for (int z = 0; z < FINE; z++) for (int x = 0; x < FINE; x++) for (int y = 0; y < FINE; y++) {
            int index = ((z / step) * axis + x / step) * axis + y / step;
            masks[index] |= 1L << ((z * FINE + x) * FINE + y);
        }
        return masks;
    }

    private static final long[] MASKS_1 = subdivisionMasks(1);
    private static final long[] MASKS_2 = subdivisionMasks(2);
    private record ReductionKey(long id, int step, int bx, int bz) { }

    private record Phase(TemplateKey template, int x, int y, int z) { }
    private static final class Fragment extends FineCell {
        final int x, y, z;
        int spans;

        Fragment(long pos) {
            x = BlockPos.getX(pos);
            y = BlockPos.getY(pos);
            z = BlockPos.getZ(pos);
        }
    }
    private record Stencil(Fragment[] fragments, long bytes) { }

    // One synchronous pass. Neither the reusable position tables nor mutable
    // chunk cells may escape into a cached occupancy or a continuation.
    private static final class Scratch {
        final Map<Phase, Stencil> local = new HashMap<>();
        Long2ObjectOpenHashMap<Fragment> fragments;
        Long2ObjectOpenHashMap<FineCell> chunk;
        final ArrayList<FineCell> pool = new ArrayList<>();
        int used;

        private static <T> Long2ObjectOpenHashMap<T> reset(Long2ObjectOpenHashMap<T> table) {
            if (table == null) return new Long2ObjectOpenHashMap<>();
            table.clear();
            // A grown table iterates differently even after clear(). Starting at the
            // size of a new one preserves packed box ordering.
            table.trim(it.unimi.dsi.fastutil.Hash.DEFAULT_INITIAL_SIZE);
            return table;
        }

        Long2ObjectOpenHashMap<FineCell> startChunk() {
            used = 0;
            return chunk = reset(chunk);
        }

        FineCell nextCell() {
            if (used == pool.size()) pool.add(new FineCell());
            var cell = pool.get(used++);
            cell.reset();
            return cell;
        }
    }

    // A 4-block grid divides every chunk. The 64 possible alignments preserve the fine
    // material masks used by all five LODs, even for overlapping trees and clipped crowns.
    private static Stencil project(Phase phase, Geometry geometry, Runnable check, Scratch scratch) {
        var cells = scratch.fragments = Scratch.reset(scratch.fragments);
        for (int i=0; i<geometry.spans.length; i++) {
            if ((i & 255)==0) check.run();
            var span = geometry.spans[i];
            int x=phase.x+span.x(), z=phase.z+span.z();
            int bottom=phase.y+span.bottom(), top=phase.y+span.top();
            for (int y=bottom & -FINE; y<top; y+=FINE) {
                long pos=BlockPos.asLong(x & -FINE,y,z & -FINE);
                var cell=cells.get(pos);
                if (cell==null) cells.put(pos,cell=new Fragment(pos));
                if (y<=bottom) cell.spans++;
                cell.add(geometry.stateIds[i],geometry.wood[i],x & 3,z & 3,Math.max(y,bottom)-y,Math.min(y+FINE,top)-y);
            }
        }
        var fragments=new Fragment[cells.size()];
        int index=0;
        long bytes=96;
        for (var cell : cells.values()) {
            fragments[index++]=cell;
            bytes+=48+cell.bytes();
        }
        return new Stencil(fragments,bytes);
    }

    private Occupancy resolve(List<Placement> placements, Map<TemplateKey, Geometry> geometryByTemplate,
                              Scratch scratch, Runnable check, boolean retain) {
        var cells = retain ? new Long2ObjectOpenHashMap<FineCell>() : scratch.startChunk();
        long spans = 0, bytes = 96;
        for (var placement : placements) {
            check.run();
            if (retain) bytes += placement.bytes();
            var geometry = geometryByTemplate.get(placement.template);
            if (placement.extensions == null && geometry.spans.length >= 8) {
                var phase = new Phase(placement.template, placement.x & 3, placement.y & 3, placement.z & 3);
                var stencil = scratch.local.get(phase);
                if (stencil == null) {
                    stencil = stencils.get(phase, () -> project(phase, geometry, check, scratch), check);
                    scratch.local.put(phase, stencil);
                }
                for (var fragment : stencil.fragments) {
                    int x=(placement.x & -FINE)+fragment.x, z=(placement.z & -FINE)+fragment.z;
                    if (x<0 || x>=CHUNK || z<0 || z>=CHUNK) continue;
                    long pos=BlockPos.asLong(x,(placement.y & -FINE)+fragment.y,z);
                    var cell=cells.get(pos);
                    if (cell==null) cells.put(pos,cell=retain ? new FineCell() : scratch.nextCell());
                    cell.overlay(fragment);
                    spans+=fragment.spans;
                }
                continue;
            }
            int end = geometry.start(CHUNK - placement.z);
            for (int i = geometry.start(-placement.z); i < end; i++) {
                if ((i & 255) == 0) check.run();
                var span = geometry.spans[i];
                int x = placement.x + span.x(), z = placement.z + span.z();
                if (x < 0 || x >= CHUNK) continue;
                int bottom = placement.y + span.bottom(), top = placement.y + span.top();
                int log = geometry.logIndices[i];
                if (placement.extensions != null && log >= 0) bottom = placement.extensions[log];
                int sx = x / FINE * FINE, sz = z / FINE * FINE;
                int state = geometry.stateIds[i];
                boolean wood = geometry.wood[i];
                for (int y = Math.floorDiv(bottom, FINE) * FINE; y < top; y += FINE) {
                    long position = BlockPos.asLong(sx, y, sz);
                    var votes = cells.get(position);
                    if (votes == null) {
                        votes = retain ? new FineCell() : scratch.nextCell();
                        cells.put(position, votes);
                    }
                    votes.add(state, wood, x - sx, z - sz, Math.max(y, bottom) - y,
                            Math.min(y + FINE, top) - y);
                }
                spans++;
            }
        }
        if (!retain) return new Occupancy(0, cells, spans, 0);
        // Account for the retained placement identities, hash table and material masks.
        bytes += cells.size() * 32L;
        for (var cell : cells.values()) bytes += cell.bytes();
        return new Occupancy(ids.incrementAndGet(), cells, spans, bytes);
    }

    private PredictionVoxyBoxes reduce(Occupancy occupancy, int step, int bx, int bz, Runnable check) {
        if (step < FINE) return subdivide(occupancy, step, bx, bz, check);
        var cells = new Long2ObjectOpenHashMap<PredictionFarDecoration.MaterialVotes>();
        int processed = 0;
        var entries = occupancy.cells.long2ObjectEntrySet().fastIterator();
        while (entries.hasNext()) {
            var entry = entries.next();
            if ((processed++ & 63) == 0) check.run();
            long pos = entry.getLongKey();
            int x = BlockPos.getX(pos), y = BlockPos.getY(pos), z = BlockPos.getZ(pos);
            long target = BlockPos.asLong(x / step * step, Math.floorDiv(y, step) * step, z / step * step);
            var votes = cells.get(target);
            if (votes == null) {
                votes = new PredictionFarDecoration.MaterialVotes(step);
                cells.put(target, votes);
            }
            int patch = (z % step / FINE) * (step / FINE) + x % step / FINE;
            entry.getValue().vote(votes, -1L, Math.floorMod(y, step), patch);
        }
        return PredictionFarDecoration.packVotes(cells, CHUNK, step, bx, bz);
    }

    private PredictionVoxyBoxes subdivide(Occupancy occupancy, int step, int bx, int bz, Runnable check) {
        var exact = step == 1 ? new Long2IntOpenHashMap(occupancy.cells.size() * 16) : null;
        var states = new Long2ObjectOpenHashMap<PredictionFarDecoration.MaterialVotes>(step == 1 ? 0 : occupancy.cells.size() * 4);
        int axis = FINE / step;
        long[] masks = step == 1 ? MASKS_1 : MASKS_2;
        int processed = 0;
        var entries = occupancy.cells.long2ObjectEntrySet().fastIterator();
        while (entries.hasNext()) {
            var entry = entries.next();
            if ((processed++ & 63) == 0) check.run();
            long pos = entry.getLongKey();
            int x = BlockPos.getX(pos), y = BlockPos.getY(pos), z = BlockPos.getZ(pos);
            var fine = entry.getValue();
            for (int i = 0; i < masks.length; i++) {
                if ((fine.occupied & masks[i]) == 0) continue;
                int dy = i % axis * step;
                long target = BlockPos.asLong(x + i / axis % axis * step, y + dy, z + i / (axis * axis) * step);
                if (exact != null) exact.put(target, fine.singleState(masks[i]));
                else {
                    var votes = new PredictionFarDecoration.MaterialVotes(step);
                    fine.vote(votes, masks[i], -dy, 0);
                    votes.alignFootprints(i / axis % axis * step, i / (axis * axis) * step);
                    states.put(target, votes);
                }
            }
        }
        if (exact != null) return PredictionFarDecoration.packStates(exact.keySet().toLongArray(),
                p -> net.minecraft.world.level.block.Block.stateById(exact.get(p)), CHUNK, step);
        return PredictionFarDecoration.packVotes(states, CHUNK, step, bx, bz);
    }

    static boolean aligned(int x, int z, int span, int step) {
        return step > 0 && CHUNK % step == 0 && x % CHUNK == 0 && z % CHUNK == 0
                && span % CHUNK == 0;
    }

    // The fine view remains the ordinary feature list. Coarser views store
    // only one material per accepted cell and reuse the existing box index.
    record Levels(PredictionVoxyBoxes eight, PredictionVoxyBoxes sixteen, int bottom, int top,
                  PredictionPreviewGround.Surface surface, PredictionFarDecorations.Refresh refresh) {
        // Disk and display views contain only the finished geometry.
        Levels(PredictionVoxyBoxes eight, PredictionVoxyBoxes sixteen, int bottom, int top,
               PredictionPreviewGround.Surface surface) {
            this(eight, sixteen, bottom, top, surface, null);
        }
        // The process-local replay information is not part of a mesh or V13 content identity.
        @Override public boolean equals(Object value) {
            return value instanceof Levels that && bottom == that.bottom && top == that.top
                    && java.util.Objects.equals(surface, that.surface)
                    && eight.equals(that.eight) && sixteen.equals(that.sixteen);
        }
        @Override public int hashCode() {
            return java.util.Objects.hash(eight, sixteen, bottom, top, surface);
        }
        PredictionVoxyBoxes forStep(int step) { return step == 16 ? sixteen : eight; }
        long boxBytes() { return 40L + (refresh == null ? 0 : refresh.bytes()) + eight.bytes() + sixteen.bytes() + (surface == null ? 0 : surface.bytes()); }
        long indexBytes() { return PredictionVoxyFeatures.of(eight).bytes() + PredictionVoxyFeatures.of(sixteen).bytes(); }
        int count() { return eight.size() + sixteen.size(); }
    }
    record Views(PredictionVoxyBoxes fine, Levels levels) { }

    // A continuation owns only data. In particular Build has a worker callback,
    // a capture predicate and a terrain reference and must never escape a segment.
    static final class Regions {
        static final int SIDE = 256;
        // capture() permits offsets up to 24 blocks in either direction, including rotations.
        private static final int REACH = 24;
        final int across;
        private final Part[] parts;
        private final HashMap<TemplateKey, Geometry> geometry = new HashMap<>();
        private long bytes;
        int cursor;
        long woody;
        int[] gpuCandidates;
        PredictionNetherCanopy.Segment[] nether;

        // Patches compete for a column in grid order. A later region can
        // contain an earlier claim, even across a region boundary.
        record Site(long order, PredictionFarDecoration.Anchor anchor) {}
        final ArrayList<Site> sites = new ArrayList<>();

        Regions(int span) {
            across = Math.ceilDiv(span, SIDE);
            parts = new Part[(span / CHUNK) * (span / CHUNK)];
            bytes = 192L + 4L * parts.length;
        }

        // Roots in the outer halo belong to the nearest edge region. Clip
        // their output at the original tile boundary, never at a region edge.
        int owner(int dx, int dz) {
            return Math.clamp(dz / SIDE, 0, across-1) * across + Math.clamp(dx / SIDE, 0, across-1);
        }

        private record Input(long order, Placement placement) implements Comparable<Input> {
            @Override public int compareTo(Input other) { return Long.compare(order, other.order); }
        }

        private static final class Part implements Comparable<Part> {
            final int index;
            final int last;
            long first = Long.MAX_VALUE;
            ArrayList<Input> inputs = new ArrayList<>();
            long inputBytes = 64;
            long[] masks;

            Part(int index, int last) { this.index = index; this.last = last; }

            // The old LinkedHashMap first encounters chunks in grid, candidate,
            // then chunk Z/X order. That order also controls packed page boundaries.
            @Override public int compareTo(Part other) {
                int order = Long.compare(first, other.first);
                return order == 0 ? Integer.compare(index, other.index) : order;
            }
        }

        private void add(int index, int chunks, long order, Placement placement, Geometry value) {
            var part = parts[index];
            if (part == null) {
                int last = owner((index % chunks + 1)*CHUNK-1 + REACH, (index / chunks + 1)*CHUNK-1 + REACH);
                parts[index] = part = new Part(index, last);
                bytes += 64 + part.inputBytes;
            }
            if (geometry.putIfAbsent(placement.template, value) == null) bytes += 96 + value.bytes();
            part.first = Math.min(part.first, order);
            part.inputs.add(new Input(order, placement));
            long additional = 32 + placement.bytes();
            bytes += additional;
            part.inputBytes += additional;
        }

        // Includes the storage pinned by the continuation, even if some
        // template geometry is also still resident in the world cache.
        long retainedBytes() {
            long total = bytes + 40L + 96L * sites.size();
            if (gpuCandidates != null) total += 16L + 4L * gpuCandidates.length;
            if (nether != null) {
                total += 16L + 4L * nether.length;
                for (var segment : nether) if (segment != null)
                    total += 40L + segment.boxes().bytes() + 4L * segment.ends().length;
            }
            return total;
        }

        private void closeChunks(Build build) {
            var local = new Scratch();
            var placements = new ArrayList<Placement>();
            var masks = new LongArrayList();
            for (var part : parts) {
                if (part == null || part.last != cursor) continue;
                build.check.run();
                part.inputs.sort(null);
                placements.clear();
                for (var input : part.inputs) placements.add(input.placement);
                // Only the two frontier strips can still receive roots from
                // later regions. Release resolved placements before yielding.
                var occupancy = build.resolvePart(placements, geometry, local);
                part.inputs = null;
                masks.clear();
                var entries = occupancy.cells.long2ObjectEntrySet().fastIterator();
                while (entries.hasNext()) {
                    var e = entries.next();
                    long p = e.getLongKey();
                    int pos = BlockPos.getY(p) << 8 | BlockPos.getZ(p) << 4 | BlockPos.getX(p);
                    var cell = e.getValue();
                    material(masks, pos, cell.firstState, cell.firstMask);
                    var palette = cell.otherMasks;
                    if (palette != null) for (int i = palette.first(); i >= 0; i = palette.previous(i))
                        material(masks, pos, palette.state(i), palette.bits(i));
                }
                part.masks = masks.toLongArray();
                bytes += 16 + part.masks.length * 8L - part.inputBytes;
            }
            cursor++;
        }

        private static void material(LongArrayList masks, int pos, int state, long mask) {
            masks.add((long)pos << 32 | (state & 0xffffffffL));
            masks.add(mask);
        }
    }

    final class Build {
        private final int bx, bz, chunks, step;
        private final PredictionVoxySource.Tile ground;
        private final LongPredicate captured;
        private final Runnable check;
        private final Map<Integer, List<Placement>> inputs = new LinkedHashMap<>();
        private final Map<TemplateKey, Geometry> localGeometry = new HashMap<>();
        private final byte[] chunkVisibility;
        private final int[] supports;
        private final boolean[] supportKnown;
        long emitted;
        Regions regions;
        long order;

        Build(int bx, int bz, int span, int step, PredictionVoxySource.Tile ground,
              LongPredicate captured, Runnable check) {
            this.bx = bx;
            this.bz = bz;
            this.chunks = span / CHUNK;
            this.step = step;
            this.ground = ground;
            this.captured = captured;
            this.check = check;
            chunkVisibility = new byte[chunks * chunks];
            supports = ground == null ? null : new int[ground.columns().length];
            supportKnown = ground == null ? null : new boolean[ground.columns().length];
        }

        private int support(int x, int z) {
            int cx = Math.min(ground.axis() - 1, x / ground.step());
            int cz = Math.min(ground.axis() - 1, z / ground.step());
            int index = cz * ground.axis() + cx;
            if (!supportKnown[index]) {
                supports[index] = PredictionFarDecoration.solidTop(ground.columns()[index]);
                supportKnown[index] = true;
            }
            return supports[index];
        }

        void add(PredictionFarDecoration.Anchor anchor, int rotation,
                 Supplier<List<PredictionFarDecoration.Span>> rotated) {
            var key = new TemplateKey(anchor.model(), rotation);
            var geometry = localGeometry.computeIfAbsent(key,
                    k -> templates.get(k, () -> new Geometry(rotated.get()), check));
            if (geometry.spans.length == 0) return;
            int ax = anchor.x() - bx, az = anchor.z() - bz;
            int minX = Math.max(0, Math.floorDiv(ax + geometry.minX, CHUNK));
            int minZ = Math.max(0, Math.floorDiv(az + geometry.minZ, CHUNK));
            int maxX = Math.min(chunks - 1, Math.floorDiv(ax + geometry.maxX, CHUNK));
            int maxZ = Math.min(chunks - 1, Math.floorDiv(az + geometry.maxZ, CHUNK));
            for (int z = minZ; z <= maxZ; z++) for (int x = minX; x <= maxX; x++) {
                int index = z * chunks + x;
                if (chunkVisibility[index] == 0) {
                    long worldChunk = (long)(bx / CHUNK + x) << 32 | (bz / CHUNK + z) & 0xffffffffL;
                    chunkVisibility[index] = (byte)(captured.test(worldChunk) ? 2 : 1);
                }
                if (chunkVisibility[index] == 2) continue;
                int px = ax - x * CHUNK, pz = az - z * CHUNK;
                int[] extensions = null;
                if (ground != null) for (int i = 0; i < geometry.logs.length; i++) {
                    var log = geometry.spans[geometry.logs[i]];
                    int lx = px + log.x(), lz = pz + log.z();
                    if (lx < 0 || lx >= CHUNK || lz < 0 || lz >= CHUNK) continue;
                    int top = support(x * CHUNK + lx, z * CHUNK + lz);
                    if (top != Integer.MIN_VALUE && anchor.y() - top <= step && top < anchor.y()) {
                        if (extensions == null) {
                            extensions = new int[geometry.logs.length];
                            Arrays.fill(extensions, anchor.y());
                        }
                        extensions[i] = top;
                    }
                }
                var placement = new Placement(key, px, anchor.y(), pz, extensions);
                if (regions != null) regions.add(index, chunks, order, placement, geometry);
                else inputs.computeIfAbsent(index, ignored -> new ArrayList<>()).add(placement);
            }
        }

        private Occupancy resolvePart(List<Placement> placements, Map<TemplateKey, Geometry> geometry,
                                      Scratch local) {
            return resolve(placements, geometry, local, check, false);
        }

        boolean closeRegion() {
            // Fine terrain tiles normally fit in a single region. Keep the
            // subdivision path and its global packed-position sort intact.
            if (step < FINE) {
                if (++regions.cursor < regions.across * regions.across) return false;
                localGeometry.putAll(regions.geometry);
                for (var part : regions.parts) {
                    if (part == null) continue;
                    part.inputs.sort(null);
                    var list = new ArrayList<Placement>(part.inputs.size());
                    for (var input : part.inputs) list.add(input.placement);
                    inputs.put(part.index, list);
                }
                return true;
            }
            regions.closeChunks(this);
            return regions.cursor == regions.across * regions.across;
        }

        // One clipped union and one anchor selection for all display steps.
        // Aggregating an already packed 16-wide cell back to 4 creates plates.
        private int bottomY = Integer.MAX_VALUE, topY = Integer.MIN_VALUE;

        Views finishLevels(PredictionPreviewGround.Surface surface) {
            var fine = new PredictionVoxyBoxes.Builder();
            var middle = new PredictionVoxyBoxes.Builder();
            var far = new PredictionVoxyBoxes.Builder();
            var cells8 = new Long2LongOpenHashMap();
            var cells16 = new Long2LongOpenHashMap();
            if (regions != null) {
                // Keep the same map growth and iteration history as a whole-tile
                // pass. Material masks in each fine cell are disjoint: the max
                // of their sampled heights is the sample of their union.
                int n = 0;
                for (var part : regions.parts) if (part != null) regions.parts[n++] = part;
                Arrays.sort(regions.parts, 0, n);
                var cell = new FineCell();
                for (int i = 0; i < n; i++) {
                    check.run();
                    var part = regions.parts[i];
                    int ox = part.index % chunks * CHUNK, oz = part.index / chunks * CHUNK;
                    for (int j = 0; j < part.masks.length; j += 2) {
                        int p = (int)(part.masks[j] >> 32);
                        int x = ox + (p & 15), y = p >> 8, z = oz + (p >> 4 & 15);
                        cell.firstState = (int)part.masks[j];
                        cell.firstMask = cell.occupied = part.masks[j+1];
                        fineMaterial(fine, x, y, z, cell.firstState, cell.firstMask);
                        sample(cells8, cell, x, y, z, 8);
                        sample(cells16, cell, x, y, z, 16);
                    }
                    part.masks = null;
                    emit(cells8, middle, 8);
                    emit(cells16, far, 16);
                }
                return new Views(fine.build(), new Levels(middle.build(), far.build(), bottomY, topY, surface));
            }
            var local = new Scratch();
            for (var entry : inputs.entrySet()) {
                check.run();
                int ox = entry.getKey() % chunks * CHUNK, oz = entry.getKey() / chunks * CHUNK;
                var occupancy = resolve(entry.getValue(), localGeometry, local, check, false);
                emitted += occupancy.spans;
                var entries = occupancy.cells.long2ObjectEntrySet().fastIterator();
                while (entries.hasNext()) {
                    var e = entries.next();
                    long p = e.getLongKey();
                    int x = BlockPos.getX(p), y = BlockPos.getY(p), z = BlockPos.getZ(p);
                    var cell = e.getValue();
                    // Keep each material's real rows. Combining all horizontal
                    // footprints with all heights creates leaves in empty columns.
                    fineMaterial(fine, ox+x, y, oz+z, cell.firstState, cell.firstMask);
                    var palette = cell.otherMasks;
                    if (palette != null) for (int i = palette.first(); i >= 0; i = palette.previous(i))
                        fineMaterial(fine, ox+x, y, oz+z, palette.state(i), palette.bits(i));
                    sample(cells8, cell, ox+x, y, oz+z, 8);
                    sample(cells16, cell, ox+x, y, oz+z, 16);
                }
                emit(cells8, middle, 8);
                emit(cells16, far, 16);
            }
            return new Views(fine.build(), new Levels(middle.build(), far.build(), bottomY, topY, surface));
        }

        // Equal vertical masks on neighbouring columns share a box.
        private static void fineMaterial(PredictionVoxyBoxes.Builder fine, int x, int y, int z, int id, long bits) {
            var state = net.minecraft.world.level.block.Block.stateById(id);
            while (bits != 0) {
                int at = Long.numberOfTrailingZeros(bits) / 4;
                int left = at % 4, row = at / 4;
                int layers = (int)(bits >>> (at * 4)) & 15;
                int right = left + 1;
                while (right < 4 && ((bits >>> ((row * 4 + right) * 4)) & 15) == layers) right++;
                int width = (right - left) * 4;
                long mask = (1L << width) - 1;
                long pattern = bits >>> (at * 4) & mask;
                int next = row;
                while (next < 4) {
                    int shift = (next * 4 + left) * 4;
                    if ((bits >>> shift & mask) != pattern) break;
                    bits &= ~(mask << shift);
                    next++;
                }
                while (layers != 0) {
                    int start = Integer.numberOfTrailingZeros(layers);
                    int end = start + Integer.numberOfTrailingZeros(~(layers >>> start));
                    fine.add(x+left, y+start, z+row, x+right, y+end, z+next, state);
                    layers &= -1 << end;
                }
            }
        }

        // Preserve the actual material and height of the selected fine
        // column, including the support immediately below a snow layer.
        private void sample(Long2LongOpenHashMap cells, FineCell cell, int x, int y, int z, int size) {
            int q = PredictionFarDecoration.probe(Math.floorDiv(bx+x, size), Math.floorDiv(bz+z, size), size);
            int dx = (q & 65535) - x % size, dz = (q >>> 16) - z % size;
            if (dx < 0 || dx >= FINE || dz < 0 || dz >= FINE) return;
            long column = cell.occupied & (15L << ((dz * 4 + dx) * 4));
            if (column == 0) return;
            long bit = Long.highestOneBit(column);
            int top = y + (Long.numberOfTrailingZeros(bit) & 3) + 1;
            int bottom = y & -size;
            long key = BlockPos.asLong(x & -size, bottom, z & -size);
            long value = ((long)(top - bottom) << 32) | (cell.singleState(bit) & 0xffffffffL);
            if (value > cells.get(key)) cells.put(key, value);
        }

        // V13 stores only the aligned origin and material of each level cell.
        private void emit(Long2LongOpenHashMap cells, PredictionVoxyBoxes.Builder output, int size) {
            var entries = cells.long2LongEntrySet().fastIterator();
            while (entries.hasNext()) {
                var e = entries.next();
                long key = e.getLongKey();
                int x = BlockPos.getX(key), y = BlockPos.getY(key), z = BlockPos.getZ(key);
                bottomY = Math.min(bottomY, y);
                topY = Math.max(topY, y + size);
                output.add(x, y, z, x+size, y+size, z+size,
                        net.minecraft.world.level.block.Block.stateById((int)e.getLongValue()));
            }
            cells.clear();
        }

        PredictionVoxyBoxes finish() {
            var output = new ArrayList<PredictionVoxySource.Box>();
            var local = new Scratch();
            for (var entry : inputs.entrySet()) {
                check.run();
                int x = entry.getKey() % chunks * CHUNK, z = entry.getKey() / chunks * CHUNK;
                var placements = entry.getValue();
                PredictionVoxyBoxes boxes;
                if (!repeated(placements.hashCode())) {
                    bypasses.increment();
                    var occupancy = resolve(placements, localGeometry, local, check, false);
                    emitted += occupancy.spans;
                    boxes = reduce(occupancy, step, bx + x, bz + z, check);
                } else {
                    var key = new OccupancyKey(List.copyOf(placements));
                    var occupancy = resolved.get(key, () -> resolve(key.placements, localGeometry, local, check, true), check);
                    emitted += occupancy.spans;
                    boxes = reductions.get(new ReductionKey(occupancy.id, step, bx + x, bz + z),
                            () -> reduce(occupancy, step, bx + x, bz + z, check), check);
                }
                for (var b : boxes) output.add(new PredictionVoxySource.Box(x + b.minX(), b.minY(),
                        z + b.minZ(), x + b.maxX(), b.maxY(), z + b.maxZ(), b.state()));
            }
            // Preserve the original tile-wide packed position ordering across chunk boundaries.
            output.sort(Comparator.comparingLong(b -> BlockPos.asLong(b.minX(), b.minY(), b.minZ())));
            check.run();
            return PredictionVoxyBoxes.of(output);
        }
    }

    Map<String, Object> statistics() {
        return Map.of("templateGeometry", templates.statistics(), "resolvedChunks", resolved.statistics(),
                "lodReductions", reductions.statistics(), "templateStencils", stencils.statistics(),
                "firstVisitBypasses", bypasses.sum());
    }

    /**
     * The mapper belongs to the render engine, not to the prediction worker or the disk cache.
     * Link only public Voxy methods. The source scopes paired results to one mapper.
     * A worker keeps the buffers and opens them for one section or face at a time.
     */
    static final class NativeMip {
        private static final java.lang.invoke.MethodHandle CREATE, DATA, POSITION, COUNT, REDUCE, GET, ID, STATE;
        static {
            try {
                var lookup = java.lang.invoke.MethodHandles.publicLookup();
                var section = Class.forName("me.cortex.voxy.common.voxelization.VoxelizedSection");
                var mipper = Class.forName("me.cortex.voxy.common.voxelization.WorldVoxilizedSectionMipper");
                var mapper = Class.forName("me.cortex.voxy.common.world.other.Mapper");
                CREATE = lookup.unreflect(section.getMethod("createEmpty")).asType(methodType(Object.class));
                DATA = lookup.unreflectGetter(section.getField("section")).asType(methodType(long[].class, Object.class));
                POSITION = lookup.unreflect(section.getMethod("setPosition", int.class, int.class, int.class))
                        .asType(methodType(void.class, Object.class, int.class, int.class, int.class));
                COUNT = lookup.unreflectSetter(section.getField("lvl0NonAirCount"))
                        .asType(methodType(void.class, Object.class, int.class));
                REDUCE = lookup.unreflect(mipper.getMethod("mipSection", section, mapper))
                        .asType(methodType(void.class, Object.class, Object.class));
                GET = lookup.unreflect(section.getMethod("get", int.class, int.class, int.class, int.class))
                        .asType(methodType(long.class, Object.class, int.class, int.class, int.class, int.class));
                ID = lookup.unreflect(mapper.getMethod("getBlockId", long.class));
                STATE = lookup.unreflect(mapper.getMethod("getBlockStateFromBlockId", int.class))
                        .asType(methodType(BlockState.class, Object.class, int.class));
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException("Cannot bind Voxy section reduction", e);
            }
        }

        // List capacity a worker keeps between sections, in elements.
        private static final int RETAINED = 65536;
        private Object mapper;
        private long air;
        // Every cube rewrites all of it: its blocks here, the coarser levels in Voxy's own reduction.
        private final Object section;
        private final long[] words;
        private final IntArrayList hits = new IntArrayList();
        private final PredictionVoxyMaterials palette;

        NativeMip(PredictionVoxyMaterials palette) {
            this.palette = palette;
            Arrays.fill(first, -1);
            try {
                section = CREATE.invokeExact();
                words = (long[]) DATA.invokeExact(section);
            } catch (Throwable t) { throw failure(t); }
        }

        NativeMip open(Object mapper, long air) {
            this.mapper = mapper;
            this.air = air;
            return this;
        }

        /** Also after a failure in the middle of a page. */
        void close() {
            clearEntries();
            mapper = null;
            hits.clear();
            hits.trim(RETAINED);
            entries.trim(RETAINED);
            next.trim(RETAINED);
        }

        private static RuntimeException failure(Throwable t) {
            if (t instanceof Error error) throw error;
            if (t instanceof RuntimeException runtime) return runtime;
            return new IllegalStateException("Voxy section reduction failed", t);
        }

        static final int PAGE = 128;
        private static final int CUBES = PAGE / CHUNK;
        // The boxes of every cube of a page share these two lists: next is the following entry of the same cube, or -1.
        private final LongArrayList entries = new LongArrayList();
        private final IntArrayList next = new IntArrayList();
        private final int[] first = new int[CUBES*CUBES*CUBES], last = new int[first.length];
        private final java.util.BitSet active = new java.util.BitSet(first.length);
        private final IntArrayList touched = new IntArrayList();

        private void clearEntries() {
            for(int i=0;i<touched.size();i++)first[touched.getInt(i)]=-1;
            touched.clear();
            active.clear();
            entries.clear();
            next.clear();
        }

        // Bits 0..11 hold the three coordinates, bit 12 the level and bit 13 log provenance.
        // Keep the native long intact, including light, fill, species and biome.
        static final int STRUCTURE_LOG = 1 << 13;
        record Page(short[] positions, long[] values) {
            long bytes() { return 10L*values.length+320; }
        }
        private final ShortArrayList positions =
                new ShortArrayList();
        private final LongArrayList values =
                new LongArrayList();

        // Query the page tree once for up to 512 native cubes. Preserve the
        // publication order inside each cube, including crossing boxes.
        Page page(PredictionVoxySource.Tile tile, int x, int y, int z,
                  int xMin,int yMin,int zMin,int xMax,int yMax,int zMax) {
            tile.featureIndex().intersect(x+xMin,y+yMin,z+zMin,x+xMax,y+yMax,z+zMax,hits);
            if (hits.isEmpty()) return null;
            positions.clear();
            values.clear();
            var boxes=tile.boxes();
            for (int i=0;i<hits.size();i++) {
                int id=hits.getInt(i);
                int x0=Math.max(xMin,boxes.coordinate(id,0)-x), y0=Math.max(yMin,boxes.coordinate(id,1)-y);
                int z0=Math.max(zMin,boxes.coordinate(id,2)-z);
                int x1=Math.min(xMax,boxes.coordinate(id,3)-x)-1, y1=Math.min(yMax,boxes.coordinate(id,4)-y)-1;
                int z1=Math.min(zMax,boxes.coordinate(id,5)-z)-1;
                for (int dy=y0&-16;dy<=y1;dy+=16) for (int dz=z0&-16;dz<=z1;dz+=16)
                    for (int dx=x0&-16;dx<=x1;dx+=16) {
                        int slot=(dy<<2)|(dz>>1)|(dx>>4), entry=entries.size();
                        if(first[slot]<0) {touched.add(slot);first[slot]=entry;}
                        else next.set(last[slot],entry);
                        last[slot]=entry;
                        if(!active.get(slot)) {
                            var state=boxes.state(id);
                            if(PredictionVegetationTraits.leaves(state)||state.is(BlockTags.LOGS)
                                    ||state.is(Blocks.SNOW))active.set(slot);
                        }
                        int bounds=Math.max(0,x0-dx) | Math.max(0,y0-dy)<<4 | Math.max(0,z0-dz)<<8
                                | Math.min(15,x1-dx)<<12 | Math.min(15,y1-dy)<<16 | Math.min(15,z1-dz)<<20;
                        entries.add((long)id<<32 | bounds);
                        next.add(-1);
                    }
            }
            for(int i=0;i<touched.size();i++) {
                int slot=touched.getInt(i);
                if (active.get(slot)) {
                    int dx=(slot&7)<<4, dz=((slot>>3)&7)<<4, dy=(slot>>6)<<4;
                    reduce(tile,x+dx,y+dy,z+dz,first[slot]);
                    for (int level=3;level<=4;level++) {
                        int edge=16>>level;
                        for (int j=0;j<edge;j++) for (int k=0;k<edge;k++) for (int u=0;u<edge;u++) {
                            long word=cell(level,u,j,k);
                            BlockState material=state(word);
                            if (material==null) continue;
                            int px=dx+(u<<level), py=dy+(j<<level), pz=dz+(k<<level);
                            if (!PredictionVegetationTraits.leaves(material) && !material.is(BlockTags.LOGS)
                                    && !(material.is(Blocks.SNOW)
                                    && crownSnow(tile,x+px,y+py,z+pz,1<<level))) continue;
                            int at=(level-3)<<12 | py<<5 | pz<<1 | px>>3;
                            if (PredictionPlantSupport.trunk(material) && tile.templateFeatures() != boxes.size()
                                    && structureLog(tile, first[slot], material, x+px, y+py, z+pz, 1<<level))
                                at |= STRUCTURE_LOG;
                            positions.add((short)at);
                            values.add(word);
                        }
                    }
                }
            }
            clearEntries();
            return new Page(positions.toShortArray(),values.toLongArray());
        }

        // A native cube may contain both trees and buildings. Only a matching log
        // in this winner's footprint can exempt it from the template soil check.
        private boolean structureLog(PredictionVoxySource.Tile tile, int firstEntry, BlockState material,
                                     int x, int y, int z, int side) {
            var boxes = tile.boxes();
            for (int i = firstEntry; i >= 0; i = next.getInt(i)) {
                int id = (int)(entries.getLong(i) >>> 32);
                if (tile.template(id) || boxes.state(id) != material) continue;
                if (boxes.coordinate(id,0) < x+side && boxes.coordinate(id,3) > x
                        && boxes.coordinate(id,1) < y+side && boxes.coordinate(id,4) > y
                        && boxes.coordinate(id,2) < z+side && boxes.coordinate(id,5) > z) return true;
            }
            return false;
        }

        private void reduce(PredictionVoxySource.Tile tile, int x, int y, int z, int firstEntry) {
            Arrays.fill(words,0,4096,air);
            // Include the supporting terrain in the native decision, even
            // though the caller owns the final terrain and liquid encoding.
            ground(tile,x,y,z);
            int stride=tile.step(), axis=tile.axis();
            var boxes=tile.boxes();
            for (int i=firstEntry;i>=0;i=next.getInt(i)) {
                long entry=entries.getLong(i);
                int id=(int)(entry>>>32), bounds=(int)entry;
                int x0=bounds&15, low=bounds>>4&15, z0=bounds>>8&15;
                int x1=1+(bounds>>12&15), high=1+(bounds>>16&15), z1=1+(bounds>>20&15);
                var state=boxes.state(id);
                if ((x+x0)/stride==(x+x1-1)/stride && (z+z0)/stride==(z+z1-1)/stride) {
                    var biome=tile.columns()[((z+z0)/stride)*axis+(x+x0)/stride].biome();
                    fill(x0,low,z0,x1,high,z1,palette.map(state,biome));
                    continue;
                }
                for(int v=z0;v<z1;) {
                    int vz=Math.min(z1,((z+v)/stride+1)*stride-z);
                    for(int u=x0;u<x1;) {
                        int ux=Math.min(x1,((x+u)/stride+1)*stride-x);
                        var biome=tile.columns()[((z+v)/stride)*axis+(x+u)/stride].biome();
                        fill(u,low,v,ux,high,vz,palette.map(state,biome));
                        u=ux;
                    }
                    v=vz;
                }
            }
            try {
                int count=0;
                for(int i=0;i<4096;i++) if ((int)ID.invokeExact(words[i])!=0) count++;
                POSITION.invokeExact(section,(tile.baseX()+x)>>4,y>>4,(tile.baseZ()+z)>>4);
                COUNT.invokeExact(section,count);
                REDUCE.invokeExact(section,mapper);
            } catch(Throwable t) { throw failure(t); }
        }

        // By a column's first x in the cube: the base of its slope, and the runs [from, end) that its blocks can show here.
        private final int[] bases=new int[16], froms=new int[16], ends=new int[16];

        /**
         * A column is read once where all its blocks move alike, and on a slope each block reads only what can show.
         * Rows stay in order: Voxy numbers a new material when it first meets it.
         */
        private void ground(PredictionVoxySource.Tile tile, int x, int y, int z) {
            final int unmoved=PredictionPreviewGround.Surface.UNMOVED;
            int stride=tile.step(), axis=tile.axis();
            var slope=stride==1 ? null : tile.slope();
            for (int dz=0;dz<16;dz++) {
                int cz=(z+dz)/stride, back=Math.min(16,(cz+1)*stride-z);
                boolean first=dz==0 || (z+dz)%stride==0;
                for (int dx=0,right;dx<16;dx=right) {
                    int cx=(x+dx)/stride;
                    right=Math.min(16,(cx+1)*stride-x);
                    var column=tile.columns()[cz*axis+cx];
                    if (first) {
                        int base=slope==null ? unmoved : slope.anchor(tile,column), low=0, high=0;
                        if (base!=unmoved) {
                            // Linear in x and in z, so the corners of this part of the cell hold the extremes.
                            int a=slope.offset(x+dx,z+dz,base), b=slope.offset(x+right-1,z+dz,base);
                            int c=slope.offset(x+dx,z+back-1,base), d=slope.offset(x+right-1,z+back-1,base);
                            low=Math.min(Math.min(a,b),Math.min(c,d));
                            high=Math.max(Math.max(a,b),Math.max(c,d));
                        }
                        bases[dx]=low==high ? unmoved : base;
                        if (low==high) fillRuns(column,0,column.runs().size(),low,y,dx,dz,right,back);
                        else limitRuns(column,low,high,y,dx);
                    }
                    if (bases[dx]!=unmoved) for (int u=dx;u<right;u++)
                        fillRuns(column,froms[dx],ends[dx],slope.offset(x+u,z+dz,bases[dx]),y,u,dz,u+1,dz+1);
                }
            }
        }

        private void limitRuns(PredictionVoxySource.Column column, int low, int high, int y, int dx) {
            var runs=column.runs();
            int from=runs.size(), end=0;
            for (int r=runs.size()-1;r>=0;r--) {
                var run=runs.get(r);
                if (run.bottom()+(r==0 ? 0 : low)-y>=16 || run.top()+high<=y) continue;
                if (end==0) end=r+1;
                from=r;
            }
            froms[dx]=from;
            ends[dx]=end;
        }

        private void fillRuns(PredictionVoxySource.Column column, int from, int end, int offset, int y,
                              int left, int front, int right, int back) {
            var runs=column.runs();
            for (int r=from;r<end;r++) {
                var run=runs.get(r);
                int low=Math.max(0,run.bottom()+(r==0 ? 0 : offset)-y), high=Math.min(16,run.top()+offset-y);
                if (low<high) fill(left,low,front,right,high,back,palette.map(run.state(),column.biome()));
            }
        }

        private void fill(int x,int y,int z,int right,int top,int back,long value) {
            if (right==16 && x==0 && back==16 && z==0) {
                Arrays.fill(words,y<<8,top<<8,value);
                return;
            }
            for(int h=y;h<top;h++) for(int row=z;row<back;row++) {
                int base=(h<<8)|(row<<4);
                for(int i=base+x;i<base+right;i++)words[i]=value;
            }
        }

        // Ground snow is owned by the terrain pass. Check the actual fine
        // support, including snow exactly on a section boundary.
        boolean crownSnow(PredictionVoxySource.Tile tile, int x, int y, int z, int side) {
            int baseX=x&15, baseZ=z&15, baseY=y&15;
            for (int h=baseY;h<baseY+side;h++) for(int v=baseZ;v<baseZ+side;v++)
                for(int u=baseX;u<baseX+side;u++) {
                    int at=h*256+v*16+u;
                    if (words[at]==air) continue;
                    var layer=state(words[at]);
                    if (layer==null || !layer.is(Blocks.SNOW)) continue;
                    if (h>0) {
                        var below=state(words[at-256]);
                        if (below!=null && (PredictionVegetationTraits.leaves(below)||below.is(BlockTags.LOGS))) return true;
                    } else {
                        int px=x+u-baseX, pz=z+v-baseZ;
                        tile.featureIndex().intersect(px,y-1,pz,px+1,y,pz+1,hits);
                        if (!hits.isEmpty()) {
                            var below=tile.boxes().state(hits.getInt(hits.size()-1));
                            if (PredictionVegetationTraits.leaves(below)||below.is(BlockTags.LOGS)) return true;
                        }
                    }
                }
            return false;
        }

        long cell(int level,int x,int y,int z) {
            try { return (long) GET.invokeExact(section,level,x,y,z); }
            catch(Throwable t) { throw failure(t); }
        }

        BlockState state(long value) {
            try {
                int id=(int)ID.invokeExact(value);
                return id==0 ? null : (BlockState)STATE.invokeExact(mapper,id);
            } catch(Throwable t) { throw failure(t); }
        }
    }
}
