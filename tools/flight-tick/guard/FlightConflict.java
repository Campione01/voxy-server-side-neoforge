import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import org.objectweb.asm.tree.*;
import org.spongepowered.asm.mixin.MixinEnvironment;
import org.spongepowered.asm.mixin.transformer.IMixinTransformer;
import packmaint.apply.GateBridge;
import packmaint.apply.engine.WeaveSession;

// Standalone Sponge fixture using the same GateWorld as the add-on checks.
public final class FlightConflict {
    private static final String VSS = "vss.compat.mixins.json", OTHER = "taken.mixins.json";

    private static GateBridge.Inputs overlay(GateWorld world) {
        var loader = FlightConflict.class.getClassLoader();
        return (GateBridge.Inputs) Proxy.newProxyInstance(loader, new Class<?>[]{GateBridge.Inputs.class},
                (proxy, method, args) -> {
                    if (method.getName().equals("resource")) {
                        String name = (String) args[0];
                        if (name.equals(VSS)) return """
                                {"package":"dev.xantha.vss.mixin","compatibilityLevel":"JAVA_21",
                                 "plugin":"dev.xantha.vss.mixin.voxy.VoxyPredictionPlugin",
                                 "mixins":["minecraft.PlayerFlightReadMixin","minecraft.PlayerFlightTickMixin",
                                           "minecraft.PlayerFlightMovementMixin"]}
                                """.getBytes(StandardCharsets.UTF_8);
                        if (name.equals(OTHER)) return """
                                {"required":true,"package":"flightcheck.competitor","compatibilityLevel":"JAVA_21",
                                 "mixins":["TakenRead"]}
                                """.getBytes(StandardCharsets.UTF_8);
                        if (name.equals("flightcheck/competitor/TakenRead.class"))
                            try (var in = loader.getResourceAsStream(name)) { return in.readAllBytes(); }
                    }
                    try { return method.invoke(world, args); }
                    catch (InvocationTargetException e) { throw e.getCause(); }
                });
    }

    private static void count(ClassNode node, String suffix, int expected) {
        int hits = 0;
        for (var method : node.methods) for (var instruction : method.instructions)
            if (instruction instanceof MethodInsnNode call && call.name.endsWith(suffix)) hits++;
        if (hits != expected) throw new AssertionError(node.name + " " + suffix + " hits=" + hits);
        System.out.println("PASS " + suffix + " " + hits);
    }

    public static void main(String[] args) throws Throwable {
        Path root = Path.of(args[1]), lib = root.resolve("runtime-libraries");
        var game = List.of(root.resolve("neoforge-21.1.268-client.jar"), lib.resolve("client-1.21.1-20240808.144430-srg.jar"));
        var libraries = new java.util.ArrayList<Path>();
        libraries.add(root.resolve("neoforge-21.1.268-universal.jar"));
        for (var jar : Weave.jars(lib))
            if (!jar.getFileName().toString().matches("(client|neoforge)-.*")) libraries.add(jar);
        try (var world = new GateWorld(List.of(Path.of(args[0])), game, libraries, List.of(),
                lib.resolve("sponge-mixin-0.16.4+mixin.0.8.7.jar"), lib.resolve("mixinextras-neoforge-0.5.5.jar"),
                Path.of(args[2]), "client")) {
            var run = new GateBridge.Run(overlay(world));
            GateBridge.begin(run);
            try {
                var session = new WeaveSession("client", true);
                session.prepare(VSS, List.of(OTHER));
                var transformer = (IMixinTransformer) GateBridge.field(session, "transformer");
                var environment = (MixinEnvironment) GateBridge.field(session, "environment");
                for (String key : List.of("world/level/Level", "server/level/ServerLevel", "world/entity/Entity")) {
                    String owner = "net/minecraft/" + key;
                    byte[] data = Objects.requireNonNull(world.resource(owner + ".class"));
                    var node = Weave.parse(transformer.transformClass(environment, owner.replace('/', '.'), data));
                    if (key.equals("world/level/Level")) {
                        count(node, "competitor$read", 1);
                        count(node, "vss$blockChunk", 0);
                        count(node, "vss$fluidChunk", 1);
                    } else if (key.endsWith("ServerLevel")) count(node, "vss$flightRange", 1);
                    else count(node, "frictionBlock", 1);
                }
                if (!run.problems.isEmpty()) throw new AssertionError(run.problems);
            } finally {
                GateBridge.end();
            }
        }
    }
}
