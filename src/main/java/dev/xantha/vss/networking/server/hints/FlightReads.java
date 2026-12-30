package dev.xantha.vss.networking.server.hints;

import dev.xantha.vss.common.VSSLogger;
import java.lang.StackWalker.StackFrame;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Iterator;
import java.util.Set;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.ServerPlayerGameMode;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LevelAccessor;
import net.minecraft.world.level.LevelReader;
import net.minecraft.world.level.LevelWriter;
import net.minecraft.world.level.biome.BiomeManager;
import net.neoforged.neoforge.event.EventHooks;

final class FlightReads {
    private FlightReads() {}

    private static final StackWalker STACK = StackWalker.getInstance(Set.of(
            StackWalker.Option.RETAIN_CLASS_REFERENCE, StackWalker.Option.SHOW_REFLECT_FRAMES));

    static StackFrame caller(boolean playerChunk) {
        return STACK.walk(frames -> caller(frames.dropWhile(f -> f.getDeclaringClass() != ServerChunkCache.class).iterator(), playerChunk));
    }

    static StackFrame tickCaller(boolean playerChunk) {
        return STACK.walk(frames -> caller(frames.dropWhile(f -> f.getDeclaringClass() != ServerChunkCache.class)
                .iterator(), playerChunk, true));
    }

    static StackFrame biomeCaller(boolean identifyReader) {
        return STACK.walk(frames -> biomeCaller(frames.dropWhile(f -> f.getDeclaringClass() != ServerChunkCache.class)
                .dropWhile(f -> f.getDeclaringClass() == ServerChunkCache.class).iterator(), identifyReader));
    }

    // Only the direct caller of Level.getChunk can authorize the generator fallback.
    static StackFrame biomeCaller(Iterator<StackFrame> frames, boolean identifyReader) {
        if (!frames.hasNext()) return null;
        var access = frames.next();
        if (access.getDeclaringClass() != Level.class || !access.getMethodName().equals("getChunk") || !frames.hasNext()) return null;
        var caller = frames.next();
        if (caller.getDeclaringClass() != LevelReader.class || !caller.getMethodName().equals("getNoiseBiome")) return null;
        while (identifyReader && frames.hasNext()) {
            var reader = frames.next();
            var type = reader.getDeclaringClass();
            if (type != LevelReader.class && type != BiomeManager.class && !jdk(type)) return reader;
        }
        return caller;
    }

    private static boolean jdk(Class<?> type) {
        var loader = type.getClassLoader();
        return loader == null || loader == ClassLoader.getPlatformClassLoader();
    }

    // These queries only project block or fluid values. Never unwrap a ray or a chunk accessor.
    private static boolean forwards(Class<?> type, String method) {
        if (type == BlockGetter.class)
            return method.equals("getBlockStates") || method.startsWith("lambda$getBlockStates$");
        // Occupancy and liquid predicates also select targets for placement or teleportation.
        return type == LevelReader.class && (method.equals("getBlockStatesIfLoaded")
                || method.startsWith("lambda$getBlockStatesIfLoaded$"));
    }

    static String context(StackFrame reader) {
        return STACK.walk(frames -> frames.dropWhile(f -> f.getDeclaringClass() != ServerChunkCache.class)
                .dropWhile(f -> reader == null ? f.getDeclaringClass() == ServerChunkCache.class
                        : f.getDeclaringClass() != reader.getDeclaringClass() || !f.getMethodName().equals(reader.getMethodName()))
                .skip(reader == null ? 0 : 1).filter(f -> !jdk(f.getDeclaringClass())).limit(3)
                .map(f -> f.getClassName() + "#" + f.getMethodName()).collect(java.util.stream.Collectors.joining(" < ")));
    }

    static StackFrame caller(Iterator<StackFrame> frames) {
        return caller(frames, false);
    }

    // Match the actual getChunk chain up to the public getter. Its wrapper is not its caller.
    static StackFrame caller(Iterator<StackFrame> frames, boolean playerChunk) {
        return caller(frames, playerChunk, false);
    }

    static StackFrame caller(Iterator<StackFrame> frames, boolean playerChunk, boolean tickRead) {
        StackFrame accessor = null;
        boolean scoped = false;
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
                return PlayerFlight.refused(frame, frame, "UNKNOWN_FRAME");
            }
            if (owner == LevelReader.class && name.equals("getChunk")
                    || owner == Level.class && (name.equals("getChunk") || name.equals("getChunkAt"))) {
                accessor = frame;
                continue;
            }
            if (owner != Level.class) return PlayerFlight.refused(frame, accessor == null ? frame : accessor, "UNKNOWN_FRAME");
            if (name.startsWith("redirect$") && (name.endsWith("$vss$blockChunk") || name.endsWith("$vss$fluidChunk"))) {
                scoped = tickRead;
                continue;
            }
            if (name.startsWith("getBlockState$mixinextras$wrapped$")
                    || name.startsWith("mixinextras$bridge$getBlockState$mixinextras$wrapped$")
                    || name.startsWith("wrapMethod$") && name.endsWith("$confluence$wrap")) continue;
            if (!(name.equals("getBlockState") || name.equals("getFluidState")))
                return PlayerFlight.refused(frame, frame, "ENTRY");
            boolean forwarded = false;
            StackFrame reader;
            Class<?> type;
            while (true) {
                if (!frames.hasNext()) return PlayerFlight.refused(frame, null, "NO_READER");
                reader = frames.next();
                type = reader.getDeclaringClass();
                if (!jdk(type) && !forwards(type, reader.getMethodName())) break;
                forwarded = true;
            }
            if (type != Entity.class && type != LivingEntity.class && type != Player.class && type != ServerPlayer.class) {
                if (forwarded && !scoped) return PlayerFlight.refused(reader, reader, "STREAM_READER");
                if (type.getName().startsWith("net.minecraft."))
                    return PlayerFlight.refused(reader, reader, "VANILLA_READER");
            }
            boolean movement = false;
            for (var current = reader; ; current = frames.next()) {
                Class<?> source = current.getDeclaringClass();
                String method = current.getMethodName();
                if (writes(source, method)) return PlayerFlight.refused(reader, current, "WRITE_PATH");
                if (source == EventHooks.class && method.startsWith("fireEntityTick")) {
                    if (!playerChunk && !scoped) return PlayerFlight.refused(reader, current, "OTHER_CHUNK");
                    movement = true;
                }
                if (source == ServerGamePacketListenerImpl.class && method.equals("handleMovePlayer")
                        || source == ServerPlayer.class && (method.equals("tick") || method.equals("doTick"))
                        || source == EventHooks.class && (method.startsWith("firePlayerTick")
                        || method.startsWith("fireServerTick") || method.startsWith("fireLevelTick"))) movement = true;
                if (!frames.hasNext()) return movement ? reader : PlayerFlight.refused(reader, null, "NO_MOVE_OR_TICK");
            }
        }
        return PlayerFlight.refused(accessor, null, "NO_ENTRY");
    }

    private static final String[] WRITE_PATHS = {
            "net.minecraft.commands.", "net.minecraft.server.commands.", "com.mojang.brigadier.",
            "net.minecraft.world.level.levelgen.", "net.minecraft.world.level.block.",
            "net.minecraft.world.level.material.", "net.minecraft.world.level.Explosion",
            "net.neoforged.neoforge.network."
    };
    private static final String[] LEVEL_WRITES = {
            "setBlock", "setBlockAndUpdate", "removeBlock", "destroyBlock", "setBlockEntity", "removeBlockEntity",
            "markAndNotifyBlock", "onBlockStateChange", "setBlocksDirty", "sendBlockUpdated", "blockUpdated",
            "blockEntityChanged", "neighborChanged", "neighborShapeChanged", "updateNeighborsAt",
            "updateNeighborsAtExceptFromFacing", "updateNeighbourForOutputSignal", "explode", "tickPrecipitation"
    };
    private static final String[] INTERACTIONS = {
            "handleBlockBreakAction", "incrementDestroyProgress", "destroyAndAck", "destroyBlock", "removeBlock",
            "useItem", "useItemOn", "handlePlayerAction", "handleUseItem", "handleUseItemOn", "handleInteract",
            "handleSetCommandBlock", "handleSetStructureBlock", "handleSetJigsawBlock", "handleJigsawGenerate",
            "handleSignUpdate", "handlePlaceRecipe"
    };

    // MixinExtras preserves the original name as a dollar-delimited part of a bridge or wrapped body.
    private static boolean named(String name, String part) {
        int index = name.indexOf(part);
        int end = index + part.length();
        return index >= 0 && (index == 0 || name.charAt(index - 1) == '$')
                && (end == name.length() || name.charAt(end) == '$');
    }

    private static boolean writes(Class<?> owner, String name) {
        for (String prefix : WRITE_PATHS) if (owner.getName().startsWith(prefix)) return true;
        if (owner == Level.class || owner == ServerLevel.class || owner == LevelAccessor.class || owner == LevelWriter.class) {
            for (String part : LEVEL_WRITES) if (named(name, part)) return true;
        } else if (owner == ServerGamePacketListenerImpl.class || owner == ServerPlayerGameMode.class) {
            if (owner == ServerPlayerGameMode.class && named(name, "tick")) return true;
            for (String part : INTERACTIONS) if (named(name, part)) return true;
        } else if (owner == LivingEntity.class) {
            return named(name, "createWitherRose") || named(name, "startSleeping")
                    || named(name, "stopSleeping") || named(name, "checkBedExists");
        } else if (owner == ServerPlayer.class) {
            return named(name, "findRespawnAndUseSpawnBlock") || named(name, "startSleepInBed");
        }
        return false;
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
