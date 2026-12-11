package dev.xantha.vss.client.prediction;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonObject;
import dev.xantha.vss.networking.payloads.WorldgenProfileS2CPayload;
import dev.xantha.vss.networking.payloads.WorldgenProfileS2CPayload.DimensionProfile;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import net.minecraft.core.RegistryAccess;
import net.minecraft.world.level.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Property;
import org.junit.jupiter.api.Test;

class PredictionInitializationFailureTest {
    @Test void backendLinkageErrorWarnsOnceAndOnlyFailsItsDimension() throws Exception {
        ClientTerrainSamplerTest.bootstrapMinecraft();
        String id = "test:linkage";
        var overworld = new DimensionProfile(Level.OVERWORLD.location(), 42, -64, 384, id, id, 1);
        var end = new DimensionProfile(Level.END.location(), 42, 0, 256, id, id, 2);
        var payload = new WorldgenProfileS2CPayload(3, 42, 1, List.of(overworld, end));
        var state = new PredictionFailureState();
        var published = new ArrayList<net.minecraft.resources.ResourceKey<Level>>();
        var warnings = new ArrayList<LogEvent>();
        var logger = (Logger) LogManager.getLogger("VSS");
        var oldLevel = logger.getLevel();
        var appender = new AbstractAppender("prediction-initialization-failure", null, null, false, Property.EMPTY_ARRAY) {
            @Override public void append(LogEvent event) {
                if (event.getLevel() == org.apache.logging.log4j.Level.WARN
                        && event.getMessage().getFormattedMessage().startsWith("VSS prediction failed:"))
                    warnings.add(event.toImmutable());
            }
        };
        appender.start();
        logger.addAppender(appender);
        logger.setLevel(org.apache.logging.log4j.Level.WARN);
        PredictionTerrainBackends.register(new PredictionTerrainBackend() {
            @Override public String id() { return id; }
            @Override public int priority() { return Integer.MAX_VALUE; }
            @Override public Optional<ClientTerrainSampler> open(DimensionProfile profile, long seed, RegistryAccess registries) {
                if (!profile.generatorType().equals(id)) return Optional.empty();
                if (profile.levelKey().equals(Level.OVERWORLD)) throw new LinkageError("fixture missing hook");
                return Optional.of(new ClientTerrainSampler(seed, profile));
            }
        });
        try (var session = new ClientWorldgenProfileDecoder.Session(payload, RegistryAccess.EMPTY,
                new JsonObject(), null, null, () -> "test")) {
            java.util.function.BiConsumer<net.minecraft.resources.ResourceKey<Level>, ClientTerrainSampler> ready =
                    (dimension, sampler) -> {
                        published.add(dimension);
                        PredictionResources.releaseSampler(sampler);
                    };
            state.run(Level.OVERWORLD, () -> true, () -> session.decode(Level.OVERWORLD, () -> true, ready));
            state.run(Level.OVERWORLD, () -> true, () -> session.decode(Level.OVERWORLD, () -> true, ready));
            state.run(Level.END, () -> true, () -> session.decode(Level.END, () -> true, ready));

            var failure = state.get(Level.OVERWORLD);
            assertNotNull(failure);
            assertEquals(id, failure.backend());
            assertEquals("LinkageError: fixture missing hook", failure.reason());
            assertNull(state.get(Level.END));
            assertEquals(List.of(Level.END), published);
            assertEquals(1, warnings.size());
            assertEquals("VSS prediction failed: dimension=minecraft:overworld, backend=test:linkage, "
                    + "stage=dimension-decode, reason=LinkageError: fixture missing hook",
                    warnings.getFirst().getMessage().getFormattedMessage());
            assertInstanceOf(LinkageError.class, warnings.getFirst().getThrown());
        } finally {
            PredictionTerrainBackends.unregister(id);
            logger.removeAppender(appender);
            logger.setLevel(oldLevel);
            appender.stop();
        }
    }
}
