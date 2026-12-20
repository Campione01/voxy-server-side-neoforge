package dev.xantha.vss.client.prediction;

import dev.xantha.vss.client.prediction.PredictionFarDecoration.*;
import dev.xantha.vss.client.prediction.PredictionVoxySource.*;
import dev.xantha.vss.client.prediction.PredictionTileManager.PredictionTileKey;
import dev.xantha.vss.compat.VoxyPredictionBridge;
import dev.xantha.vss.config.VSSClientConfig;
import java.util.*;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Property;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class PredictionCanopyRefreshTest {
    @BeforeAll static void prepare() { PredictionCanopyTest.bootstrap(); }

    private static Tile ground(int step, Column column) {
        var key = new PredictionTileKey(Level.OVERWORLD, -44, 13, 3);
        int axis = 512 / step;
        var columns = new Column[axis * axis];
        Arrays.fill(columns, column);
        return new Tile(key,-22528,6656,512,axis,step,columns,List.of(),512);
    }

    @Test void refinedGridReplantsMissingPreviewWithoutPromotingIt() throws Exception {
        var old = ground(64, new Column(List.of(new Run(0,150,Blocks.STONE.defaultBlockState())),
                "biomeswevegone:skyris_vale"));
        var grass = ground(8, new Column(List.of(new Run(0,154,Blocks.GRASS_BLOCK.defaultBlockState())),
                "biomeswevegone:skyris_vale"));
        var leaf = Blocks.OAK_LEAVES.defaultBlockState();
        var tree = new Template(List.of(new Span(0,0,10,13,leaf)),13,true,
                Set.of(new GroundCondition(s -> s.is(Blocks.GRASS_BLOCK),true)));
        var service = PredictionFirstPreviewTest.service(PredictionFirstPreviewTest.sampler(),tree,1.0);
        var coarse = service.preview(old,null,true,k -> (int)(k>>32) < -1392,()->true);
        assertEquals(0,coarse.templateFeatures());
        var result = grass.retainFeatures(coarse);
        assertTrue(result.templateFeatures()>0,"missing crowns after refinement");
        assertTrue(result.boxes().stream().allMatch(b -> b.minX()>=256 && b.minY()>=164 && b.maxY()<=167));
        assertEquals(8,result.decorationStep());
        assertFalse(result.surfaceComplete());
        assertSame(grass.columns(), result.columns());
        assertNotNull(result.levels());
        assertTrue(grass.afterLocalEdit(coarse,k -> true).features().isEmpty());
    }

    @Test void caveCeilingCannotMoveLeavesOrTheirSnow() {
        var flat = ground(8,new Column(List.of(new Run(-80,154,Blocks.GRASS_BLOCK.defaultBlockState())),"minecraft:taiga"));
        // S34 at (-22344,6984): a lower span follows the exterior cap.
        var split = ground(8,new Column(List.of(new Run(43,150,Blocks.STONE.defaultBlockState()),
                new Run(150,153,Blocks.DIRT.defaultBlockState()),new Run(153,154,Blocks.GRASS_BLOCK.defaultBlockState()),
                new Run(36,42,Blocks.STONE.defaultBlockState())),"minecraft:taiga"));
        var leaf = Blocks.SPRUCE_LEAVES.defaultBlockState();
        var eight = PredictionVoxyBoxes.of(List.of(new Box(184,160,328,192,168,336,leaf)));
        var sixteen = PredictionVoxyBoxes.of(List.of(new Box(176,160,320,192,176,336,leaf)));
        var layers = new PredictionFarProjection.Levels(eight,sixteen,160,176,null);
        var boxes = List.of(new Box(184,165,328,185,166,329,leaf),
                new Box(184,166,328,185,167,329,Blocks.SNOW.defaultBlockState()));
        var old = new Tile(flat.key(),flat.baseX(),flat.baseZ(),512,64,8,flat.columns(),boxes,512,false,0,null,true,64,2,layers);
        var moved = split.afterLocalEdit(old,k -> false);
        assertEquals(166,moved.boxes().coordinate(0,4));
        assertEquals(boxes,moved.features());
        assertEquals(layers,moved.levels());
        assertEquals(boxes,flat.afterLocalEdit(moved,k -> false).features());
    }

    @Test void drawEvidenceIsOptInAndDeduplicated() {
        var config=VSSClientConfig.CONFIG;
        var prior=config.snowDiagnosticPoints;
        boolean active=config.farDiagnostics;
        var lines=new ArrayList<String>();
        var logger=(Logger) LogManager.getLogger("VSS");
        var oldLevel=logger.getLevel();
        var sink=new AbstractAppender("canopy-test",null,null,false,Property.EMPTY_ARRAY) {
            @Override public void append(org.apache.logging.log4j.core.LogEvent e) {
                var text=e.getMessage().getFormattedMessage();
                if(text.startsWith("VSS canopy draw")) lines.add(text);
            }
        };
        sink.start();
        logger.addAppender(sink);
        logger.setLevel(org.apache.logging.log4j.Level.WARN);
        try(var source=new PredictionVoxySource()) {
            config.snowDiagnosticPoints="-22344,6991";
            var base=ground(8,new Column(List.of(new Run(-80,154,Blocks.GRASS_BLOCK.defaultBlockState())),"minecraft:taiga"));
            var crown=new Box(184,165,335,185,166,336,Blocks.SPRUCE_LEAVES.defaultBlockState());
            source.put(new Tile(base.key(),base.baseX(),base.baseZ(),512,64,8,base.columns(),List.of(crown),512,false,0,null,true,64,1));
            long pos=VoxyPredictionBridge.position(0,-22344>>5,165>>5,6991>>5);
            config.farDiagnostics=false;
            source.section(pos,PredictionCanopyTest.MAPPER);
            assertTrue(lines.isEmpty());
            config.farDiagnostics=true;
            for (int i=0;i<2;i++) {
                var mapper=new VoxyPredictionBridge.Mapper() {
                    public long map(net.minecraft.world.level.block.state.BlockState state,String biome) {
                        return PredictionCanopyTest.MAPPER.map(state,biome);
                    }
                };
                source.section(pos,mapper);
            }
            assertEquals(1,lines.size());
            assertTrue(lines.getFirst().contains("decorationStep=64"));
            assertTrue(lines.getFirst().contains("/template=minecraft:spruce_leaves@165"));
            assertTrue(lines.getFirst().contains("after=minecraft:spruce_leaves@165"));
        } finally {
            config.snowDiagnosticPoints=prior;
            config.farDiagnostics=active;
            logger.removeAppender(sink);
            logger.setLevel(oldLevel);
            sink.stop();
        }
    }
}