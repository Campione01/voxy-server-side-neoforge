package dev.xantha.vss.client.prediction;

import static org.junit.jupiter.api.Assertions.*;

import com.mojang.serialization.Codec;
import dev.xantha.vss.client.prediction.PredictionVoxySource.Column;
import dev.xantha.vss.client.prediction.PredictionVoxySource.Run;
import dev.xantha.vss.client.prediction.feature.FeatureStampLevel;
import dev.xantha.vss.testutil.TerrainPredictionFixtures;
import java.util.Arrays;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.levelgen.blockpredicates.BlockPredicate;
import net.minecraft.world.level.levelgen.feature.ConfiguredFeature;
import net.minecraft.world.level.levelgen.feature.Feature;
import net.minecraft.world.level.levelgen.feature.FeaturePlaceContext;
import net.minecraft.world.level.levelgen.feature.configurations.FeatureConfiguration;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class PredictionPlantingDensityTest {
    @BeforeAll static void load() {
        TerrainPredictionFixtures.bootstrap();
        FarVanillaTags.bootstrap();
    }

    public record Ground(BlockPredicate growableOn, int maxLogDepth, String orientation)
            implements FeatureConfiguration {}

    @Test void rotatedTreeRequiresEachRootWithinTheConfiguredDepth() {
        var dirt = BlockPredicate.matchesTag(BlockTags.DIRT);
        var config = new Ground(dirt,2,"STANDARD");
        var tree = new Feature<Ground>(Codec.unit(config)) {
            @Override public boolean place(FeaturePlaceContext<Ground> context) {
                var soil = context.config().growableOn();
                var p = context.origin().below();
                return soil.test(context.level(),p) && soil.test(context.level(),p.east());
            }
        };
        var probe = new PredictionFarPlanting.RootProbe();
        var feature = probe.wrap(new ConfiguredFeature<>(tree,config));
        var plain = new FeatureStampLevel(42,TerrainPredictionFixtures.access(),Blocks.GRASS_BLOCK.defaultBlockState());
        var origin = new BlockPos(0,64,0);
        assertTrue(feature.place(plain,TerrainPredictionFixtures.noise(),plain.getRandom(),origin));
        assertSame(dirt,config.growableOn());
        var roots = probe.roots();
        assertNotNull(roots);
        assertTrue(roots.supported(plain,origin,1));
        var east = origin.below().east();
        plain.setBlock(east,Blocks.AIR.defaultBlockState(),2);
        assertTrue(roots.supported(plain,origin,0));
        plain.setBlock(east.below(),Blocks.STONE.defaultBlockState(),2);
        assertFalse(roots.supported(plain,origin,0),"second root beyond reach");
        assertTrue(roots.supported(plain,origin,1),"rotated second root points south");
    }

    @Test void widePreviewUsesTheBankBelowDisplaySnowAndPreservesGaps() {
        var columns = new Column[64];
        Arrays.fill(columns,new Column(List.of(
                new Run(51,57,Blocks.STONE.defaultBlockState()),
                new Run(61,65,Blocks.DIRT.defaultBlockState()),
                new Run(65,66,Blocks.GRASS_BLOCK.defaultBlockState()),
                new Run(66,67,Blocks.SNOW.defaultBlockState())),"minecraft:plains"));
        var tile = PredictionFirstPreviewTest.terrain(2,columns);
        var sampler = PredictionFirstPreviewTest.sampler();
        var session = new PredictionFarDecoration(sampler,true,8);
        try (var scope = session.enter(() -> true, k -> false,tile)) {
            session.usePreviewGround();
            var level = new PredictionFarPlanting(session,new PredictionFarPlanting.Catalog(),
                    new PredictionPreviewGround(tile,List.of("minecraft:plains")));
            var pos = new BlockPos(tile.baseX()+4,64,tile.baseZ()+8);
            assertTrue(level.getBlockState(pos).is(Blocks.DIRT));
            assertTrue(level.getBlockState(pos.above()).is(Blocks.GRASS_BLOCK));
            assertTrue(level.getBlockState(pos.below(5)).isAir());
            assertTrue(level.getBlockState(pos.below(8)).is(Blocks.STONE));
        }
    }
}
