package art.arcane.iris.auram.probe;

import art.arcane.iris.auram.probe.ChunkContent.Material;
import art.arcane.iris.auram.probe.ChunkContent.Surface;
import com.google.gson.JsonObject;
import net.minecraft.world.level.ChunkPos;

import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/** Standalone tests on the mapped classpath. No game or registry bootstrap required. */
public final class ChunkProbeTest {
    public static void main(String[] args) {
        windows();
        explicitTargets();
        content();
        ticketTiming();
        ticketSettings();
        System.out.println("PASS probe windows, explicit targets, bounds, content and per-ticket timing");
    }

    private static void windows() {
        Properties settings = new Properties();
        ProbeTargets fresh = ProbeTargets.read(settings);
        check(fresh.center().equals(new ChunkPos(-1024, -1024)), "default center");
        check(fresh.positions().size() == 9, "default size");
        JsonObject report = new JsonObject();
        fresh.describe(report);
        check(report.toString().equals("{\"centerX\":-1024,\"centerZ\":-1024,\"requested\":9}"), "default fields");
        settings.setProperty("auramiris.probe.adjacent", "true");
        var restart = ProbeTargets.read(settings).positions();
        check(restart.size() == 18 && restart.subList(0, 9).equals(fresh.positions()), "restart prefix");
        for (int n = 0; n < 18; n++) {
            ChunkPos expected = new ChunkPos(-1025 + n % 3 + 3 * (n / 9), -1025 + n % 9 / 3);
            check(restart.get(n).equals(expected), "window order at " + n);
        }
        settings.setProperty("auramiris.probe.centerX", "1874996");
        reject(settings, "3x3");
        settings.setProperty("auramiris.probe.adjacent", "false");
        check(ProbeTargets.read(settings).positions().size() == 9, "legal single window");
    }

    private static void explicitTargets() {
        Properties settings = new Properties();
        settings.setProperty("auramiris.probe.adjacent", "true");
        settings.setProperty("auramiris.probe.centerZ", "ignored");
        String key = "auramiris.probe.targets";
        settings.setProperty(key, " -7, 9 ;1874999,-1875000;-7,+9;0,0");
        ProbeTargets plan = ProbeTargets.read(settings);
        check(plan.positions().equals(List.of(new ChunkPos(-7, 9), new ChunkPos(1874999, -1875000),
                new ChunkPos(0, 0))), "first occurrence, overrides center/adjacent");
        JsonObject report = new JsonObject();
        plan.describe(report);
        check(report.get("centerX").isJsonNull() && report.get("centerZ").isJsonNull()
                && report.get("requested").getAsInt() == 3
                && report.getAsJsonArray("targets").get(0).getAsJsonObject().get("x").getAsInt() == -7,
                "explicit report");
        String full = IntStream.range(0, 24).mapToObj(i -> i + ",-1").collect(Collectors.joining(";"));
        settings.setProperty(key, full + ";0,-1");
        check(ProbeTargets.read(settings).positions().size() == 24, "24 distinct");
        settings.setProperty(key, full + ";24,-1");
        reject(settings, "24 distinct");
        for (String invalid : List.of("", " ", ",", "1", "1,2;", "1,2;;3,4", "1,2,3", "1,",
                "0,foo", "0,1.5", "2147483648,0", "0,-1875001", "0,1875000", "1875000,0", "-1875001,0")) {
            settings.setProperty(key, invalid);
            reject(settings, key);
        }
    }

    private static void reject(Properties properties, String message) {
        try {
            ProbeTargets.read(properties);
            throw new AssertionError("Accepted " + properties);
        } catch (IllegalArgumentException expected) {
            check(expected.getMessage().contains(message), expected.toString());
        }
    }

    private static final class TestTickets extends ChunkProbe.TicketSequence {
        final List<ChunkPos> added = new ArrayList<>();
        final List<ChunkPos> removed = new ArrayList<>();
        int lookups;
        boolean ready;

        TestTickets(Properties settings, AtomicLong now) {
            super(settings, now::get);
        }

        @Override
        void addTicket() {
            check(added.equals(removed), "overlapping tickets");
            added.add(pending);
        }

        @Override
        boolean observe() {
            lookups++;
            return ready;
        }

        @Override
        void removeTicket() {
            removed.add(pending);
        }
    }

    private static void ticketTiming() {
        AtomicLong now = new AtomicLong();
        Properties settings = new Properties();
        TestTickets run = new TestTickets(settings, now);
        ChunkPos first = new ChunkPos(-1025, -1025);
        ChunkPos second = new ChunkPos(-1024, -1025);
        run.requests.addAll(List.of(first, second));
        check(run.timeoutSeconds == 120 && run.ticket.timeout() == 2400, "default ticket lifetime");

        // Actual delay from ServerStartedEvent to the failed END tick in the regression.
        now.set(135_444_261_000L);
        check(run.pending == null && run.added.isEmpty(), "ticket issued during startup");
        check(!run.poll() && run.lookups == 0 && run.requested == now.get(), "first END only requests");
        check(run.added.equals(List.of(first)), "first ticket");
        now.addAndGet(TimeUnit.SECONDS.toNanos(120) - 1);
        check(!run.poll() && run.lookups == 1 && run.pending.equals(first), "wait until deadline");
        now.addAndGet(TimeUnit.SECONDS.toNanos(5));
        run.ready = true;
        check(!run.poll() && run.lookups == 2 && run.requested == now.get(), "late FULL wins, new budget");
        check(run.added.equals(List.of(first, second)) && run.removed.equals(List.of(first)), "ticket order");
        run.ready = false;
        now.addAndGet(TimeUnit.SECONDS.toNanos(120) - 1);
        check(!run.poll(), "second ticket inherited previous wait");
        now.incrementAndGet();
        try {
            run.poll();
            throw new AssertionError("missing chunk accepted at deadline");
        } catch (IllegalStateException expected) {
            check(expected.getMessage().contains(second.toString()), "timeout identifies second chunk");
        } finally {
            run.release();
        }
        check(run.pending == null && run.removed.equals(run.added), "timeout cleanup");
    }

    private static void ticketSettings() {
        AtomicLong now = new AtomicLong();
        Properties settings = new Properties();
        ChunkPos first = new ChunkPos(-1025, -1025);
        String key = "auramiris.probe.timeoutSeconds";
        settings.setProperty(key, "300");
        TestTickets custom = new TestTickets(settings, now);
        check(custom.timeoutSeconds == 300 && custom.ticket.timeout() == 6000, "configured lifetime");
        settings.setProperty(key, "1800");
        TestTickets extended = new TestTickets(settings, now);
        check(extended.timeoutSeconds == 1200 && extended.ticket.timeout() == 24000, "finite ticket cap");
        extended.requests.add(first);
        check(!extended.poll(), "request extended ticket");
        now.addAndGet(TimeUnit.SECONDS.toNanos(600));
        check(!extended.poll(), "extended wait expired early");
        extended.ready = true;
        check(extended.poll() && extended.removed.equals(List.of(first)), "success cleanup");
        settings.setProperty(key, "0");
        TestTickets cancel = new TestTickets(settings, now);
        check(cancel.timeoutSeconds == 1 && cancel.ticket.timeout() == 20, "positive minimum");
        cancel.requests.add(first);
        cancel.release();
        check(cancel.removed.isEmpty(), "cleanup before first tick");
        cancel.poll();
        cancel.release();
        cancel.release();
        check(cancel.removed.equals(List.of(first)) && cancel.lookups == 0, "cancel once before lookup");
        settings.setProperty(key, "invalid");
        check(new TestTickets(settings, now).timeoutSeconds == 120, "invalid timeout fallback");
    }

    private static void content() {
        check(Material.classify(true, false, true, true) == Surface.GROUND, "waterlogged solid");
        check(Material.classify(true, true, false, false) == Surface.SKIP, "tree canopy");
        check(Material.classify(false, false, false, false) == Surface.SKIP, "decoration");
        check(Material.classify(false, true, true, true) == Surface.WATER, "submerged plant");
        check(Material.classify(false, false, true, false) == Surface.OTHER_FLUID, "lava");

        var content = new ChunkContent();
        var ore = new Material("z:copper", true, false, Surface.GROUND);
        var leaves = new Material("a:leaves", false, true, Surface.SKIP);
        var water = new Material("minecraft:water", false, false, Surface.WATER);
        content.block(15, -64, 0, ore);
        content.block(15, -63, 0, ore);
        content.block(15, -5, 0, new Material("minecraft:sand", false, false, Surface.GROUND));
        content.block(15, -1, 0, water);
        content.block(15, 7, 0, leaves);
        content.block(0, 0, 15, water);
        content.block(0, 63, 15, new Material("a:ore_lookalike", false, false, Surface.GROUND));
        content.block(0, 70, 15, leaves);
        content.block(1, 1023, 15, new Material("minecraft:iron_ore", true, false, Surface.GROUND));
        content.block(1, -64, 1, new Material("minecraft:lava", false, false, Surface.OTHER_FLUID));
        ChunkPos pos = new ChunkPos(-2, -3);
        ChunkContent.QuartLookup lookup = (x, y, z) -> switch (x + "," + y + "," + z) {
            case "-5,-1,-12" -> "z:lake";
            case "-8,-16,-12" -> "a:cave";
            case "-8,15,-9", "-8,255,-9" -> "a:forest";
            default -> throw new AssertionError("Unexpected quart " + x + "," + y + "," + z);
        };
        JsonObject result = content.summarize(pos, lookup);
        check(result.toString().equals(content.summarize(pos, lookup).toString()), "stable repeat");
        expect(result, "surfaceKinds", "{\"ground\":2,\"none\":252,\"otherFluid\":1,\"water\":1}");
        expect(result, "surfaceBiomes", "{\"a:cave\":1,\"a:forest\":2,\"z:lake\":1}");
        expect(result, "topBlocks", "{\"a:leaves\":2,\"minecraft:iron_ore\":1,\"minecraft:lava\":1}");
        expect(result, "groundBlocks", "{\"a:ore_lookalike\":1,\"minecraft:iron_ore\":1,\"minecraft:sand\":1}");
        expect(result, "underwaterGroundBlocks", "{\"minecraft:sand\":1}");
        expect(result, "ores", "{\"minecraft:iron_ore\":1,\"z:copper\":2}");
        expect(result, "moddedBlocks", "{\"a:leaves\":2,\"a:ore_lookalike\":1,\"z:copper\":2}");
        expect(result, "moddedVegetation", "{\"a:leaves\":2}");
    }

    private static void expect(JsonObject result, String key, String expected) {
        check(result.get(key).toString().equals(expected), key + " was " + result.get(key));
    }

    private static void check(boolean value, String message) {
        if (!value) {
            throw new AssertionError(message);
        }
    }
}
