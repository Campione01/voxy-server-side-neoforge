package dev.xantha.vss.client.prediction;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import net.minecraft.util.KeyDispatchDataCodec;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.SurfaceRules;

/**
 * Compile the immutable sequence/test structure once per prediction owner.
 * Only the shape crosses chunks. Bind every opaque rule in source order to
 * its own context, including rules that may capture a pooled terrain cell.
 */
final class PredictionSurfaceProgram extends SurfaceRules {
    private record Entry(RuleSource source, RuleSource prepared) {}
    private volatile Entry entry;

    RuleSource prepare(RuleSource source) {
        Entry known = entry;
        if (known != null && known.source == source) return known.prepared;
        RuleSource prepared;
        try {
            prepared = compile(source);
        } catch (ReflectiveOperationException | RuntimeException unavailable) {
            // Unknown layouts keep the original binding operation.
            prepared = source;
        }
        entry = new Entry(source, prepared);
        return prepared;
    }

    private static RuleSource compile(RuleSource source) throws ReflectiveOperationException {
        var builder = new Builder();
        builder.emit(source);
        if (builder.instructions.size() == 1) return (RuleSource) builder.slots.getFirst();
        int[] slots = new int[builder.instructions.size()], skip = new int[slots.length];
        for (int i = 0; i < slots.length; i++) {
            var instruction = builder.instructions.get(i);
            slots[i] = instruction.slot;
            skip[i] = instruction.skip;
        }
        return new Program(source, builder.slots.toArray(Function[]::new), slots, skip);
    }

    private static Object component(Object record, String name) throws ReflectiveOperationException {
        var method = record.getClass().getDeclaredMethod(name);
        method.setAccessible(true);
        return method.invoke(record);
    }

    private record Instruction(int slot, int skip) {}

    private static final class Builder {
        final List<Instruction> instructions = new ArrayList<>();
        final List<Function<Context, ?>> slots = new ArrayList<>();
        final Map<ConditionSource, Integer> shared = new HashMap<>();
        static final String VANILLA = "net.minecraft.world.level.levelgen.SurfaceRules$";

        int add(Function<Context, ?> source) {
            slots.add(source);
            return slots.size() - 1;
        }

        int predicate(ConditionSource source) {
            // These vanilla record conditions depend only on their value and
            // the current context. Do not compare or coalesce modded predicates.
            return switch (source.getClass().getName()) {
                case VANILLA + "StoneDepthCheck", VANILLA + "NoiseThresholdConditionSource",
                        VANILLA + "WaterConditionSource", VANILLA + "YConditionSource" ->
                        shared.computeIfAbsent(source, this::add);
                default -> add(source);
            };
        }

        void emit(RuleSource source) throws ReflectiveOperationException {
            switch (source.getClass().getName()) {
                case VANILLA + "SequenceRuleSource" -> {
                    for (Object child : (List<?>) component(source, "sequence")) emit((RuleSource) child);
                }
                case VANILLA + "TestRuleSource" -> {
                    int at = instructions.size();
                    int slot = predicate((ConditionSource) component(source, "ifTrue"));
                    instructions.add(null);
                    emit((RuleSource) component(source, "thenRun"));
                    instructions.set(at, new Instruction(slot, instructions.size()));
                }
                case "terrablender.worldgen.surface.NamespacedSurfaceRuleSource" -> {
                    // Keep TerraBlender's dispatch and iteration order.
                    var original = (Map<?, ?>) component(source, "sources");
                    var branches = new LinkedHashMap<String, RuleSource>();
                    for (var e : original.entrySet()) branches.put((String) e.getKey(), compile((RuleSource) e.getValue()));
                    var base = compile((RuleSource) component(source, "base"));
                    var constructor = source.getClass().getConstructor(RuleSource.class, Map.class);
                    var rule = (RuleSource) constructor.newInstance(base, Collections.unmodifiableMap(branches));
                    instructions.add(new Instruction(add(rule), 0));
                }
                default -> instructions.add(new Instruction(add(source), 0));
            }
        }
    }

    // Transient execution view only. The generator and serialized profile keep the original source.
    private record Program(RuleSource original, Function<Context, ?>[] bindings, int[] slots, int[] skip)
            implements RuleSource {
        @Override public KeyDispatchDataCodec<? extends RuleSource> codec() { return original.codec(); }

        @Override public SurfaceRule apply(Context context) {
            Object[] bound = new Object[bindings.length];
            for (int i = 0; i < bindings.length; i++) bound[i] = bindings[i].apply(context);
            return (x, y, z) -> {
                for (int i = 0; i < slots.length;) {
                    Object op = bound[slots[i]];
                    if (skip[i] != 0) {
                        i = test(op) ? i + 1 : skip[i];
                    } else {
                        BlockState state = ((SurfaceRule) op).tryApply(x, y, z);
                        if (state != null) return state;
                        i++;
                    }
                }
                return null;
            };
        }
    }

    // SurfaceRules.Condition is package-private.
    private static final MethodHandle TEST = conditionTest();

    private static MethodHandle conditionTest() {
        try {
            Class<?> type = Class.forName(SurfaceRules.class.getName() + "$Condition");
            var method = type.getDeclaredMethod("test");
            method.setAccessible(true);
            return MethodHandles.lookup().unreflect(method).asType(MethodType.methodType(boolean.class, Object.class));
        } catch (ReflectiveOperationException failure) {
            throw new ExceptionInInitializerError(failure);
        }
    }

    private static boolean test(Object condition) {
        try {
            return (boolean) TEST.invokeExact(condition);
        } catch (RuntimeException | Error failure) {
            throw failure;
        } catch (Throwable failure) {
            throw new IllegalStateException(failure);
        }
    }
}
