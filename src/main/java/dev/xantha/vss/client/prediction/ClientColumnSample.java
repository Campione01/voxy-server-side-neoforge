package dev.xantha.vss.client.prediction;

/**
 * VSS-owned equivalent of the column sample.  Keeping the complete
 * column metadata (rather than only a height) lets the mesh builder represent
 * water, underground bands and floating spans entirely in-process.
 */
public record ClientColumnSample(
        int surfaceY,
        int fluidY,
        int biomeIndex,
        int topBlockIndex,
        int structureIndex,
        int treeKind,
        int treeDensity,
        int treeHeight,
        int fluid,
        int flags,
        int groundFeatureKind,
        int underBlockIndex,
        int deepBlockIndex,
        int surfaceBottom,
        int lowerTop,
        int lowerBottom,
        int spanFloor,
        PredictionColumnVolume volume) {

    public ClientColumnSample(int surfaceY, int fluidY, int biomeIndex, int topBlockIndex,
            int structureIndex, int treeKind, int treeDensity, int treeHeight, int fluid, int flags,
            int groundFeatureKind, int underBlockIndex, int deepBlockIndex, int surfaceBottom,
            int lowerTop, int lowerBottom, int spanFloor) {
        this(surfaceY, fluidY, biomeIndex, topBlockIndex, structureIndex, treeKind, treeDensity,
                treeHeight, fluid, flags, groundFeatureKind, underBlockIndex, deepBlockIndex,
                surfaceBottom, lowerTop, lowerBottom, spanFloor, null);
    }

    public static final int NO_SPAN = Short.MIN_VALUE;
    public static final int NO_BLOCK = 0xFFFF;
    public static final int FLAG_SNOW = 1;
    public static final int FLAG_ICE = 1 << 1;
    public static final int FLAG_TREE_HERE = 1 << 2;
    /** Surface material placed by the prediction disk pass, removable at coarse LODs. */
    static final int FLAG_BED_PATCH = 1 << 13;
    public static final int FLAG_CAPTURED = 1 << 30;
    public static final int FLAG_NO_SURFACE = 1 << 29;
    /** No underground occupancy was sampled. Exterior rendering may close the heightfield;
     * this flag does not describe real underground blocks or override known real air. */
    public static final int FLAG_SURFACE_ONLY = 1 << 28;
    /** Preview geometry must be resampled before exact terrain or decoration. */
    public static final int FLAG_APPROXIMATE = 1 << 27;
    /** Interpolated-density display surface, distinct from the raw first preview. */
    public static final int FLAG_DISPLAY = 1 << 26;
    /** Basic coverage has not executed runtime surface hooks, even at the final grid resolution. */
    public static final int FLAG_SURFACE_PENDING = 1 << 16;
    // Bits 3 to 8 tell how deep the generator lays snow here if any lies. Older records have none of them: one layer.
    private static final int SNOW_LAYERS_SHIFT = 3;
    static final int FLAG_SNOW_SLIDES = 1 << 6;
    static final int FLAG_SNOW_DEPTH_KNOWN = 1 << 7;
    static final int FLAG_SNOW_OTHER_GROUND = 1 << 8;
    /** In the bits of the layers while the depth is not known: a coarser grid has asked whether the snow slides off. */
    private static final int SNOW_SLIDES_KNOWN = 1 << SNOW_LAYERS_SHIFT;
    /** Leave these bits out when all flags of two columns are compared: they change neither the shape nor the ground. */
    static final int SNOW_DEPTH_MASK = 7 << SNOW_LAYERS_SHIFT | FLAG_SNOW_SLIDES | FLAG_SNOW_DEPTH_KNOWN | FLAG_SNOW_OTHER_GROUND;
    // Snow verification uses bits 15 and 17. Exterior profile spacing uses bits 21-22.
    // Only valid for exterior rendering within this request, including its suspended slices.
    private static final int FLAG_EXTERIOR_ONLY = 1 << 9;
    boolean exteriorOnly() { return (flags & FLAG_EXTERIOR_ONLY) != 0; }
    ClientColumnSample forExterior() {
        return new ClientColumnSample(surfaceY, fluidY, biomeIndex, topBlockIndex, structureIndex,
                treeKind, treeDensity, treeHeight, fluid, flags | FLAG_EXTERIOR_ONLY, groundFeatureKind,
                underBlockIndex, deepBlockIndex, surfaceBottom, lowerTop, lowerBottom, spanFloor, volume);
    }

    /** Renderable as preview, but must pass the current distance and step gate again on reuse. */
    static final int FLAG_SPARSE_PREVIEW = 1 << 10;
    boolean sparsePreview() { return (flags & FLAG_SPARSE_PREVIEW) != 0; }
    /** Session-local server preview. Never resume it as a retained or persisted point. */
    static final int FLAG_TERRAIN_HINT = 1 << 14;
    boolean terrainHint() { return (flags & FLAG_TERRAIN_HINT) != 0; }
    public boolean surfacePending() { return !captured() && (flags & FLAG_SURFACE_PENDING) != 0; }
    /**
     * Same-source column mip, never an exact worldgen/capture sample.
     * Bit 25 belongs to persisted wall evidence; parent mips are transient and
     * must not change the provenance of checked worldgen/captured columns.
     */
    public static final int FLAG_PARENT_LOD = 1 << 18;
    /** City-plan heights are render summaries, never inputs to noise refinement. */
    public static final int FLAG_CITY_GROUND = 1 << 20;
    /** Area-reduced real terrain; never promote this summary into an exact column. */
    public static final int FLAG_CAPTURE_MIP = 1 << 19;
    public static final int PREFILLED = 0xFF;

    public boolean hasFluid() {
        return fluid != 0 && fluidY > surfaceY;
    }

    public boolean captured() { return (flags & FLAG_CAPTURED) != 0; }

    public boolean hasSurface() { return (flags & FLAG_NO_SURFACE) == 0; }

    public boolean surfaceOnly() { return (flags & FLAG_SURFACE_ONLY) != 0; }
    public boolean approximate() { return (flags & FLAG_APPROXIMATE) != 0; }
    boolean cityGround() {
        // Older summaries did not carry a provenance bit. Their dry-fluid sentinel
        // distinguishes them from native dry columns (fluidY == surfaceY).
        return (flags & FLAG_CITY_GROUND) != 0 || (flags & ~SNOW_DEPTH_MASK) == FLAG_SURFACE_ONLY
                && fluid == 0 && fluidY == NO_SPAN && surfaceBottom == NO_SPAN
                && lowerTop == NO_SPAN && lowerBottom == NO_SPAN && spanFloor == NO_SPAN
                && treeKind == 0 && treeDensity == 0 && treeHeight == 0
                && groundFeatureKind == 0 && underBlockIndex == deepBlockIndex && volume == null;
    }
    boolean reusableFor(boolean preview) {
        return !sparsePreview() && (flags & (FLAG_PARENT_LOD | FLAG_CAPTURE_MIP)) == 0 && !cityGround() && (preview || captured() || (!surfacePending() && !approximate() && (flags & FLAG_DISPLAY) == 0));
    }
    boolean reusableForDisplay() { return !sparsePreview() && (flags & (FLAG_PARENT_LOD | FLAG_CAPTURE_MIP)) == 0 && !cityGround() && (!approximate() || captured() || (flags & FLAG_DISPLAY) != 0); }

    ClientColumnSample withBiomeIndex(int index) {
        return index == biomeIndex ? this : new ClientColumnSample(surfaceY, fluidY, index, topBlockIndex,
                structureIndex, treeKind, treeDensity, treeHeight, fluid, flags, groundFeatureKind,
                underBlockIndex, deepBlockIndex, surfaceBottom, lowerTop, lowerBottom, spanFloor, volume);
    }

    ClientColumnSample withFlags(int value) {
        return value == flags ? this : new ClientColumnSample(surfaceY, fluidY, biomeIndex, topBlockIndex,
                structureIndex, treeKind, treeDensity, treeHeight, fluid, value, groundFeatureKind,
                underBlockIndex, deepBlockIndex, surfaceBottom, lowerTop, lowerBottom, spanFloor, volume);
    }

    ClientColumnSample withoutVegetationHints() {
        return new ClientColumnSample(surfaceY, fluidY, biomeIndex, topBlockIndex,
                structureIndex, 0, 0, 0, fluid, flags & ~FLAG_TREE_HERE, 0,
                underBlockIndex, deepBlockIndex, surfaceBottom, lowerTop, lowerBottom, spanFloor, volume);
    }

    public boolean hasLowerSpan() {
        return lowerTop != NO_SPAN && lowerBottom != NO_SPAN;
    }

    public boolean floating() {
        return surfaceBottom != NO_SPAN;
    }

    public boolean snow() {
        return (flags & FLAG_SNOW) != 0;
    }

    public boolean ice() {
        return (flags & FLAG_ICE) != 0;
    }

    /** Snow layers, 1 to 8, wherever snow lies on this column. A predicted column has them as in open snow. */
    int snowLayers() { return snowDepthKnown() ? ((flags & 7 << SNOW_LAYERS_SHIFT) >> SNOW_LAYERS_SHIFT) + 1 : 1; }

    /** Whether the generator takes the snow of this column away again. */
    boolean snowSlides() { return (flags & FLAG_SNOW_SLIDES) != 0; }

    /** Whether the generator has been asked, so that one layer is its answer. */
    boolean snowDepthKnown() { return (flags & FLAG_SNOW_DEPTH_KNOWN) != 0; }

    /** Whether the generator has been asked if this snow slides off, for its depth or for that alone. */
    boolean snowSlidesKnown() { return snowDepthKnown() || (flags & SNOW_SLIDES_KNOWN) != 0; }

    /** Whether the ground is not the terrain that the generator lays deep snow on, so that the snow around runs out towards it. */
    boolean snowOnOtherGround() { return (flags & FLAG_SNOW_OTHER_GROUND) != 0; }

    /** @param answer as {@link PredictionSnowDepth#openLayers} returns it */
    ClientColumnSample withSnowDepth(int answer) {
        int depth = switch (answer) {
            case PredictionSnowDepth.SLIDES_OFF -> FLAG_SNOW_SLIDES;
            case PredictionSnowDepth.OTHER_GROUND -> FLAG_SNOW_OTHER_GROUND;
            case 1, 2, 3, 4, 5, 6, 7, 8 -> answer - 1 << SNOW_LAYERS_SHIFT;
            default -> throw new IllegalArgumentException("snow layers " + answer);
        };
        return withFlags(flags & ~SNOW_DEPTH_MASK | FLAG_SNOW_DEPTH_KNOWN | depth);
    }

    /** Whether the snow slides off as a preview guesses it. Once finished, the column asks again. */
    ClientColumnSample withSnowSlides(boolean slides) {
        return withFlags(flags & ~SNOW_DEPTH_MASK | (slides ? FLAG_SNOW_SLIDES : 0));
    }

    /** The generator's answer for a finished column of a grid that shows no depth. Such grids keep it; the finest one asks for the depth. */
    ClientColumnSample withKnownSnowSlides(boolean slides) {
        return withFlags(flags & ~SNOW_DEPTH_MASK | SNOW_SLIDES_KNOWN | (slides ? FLAG_SNOW_SLIDES : 0));
    }

    ClientColumnSample withoutSnowDepth() { return withFlags(flags & ~SNOW_DEPTH_MASK); }
}
