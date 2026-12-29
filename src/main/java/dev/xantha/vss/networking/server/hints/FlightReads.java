package dev.xantha.vss.networking.server.hints;

import dev.xantha.vss.common.VSSLogger;
import java.lang.StackWalker.StackFrame;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Iterator;
import java.util.Set;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LevelAccessor;
import net.minecraft.world.level.LevelReader;
import net.minecraft.world.level.LevelWriter;

final class FlightReads {
    private FlightReads() {}

    private static final StackWalker STACK = StackWalker.getInstance(Set.of(
            StackWalker.Option.RETAIN_CLASS_REFERENCE, StackWalker.Option.SHOW_REFLECT_FRAMES));

    static StackFrame caller() {
        return STACK.walk(frames -> caller(frames.skip(2).iterator()));
    }

    // Match the actual getChunk chain up to the public getter. Its wrapper is not its caller.
    static StackFrame caller(Iterator<StackFrame> frames) {
        while (frames.hasNext()) {
            var frame = frames.next();
            Class<?> owner = frame.getDeclaringClass();
            String name = frame.getMethodName();
            if (owner == ServerChunkCache.class) {
                if (name.equals("getChunk") || name.startsWith("getChunk$mixinextras$wrapped$")
                        || name.startsWith("mixinextras$bridge$getChunk$mixinextras$wrapped$")
                        || name.startsWith("handler$") && name.endsWith("$vss$flightRead")
                        || name.startsWith("wrapMethod$") && (name.endsWith("$c2me_base$instrumentGetChunk")
                        || name.endsWith("$reterraforged$publishWarmRoadWeaverStarts"))) continue;
                return null;
            }
            if (owner == LevelReader.class && name.equals("getChunk")) continue;
            if (owner != Level.class) return null;
            if (name.equals("getChunk") || name.equals("getChunkAt")
                    || name.startsWith("getBlockState$mixinextras$wrapped$")
                    || name.startsWith("mixinextras$bridge$getBlockState$mixinextras$wrapped$")
                    || name.startsWith("wrapMethod$") && name.endsWith("$confluence$wrap")) continue;
            if (!(name.equals("getBlockState") || name.equals("getFluidState")) || !frames.hasNext()) return null;
            StackFrame reader = frames.next();
            Class<?> type = reader.getDeclaringClass();
            if (type == Level.class || type == ServerLevel.class || type == LevelAccessor.class
                    || type == LevelWriter.class || type == BlockGetter.class || type == LevelReader.class
                    || type.getClassLoader() == null) return null;
            return reader;
        }
        return null;
    }

    private interface Preview {
        boolean contains(ServerLevel level, long position) throws ReflectiveOperationException;
    }

    private static final Preview PREVIEW = findPreview();

    static boolean previewing(ServerLevel level, int x, int z) {
        try {
            return PREVIEW.contains(level, ChunkPos.asLong(x, z));
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
            VSSLogger.warnOnce("Skipping flight reads: RoadWeaver preview lookup failed: " + unavailable);
            return true;
        }
    }

    private static Preview findPreview() {
        String name = "raccoonman.reterraforged.compat.roadweaver.RoadWeaverPreview";
        var loader = FlightReads.class.getClassLoader();
        try {
            Class<?> preview = Class.forName(name, false, loader);
            Method getter = Class.forName(name + "$Host", false, loader).getMethod("reterraforged$roadWeaverPreview");
            Field active = preview.getDeclaredField("active");
            active.setAccessible(true);
            return (level, pos) -> {
                Object state = getter.invoke(level);
                return state != null && ((Set<?>) active.get(state)).contains(pos);
            };
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
            if (unavailable instanceof ClassNotFoundException && name.equals(unavailable.getMessage())) {
                var mods = net.neoforged.fml.ModList.get();
                if (mods != null && !mods.isLoaded("reterraforged")) return (level, pos) -> false;
            }
            VSSLogger.warnOnce("Skipping flight reads: RoadWeaver preview inaccessible: " + unavailable);
            return (level, pos) -> true;
        }
    }
}
