package dev.xantha.vss.networking.server.request;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.xantha.vss.common.VSSConstants;
import org.junit.jupiter.api.Test;

class ColumnStorageReadPipelineTest {

    @Test
    void untrustedChunkCoordinatesCannotWrapIntoTheReadWindow() {
        assertTrue(ColumnRequestBatchHandler.withinDistance(-10, 3, 150, -157, 160));
        assertFalse(ColumnRequestBatchHandler.withinDistance(0, 0, Integer.MIN_VALUE, 0, 160));
        assertFalse(ColumnRequestBatchHandler.withinDistance(0, -1, 0, Integer.MAX_VALUE, 160));
    }

    @Test
    void explicitNbtSyncAlwaysReadsExistingChunkNbt() {
        assertTrue(ColumnStorageReadPipeline.shouldReadExistingChunkNbt(true, true, true));
        assertTrue(ColumnStorageReadPipeline.shouldReadExistingChunkNbt(true, false, true));
    }

    @Test
    void unavailableGenerationReadsExistingChunkNbt() {
        assertTrue(ColumnStorageReadPipeline.shouldReadExistingChunkNbt(false, true, false));
    }

    @Test
    void disallowedGenerationReadsExistingChunkNbt() {
        assertTrue(ColumnStorageReadPipeline.shouldReadExistingChunkNbt(false, false, true));
    }

    @Test
    void generationPathSkipsExistingChunkNbtWhenNbtSyncIsDisabled() {
        assertFalse(ColumnStorageReadPipeline.shouldReadExistingChunkNbt(false, true, true));
    }

    @Test
    void cacheProbeAlwaysSkipsExistingChunkNbt() {
        assertFalse(ColumnStorageReadPipeline.shouldReadExistingChunkNbt(true, true, true, true));
        assertFalse(ColumnStorageReadPipeline.shouldReadExistingChunkNbt(false, false, false, true));
    }

    @Test
    void dedicatedGenerationUsesInclusiveChebyshevRadiusWithoutIntegerOverflow() {
        LiveColumnMode mode = LiveColumnMode.request(true, false);
        assertEquals(LiveColumnMode.GENERATE, mode.limit(true, -20, 10, -4, -6));
        assertEquals(LiveColumnMode.RADIUS_LIMITED, mode.limit(true, -20, 10, -37, 10));
        assertEquals(LiveColumnMode.RADIUS_LIMITED, mode.limit(true, -20, 10, -20, 27));
        assertEquals(LiveColumnMode.RADIUS_LIMITED, mode.limit(true, 0, 0, Integer.MIN_VALUE, 0));
        assertEquals(LiveColumnMode.GENERATE, mode.limit(false, 0, 0, 100, 100));
    }

    @Test
    void integratedGenerationFollowsTheConfiguredSquareOnlyInsideTheSyncDistance() {
        var config = dev.xantha.vss.config.VSSServerConfig.CONFIG;
        int saved = config.singleplayerGenerationRadiusChunks, distance = config.lodDistanceChunks;
        try {
            config.lodDistanceChunks = 2048;
            var mode = LiveColumnMode.GENERATE;
            assertEquals(2048, saved);
            assertEquals(mode, mode.limit(false, 0, 0, 2048, 2048));
            config.singleplayerGenerationRadiusChunks = 48;
            assertEquals(mode, mode.limit(false, 0, 0, 47, -47));
            assertEquals(mode, mode.limit(false, 0, 0, 48, 0));
            assertEquals(LiveColumnMode.RADIUS_LIMITED, mode.limit(false, 0, 0, 0, 49));
            assertEquals(mode, mode.limit(true, 0, 0, 16, 0));
            assertEquals(LiveColumnMode.RADIUS_LIMITED, mode.limit(true, 0, 0, 17, 0));
            config.singleplayerGenerationRadiusChunks = 512;
            assertEquals(mode, mode.limit(false, 0, 0, 0, 49));
        } finally {
            config.singleplayerGenerationRadiusChunks = saved;
            config.lodDistanceChunks = distance;
        }
    }

    @Test
    void dedicatedServerUsesItsOwnConfiguredRadius() {
        var config = dev.xantha.vss.config.VSSServerConfig.CONFIG;
        int saved = config.multiplayerGenerationRadiusChunks, distance = config.lodDistanceChunks;
        try {
            assertEquals(16, saved);
            config.lodDistanceChunks = 128;
            config.multiplayerGenerationRadiusChunks = 64;
            var mode = LiveColumnMode.GENERATE;
            assertEquals(mode, mode.limit(true, 0, 0, 63, 0));
            assertEquals(LiveColumnMode.RADIUS_LIMITED, mode.limit(true, 0, 0, 65, 0));
        } finally {
            config.multiplayerGenerationRadiusChunks = saved;
            config.lodDistanceChunks = distance;
        }
    }

    @Test
    void guestAskingForGenerationAtItsLocal2048SettingIsRejectedBeforeCacheOrDisk() throws Exception {
        dev.xantha.vss.testutil.MinecraftTestBootstrap.initialize();
        var server = org.mockito.Mockito.mock(net.minecraft.server.MinecraftServer.class);
        var level = org.mockito.Mockito.mock(net.minecraft.server.level.ServerLevel.class);
        var player = org.mockito.Mockito.mock(net.minecraft.server.level.ServerPlayer.class);
        org.mockito.Mockito.when(player.serverLevel()).thenReturn(level);
        org.mockito.Mockito.when(level.getServer()).thenReturn(server);
        org.mockito.Mockito.when(level.dimension()).thenReturn(net.minecraft.world.level.Level.OVERWORLD);
        org.mockito.Mockito.when(player.getGameProfile()).thenReturn(
                new com.mojang.authlib.GameProfile(java.util.UUID.randomUUID(), "guest"));
        var state = new dev.xantha.vss.networking.server.state.PlayerRequestState();
        var cache = org.mockito.Mockito.mock(dev.xantha.vss.networking.server.storage.ColumnLodCache.class);
        var pipeline = org.mockito.Mockito.mock(ColumnStorageReadPipeline.class);
        var delivery = org.mockito.Mockito.mock(dev.xantha.vss.networking.server.sending.ColumnDeliveryService.class);
        var handler = new ColumnRequestBatchHandler(null, cache, pipeline,
                new dev.xantha.vss.networking.server.diagnostics.ServerRequestStats(), null, 0L,
                new dev.xantha.vss.networking.server.runtime.ServerLifecycleGuard(), delivery);
        var guestConfig = new dev.xantha.vss.config.VSSServerConfig();
        guestConfig.singleplayerGenerationRadiusChunks = 2048;
        long pos = dev.xantha.vss.common.PositionUtil.packPosition(17,0);
        var request = new dev.xantha.vss.networking.payloads.BatchChunkRequestC2SPayload(
                new int[]{1},new long[]{pos},new long[]{0},new boolean[]{17 <= guestConfig.singleplayerGenerationRadiusChunks},
                new boolean[]{false},1);
        var responses = new BatchResponseAccumulator(1);
        var handle = ColumnRequestBatchHandler.class.getDeclaredMethod("handleColumnRequest",
                net.minecraft.server.level.ServerPlayer.class,state.getClass(),net.minecraft.server.level.ServerLevel.class,
                request.getClass(),BatchResponseAccumulator.class,int.class);
        handle.setAccessible(true);
        handle.invoke(handler,player,state,level,request,responses,0);
        assertEquals(1, responses.count());
        assertEquals(VSSConstants.RESPONSE_RATE_LIMITED, responses.toPayload().responseTypes()[0]);
        assertFalse(state.isActiveRequest(1));
        org.mockito.Mockito.verifyNoInteractions(cache,pipeline,delivery);
    }

    @Test
    void movingAwayDuringReadDowngradesButReturningDoesNotUpgrade() {
        LiveColumnMode initial = LiveColumnMode.request(true, false).limit(true, 0, 0, 16, 0);
        LiveColumnMode moved = initial.limit(true, -1, 0, 16, 0);
        assertEquals(LiveColumnMode.RADIUS_LIMITED, moved);
        assertEquals(moved, moved.limit(true, 0, 0, 16, 0));
        assertTrue(ColumnStorageReadPipeline.shouldReadExistingChunkNbt(
                false, moved == LiveColumnMode.GENERATE, true, moved == LiveColumnMode.PROBE));
        assertEquals(VSSConstants.RESPONSE_RATE_LIMITED, moved.missResponse(true));
        assertEquals(VSSConstants.RESPONSE_NOT_GENERATED, moved.missResponse(false));
    }

    @Test
    void remoteSyncAndProbeKeepTheirOriginalMissSemantics() {
        LiveColumnMode sync = LiveColumnMode.request(false, false).limit(true, 0, 0, 17, 0);
        LiveColumnMode probe = LiveColumnMode.request(true, true).limit(true, 0, 0, 17, 0);
        assertEquals(LiveColumnMode.READ_ONLY, sync);
        assertEquals(LiveColumnMode.PROBE, probe);
        assertEquals(VSSConstants.RESPONSE_NOT_GENERATED, sync.missResponse(true));
        assertEquals(VSSConstants.RESPONSE_NOT_GENERATED, probe.missResponse(true));
    }
}
