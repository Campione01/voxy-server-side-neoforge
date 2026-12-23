package dev.xantha.vss.client.prediction;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.util.Set;

/**
 * A FluvialOverlay of RTF 0.0.9 that owns nothing and has decided everything from the start: RTF's terrain as its REALISTIC
 * hydrology finds it. Without an overlay, or with a FLAT preset, RTF would carve the rivers of its older system instead.
 */
final class LegacyRtfDryOverlay implements InvocationHandler {
    /** RTF calls the last two only for columns the overlay owns. */
    private static final Set<String> ABSTRACT_METHODS = Set.of("owns", "mark", "compose");

    private LegacyRtfDryOverlay() { }

    /** @param type RTF's FluvialOverlay */
    static Object create(Class<?> type) {
        for (Method method : type.getMethods()) if (Modifier.isAbstract(method.getModifiers()) && !ABSTRACT_METHODS.contains(method.getName()))
            throw LegacyRtfInitialization.failure("RTF's hydrology overlay has a method that VSS does not know: " + method);
        return Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, new LegacyRtfDryOverlay());
    }

    static boolean isDry(Object overlay) {
        return overlay != null && Proxy.isProxyClass(overlay.getClass()) && Proxy.getInvocationHandler(overlay) instanceof LegacyRtfDryOverlay;
    }

    @Override public Object invoke(Object proxy, Method method, Object[] arguments) throws Throwable {
        return switch (method.getName()) {
            case "owns" -> false;
            case "suppressesLegacyRivers" -> true;
            case "hashCode" -> System.identityHashCode(proxy);
            case "equals" -> proxy == arguments[0];
            case "toString" -> "VSS overlay without hydrology";
            default -> {
                if (!method.isDefault()) throw new UnsupportedOperationException("No column is owned: " + method);
                yield InvocationHandler.invokeDefault(proxy, method, arguments);
            }
        };
    }
}
