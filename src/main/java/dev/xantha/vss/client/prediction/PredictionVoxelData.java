package dev.xantha.vss.client.prediction;

/** Immutable geometry with CPU provenance. Publication may adopt an equivalent canonical payload. */
public final class PredictionVoxelData {
    volatile PredictionVoxySource.Tile voxyTile;
    PredictionVoxySource.Tile snowPreview;
    PredictionVoxySource.Tile displayTerrain() { return snowPreview == null ? voxyTile : snowPreview; }
    PredictionParentLod.Proof parentLod;
    // Decoration-only publications share the terrain provenance without retaining old sample arrays.
    long terrainRevision = -1;
    volatile byte[] cacheContentIdentity;
    int retainedSampleObjects = -1;
    long retainedVolumeBytes;
    boolean hintedTerrain, sparseTerrain, exteriorOnly;
    boolean transientTerrain() { return hintedTerrain || sparseTerrain; }
    /** Set if columns of this tile stand in for terrain that the generator had not decided. Null for the generator's own. */
    PredictionProvisionalTerrain.Look provisional;
    // The resident terrain is fully covered by templates, but exact placement has not run.
    boolean templatesOnly;
    // Ephemeral per-publication state, deliberately absent from voxel serialization.
    PredictionRelief visualEvidence;
    volatile boolean visualHeld, visualControl;
    // Only the final templates-only pass can certify a full placement window, and only for the ground it stood on.
    boolean completedTemplates;
    // Only this resident's crowns can be reused. A new terrain publication has no such proof.
    record StructureWait(PredictionWorkDeferred input, long retryAt, PredictionDecorationRange range) {
        boolean due() {
            return System.nanoTime() - retryAt >= 0 || input.wait != null && input.wait.arrived();
        }
    }
    volatile StructureWait structures;
    boolean structuresDue() {
        var pending = structures;
        return pending == null || pending.due();
    }
    void deferStructures(PredictionWorkDeferred input) {
        structures = new StructureWait(input, System.nanoTime() + input.retryNanos, PredictionDecorationRange.current());
    }
    void forgetStructures() {
        var previous = structures;
        structures = null;
        if (previous != null && previous.input.wait != null) previous.input.wait.close();
    }
    // Only on the copy that is saved for finished templates without that certificate. Its record is a preview, so that
    // the next session plants them again.
    boolean plantAgain;
    // Read from its record in this session, and neither planted nor built since. Only counted, never saved.
    boolean restored;
    // Task-owned grid becomes immutable on publication; retains progress including the halo.
    ClientColumnSample[] surfaceRefinement;
    // Only frozen at publication. Work grids may still change before that point.
    Boolean surfacePending;
    // Restored exact plants on grid points without a weather result. Placement runs again; never saved.
    boolean weatherPending;
    // The plants were complete until real terrain dated them. The next ones only follow it and are no first ones.
    boolean plantsFollow;
    private PredictionVoxelData(PredictionVoxySource.Tile tile) { voxyTile = java.util.Objects.requireNonNull(tile); }
    static PredictionVoxelData forVoxy(PredictionVoxySource.Tile tile) { return new PredictionVoxelData(tile); }
    public int cellAxis() { return voxyTile.axis(); }
    long retainedHeapBytes() { return 64L + displayTerrain().bytes() + (surfaceRefinement==null?0:16L+4L*surfaceRefinement.length); }
}
