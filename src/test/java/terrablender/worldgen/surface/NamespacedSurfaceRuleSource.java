package terrablender.worldgen.surface;

import java.util.HashMap;
import java.util.Map;
import java.util.function.Supplier;
import net.minecraft.core.Holder;
import net.minecraft.util.KeyDispatchDataCodec;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.levelgen.SurfaceRules;

/** The shape and the evaluation order of TerraBlender's rule, for tests without TerraBlender. */
public final class NamespacedSurfaceRuleSource extends SurfaceRules implements SurfaceRules.RuleSource {
    private final RuleSource base;
    private final Map<String, RuleSource> sources;

    public NamespacedSurfaceRuleSource(RuleSource base, Map<String, RuleSource> sources) {
        this.base = base;
        this.sources = sources;
    }

    public RuleSource base() { return base; }
    public Map<String, RuleSource> sources() { return sources; }

    @Override public KeyDispatchDataCodec<? extends RuleSource> codec() { throw new UnsupportedOperationException(); }

    @Override public SurfaceRule apply(Context context) {
        var rules = new HashMap<String, SurfaceRule>();
        sources.forEach((namespace, rule) -> rules.put(namespace, rule.apply(context)));
        var fallback = base.apply(context);
        return (x, y, z) -> {
            var biome = biome(context);
            var state = biome.is(key -> rules.containsKey(key.location().getNamespace()))
                    ? rules.get(biome.unwrapKey().orElseThrow().location().getNamespace()).tryApply(x, y, z) : null;
            return state == null ? fallback.tryApply(x, y, z) : state;
        };
    }

    @SuppressWarnings("unchecked")
    private static Holder<Biome> biome(Context context) {
        try {
            var field = Context.class.getDeclaredField("biome");
            field.setAccessible(true);
            return ((Supplier<Holder<Biome>>) field.get(context)).get();
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError(failure);
        }
    }
}
