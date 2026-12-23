package dev.xantha.vss.client.prediction;

import com.google.common.collect.MapMaker;
import dev.xantha.vss.common.VSSLogger;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.invoke.VarHandle;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import net.minecraft.core.Holder;
import net.minecraft.resources.ResourceKey;
import net.minecraft.util.KeyDispatchDataCodec;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.SurfaceRules;

/**
 * Prepares a surface rule tree so that a rule context binds only the rules its columns reach. The tree itself binds
 * every rule of every biome for each context, and a coarse prediction grid needs a context for each column.
 *
 * <p>Vanilla sequences, tests, blocks and biome checks and TerraBlender's namespace dispatch become one shared
 * instruction list. Every other rule and condition stays an object of its own, bound when a column first reaches it.
 * A prepared tree gives the same block as its source at every position. It is only for prediction workers and is
 * never serialized.
 */
final class PredictionSurfaceProgram extends SurfaceRules {
    private static final String VANILLA = "net.minecraft.world.level.levelgen.SurfaceRules$";
    private static final String NAMESPACED = "terrablender.worldgen.surface.NamespacedSurfaceRuleSource";
    private static final int SOURCES_PER_OWNER = 8;
    // One result per source object: ByePregen compiles again whenever a SurfaceSystem gets another root object.
    private static final ConcurrentMap<RuleSource, RuleSource> WHOLE = new MapMaker().weakKeys().weakValues().makeMap();
    private static final ConcurrentMap<RuleSource, RuleSource> NESTED = new MapMaker().weakKeys().weakValues().makeMap();

    private record Entry(RuleSource source, RuleSource prepared) { }

    private final boolean whole;
    /** The sources this owner got, each with its result. Replaced as a whole, so that readers need no lock. */
    private volatile Entry[] entries = {};
    private boolean unknownReported, replacedReported;

    private PredictionSurfaceProgram(boolean whole) { this.whole = whole; }

    /** For a caller that evaluates the rules itself: the whole tree becomes one program. */
    static PredictionSurfaceProgram whole() { return new PredictionSurfaceProgram(true); }

    /**
     * For SurfaceSystem.buildSurface: only TerraBlender dispatches inside the tree become programs. ByePregen compiles
     * the vanilla rules around them, and a dispatch at the root, but takes a program there for one unknown rule.
     */
    static PredictionSurfaceProgram nested() { return new PredictionSurfaceProgram(false); }

    /**
     * Any thread. Returns the source itself when there is nothing to prepare, when its shape is unknown, and when this
     * owner already got SOURCES_PER_OWNER others. Each owner logs the last two once.
     */
    RuleSource prepare(RuleSource source) {
        RuleSource known = find(source);
        if (known != null) return known;
        synchronized (this) {
            known = find(source);
            if (known != null) return known;
            // Citadel can merge its rules into another tree on every call. Preparing each costs more than binding it.
            if (entries.length == SOURCES_PER_OWNER) {
                if (!replacedReported) VSSLogger.warn("Prediction got more than " + SOURCES_PER_OWNER
                        + " surface rule trees for one generator; it binds every further tree whole for each context");
                replacedReported = true;
                return source;
            }
            RuleSource prepared = shared(source);
            Entry[] next = Arrays.copyOf(entries, entries.length + 1);
            next[entries.length] = new Entry(source, prepared);
            entries = next;
            return prepared;
        }
    }

    private RuleSource find(RuleSource source) {
        for (Entry entry : entries) if (entry.source == source) return entry.prepared;
        return null;
    }

    /** What every owner of this kind gets for the source. An unknown shape is not shared: each owner finds and logs it. */
    private RuleSource shared(RuleSource source) {
        var results = whole ? WHOLE : NESTED;
        RuleSource prepared = results.get(source);
        if (prepared != null) return prepared;
        try {
            prepared = compile(source);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unknown) {
            if (!unknownReported) VSSLogger.warn("Prediction does not know the shape of these surface rules; "
                    + "it binds the whole tree for each context instead", unknown);
            unknownReported = true;
            return source;
        }
        RuleSource first = results.putIfAbsent(source, prepared);
        return first == null ? prepared : first;
    }

    private RuleSource compile(RuleSource source) throws ReflectiveOperationException {
        if (whole) return program(source);
        return source.getClass().getName().equals(NAMESPACED) ? source : replaceDispatches(source);
    }

    private static RuleSource replaceDispatches(RuleSource source) throws ReflectiveOperationException {
        switch (source.getClass().getName()) {
            case NAMESPACED -> { return program(source); }
            case VANILLA + "SequenceRuleSource" -> {
                var rules = ((List<?>) component(source, "sequence")).toArray(RuleSource[]::new);
                boolean changed = false;
                for (int i = 0; i < rules.length; i++) {
                    var rule = replaceDispatches(rules[i]);
                    changed |= rule != rules[i];
                    rules[i] = rule;
                }
                return changed ? SurfaceRules.sequence(rules) : source;
            }
            case VANILLA + "TestRuleSource" -> {
                var then = (RuleSource) component(source, "thenRun");
                var rule = replaceDispatches(then);
                return rule == then ? source : SurfaceRules.ifTrue((ConditionSource) component(source, "ifTrue"), rule);
            }
            default -> { return source; }
        }
    }

    private static RuleSource program(RuleSource source) throws ReflectiveOperationException {
        var builder = new Builder();
        builder.rule(source);
        return builder.code.size() == WIDTH ? source : builder.build(source);
    }

    private static Object component(Object record, String name) throws ReflectiveOperationException {
        var method = record.getClass().getDeclaredMethod(name);
        method.setAccessible(true);
        return method.invoke(record);
    }

    // An instruction is an operation, its index into the table the operation uses, and a jump target.
    private static final int WIDTH = 3;
    private static final int TEST = 0, TEST_NOT = 1, BIOME = 2, BIOME_NOT = 3, STATE = 4, RULE = 5, DISPATCH = 6,
            JUMP = 7, END = 8;

    private record Dispatch(Map<String, Integer> branches, int base) {
        int target(Holder<Biome> biome) {
            return biome.is(key -> branches.containsKey(key.location().getNamespace()))
                    ? branches.get(biome.unwrapKey().orElseThrow().location().getNamespace()) : base;
        }
    }

    private static final class Builder {
        final IntArrayList code = new IntArrayList();
        private final List<Function<Context, ?>> nodes = new ArrayList<>();
        private final List<BlockState> states = new ArrayList<>();
        private final List<Predicate<ResourceKey<Biome>>> biomes = new ArrayList<>();
        private final List<Dispatch> dispatches = new ArrayList<>();
        private final Map<Object, Integer> shared = new HashMap<>();

        RuleSource build(RuleSource source) {
            add(END, 0);
            return new Program(source, code.toIntArray(), List.copyOf(nodes), states.toArray(BlockState[]::new),
                    List.copyOf(biomes), List.copyOf(dispatches));
        }

        void rule(RuleSource source) throws ReflectiveOperationException {
            switch (source.getClass().getName()) {
                case VANILLA + "SequenceRuleSource" -> {
                    for (Object rule : (List<?>) component(source, "sequence")) rule((RuleSource) rule);
                }
                case VANILLA + "TestRuleSource" -> {
                    int test = test((ConditionSource) component(source, "ifTrue"), false);
                    rule((RuleSource) component(source, "thenRun"));
                    jumpHere(test);
                }
                case VANILLA + "BlockRuleSource" -> {
                    states.add(Objects.requireNonNull((BlockState) component(source, "resultState")));
                    add(STATE, states.size() - 1);
                }
                case NAMESPACED -> dispatch(source);
                default -> add(RULE, node(source));
            }
        }

        private int test(ConditionSource source, boolean negated) throws ReflectiveOperationException {
            switch (source.getClass().getName()) {
                case VANILLA + "NotConditionSource" -> {
                    return test((ConditionSource) component(source, "target"), !negated);
                }
                case VANILLA + "BiomeConditionSource" -> {
                    if (!shared.containsKey(source)) {
                        shared.put(source, biomes.size());
                        biomes.add(biomeTest(source));
                    }
                    return add(negated ? BIOME_NOT : BIOME, shared.get(source));
                }
                default -> { return add(negated ? TEST_NOT : TEST, node(source)); }
            }
        }

        private void dispatch(RuleSource source) throws ReflectiveOperationException {
            var branches = new HashMap<String, Integer>();
            var ends = new IntArrayList();
            int index = dispatches.size();
            dispatches.add(null);
            add(DISPATCH, index);
            for (var branch : ((Map<?, ?>) component(source, "sources")).entrySet()) {
                branches.put((String) branch.getKey(), code.size());
                rule((RuleSource) branch.getValue());
                ends.add(add(JUMP, 0));
            }
            ends.forEach(this::jumpHere);
            dispatches.set(index, new Dispatch(branches, code.size()));
            rule((RuleSource) component(source, "base"));
        }

        private int node(Function<Context, ?> source) {
            // Equal vanilla rules answer alike, so one object can serve them all. Nothing is known about others.
            Integer known = vanilla(source) ? shared.putIfAbsent(source, nodes.size()) : null;
            if (known != null) return known;
            nodes.add(source);
            return nodes.size() - 1;
        }

        private int add(int operation, int index) {
            int at = code.size();
            code.add(operation);
            code.add(index);
            code.add(0);
            return at;
        }

        private void jumpHere(int instruction) { code.set(instruction + 2, code.size()); }

        @SuppressWarnings("unchecked")
        private static Predicate<ResourceKey<Biome>> biomeTest(ConditionSource source) throws ReflectiveOperationException {
            var field = source.getClass().getDeclaredField("biomeNameTest");
            field.setAccessible(true);
            return Objects.requireNonNull((Predicate<ResourceKey<Biome>>) field.get(source));
        }
    }

    private static boolean vanilla(Function<Context, ?> source) { return source.getClass().getName().startsWith(VANILLA); }

    /** What one biome answers to every biome test and dispatch of a program. */
    private record Answers(long[] matches, int[] targets) {
        boolean matches(int test) { return (matches[test >> 6] & 1L << (test & 63)) != 0; }
    }

    private static final class Program implements RuleSource {
        private final RuleSource original;
        private final int[] code;
        private final Function<Context, ?>[] nodes;
        private final boolean[] vanilla;
        private final BlockState[] states;
        private final List<Predicate<ResourceKey<Biome>>> biomes;
        private final List<Dispatch> dispatches;
        private final Map<Holder<Biome>, Answers> answers = new ConcurrentHashMap<>();
        private volatile boolean bindable;

        @SuppressWarnings("unchecked")
        Program(RuleSource original, int[] code, List<Function<Context, ?>> nodes, BlockState[] states,
                List<Predicate<ResourceKey<Biome>>> biomes, List<Dispatch> dispatches) {
            // Fail here, where the caller still has the original rules, when the context has other fields.
            Objects.requireNonNull(Access.BIOME);
            this.original = original;
            this.code = code;
            this.nodes = nodes.toArray(Function[]::new);
            this.vanilla = new boolean[this.nodes.length];
            for (int i = 0; i < vanilla.length; i++) vanilla[i] = vanilla(this.nodes[i]);
            this.states = states;
            this.biomes = biomes;
            this.dispatches = dispatches;
        }

        @Override public KeyDispatchDataCodec<? extends RuleSource> codec() { return original.codec(); }

        @Override public SurfaceRule apply(Context context) {
            var bound = new Bound(this, context);
            if (!bindable) {
                // A tree with a rule that cannot be bound must keep failing for every column, as its source does,
                // and not only for the columns that reach the rule.
                for (int i = 0; i < nodes.length; i++) bound.node(i);
                bindable = true;
            }
            return bound;
        }

        Answers answers(Holder<Biome> biome) {
            var known = answers.get(biome);
            if (known != null) return known;
            var matches = new long[(biomes.size() + 63) >> 6];
            for (int i = 0; i < biomes.size(); i++) if (biome.is(biomes.get(i))) matches[i >> 6] |= 1L << (i & 63);
            var targets = new int[dispatches.size()];
            for (int i = 0; i < targets.length; i++) targets[i] = dispatches.get(i).target(biome);
            known = new Answers(matches, targets);
            answers.put(biome, known);
            return known;
        }
    }

    /** One context's rules. Used by the thread that owns the context. */
    private static final class Bound implements SurfaceRule {
        private final Program program;
        private final Context context;
        private final Position start;
        private final Object[] nodes;
        private Holder<Biome> biome;
        private Answers answers;

        Bound(Program program, Context context) {
            this.program = program;
            this.context = context;
            start = Position.of(context);
            nodes = new Object[program.nodes.length];
        }

        @Override public BlockState tryApply(int x, int y, int z) {
            int[] code = program.code;
            Answers here = null;
            int at = 0;
            while (true) {
                int index = code[at + 1], jump = code[at + 2];
                switch (code[at]) {
                    case TEST -> at = test(index) ? at + WIDTH : jump;
                    case TEST_NOT -> at = test(index) ? jump : at + WIDTH;
                    case BIOME -> {
                        if (here == null) here = here();
                        at = here.matches(index) ? at + WIDTH : jump;
                    }
                    case BIOME_NOT -> {
                        if (here == null) here = here();
                        at = here.matches(index) ? jump : at + WIDTH;
                    }
                    case DISPATCH -> {
                        if (here == null) here = here();
                        at = here.targets[index];
                    }
                    case STATE -> { return program.states[index]; }
                    case RULE -> {
                        var state = ((SurfaceRule) node(index)).tryApply(x, y, z);
                        if (state != null) return state;
                        at += WIDTH;
                    }
                    case JUMP -> at = jump;
                    case END -> { return null; }
                    default -> throw new IllegalStateException("Surface program operation " + code[at]);
                }
            }
        }

        @SuppressWarnings("unchecked")
        private Answers here() {
            var current = (Holder<Biome>) ((Supplier<?>) Access.BIOME.get(context)).get();
            if (current != biome) {
                answers = program.answers(current);
                biome = current;
            }
            return answers;
        }

        private boolean test(int index) {
            try {
                return (boolean) Access.TEST.invokeExact(node(index));
            } catch (RuntimeException | Error failure) {
                throw failure;
            } catch (Throwable failure) {
                throw new IllegalStateException(failure);
            }
        }

        Object node(int index) {
            Object node = nodes[index];
            if (node == null) nodes[index] = node = bind(index);
            return node;
        }

        private Object bind(int index) {
            var source = program.nodes[index];
            // Vanilla rules read the position only when they run.
            if (program.vanilla[index]) return source.apply(context);
            // Others may read it while they are bound. Their source binds them before the context has a position.
            var now = Position.of(context);
            start.set(context);
            try {
                return source.apply(context);
            } finally {
                now.set(context);
            }
        }
    }

    /** Everything updateXZ and updateY change in a context. */
    private record Position(long updateXZ, long updateY, int x, int z, int surfaceDepth, int y, int waterHeight,
                            int stoneDepthBelow, int stoneDepthAbove, Supplier<?> biome) {
        static Position of(Context context) {
            return new Position((long) Access.UPDATE_XZ.get(context), (long) Access.UPDATE_Y.get(context),
                    (int) Access.X.get(context), (int) Access.Z.get(context), (int) Access.SURFACE_DEPTH.get(context),
                    (int) Access.Y.get(context), (int) Access.WATER_HEIGHT.get(context),
                    (int) Access.STONE_DEPTH_BELOW.get(context), (int) Access.STONE_DEPTH_ABOVE.get(context),
                    (Supplier<?>) Access.BIOME.get(context));
        }

        void set(Context context) {
            Access.UPDATE_XZ.set(context, updateXZ);
            Access.UPDATE_Y.set(context, updateY);
            Access.X.set(context, x);
            Access.Z.set(context, z);
            Access.SURFACE_DEPTH.set(context, surfaceDepth);
            Access.Y.set(context, y);
            Access.WATER_HEIGHT.set(context, waterHeight);
            Access.STONE_DEPTH_BELOW.set(context, stoneDepthBelow);
            Access.STONE_DEPTH_ABOVE.set(context, stoneDepthAbove);
            Access.BIOME.set(context, biome);
        }
    }

    private static final class Access {
        // SurfaceRules.Condition is package-private.
        static final MethodHandle TEST;
        static final VarHandle UPDATE_XZ, UPDATE_Y, X, Z, SURFACE_DEPTH, Y, WATER_HEIGHT, STONE_DEPTH_BELOW,
                STONE_DEPTH_ABOVE, BIOME;

        static {
            try {
                var test = Class.forName(VANILLA + "Condition").getDeclaredMethod("test");
                test.setAccessible(true);
                TEST = MethodHandles.lookup().unreflect(test).asType(MethodType.methodType(boolean.class, Object.class));
                var context = MethodHandles.privateLookupIn(Context.class, MethodHandles.lookup());
                UPDATE_XZ = context.findVarHandle(Context.class, "lastUpdateXZ", long.class);
                UPDATE_Y = context.findVarHandle(Context.class, "lastUpdateY", long.class);
                X = context.findVarHandle(Context.class, "blockX", int.class);
                Z = context.findVarHandle(Context.class, "blockZ", int.class);
                SURFACE_DEPTH = context.findVarHandle(Context.class, "surfaceDepth", int.class);
                Y = context.findVarHandle(Context.class, "blockY", int.class);
                WATER_HEIGHT = context.findVarHandle(Context.class, "waterHeight", int.class);
                STONE_DEPTH_BELOW = context.findVarHandle(Context.class, "stoneDepthBelow", int.class);
                STONE_DEPTH_ABOVE = context.findVarHandle(Context.class, "stoneDepthAbove", int.class);
                BIOME = context.findVarHandle(Context.class, "biome", Supplier.class);
            } catch (ReflectiveOperationException failure) {
                throw new ExceptionInInitializerError(failure);
            }
        }
    }
}
