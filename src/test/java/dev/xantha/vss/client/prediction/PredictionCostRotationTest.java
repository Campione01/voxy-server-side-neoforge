package dev.xantha.vss.client.prediction;

import com.google.gson.JsonParser;
import dev.xantha.vss.client.prediction.PredictionFarPolicy.PreviewRotation;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalTime;
import java.util.Arrays;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class PredictionCostRotationTest {
    @Test void continuousDemandSharesAreaAndPreservesFirstCover() {
        var rotation = new PreviewRotation();
        int available = 0;
        for (int ring = 1; ring <= 3; ring++)
            for (int s = 0; s < 3; s++) available |= 1 << PreviewRotation.bucket(ring, s);
        for (int ring = 1; ring <= 3; ring++) {
            int first = rotation.choose(available, ring);
            assertEquals(PreviewRotation.bucket(ring, 2), first);
            assertEquals(first, rotation.choose(available, ring), "a refusal must spend nothing");
            rotation.admitted(4, ring);
        }
        // Warm through one full area cycle (16 small, 4 medium, 1 wide)
        // after the first-cover exception, then compare steady-state area.
        long[] area = new long[3];
        int seen = 0;
        for (int i = -21; i < 210; i++) {
            int chosen = rotation.choose(available, 1);
            assertTrue(chosen > 0);
            int size = (chosen - 1) % 3;
            int ring = (chosen - 1) / 3 + 1;
            if (i >= 0) {
                area[size] += footprint(2 + size);
                seen |= 1 << chosen;
            }
            rotation.admitted(2 + size, ring);
        }
        assertEquals(available, seen, "all ring and size combinations must advance");
        Arrays.sort(area);
        assertTrue(area[2] - area[0] <= footprint(4), Arrays.toString(area));
    }

    private static int footprint(int lod) {
        int span = VssLodLayout.BASE_TILE_BLOCKS << lod;
        return span * span;
    }

    // Standalone replay only. No machine-specific data dependency in the unit test.
    private static final String FUNNEL = "VSS_PREDICTION_FUNNEL ";
    private static final Pattern CLOCK = Pattern.compile(" (\\d{2}:\\d{2}:\\d{2})\\.");
    private static final Pattern RINGS = Pattern.compile("(?:512-1024|1024-2048|>=2048)=(\\d+)/(\\d+)");
    private static final int START = LocalTime.of(13,57,2).toSecondOfDay();
    private static final int JUMP = LocalTime.of(14,45,45).toSecondOfDay();

    private static final class Window {
        final int[] admitted = new int[5], started = new int[5], published = new int[5];
        int terrain;
        Window(String json) {
            for (var item : JsonParser.parseString(json).getAsJsonObject().getAsJsonArray("groups")) {
                var group = item.getAsJsonObject();
                if (!"minecraft:overworld".equals(group.get("dimension").getAsString())) continue;
                var events = group.getAsJsonObject("events");
                String lane = group.get("lane").getAsString();
                int lod = group.get("lod").getAsInt();
                if (lane.equals("terrain")) terrain += events.get("admitted").getAsInt();
                if (!lane.equals("surface") || lod < 0 || lod >= admitted.length) continue;
                admitted[lod] += events.get("admitted").getAsInt();
                started[lod] += events.get("started").getAsInt();
                published[lod] += events.get("published").getAsInt();
            }
        }
    }

    private static int sum(int[] counts) { return Arrays.stream(counts).sum(); }

    private static final class Replay {
        final PreviewRotation rotation = new PreviewRotation();
        final int[] pending = new int[5], old = new int[5], revised = new int[5];
        int rings, next = 1, windows, terrain, admitted;
        int oldWide = -1, newWide = -1, oldSix, newSix, observedSix, sixRings;
        long availableArea, used;

        void rings(String line, int time) {
            var matcher = RINGS.matcher(line);
            int occupied = 0, crowned = 0;
            for (int ring = 1; ring <= 3; ring++) {
                if (!matcher.find()) throw new IllegalArgumentException("Missing ring");
                if (Integer.parseInt(matcher.group(1)) > 0) occupied |= 1 << ring;
                if (Integer.parseInt(matcher.group(2)) > 0) crowned |= 1 << ring;
            }
            rings = occupied;
            if (time <= 360) {
                observedSix = Integer.parseInt(line.split(", wide=")[1].split(",")[0]);
                sixRings = crowned;
            }
        }

        // Old = measured publication order. The revised mix can exchange work only
        // within the same accumulated area and generation capacity. A queued admission
        // is an optimistic supply bound: the log cannot identify retries or cache hits.
        void accept(Window window, int time) {
            windows++;
            terrain += window.terrain;
            admitted += sum(window.admitted);
            for (int lod = 0; lod < 5; lod++) {
                old[lod] += window.published[lod];
                pending[lod] += window.admitted[lod];
                availableArea += (long) footprint(lod) * window.published[lod];
            }
            if (oldWide < 0 && old[3] + old[4] > 0) oldWide = time;
            // Hold terrain service fixed and allow at most one preview per three
            // terrain admissions. A direct close job may retain its old opportunity.
            int slots = Math.max(sum(old), terrain / 3) - sum(revised);
            while (slots-- > 0) {
                int mask = 0;
                for (int lod = 2; lod <= 4; lod++) {
                    if (pending[lod] == 0 || used + footprint(lod) > availableArea) continue;
                    // No key-to-ring mapping in FUNNEL. Treat occupied rings as
                    // eligible, using the outer ring until the first populated sample.
                    for (int ring = 1; ring <= 3; ring++)
                        if (((rings == 0 ? 8 : rings) & (1 << ring)) != 0)
                            mask |= 1 << PreviewRotation.bucket(ring, PreviewRotation.size(lod));
                }
                int bucket = rotation.choose(mask, next);
                int lod = bucket == 0 ? -1 : 2 + (bucket - 1) % 3;
                // Keep normal near surface service. Spend the space released by
                // a smaller choice on waiting close work before another parent.
                for (int near = 0; near <= 1; near++) {
                    if (pending[near] > 0 && used + footprint(near) <= availableArea
                            && (lod < 0 || revised[near] < old[near] || used < releasedUntil)) {
                        lod = near;
                        break;
                    }
                }
                if (lod < 0) break;
                if (lod >= 2) {
                    int ring = 1 + (bucket - 1) / 3;
                    rotation.admitted(lod, ring);
                    next = ring % 3 + 1;
                    if (lod < 4 && pending[4] > 0 && availableArea - used >= footprint(4))
                        releasedUntil = used + footprint(4);
                }
                if (newWide < 0 && lod >= 3) newWide = time;
                used += footprint(lod);
                revised[lod]++;
                pending[lod]--;
            }
            if (time <= 360) {
                oldSix = old[3] + old[4];
                newSix = revised[3] + revised[4];
            }
        }
        long releasedUntil;
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 1) throw new IllegalArgumentException("Supply the S29 diagnostic log");
        var replay = new Replay();
        int seamWindows = 0, prior = 0, firstOld = -1, firstNew = -1, closePublications = 0;
        try (var lines = Files.newBufferedReader(Path.of(args[0]))) {
            String line;
            while ((line = lines.readLine()) != null) {
                var clock = CLOCK.matcher(line);
                if (!clock.find()) continue;
                int at = LocalTime.parse(clock.group(1)).toSecondOfDay();
                if (at < START || at > JUMP + 15) continue;
                if (line.contains("VSS far rings: dimension=minecraft:overworld") && at <= START + 2700)
                    replay.rings(line, at - START);
                int pos = line.indexOf(FUNNEL);
                if (pos < 0 || at > START + 2700 && at <= JUMP) continue;
                var window = new Window(line.substring(pos + FUNNEL.length()));
                if (at <= START + 2700) {
                    replay.accept(window, at - START);
                    continue;
                }
                // Conditional contention example: covered bare seam and continuous
                // far demand after navigation. Window-end timestamps bound the first
                // free worker. The log provides no seam key or exact burst phase.
                seamWindows++;
                if (sum(window.started) > 0) {
                    if (firstNew < 0) firstNew = at - JUMP;
                    if (firstOld < 0 && prior < 12 && prior % 4 == 0) firstOld = at - JUMP;
                }
                closePublications += window.published[0] + window.published[1];
                prior += window.terrain + sum(window.admitted);
            }
        }
        if (replay.windows == 0 || replay.rings == 0 || seamWindows != 3 || replay.used > replay.availableArea)
            throw new IllegalArgumentException("Incomplete S29 windows or area overflow");
        System.out.printf("S29 45min windows=%d admitted=%d fixedTerrainAdmissions=%d area(old/new)=%d/%d%n",
                replay.windows, replay.admitted, replay.terrain, replay.availableArea, replay.used);
        System.out.printf("surface published observed=%d %s LOD0-1=%d, projected=%d %s LOD0-1=%d%n",
                sum(replay.old), Arrays.toString(replay.old), replay.old[0] + replay.old[1],
                sum(replay.revised), Arrays.toString(replay.revised), replay.revised[0] + replay.revised[1]);
        System.out.printf("first LOD3-4 window end seconds observed/projected=%d/%d, +6min cumulative=%d/%d, observed retained wide=%d crowned far rings=%d%n",
                replay.oldWide, replay.newWide, replay.oldSix, replay.newSix,
                replay.observedSix, Integer.bitCount(replay.sixRings));
        System.out.printf("jump +15s observed close publications=%d, conditional seam first chance seconds old/new=%s/%s%n",
                closePublications, firstOld < 0 ? ">15" : firstOld, firstNew < 0 ? ">15" : firstNew);
        System.out.println("Model only: admitted supply can include retries, footprint proxies cost, ring membership and seam readiness are inferred. No measured speedup or seam publication time.");
    }
}
