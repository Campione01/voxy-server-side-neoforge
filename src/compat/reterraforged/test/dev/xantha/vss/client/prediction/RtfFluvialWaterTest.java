package dev.xantha.vss.client.prediction;

import static org.junit.jupiter.api.Assertions.*;

import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;

/**
 * Predicted water of ReTerraForged columns, with -PvssReTerraForgedJar. A release with REALISTIC hydrology answers for each
 * column through its own WaterSurfaceResolver, one block below VSS's top face; an earlier one has only the sea's fluid.
 */
@EnabledIfSystemProperty(named = "vss.reTerraForgedJar", matches = ".+")
class RtfFluvialWaterTest {
    private static final String WORLD = "raccoonman.reterraforged.world.worldgen.";
    private static final String RESOLVER = WORLD + "surface.fluvial.WaterSurfaceResolver";
    private static final int DRY = Integer.MIN_VALUE;

    @BeforeAll static void bootstrap() { ClientTerrainSamplerTest.bootstrapMinecraft(); }

    private static final class RtfLoader extends URLClassLoader {
        private final boolean withoutResolver;
        RtfLoader(boolean withoutResolver) throws Exception {
            super(new URL[]{Path.of(System.getProperty("vss.reTerraForgedJar")).toUri().toURL()}, RtfFluvialWaterTest.class.getClassLoader());
            this.withoutResolver = withoutResolver;
        }
        @Override protected Class<?> findClass(String name) throws ClassNotFoundException {
            if (!withoutResolver || !name.equals(RESOLVER)) return super.findClass(name);
            var changed = new ClassWriter(0);
            changed.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, name.replace('.', '/'), null, "java/lang/Object", null);
            changed.visitEnd();
            return defineClass(name, changed.toByteArray(), 0, changed.toByteArray().length);
        }
    }

    /**
     * RTF's own levels and cells built with RTF's own marks. The context holds nothing but the levels: building a whole one needs
     * RTF's registries, which NeoForge creates once per JVM.
     */
    private record Rtf(ClassLoader loader, Object context, Object levels) {
        static Rtf open(ClassLoader loader) throws Exception {
            var unsafe = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
            unsafe.setAccessible(true);
            Object context = ((sun.misc.Unsafe) unsafe.get(null)).allocateInstance(loader.loadClass(WORLD + "GeneratorContext"));
            Object levels = loader.loadClass(WORLD + "cell.heightmap.Levels").getConstructor(int.class, int.class).newInstance(256, 63);
            context.getClass().getField("levels").set(context, levels);
            return new Rtf(loader, context, levels);
        }
        Class<?> type(String name) throws Exception { return loader.loadClass(WORLD + name); }
        float height(int topBlock) throws Exception { return (float) levels.getClass().getMethod("scale", int.class).invoke(levels, topBlock); }
        Object cell(int topBlock) throws Exception {
            Object cell = type("cell.Cell").getConstructor().newInstance();
            set(cell, "height", height(topBlock));
            return cell;
        }
        void mark(String name, Object... arguments) throws Exception {
            for (var method : type("cell.fluvial.FluvialMarks").getMethods())
                if (method.getName().equals(name) && method.getParameterCount() == arguments.length) { method.invoke(null, arguments); return; }
            throw new NoSuchMethodException(name);
        }
        Object channel(int bed, float waterLevel) throws Exception {
            Object cell = cell(bed);
            mark("channel", cell, 10.0F);
            set(cell, "fluvialWaterLevel", waterLevel);
            return cell;
        }
        Object lake(int bed, float waterLevel) throws Exception {
            Object cell = cell(bed);
            mark("lake", cell, true, waterLevel);
            return cell;
        }
        Object dry(int top, String landform, float waterLevel) throws Exception {
            Object cell = cell(top);
            mark("dry", cell, type("cell.fluvial.FluvialLandform").getField(landform).get(null));
            set(cell, "fluvialWaterLevel", waterLevel);
            return cell;
        }
        Object block(int solidTop, int waterTop, String wet) throws Exception {
            Class<?> column = type("hydrology.v2.BlockFacts$Column");
            for (var constructor : column.getConstructors()) if (constructor.getParameterCount() == 12)
                return constructor.newInstance(4, -9, solidTop, waterTop, constant("WetKind", wet), constant("Material", "BASE"),
                        0, -1L, false, 0L, null, List.of());
            throw new NoSuchMethodException("BlockFacts.Column");
        }
        @SuppressWarnings({"unchecked", "rawtypes"})
        private Object constant(String type, String name) throws Exception {
            return Enum.valueOf((Class) type("hydrology.v2.Round6Contracts$" + type), name);
        }
        static void set(Object cell, String field, Object value) throws Exception { cell.getClass().getField(field).set(cell, value); }
    }

    private record Column(Object cell, int topWaterBlock) { }

    private static Map<String, Column> columns(Rtf rtf) throws Exception {
        int sea = rtf.levels.getClass().getField("waterY").getInt(rtf.levels);
        float seaLevel = rtf.levels.getClass().getField("water").getFloat(rtf.levels);
        var columns = new LinkedHashMap<String, Column>();
        columns.put("river channel", new Column(rtf.channel(80, rtf.height(84)), 84));
        columns.put("river channel at the sea's level", new Column(rtf.channel(sea - 3, seaLevel), sea));
        columns.put("river channel above its water", new Column(rtf.channel(85, rtf.height(84)), DRY));
        columns.put("lake", new Column(rtf.lake(90, rtf.height(100)), 100));
        Object rill = rtf.cell(99);
        rtf.mark("rill", rill, rtf.type("hydrology.rill.RillPlan$Column").getConstructor(int.class, int.class, int.class, int.class)
                .newInstance(3, -5, 96, 97), rtf.height(97));
        columns.put("narrow rill, cut below the cell's height", new Column(rill, 97));
        Object bed = rtf.channel(80, rtf.height(90));
        Rtf.set(bed, "fluvialBlock", rtf.block(80, 83, "RIVER"));
        columns.put("exact bed, whose water differs from the cell's level", new Column(bed, 83));
        Object bank = rtf.dry(80, "BANK", rtf.height(90));
        Rtf.set(bank, "fluvialBlock", rtf.block(80, DRY, "DRY"));
        columns.put("exact dry bank", new Column(bank, DRY));
        Object moved = rtf.channel(80, rtf.height(90));
        Rtf.set(moved, "fluvialBlock", rtf.block(78, 83, "RIVER"));
        columns.put("exact bed at another height than the cell", new Column(moved, 90));
        columns.put("sea", new Column(rtf.dry(sea - 20, "SEA", seaLevel), DRY));
        columns.put("dry land", new Column(rtf.cell(90), DRY));
        columns.put("floodplain beside a river", new Column(rtf.dry(82, "FLOODPLAIN", rtf.height(84)), DRY));
        return columns;
    }

    @Test
    void everyKindOfColumnHasTheWaterOfRtfsOwnResolver() throws Exception {
        try (var loader = new RtfLoader(false)) {
            var rtf = Rtf.open(loader);
            var water = new FreeTerraForgedWater(rtf.context);
            Class<?> resolver;
            try {
                resolver = loader.loadClass(RESOLVER);
            } catch (ClassNotFoundException earlierRelease) {
                for (String terrain : List.of("RIVER", "LAKE", "WETLAND", "DEEP_OCEAN", "FLATS")) {
                    Object cell = rtf.cell(terrain.equals("DEEP_OCEAN") ? 30 : 80);
                    Rtf.set(cell, "terrain", rtf.type("cell.terrain.TerrainType").getField(terrain).get(null));
                    assertEquals(DRY, water.surfaceY(cell), terrain + ": only the generator's sea level");
                }
                return;
            }
            var own = resolver.getMethod("surfaceY", rtf.type("cell.Cell"), rtf.levels.getClass());
            var floor = resolver.getMethod("floorY", rtf.type("cell.Cell"), rtf.levels.getClass());
            var rills = new java.util.ArrayList<Integer>();
            for (var entry : columns(rtf).entrySet()) {
                Object cell = entry.getValue().cell();
                int top = (int) own.invoke(null, cell, rtf.levels);
                assertEquals(entry.getValue().topWaterBlock(), top, "RTF's top water block, " + entry.getKey());
                assertEquals(top == DRY ? DRY : top + 1, water.surfaceY(cell), "VSS's water surface, " + entry.getKey());
                boolean rill = cell.getClass().getField("fluvialRill").get(cell) != null;
                assertEquals(rill ? (int) floor.invoke(null, cell, rtf.levels) + 1 : DRY, water.rillGroundY(cell), "bed below the density's ground, " + entry.getKey());
                if (rill) rills.add(water.rillGroundY(cell));
            }
            assertEquals(List.of(97), rills);
        }
    }

    @Test
    void aResolverOfAnotherShapeLeavesOnlyTheWaterOut() throws Exception {
        try (var loader = new RtfLoader(true)) {
            var rtf = Rtf.open(loader);
            var water = new FreeTerraForgedWater(rtf.context);
            Object cell = rtf.cell(80);
            for (var field : cell.getClass().getFields())
                if (field.getName().equals("fluvialWaterLevel")) cell = rtf.channel(80, rtf.height(84));
            assertEquals(DRY, water.surfaceY(cell));
            assertEquals(DRY, water.rillGroundY(cell));
        }
    }
}
