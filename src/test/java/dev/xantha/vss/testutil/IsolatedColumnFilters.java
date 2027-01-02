package dev.xantha.vss.testutil;

import dev.xantha.vss.api.column.ColumnFilters;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.extension.BeforeAllCallback;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.extension.ExtensionContext;

/** Registration freezes on the first snapshot. Give each provider fixture its own registration cycle. */
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
@ExtendWith(IsolatedColumnFilters.Scope.class)
public @interface IsolatedColumnFilters {
    final class Scope implements BeforeAllCallback {
        @Override public void beforeAll(ExtensionContext context) throws ReflectiveOperationException {
            var providers = ColumnFilters.class.getDeclaredField("ENTRIES");
            var frozen = ColumnFilters.class.getDeclaredField("frozen");
            providers.setAccessible(true);
            frozen.setAccessible(true);
            @SuppressWarnings("unchecked")
            var entries = (Map<String, Object>) providers.get(null);
            var previous = new LinkedHashMap<>(entries);
            var snapshot = frozen.get(null);
            var store = context.getStore(ExtensionContext.Namespace.create(IsolatedColumnFilters.class));
            store.put("restore", (ExtensionContext.Store.CloseableResource) () -> {
                entries.clear();
                entries.putAll(previous);
                frozen.set(null, snapshot);
            });
            entries.clear();
            frozen.set(null, null);
        }
    }
}
