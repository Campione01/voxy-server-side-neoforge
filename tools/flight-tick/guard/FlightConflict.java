import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.util.CheckClassAdapter;
import org.objectweb.asm.tree.*;
import org.spongepowered.asm.mixin.MixinEnvironment;
import org.spongepowered.asm.mixin.transformer.IMixinTransformer;
import packmaint.apply.GateBridge;
import packmaint.apply.engine.WeaveSession;

// Standalone Sponge fixture using the same GateWorld as the add-on checks.
public final class FlightConflict {
    private static final String VSS = "vss.compat.mixins.json", OTHER = "taken.mixins.json";

    private static GateBridge.Inputs overlay(GateWorld world, boolean wrap) {
        var loader = FlightConflict.class.getClassLoader();
        return (GateBridge.Inputs) Proxy.newProxyInstance(loader, new Class<?>[]{GateBridge.Inputs.class},
                (proxy, method, args) -> {
                    if (method.getName().equals("resource")) {
                        String name = (String) args[0];
                        if (name.equals(VSS)) return """
                                {"package":"dev.xantha.vss.mixin","compatibilityLevel":"JAVA_21",
                                 "plugin":"dev.xantha.vss.mixin.voxy.VoxyPredictionPlugin",
                                 "mixins":["minecraft.PlayerFlightReadMixin","minecraft.PlayerFlightTickMixin",
                                           "minecraft.PlayerFlightMovementMixin","minecraft.FlightRiderMixin"]}
                                """.getBytes(StandardCharsets.UTF_8);
                        if (name.equals(OTHER)) return """
                                {"required":true,"package":"flightcheck.competitor","compatibilityLevel":"JAVA_21",
                                 "mixins":[%s]}
                                """.formatted(wrap ? "\"WrappedRead\",\"WrappedWall\"" : "\"TakenRead\"").getBytes(StandardCharsets.UTF_8);
                        if (name.startsWith("flightcheck/competitor/") && name.endsWith(".class"))
                            try (var in = loader.getResourceAsStream(name)) { return in.readAllBytes(); }
                    }
                    try { return method.invoke(world, args); }
                    catch (InvocationTargetException e) { throw e.getCause(); }
                });
    }

    private static void count(ClassNode node, String suffix, int expected) {
        count(node, "", suffix, expected);
    }

    private static void count(ClassNode node, String methodStart, String suffix, int expected) {
        int hits = 0;
        for (var method : node.methods) if (method.name.startsWith(methodStart)) for (var instruction : method.instructions)
            if (instruction instanceof MethodInsnNode call && call.name.endsWith(suffix)) hits++;
        if (hits != expected) throw new AssertionError(node.name + " " + suffix + " hits=" + hits);
        System.out.println("PASS " + suffix + " " + hits);
    }

    private static void beforeLoad(ClassNode node) {
        boolean before = false;
        for (var m : node.methods) if (m.name.equals("setPosRaw")) for (var op : m.instructions) {
            if (!(op instanceof MethodInsnNode call)) continue;
            if (call.name.endsWith("vss$avoidRiderLoad")) before = true;
            if (call.name.equals("getChunk") && before) {
                count(node, "beforeRiderLoad", 1);
                return;
            }
        }
        throw new AssertionError("setPosRaw must visit the flight hook before getChunk");
    }

    private static void wrappedRead(ClassNode node, String name) {
        var method = node.methods.stream().filter(m -> m.name.equals(name)).findFirst().orElseThrow();
        var calls = new java.util.ArrayList<String>();
        for (var insn : method.instructions) {
            if (insn instanceof MethodInsnNode call) {
                if (call.name.endsWith("competitor$wrap")) calls.add("wrapper");
                if (call.name.equals("enterY") || call.name.equals("leaveY")) calls.add(call.name);
            }
        }
        if (!calls.equals(List.of("enterY", "wrapper", "leaveY", "leaveY"))) throw new AssertionError(calls);
        System.out.println("PASS " + name + " " + calls);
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
            boolean wrap = args[3].equals("wrap");
            var run = new GateBridge.Run(overlay(world, wrap));
            GateBridge.begin(run);
            try {
                var session = new WeaveSession("client", true);
                session.prepare(VSS, List.of(OTHER));
                var transformer = (IMixinTransformer) GateBridge.field(session, "transformer");
                var environment = (MixinEnvironment) GateBridge.field(session, "environment");
                var targets = wrap ? List.of("world/level/Level", "server/level/ServerLevel", "world/entity/Entity")
                        : List.of("world/level/Level");
                for (String key : targets) {
                    String owner = "net/minecraft/" + key;
                    byte[] data = Objects.requireNonNull(world.resource(owner + ".class"));
                    byte[] transformed = transformer.transformClass(environment, owner.replace('/', '.'), data);
                    var reader = new ClassReader(transformed);
                    reader.accept(new CheckClassAdapter(new ClassWriter(0), true), ClassReader.EXPAND_FRAMES);
                    System.out.println("PASS CheckClassAdapter " + owner);
                    var node = new ClassNode();
                    reader.accept(node, ClassReader.EXPAND_FRAMES);
                    if (!wrap) {
                        count(node, "competitor$read", 1);
                        count(node, "enterY", 1);
                    } else if (key.equals("world/level/Level")) {
                        wrappedRead(node, "getBlockState");
                        wrappedRead(node, "getFluidState");
                        WrappedCalls.export(node, Path.of(args[2]), "LevelCalls", "getBlockState", "getFluidState");
                    } else if (key.endsWith("ServerLevel")) count(node, "vss$flightRange", 1);
                    else {
                        count(node, "lambda$isInWall$", "movementAir", 1);
                        count(node, "lambda$isInWall$", "competitor$wrap", 1);
                        beforeLoad(node);
                        var wall = node.methods.stream().filter(m -> m.name.startsWith("lambda$isInWall$"))
                                .findFirst().orElseThrow();
                        WrappedCalls.export(node, Path.of(args[2]), "WallCalls", wall.name);
                    }
                }
                if (!run.problems.isEmpty()) throw new AssertionError(run.problems);
            } finally {
                GateBridge.end();
            }
        }
    }
}
