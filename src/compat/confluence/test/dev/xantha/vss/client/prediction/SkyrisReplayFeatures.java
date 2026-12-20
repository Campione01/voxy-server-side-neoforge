package dev.xantha.vss.client.prediction;

import com.google.gson.JsonObject;
import com.mojang.serialization.JsonOps;
import java.io.DataInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.GZIPInputStream;
import java.util.zip.ZipFile;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.util.valueproviders.IntProvider;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.levelgen.blockpredicates.BlockPredicate;
import net.minecraft.world.level.levelgen.feature.ConfiguredFeature;
import net.minecraft.world.level.levelgen.feature.Feature;
import net.minecraft.world.level.levelgen.feature.FeaturePlaceContext;
import net.minecraft.world.level.levelgen.feature.WeightedPlacedFeature;
import net.minecraft.world.level.levelgen.feature.configurations.FeatureConfiguration;
import net.minecraft.world.level.levelgen.feature.configurations.RandomFeatureConfiguration;
import net.minecraft.world.level.levelgen.feature.stateproviders.BlockStateProvider;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;
import net.minecraft.world.level.levelgen.placement.PlacementModifier;

/**
 * S30 soil comparison. Keep the vanilla placement and selector streams, substituting a
 * stamp for the external NBT tree feature only. Root extension, trunk joins and draw
 * order are approximate. No vine or fruit decorators, so later attempts in the same
 * feature are paired fixture results, not a reconstruction of the server RNG stream.
 */
final class SkyrisReplayFeatures {
    private SkyrisReplayFeatures() { }

    // Expose the same predicate to template capture as the mod's public record.
    // This fixture has always checked one position immediately below the origin.
    public record SoilFilter(BlockPredicate growableOn, int maxLogDepth, String orientation)
            implements FeatureConfiguration {}

    static PlacedFeature placed(JsonObject registries, String key) throws Exception {
        boolean skyris = switch (key) {
            case "biomeswevegone:skyris_trees" -> true;
            case "biomeswevegone:sparse_blue_spruce_trees", "biomeswevegone:cika_trees",
                    "biomeswevegone:zelkova_trees" -> false;
            default -> throw new IllegalArgumentException(key);
        };
        var outer = registries.getAsJsonObject("placed_features").getAsJsonObject(key);
        var configured = registries.getAsJsonObject("configured_features");
        var selector = configured.getAsJsonObject(outer.get("feature").getAsString());
        if (!"minecraft:random_selector".equals(selector.get("type").getAsString()))
            throw new IllegalArgumentException("Expected a captured random selector for " + key);
        var config = selector.getAsJsonObject("config");
        var choices = new ArrayList<WeightedPlacedFeature>();
        try (var zip = new ZipFile(System.getProperty("replay.bwg"))) {
            for (var item : config.getAsJsonArray("features")) {
                var choice = item.getAsJsonObject();
                choices.add(new WeightedPlacedFeature(tree(zip, configured, choice.getAsJsonObject("feature"), skyris),
                        choice.get("chance").getAsFloat()));
            }
            var fallback = tree(zip, configured, config.getAsJsonObject("default"), skyris);
            return placement(outer, new ConfiguredFeature<>(Feature.RANDOM_SELECTOR,
                    new RandomFeatureConfiguration(choices, fallback)));
        }
    }

    private static PlacedFeature placement(JsonObject definition, ConfiguredFeature<?, ?> feature) {
        var modifiers = new ArrayList<PlacementModifier>();
        for (var item : definition.getAsJsonArray("placement"))
            modifiers.add(PlacementModifier.CODEC.parse(JsonOps.INSTANCE, item).getOrThrow());
        return new PlacedFeature(Holder.direct(feature), modifiers);
    }

    private static Holder<PlacedFeature> tree(ZipFile zip, JsonObject configured, JsonObject entry, boolean skyris)
            throws IOException {
        var definition = configured.getAsJsonObject(entry.get("feature").getAsString());
        if (!"ohthetreesyoullgrow:tree_from_nbt_v1".equals(definition.get("type").getAsString()))
            throw new IllegalArgumentException("Unexpected tree " + entry);
        var config = definition.getAsJsonObject("config");
        var soil = BlockPredicate.CODEC.parse(JsonOps.INSTANCE, config.get("can_grow_on_filter")).getOrThrow();
        var wood = BlockPredicate.CODEC.parse(JsonOps.INSTANCE, config.get("can_logs_place_filter")).getOrThrow();
        var foliage = BlockPredicate.CODEC.parse(JsonOps.INSTANCE, config.get("can_leaves_place_filter")).getOrThrow();
        var height = IntProvider.CODEC.parse(JsonOps.INSTANCE, config.get("height")).getOrThrow();
        int depth = config.get("max_log_depth").getAsInt();
        boolean rotate = config.get("random_rotation").getAsBoolean();
        var log = (skyris ? Blocks.CHERRY_LOG : Blocks.ACACIA_LOG).defaultBlockState();
        // Confluence already uses cherry leaves. Preserve the captured leaf weights and draws.
        var provider = config.getAsJsonObject("leaves_provider").deepCopy();
        if (skyris) {
            for (var item : provider.getAsJsonArray("entries"))
                item.getAsJsonObject().getAsJsonObject("data").addProperty("Name", "minecraft:mangrove_leaves");
        } else provider.getAsJsonObject("state").addProperty("Name", "minecraft:acacia_leaves");
        var leaves = BlockStateProvider.CODEC.parse(JsonOps.INSTANCE, provider).getOrThrow();

        var base = base(zip, path(config, "base_location"));
        String crownName = path(config, "canopy_location");
        var crown = CanopyViewRenderer.tree(zip, crownName, 0,
                (skyris ? Blocks.MANGROVE_LEAVES : Blocks.ACACIA_LEAVES).defaultBlockState());
        // The renderer anchors at the last red marker. Cika has several, so centre the
        // lowest cross instead. Zelkova's single marker is on the template floor.
        var offset = switch (crownName) {
            case "cika/cika_canopy1" -> new BlockPos(1, -1, 0);
            case "cika/cika_canopy3" -> new BlockPos(-2, 0, -3);
            default -> skyris || crownName.startsWith("zelkova/") ? BlockPos.ZERO : BlockPos.ZERO.below();
        };
        // The renderer prepends a single synthetic trunk. Use the actual base footprint instead.
        var canopy = crown.spans().subList(1, crown.spans().size());
        var filter = new SoilFilter(soil,1,"STANDARD");
        Feature<SoilFilter> stamp = new Feature<>(com.mojang.serialization.Codec.unit(filter)) {
            @Override public boolean place(FeaturePlaceContext<SoilFilter> context) {
                var level = context.level();
                var origin = context.origin();
                if (!context.config().growableOn().test(level, origin.below())) return false;
                var random = context.random();
                int rise = height.sample(random);
                var turn = rotate ? Rotation.getRandom(random) : Rotation.NONE;
                for (var root : base.roots()) {
                    var pos = origin.offset(root.rotate(turn));
                    for (int i = 0; i < depth && level.getBlockState(pos).canBeReplaced(); i++, pos = pos.below())
                        if (wood.test(level, pos)) level.setBlock(pos, log, 2);
                }
                for (var cell : base.logs()) {
                    var pos = origin.offset(cell.rotate(turn));
                    if (wood.test(level, pos)) level.setBlock(pos, log, 2);
                }
                for (var stem : base.stems()) {
                    var pos = origin.offset(stem.rotate(turn));
                    for (int y = stem.getY(); y <= rise; y++, pos = pos.above())
                        if (wood.test(level, pos)) level.setBlock(pos, log, 2);
                }
                var join = origin.above(rise).offset(offset.rotate(turn));
                for (var span : canopy) {
                    var pos = join.offset(new BlockPos(span.x(), span.bottom(), span.z()).rotate(turn));
                    if (span.state().is(Blocks.OAK_LOG)) {
                        if (wood.test(level, pos)) level.setBlock(pos, log, 2);
                    } else if (foliage.test(level, pos)) {
                        level.setBlock(pos, leaves.getState(random, pos), 2);
                    }
                }
                return true;
            }
        };
        return Holder.direct(placement(entry, new ConfiguredFeature<>(stamp, filter)));
    }

    private static String path(JsonObject config, String field) {
        var id = ResourceLocation.parse(config.get(field).getAsString());
        if (!id.getNamespace().equals("biomeswevegone") || !id.getPath().startsWith("features/trees/"))
            throw new IllegalArgumentException("Unexpected template " + id);
        return id.getPath().substring("features/trees/".length());
    }

    private record Base(List<BlockPos> roots, List<BlockPos> logs, List<BlockPos> stems) { }

    private static Base base(ZipFile zip, String name) throws IOException {
        var file = zip.getEntry("data/biomeswevegone/structure/features/trees/" + name + ".nbt");
        try (var in = new DataInputStream(new GZIPInputStream(zip.getInputStream(file)))) {
            var nbt = NbtIo.read(in);
            var palette = nbt.getList("palette", Tag.TAG_COMPOUND);
            var roots = new ArrayList<BlockPos>();
            var logs = new ArrayList<BlockPos>();
            BlockPos anchor = null;
            for (var item : nbt.getList("blocks", Tag.TAG_COMPOUND)) {
                var block = (CompoundTag) item;
                var coords = block.getList("pos", Tag.TAG_INT);
                var pos = new BlockPos(coords.getInt(0), coords.getInt(1), coords.getInt(2));
                switch (palette.getCompound(block.getInt("state")).getString("Name")) {
                    case "minecraft:white_wool" -> anchor = pos.above();
                    case "minecraft:red_wool" -> roots.add(pos);
                    case "minecraft:oak_log", "minecraft:spruce_log" -> logs.add(pos);
                }
            }
            if (anchor == null || roots.isEmpty()) throw new IOException("Missing trunk markers in " + name);
            var origin = anchor;
            roots.replaceAll(pos -> pos.subtract(origin));
            logs.replaceAll(pos -> pos.subtract(origin));
            // Extend the top log layer of the flared Skyris base. The generic spruce
            // base is markers only, while its medium variant adds an off-centre root.
            int top = logs.stream().mapToInt(BlockPos::getY).max().orElse(0);
            var stems = top > 0 ? logs.stream().filter(pos -> pos.getY() == top).map(BlockPos::above).toList()
                    : List.of(BlockPos.ZERO);
            return new Base(roots, logs, stems);
        }
    }
}
