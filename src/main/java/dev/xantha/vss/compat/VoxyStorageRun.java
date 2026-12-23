package dev.xantha.vss.compat;

import dev.xantha.vss.common.VSSLogger;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;
import java.util.UUID;
import java.util.function.LongConsumer;

/**
 * The time during which Voxy has any world storage open. Voxy writes sections without RocksDB's log and flushes them only
 * while it closes a storage, so a killed game loses even sections whose write batch was committed. Nothing received during
 * a run may be trusted by a later game start before the run is closed.
 */
public final class VoxyStorageRun {
    private static final Set<Object> OPEN = Collections.newSetFromMap(new IdentityHashMap<>());
    /** Stands for no open storage, and for Voxy versions whose completed close cannot be observed. */
    private static final VoxyStorageRun NONE = new VoxyStorageRun(0L);
    private static volatile VoxyStorageRun current = NONE;
    private static volatile LongConsumer closeListener;
    private final long id;
    private volatile boolean closed;

    private VoxyStorageRun(long id) {
        this.id = id;
        closed = id == 0L;
    }

    /** Never null. Without an observable open storage this is a closed run with id zero. */
    public static VoxyStorageRun current() { return current; }

    /** Unique across game starts; zero only when there was no observable open storage. */
    public long id() { return id; }

    /** True once every storage of the run has written everything it held to disk, or when that cannot be observed. */
    public boolean closed() { return closed; }

    /**
     * Called with the id of each closed run, on the thread closing Voxy's storage and possibly under Voxy's world lock:
     * the listener must not wait for a lock whose holder may ask Voxy for a world.
     */
    public static void onClose(LongConsumer listener) { closeListener = listener; }

    static void opened(Object storage) {
        if (!closeObserved(storage)) return;
        synchronized (OPEN) {
            OPEN.add(storage);
            // The version bits of a random UUID keep the id from being zero.
            if (current == NONE) current = new VoxyStorageRun(UUID.randomUUID().getMostSignificantBits());
        }
    }

    /** Injected into WorldEngine.free, which refuses to run with loaded sections, after its storage flush succeeded. */
    public static void flushed(Object storage) {
        VoxyStorageRun finished;
        synchronized (OPEN) {
            if (!OPEN.remove(storage) || !OPEN.isEmpty()) return;
            finished = current;
            finished.closed = true;
            current = NONE;
        }
        LongConsumer listener = closeListener;
        if (listener == null) return;
        try {
            listener.accept(finished.id);
        } catch (RuntimeException failure) {
            VSSLogger.warn("Could not record that Voxy closed its storage; this session's LOD columns will be requested again", failure);
        }
    }

    private static boolean closeObserved(Object storage) {
        try {
            Class<?> engine = Class.forName("me.cortex.voxy.common.world.WorldEngine", false, storage.getClass().getClassLoader());
            return Boolean.TRUE.equals(engine.getMethod("vss$storageCloseReady").invoke(null));
        } catch (ReflectiveOperationException unsupported) {
            return false;
        }
    }
}
