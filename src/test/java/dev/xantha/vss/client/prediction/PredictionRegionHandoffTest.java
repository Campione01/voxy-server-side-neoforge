package dev.xantha.vss.client.prediction;

import dev.xantha.vss.client.prediction.PredictionFarDecorations.PreviewVersion;
import dev.xantha.vss.client.prediction.PredictionVoxySource.Column;
import dev.xantha.vss.client.prediction.PredictionVoxySource.Run;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CancellationException;
import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class PredictionRegionHandoffTest {
    @Test void onlyCurrentOwnerMayResumeAndNoPartialResultEscapes() throws Exception {
        PredictionCanopyTest.bootstrap();
        var columns = new Column[64];
        Arrays.fill(columns, new Column(List.of(new Run(0,68,Blocks.GRASS_BLOCK.defaultBlockState())),
                "biomeswevegone:skyris_vale"));
        var base = PredictionFirstPreviewTest.terrain(3, columns);
        var template = new PredictionFarDecoration.Template(List.of(
                new PredictionFarDecoration.Span(0,0,7,11,Blocks.CHERRY_LEAVES.defaultBlockState())),
                11,true,Set.of());
        var service = PredictionFirstPreviewTest.service(PredictionFirstPreviewTest.sampler(),template,1.5);
        var version = new PreviewVersion(1,2,3,4);
        int area = 256 * 256;
        var paused = service.previewRegion(base,null,null,true,k -> false,() -> true,
                version,null,area-1,Long.MAX_VALUE);
        assertEquals(0,paused.area());
        assertNull(paused.tile());
        var expired = service.previewRegion(base,null,null,true,k -> false,() -> true,
                version,paused.next(),area,System.nanoTime()-1);
        assertEquals(0,expired.area());
        assertNotNull(expired.next());
        var partial = service.previewRegion(base,null,null,true,k -> false,() -> true,
                version,expired.next(),area,Long.MAX_VALUE);
        assertEquals(area,partial.area());
        assertNull(partial.tile());
        assertNotNull(partial.next());
        assertTrue(partial.retainedBytes() > expired.retainedBytes());
        assertFalse(base.hasVegetation());
        assertFalse(base.surfaceComplete());
        assertEquals(0L,service.performanceSnapshot().get("previewBuilds"));
        assertThrows(CancellationException.class, () -> service.previewRegion(base,null,null,true,
                k -> false,() -> true,new PreviewVersion(1,2,5,4),partial.next(),area,Long.MAX_VALUE));
        // Returning to the old mask cannot revive a discarded continuation.
        assertThrows(CancellationException.class, () -> service.previewRegion(base,null,null,true,
                k -> false,() -> true,version,partial.next(),area,Long.MAX_VALUE));
        var reclaimed = service.previewRegion(base,null,null,true,k -> false,() -> true,
                version,null,0,Long.MAX_VALUE).next();
        reclaimed.discard();
        assertThrows(CancellationException.class, () -> service.previewRegion(base,null,null,true,
                k -> false,() -> true,version,reclaimed,area,Long.MAX_VALUE));
        assertThrows(CancellationException.class, () -> service.previewRegion(base,null,null,true,
                k -> false,() -> false,version,null,area,Long.MAX_VALUE));
        assertNull(PredictionFarDecoration.current());
    }
}
