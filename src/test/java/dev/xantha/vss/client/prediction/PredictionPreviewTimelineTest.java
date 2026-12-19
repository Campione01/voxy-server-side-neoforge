package dev.xantha.vss.client.prediction;

import java.util.Set;
import net.minecraft.world.level.Level;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class PredictionPreviewTimelineTest {
    @Test void slowestThreeKeepTheirStageTimesAndExpireAfterReporting() {
        ClientTerrainSamplerTest.bootstrapMinecraft();
        var traces=new PredictionTileManager.PreviewTimeline();
        var queue=new PredictionVoxyWorkPreparation.Previews(null);
        for(int i=1;i<=5;i++) {
            var key=new PredictionTileManager.PredictionTileKey(Level.OVERWORLD,-i,6,4);
            traces.candidate(key,2,1);
            traces.waitFor(key,PredictionDispatch.Wait.CPU);
            traces.admit(key,1_000_001);
            traces.built(key,12,2_000_001);
            traces.snow(key,12,3_000_001);
            traces.finish(key,11,0,0,4_000_001);
            traces.finish(key,12,9,99,(3+i)*1_000_000L+1);
        }
        String log=traces.drain(10_000_001,queue,Set.of());
        assertTrue(log.contains("=5/5/5/0/0"),log);
        assertTrue(log.contains("-5/6 lod=4 ring=1024-2048 ms=0/1/2/3/8 ageMs=8 boxes=9 bytes=99 waits=[CPU]"),log);
        assertTrue(log.contains("-3/6"));
        assertFalse(log.contains("-2/6"));
        assertFalse(traces.drain(20_000_001,queue,Set.of()).contains("slow("));
    }
}
