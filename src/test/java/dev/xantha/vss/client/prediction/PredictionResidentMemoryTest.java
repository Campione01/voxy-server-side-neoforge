package dev.xantha.vss.client.prediction;

import static dev.xantha.vss.client.prediction.PredictionPlanningTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.mojang.blaze3d.systems.RenderSystem;
import dev.xantha.vss.client.prediction.PredictionTileManager.*;
import dev.xantha.vss.common.VSSLogger;
import dev.xantha.vss.config.VSSClientConfig;
import dev.xantha.vss.networking.payloads.WorldgenProfileS2CPayload.DimensionProfile;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;
import net.minecraft.world.level.Level;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;

@SuppressWarnings("unchecked")
class PredictionResidentMemoryTest {
    private VSSClientConfig saved;
    @TempDir Path directory;

    @BeforeAll static void bootstrap() { ClientTerrainSamplerTest.bootstrapMinecraft(); }
    @BeforeEach void defaults() {
        saved = VSSClientConfig.CONFIG;
        VSSClientConfig.CONFIG = new VSSClientConfig();
    }
    @AfterEach void cleanup() throws Exception {
        VSSClientConfig.CONFIG = saved;
        PredictionCacheTestFiles.awaitBackgroundClose();
    }

    private static Map<Object, Long> deadlines(Class<?> type, String name) throws Exception {
        var field = type.getDeclaredField(name);
        field.setAccessible(true);
        return (Map<Object, Long>) field.get(null);
    }

    @Test void countsPackedGeometryOnceWhenSnowSharesThePage() throws Exception {
        var deadlines=deadlines(FarRings.class,"deadlines");
        var old=new HashMap<>(deadlines);
        var profile=new DimensionProfile(Level.OVERWORLD.location(),42,-64,384,"noise","minecraft:overworld",123);
        try (var manager=new PredictionTileManager(Level.OVERWORLD,new ClientTerrainSampler(42,profile),
                new PredictionMemoryBudget(512L*PredictionMemoryBudget.MIB,0,()->Long.MAX_VALUE,System::nanoTime,1),null)) {
            deadlines.clear();
            set(manager,"unifiedVoxy",true);
            var exact=PredictionVoxelCacheTest.tile(new PredictionTileKey(Level.OVERWORLD,0,0,0),8,true);
            var key=new PredictionTileKey(Level.OVERWORLD,1,0,3);
            var preview=PredictionVoxelCacheTest.tile(key,8,false);
            var raw=preview.data().voxyTile;
            var boxes=new PredictionVoxyBoxes.Builder();
            var leaf=net.minecraft.world.level.block.Blocks.SPRUCE_LEAVES.defaultBlockState();
            for(int i=0;i<256;i++)boxes.add(i,70,0,i+1,72,1,leaf);
            var packed=boxes.build();
            var tile=new PredictionVoxySource.Tile(key,512,0,512,8,64,raw.columns(),packed,1024,false,0,null,true);
            preview.data().voxyTile=tile;
            preview.data().snowPreview=new PredictionVoxySource.Tile(key,512,0,512,8,64,raw.columns().clone(),
                    packed,1848,false,0,tile.featureIndex(),true);
            var ready=(Map<PredictionTileKey,PredictionTile>)get(manager,"ready");
            ready.put(key,preview);
            ready.put(exact.key(),exact);
            var report=PredictionTileManager.class.getDeclaredMethod("reportScheduling",long.class);
            report.setAccessible(true);
            try(var render=mockStatic(RenderSystem.class);var log=mockStatic(VSSLogger.class)) {
                render.when(RenderSystem::isOnRenderThread).thenReturn(true);
                report.invoke(manager,1L);
                log.verifyNoInteractions();
                VSSClientConfig.CONFIG.farDiagnostics=true;
                report.invoke(manager,2L);
                report.invoke(manager,3L);
                var lines=ArgumentCaptor.forClass(String.class);
                log.verify(()->VSSLogger.warn(lines.capture()),atLeastOnce());
                var rings=lines.getAllValues().stream().filter(s->s.startsWith("VSS far rings:")).toList();
                assertEquals(1,rings.size());
                var line=rings.getFirst();
                // One packed page and its root. No lazy sub-index was materialized.
                long geometry=packed.bytes()+80;
                assertTrue(line.contains(" previewGeo=1/"+geometry+" physicalBoxes=4 "),line);
                assertTrue(line.contains(" exact=1/"+(exact.retainedHeapBytes()-exact.data().voxyTile.indexBytes()+80)+" "),line);
                assertTrue(line.contains(" display=1/920 staged=0/0 stagedPeak=0/0"),line);
                assertTrue(line.contains(" columns=0/0 "),line);
            }
        } finally { deadlines.clear(); deadlines.putAll(old); }
    }
}
