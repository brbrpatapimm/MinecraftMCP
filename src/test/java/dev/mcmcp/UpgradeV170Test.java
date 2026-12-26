package dev.mcmcp;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.mcmcp.action.ActionRecorder;
import dev.mcmcp.action.LocalPathfinder;
import dev.mcmcp.config.McpConfig;
import dev.mcmcp.core.BufferIntegrity;
import dev.mcmcp.core.MainThreadDispatcher;
import dev.mcmcp.core.QueryHelper;
import dev.mcmcp.core.SafetyGuard;
import dev.mcmcp.core.TelemetryWriter;
import dev.mcmcp.core.TextNormalizer;
import dev.mcmcp.debug.EventMonitor;
import dev.mcmcp.debug.LogCaptureAppender;
import dev.mcmcp.debug.PacketInspector;
import dev.mcmcp.script.ScriptEngineService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class UpgradeV170Test {

    @Test
    void safetyGuard_firesLeaseExpiryHookOutsideLock() {
        AtomicLong clock = new AtomicLong(1_000_000_000L);
        SafetyGuard guard = new SafetyGuard(clock::get);
        AtomicReference<Long> hookedId = new AtomicReference<>(0L);
        guard.registerLeaseExpiryHook(id -> {
            hookedId.set(id);
            // If leaseLock were still held by a non-reentrant thread, this would deadlock.
            assertFalse(guard.getLeaseStatusJson().get("active").getAsBoolean());
        });

        JsonObject lease = guard.acquireLease("sess-a", 3000);
        assertTrue(lease.get("ok").getAsBoolean());
        clock.addAndGet(5_000L * 1_000_000L);

        // Trigger expiry via acquireLease path
        JsonObject lease2 = guard.acquireLease("sess-b", 3000);
        assertTrue(lease2.get("ok").getAsBoolean());
        assertEquals(lease.get("leaseId").getAsLong(), hookedId.get());
    }

    @Test
    void localPathfinder_preservesStairMidpointsAndRejectsUnreachableStandableGoal() {
        // Ascending staircase: (0,0,0) -> (1,1,0) -> (2,2,0) -> (3,3,0)
        LocalPathfinder.GridAccess stairs = new LocalPathfinder.GridAccess() {
            @Override
            public boolean isSolid(int x, int y, int z) {
                return z == 0 && x >= 0 && x <= 3 && y == x - 1;
            }
            @Override
            public boolean isHazard(int x, int y, int z) {
                return false;
            }
        };
        LocalPathfinder.PathResult res = LocalPathfinder.findPath(
                stairs,
                new LocalPathfinder.NodePos(0, 0, 0),
                new LocalPathfinder.NodePos(3, 3, 0),
                12,
                500
        );
        assertTrue(res.found());
        assertEquals(4, res.waypoints().size(), "Every stair step must be preserved: " + res.waypoints());
        assertEquals(new LocalPathfinder.NodePos(1, 1, 0), res.waypoints().get(1));
        assertEquals(new LocalPathfinder.NodePos(2, 2, 0), res.waypoints().get(2));
    }

    @Test
    void bufferIntegrity_distinguishesExplicitClearFromEpochMismatch() {
        BufferIntegrity.BufferSnapshot snap = new BufferIntegrity.BufferSnapshot(100L, 1L, 2L, 0L, 200, 100);
        BufferIntegrity.GapReport older = BufferIntegrity.evaluateGap(snap, 0, 1L);
        assertTrue(older.bufferGap());
        assertEquals("explicit_clear", older.gapReason());

        BufferIntegrity.GapReport newer = BufferIntegrity.evaluateGap(snap, 0, 999L);
        assertTrue(newer.bufferGap());
        assertEquals("epoch_mismatch", newer.gapReason());
    }

    @Test
    void textNormalizer_foldsSmallCapsHexAndFormattingCodes() {
        String raw = "\u00A7x\u00A7f\u00A7f\u00A75\u00A75\u00A70\u00A70\u00A7l\u0280\u1D07\u0299\u026A\u0280\u1D1B\u029C   \u0262\u1D1C\u026A";
        assertEquals("rebirth gui", TextNormalizer.normalize(raw));
        assertEquals("Hello World", TextNormalizer.stripFormatting("\u00A7aHello \u00A7lWorld"));
    }

    @Test
    void telemetryWriter_rotatesAndPreventsTraversal(@TempDir Path tempDir) throws Exception {
        try (TelemetryWriter writer = new TelemetryWriter(tempDir, "../../escape_test", "jsonl", 4096)) {
            assertTrue(writer.getOutputFile().startsWith(tempDir.toAbsolutePath().normalize()));
            for (int i = 0; i < 60; i++) {
                JsonObject obj = new JsonObject();
                obj.addProperty("idx", i);
                obj.addProperty("payload", "x".repeat(120));
                assertTrue(writer.writeJson(obj));
            }
            writer.flush();
            assertEquals(60L, writer.getWrittenCount());
            assertTrue(writer.getRotationCount() >= 1L);
            assertEquals(0L, writer.getDroppedCount());
        }
        assertTrue(Files.list(tempDir).count() >= 2);
    }

    @Test
    void eventMonitorAndLogAppender_supportCursorPaginationAndTruncationMetadata() {
        EventMonitor em = new EventMonitor(200);
        for (int i = 0; i < 210; i++) {
            JsonObject d = new JsonObject();
            d.addProperty("i", i);
            em.emit(i % 2 == 0 ? "tick_sample" : "chat_message", d);
        }
        JsonObject q = new JsonObject();
        q.addProperty("event_type", "tick_sample");
        q.addProperty("offset", 0);
        q.addProperty("max_items", 20);
        JsonObject r = em.query(q);
        assertTrue(r.get("ok").getAsBoolean());
        assertEquals(210L, r.get("total_recorded").getAsLong());
        assertEquals(10L, r.get("evicted_count").getAsLong());
        assertEquals(20, r.get("returned_count").getAsInt());
        assertTrue(r.get("truncated").getAsBoolean());
        assertTrue(r.has("next_cursor"));
        assertTrue(r.has("first_ts"));
        assertTrue(r.has("last_ts"));

        LogCaptureAppender logs = new LogCaptureAppender(100);
        for (int i = 0; i < 120; i++) {
            logs.recordEntry(1000L + i, "INFO", "dev.mcmcp.Test", "Render thread", "msg " + i, null);
        }
        JsonObject lq = new JsonObject();
        lq.addProperty("max_items", 15);
        lq.addProperty("since_ts", 1050L);
        lq.addProperty("compact", true);
        JsonObject lr = logs.query(lq, "INFO");
        assertEquals(15, lr.get("returned_count").getAsInt());
        assertTrue(lr.get("truncated").getAsBoolean());
        assertEquals(120L, lr.get("total_recorded").getAsLong());
        assertEquals(20L, lr.get("evicted_count").getAsLong());
    }

    @Test
    void packetInspector_supportsStructuredFiltersAndSummaryOnly() {
        PacketInspector pi = new PacketInspector(200, false);
        for (int i = 0; i < 20; i++) {
            pi.recordRaw("S2C", "minecraft:chunk_data", "ChunkPkt", null);
            pi.recordRaw("C2S", "minecraft:move_player_pos", "MovePkt", null);
        }
        JsonObject args = new JsonObject();
        JsonArray excl = new JsonArray();
        excl.add("chunk_data");
        args.add("exclude_types", excl);
        args.addProperty("summary_only", true);
        JsonObject res = pi.query(args);
        assertTrue(res.get("ok").getAsBoolean());
        assertTrue(res.get("summary_only").getAsBoolean());
        assertEquals(1, res.getAsJsonArray("summary").size());
        assertEquals("C2S:minecraft:move_player_pos",
                res.getAsJsonArray("summary").get(0).getAsJsonObject().get("packet").getAsString());
    }

    @Test
    void actionRecorder_tagsSourceAndPersistsBeyondHardCap(@TempDir Path tempDir) {
        dev.mcmcp.action.ActionSimulator.clearAllVirtualInputsForTest();
        ActionRecorder rec = new ActionRecorder(null, tempDir, 5);
        rec.start("capped_test", false, "jsonl");
        for (int i = 0; i < 10; i++) {
            rec.addStepForTest("waypoint", new JsonObject());
        }
        JsonObject s1 = rec.stop(false);
        assertTrue(s1.get("truncated").getAsBoolean());
        assertEquals(5, s1.get("droppedSteps").getAsInt());
        assertEquals("manual", s1.getAsJsonArray("steps").get(0).getAsJsonObject().getAsJsonObject("detail").get("source").getAsString());

        // persist_to_file=true lifts hard cap and writes all rows to disk
        rec.start("persisted_test", true, "jsonl");
        for (int i = 0; i < 12; i++) {
            rec.addStepForTest("waypoint", new JsonObject());
        }
        JsonObject s2 = rec.stop(false);
        assertFalse(s2.get("truncated").getAsBoolean());
        assertEquals(0, s2.get("droppedSteps").getAsInt());
        assertEquals(12L, s2.get("total_recorded").getAsLong());
        assertTrue(s2.has("output_file"));
    }

    @Test
    void scriptEngine_givesHelpfulValidationErrorWithAcceptedAliases() {
        McpConfig cfg = new McpConfig();
        ScriptEngineService eng = new ScriptEngineService(cfg, new MainThreadDispatcher(5000), new SafetyGuard(), null, null, null, null, null, null, null, null);
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> eng.registerPersistentScript("hmr_20hz", "tick", "", 1, "", 15));
        assertTrue(ex.getMessage().contains("script"));
        assertTrue(ex.getMessage().contains("source"));
        assertTrue(ex.getMessage().contains("telemetry.write"));
    }

    @Test
    void queryHelper_parsesCursorAndProjectsFields() {
        JsonObject args = new JsonObject();
        args.addProperty("cursor", "3-42");
        assertEquals(42, QueryHelper.resolveOffset(args));
        JsonArray arr = new JsonArray();
        JsonObject o = new JsonObject();
        o.addProperty("id", 1);
        o.addProperty("secret", "hidden");
        arr.add(o);
        JsonArray projected = QueryHelper.projectArray(arr, List.of("id"));
        assertTrue(projected.get(0).getAsJsonObject().has("id"));
        assertFalse(projected.get(0).getAsJsonObject().has("secret"));
    }
}