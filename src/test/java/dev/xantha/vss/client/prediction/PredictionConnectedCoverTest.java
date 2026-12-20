package dev.xantha.vss.client.prediction;

import static dev.xantha.vss.client.prediction.PredictionTeleportSchedulingTest.*;
import static org.junit.jupiter.api.Assertions.*;

import dev.xantha.vss.client.prediction.PredictionTileManager.*;
import java.util.*;
import net.minecraft.world.level.Level;
import org.junit.jupiter.api.*;

class PredictionConnectedCoverTest {
    @BeforeAll static void bootstrap() { ClientTerrainSamplerTest.bootstrapMinecraft(); }

    private final VssLodLayout layout=VssLodLayout.of(8192,6,true,false);
    private final PredictionTileKey head=new PredictionTileKey(Level.OVERWORLD,0,2,3);
    private final PredictionTileKey peer=new PredictionTileKey(Level.OVERWORLD,1,2,3);
    private final PredictionTileKey neighbour=new PredictionTileKey(Level.OVERWORLD,1,1,3);

    private PredictionVoxyWorkPreparation.Previews planned(boolean joined, long younger, boolean partial) {
        var view=PredictionWorkView.of(8,100,200,0,0,1,70,1.6);
        var tiles=new HashMap<PredictionTileKey,PredictionTile>();
        tiles.put(head,tile(layout,head,8));
        var raw=tile(layout,peer,8);
        tiles.put(peer,new PredictionTile(peer,raw.heights(),raw.groundHeights(),raw.samples(),raw.data(),
                raw.depthBound(),younger,1,8,64));
        if (joined) tiles.put(neighbour,PredictionVoxelCacheTest.tile(neighbour,8,true));
        if (partial) {
            var part=new PredictionTileKey(Level.OVERWORLD,2,5,2);
            tiles.put(part,PredictionVoxelCacheTest.tile(part,8,true));
        }
        return PredictionVoxyWorkPreparation.build(new PredictionVoxyWorkPreparation.Input(
                layout,null,view,8,100,200,1000,-64,384,768,0,0,Set.of(head,peer),Set.of(),Set.of(),Set.of(),
                new RenderSnapshot(Level.OVERWORLD,layout,tiles,Map.of()),Map.of(),1024,true)).previews();
    }

    @Test void connectedEdgeBorrowsOneReadyPeerTurnAndRepaysTheHeadAcrossReplanning() throws Exception {
        assertEquals(head,planned(false,0,false).closestMedium(k -> true),"keep the first visible cover");
        var choices=planned(true,0,false);
        assertEquals(head,choices.closestMedium(k -> !peer.equals(k)),"a blocked peer cannot borrow");
        assertEquals(peer,choices.closestMedium(k -> true),"finish the visible gap along the shared edge");
        assertEquals(peer,choices.closestMedium(k -> true),"a probe consumes no turn");
        invoke(choices,"mediumAdmitted",peer,1);
        var refreshed=choices.replaceWith(planned(true,0,false));
        assertEquals(head,refreshed.closestMedium(k -> true),"the displaced head owns the next opportunity");
        assertEquals(head,planned(true,61_000_000_000L,false).closestMedium(k -> true),"protect older work");
        assertEquals(head,planned(true,0,true).closestMedium(k -> true),"do not trade a larger hole for a smaller one");
    }
}
