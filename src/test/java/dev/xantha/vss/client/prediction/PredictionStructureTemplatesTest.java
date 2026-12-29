package dev.xantha.vss.client.prediction;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonObject;
import java.lang.reflect.Field;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PredictionStructureTemplatesTest {
    private static final ResourceLocation HOUSE = ResourceLocation.parse("vss:house");
    private final LinkedBlockingQueue<Runnable> lookups = new LinkedBlockingQueue<>();
    private Field current, shared, bytes;
    private Object previousRepository, previousManager;
    private JsonObject manifest;
    private PredictionTemplateRepository repository;
    private PredictionStructureTemplates manager;

    @BeforeAll static void bootstrap() { ClientTerrainSamplerTest.bootstrapMinecraft(); }

    @BeforeEach void open(@TempDir Path directory) throws Exception {
        var resources = new LinkedHashMap<ResourceLocation, byte[]>();
        try (var in = getClass().getResourceAsStream("/data/minecraft/structure/village/plains/houses/plains_small_house_1.nbt")) {
            assertNotNull(in);
            byte[] data = in.readAllBytes();
            resources.put(HOUSE, data);
            for (int i = 0; i < 7; i++) resources.put(ResourceLocation.parse("vss:cached_" + i), data);
        }
        manifest = PredictionTemplateRepositoryTest.manifest(resources);
        current = PredictionTemplateRepository.class.getDeclaredField("current");
        shared = PredictionStructureTemplates.class.getDeclaredField("shared");
        bytes = PredictionStructureTemplates.class.getDeclaredField("decodedBytes");
        current.setAccessible(true);
        shared.setAccessible(true);
        bytes.setAccessible(true);
        previousRepository = current.get(null);
        previousManager = shared.get(null);
        repository = new PredictionTemplateRepository(manifest, directory, (id, digest) -> resources.get(id),
                request -> fail("Unexpected download"), lookups::add, System::nanoTime);
        current.set(null, repository);
        manager = PredictionStructureTemplates.open(manifest);
    }

    @AfterEach void restore() throws Exception {
        if (repository == null) return;
        repository.close();
        current.set(null, previousRepository);
        shared.set(null, previousManager);
    }

    private static Thread worker(Runnable task) {
        return PredictionCoreAffinity.newWorker(task, "shared-template-test");
    }

    private Runnable pendingLookup() throws InterruptedException {
        var lookup = lookups.poll(5, TimeUnit.SECONDS);
        assertNotNull(lookup);
        return lookup;
    }

    @Test void sevenCacheHitsFinishWhileOneWorkerWaitsForLocalBytes() throws Exception {
        var expected = new LinkedHashMap<ResourceLocation, StructureTemplate>();
        for (int i = 0; i < 7; i++) {
            var id = ResourceLocation.parse("vss:cached_" + i);
            assertThrows(PredictionWorkDeferred.class, () -> manager.get(id));
            pendingLookup().run();
            expected.put(id, manager.getOrCreate(id));
        }
        try (var pool = Executors.newFixedThreadPool(8, PredictionStructureTemplatesTest::worker)) {
            var waiting = pool.submit(() -> manager.getOrCreate(HOUSE));
            var lookup = pendingLookup();
            // Acquiring this monitor proves bytes() released it. Keep the local result pending until all hits return.
            synchronized (repository) {
                var hits = new ArrayList<Future<StructureTemplate>>();
                for (var id : expected.keySet()) hits.add(pool.submit(() -> {
                    var templates = PredictionStructureTemplates.open(manifest);
                    assertSame(manager, templates);
                    return templates.getOrCreate(id);
                }));
                int i = 0;
                for (var template : expected.values()) assertSame(template, hits.get(i++).get(5, TimeUnit.SECONDS));
                assertFalse(waiting.isDone());
                assertTrue(lookups.isEmpty());
                lookup.run();
            }
            var house = waiting.get(5, TimeUnit.SECONDS);
            assertSame(house, manager.getOrCreate(HOUSE));
            assertEquals(expected.firstEntry().getValue().getSize(), house.getSize());
        }
    }

    @Test void concurrentMissesPublishOneInstanceAndChargeOnce() throws Exception {
        var readers = new CountDownLatch(2);
        try (var pool = Executors.newFixedThreadPool(2, PredictionStructureTemplatesTest::worker)) {
            var reads = new ArrayList<Future<StructureTemplate>>();
            for (int i = 0; i < 2; i++) reads.add(pool.submit(() -> {
                synchronized (repository) {
                    readers.countDown();
                    return manager.getOrCreate(HOUSE);
                }
            }));
            assertTrue(readers.await(5, TimeUnit.SECONDS));
            synchronized (repository) { pendingLookup().run(); }
            var result = reads.getFirst().get(5, TimeUnit.SECONDS);
            assertSame(result, reads.getLast().get(5, TimeUnit.SECONDS));
            assertTrue(lookups.isEmpty());
            long weight = bytes.getLong(manager);
            assertTrue(weight > 0);
            PredictionStructureTemplates.clearShared();
            var next = PredictionStructureTemplates.open(manifest);
            assertNotSame(result, next.getOrCreate(HOUSE));
            assertEquals(weight, bytes.getLong(next));
        }
    }

    @Test void closeCancelsPendingRead() throws Exception { retireDuringLookup(true); }
    @Test void clearingOnlyTheSharedManagerRejectsLatePublication() throws Exception { retireDuringLookup(false); }

    private void retireDuringLookup(boolean close) throws Exception {
        try (var pool = Executors.newSingleThreadExecutor(PredictionStructureTemplatesTest::worker)) {
            var read = pool.submit(() -> assertThrows(CancellationException.class, () -> manager.get(HOUSE)));
            var lookup = pendingLookup();
            synchronized (repository) {
                if (close) repository.close();
                else PredictionStructureTemplates.clearShared();
                lookup.run();
            }
            assertEquals("Expired template catalog", read.get(5, TimeUnit.SECONDS).getMessage());
            assertEquals(0, bytes.getLong(manager));
            assertThrows(CancellationException.class, () -> manager.get(HOUSE));
        }
    }
}
