package dev.xantha.vss.client.prediction;

import dev.xantha.vss.client.prediction.PredictionTileManager.PredictionTileKey;
import java.util.*;

/** A short-lived subdivision frontier. All access is under the manager monitor. */
final class PredictionRejoinOrder {
    // One 1024-block sector has 340 possible descendants. Bound the header
    // lookups even when a distant view contains many unrelated sectors.
    private static final int LIMIT = 4096;
    private final Set<PredictionTileKey> direct = new HashSet<>();
    private final Set<PredictionTileKey> open = new LinkedHashSet<>();
    private final Map<PredictionTileKey,Integer> children = new HashMap<>();
    // Hints stop at this level. Wider tiles are bare relief of a few kilobytes.
    private static final int SECTOR_LOD = 4;
    // The wide tiles above the finest level of the last view. They wait for that detail like any parent.
    private final Set<PredictionTileKey> fineAreas = new HashSet<>();
    private int finestLod, fineLeft;
    private final int levels;
    private final int read;
    private final long start;
    // One coarse footprint per path, selected from the last visible leaves even
    // when the footprint itself had no plants and was not a direct hint.
    private final LinkedHashSet<PredictionTileKey> covers = new LinkedHashSet<>();
    private int ordinarySinceCover = 3;
    private int coveredBytes;
    static final int SMALL_COVER = 1 << 20;
    private int selected, restored, missing, skipped, extraRestored, vegetated;

    PredictionRejoinOrder(int read, int levels, long start) {
        this.read = read;
        this.levels = levels;
        this.start = start;
    }

    private static PredictionTileKey parent(PredictionTileKey key) {
        return new PredictionTileKey(key.dimension(), key.tileX() >> 1, key.tileZ() >> 1, key.lod()+1);
    }

    List<PredictionTileKey> plan(List<PredictionTileKey> hints, VssLodLayout layout,
                                 double x, double z, double radius) {
        direct.addAll(hints);
        open.addAll(hints);
        // A hint describes last session's plants, not all the terrain needed to
        // subdivide to them. Probe siblings too, including across negative axes.
        var sectors = new LinkedHashSet<PredictionTileKey>();
        int root = Math.min(SECTOR_LOD, levels-1);
        finestLod = hints.stream().mapToInt(PredictionTileKey::lod).min().orElse(0);
        for (var key : hints) {
            if (key.lod() != finestLod) continue;
            fineLeft++;
            for (var area=parent(key); area.lod()<levels; area=parent(area))
                if (area.lod() > SECTOR_LOD) fineAreas.add(area);
        }
        for (var key : hints) {
            while (key.lod() < root) key = parent(key);
            sectors.add(key);
        }
        if (root == SECTOR_LOD) {
            var nearest = new ArrayList<>(hints);
            nearest.sort(Comparator.comparingDouble(k -> PredictionWorkOrder.distanceSquared(k,layout,x,z)));
            for (var key : nearest) {
                if (key.lod() >= root) continue;
                while (key.lod() < root) key = parent(key);
                covers.add(key);
                open.add(key);
                if (covers.size() == 4) break;
            }
        }
        outer: for (var sector : sectors) {
            for (int lod=0; lod<root; lod++) {
                int side = 1 << (root-lod);
                for (int j=0; j<side; j++) for (int i=0; i<side; i++) {
                    var key = new PredictionTileKey(sector.dimension(), sector.tileX()*side+i,
                            sector.tileZ()*side+j, lod);
                    if (PredictionWorkOrder.distanceSquared(key,layout,x,z) <= radius*radius) open.add(key);
                    if (open.size() >= LIMIT) break outer;
                }
            }
        }
        selected = open.size();
        for (var key : open)
            for (var ancestor=key; ancestor.lod()+1<levels; ) {
                ancestor = parent(ancestor);
                children.merge(ancestor,1,Integer::sum);
            }
        // A parent waits for the saved siblings as well. Read behind every hint they would hold the coarse
        // tiles around the camera until the farthest hint is back, so they only follow the hints of their ring.
        var order = new ArrayList<>(open);
        order.sort(Comparator.comparingInt((PredictionTileKey key) -> ring(key,layout,x,z))
                .thenComparingInt(this::hintRank)
                .thenComparingDouble(key -> PredictionWorkOrder.distanceSquared(key,layout,x,z))
                .thenComparingInt(PredictionTileKey::lod));
        return order;
    }

    // One sector wide.
    private static int ring(PredictionTileKey key, VssLodLayout layout, double x, double z) {
        return (int)(Math.sqrt(PredictionWorkOrder.distanceSquared(key,layout,x,z)) / (VssLodLayout.BASE_TILE_BLOCKS << SECTOR_LOD));
    }

    private int hintRank(PredictionTileKey key) { return direct.contains(key) ? 0 : 1; }

    /** The planned keys in the order their headers are read: the hints first, then the siblings that may have no record. */
    List<PredictionTileKey> headerOrder(List<PredictionTileKey> planned) {
        var order = new ArrayList<>(planned);
        order.sort(Comparator.comparingInt(this::hintRank));
        return order;
    }

    Set<PredictionTileKey> covers() { return covers; }

    boolean coverDue() { return ordinarySinceCover >= 3 && !covers.isEmpty(); }

    boolean fits(int bytes) {
        return bytes > 0 && bytes <= SMALL_COVER && bytes <= 4 * SMALL_COVER - coveredBytes;
    }

    void admitted(PredictionTileKey key, int bytes) {
        covers.remove(key);
        if (bytes == 0) ordinarySinceCover++;
        else {
            coveredBytes += bytes;
            ordinarySinceCover = 0;
        }
    }

    boolean contains(PredictionTileKey key) { return open.contains(key); }
    boolean waitingForChildren(PredictionTileKey key) { return children.containsKey(key); }
    /** Whether this wide tile may be read before the last view: it covers the horizon, not the detail around the camera. */
    boolean farCover(PredictionTileKey key) { return key.lod() > SECTOR_LOD && !fineAreas.contains(key); }
    /** Whether finest tiles of the last view are still missing. */
    boolean fineOpen() { return fineLeft > 0; }
    // Release a stalled dependency even if the ordinary two-minute last-view
    // queue still has time to retry (e.g. sustained memory pressure).
    boolean prefersFine(long now) { return now-start < 30_000_000_000L; }
    boolean empty() { return open.isEmpty(); }

    // Planned parents whose turn came before their detail was back. At the end of the list
    // they would wait for everything behind them too, and their own parents with them.
    private final Set<PredictionTileKey> parked = new LinkedHashSet<>();
    private final ArrayDeque<PredictionTileKey> freed = new ArrayDeque<>();

    /** Takes a planned key that waits for its detail out of the list until {@link #nextFreed} or {@link #stalled} returns it. */
    void park(PredictionTileKey key) { parked.add(key); }

    /** The next parked key whose detail is back, or null. */
    PredictionTileKey nextFreed() { return freed.pollFirst(); }

    /** The keys still parked once the preference for fine detail has ended, nearest first. Empty before that. */
    List<PredictionTileKey> stalled(long now) {
        if (parked.isEmpty() || prefersFine(now)) return List.of();
        var keys = List.copyOf(parked);
        parked.clear();
        return keys;
    }

    private boolean resolve(PredictionTileKey key) {
        if (!open.remove(key)) return false;
        parked.remove(key);
        if (key.lod() == finestLod && direct.contains(key)) fineLeft--;
        covers.remove(key);
        for (var ancestor=key; ancestor.lod()+1<levels; ) {
            ancestor = parent(ancestor);
            int left = children.get(ancestor)-1;
            if (left == 0) {
                children.remove(ancestor);
                if (parked.remove(ancestor)) freed.addLast(ancestor);
            } else children.put(ancestor,left);
        }
        return true;
    }

    void absent(PredictionTileKey key) {
        if (resolve(key) && direct.contains(key)) missing++;
    }

    void skip(PredictionTileKey key) {
        if (resolve(key) && direct.contains(key)) skipped++;
    }

    void published(PredictionTileKey key, boolean plants) {
        if (!resolve(key)) return;
        if (direct.contains(key)) restored++;
        else extraRestored++;
        if (plants) vegetated++;
    }

    String summary(long now, String reason) {
        return "read="+read+", eligible="+direct.size()+", restored="+restored+", missing="+missing
                +", skipped="+skipped+", unresolved="+(direct.size()-restored-missing-skipped)
                +", extraProbes="+(selected-direct.size())+", extraRestored="+extraRestored
                +", withFeatures="+vegetated+", elapsedMs="+((now-start)/1_000_000L)+", end="+reason;
    }
}
