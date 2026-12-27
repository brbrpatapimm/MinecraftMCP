package dev.mcmcp;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.mcmcp.action.ActionSimulator;
import dev.mcmcp.core.BufferIntegrity;
import dev.mcmcp.core.TextNormalizer;
import dev.mcmcp.debug.EventMonitor;
import dev.mcmcp.debug.LogCaptureAppender;
import dev.mcmcp.debug.PacketInspector;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class UpgradeV172Test {

    @Test
    void packetInspector_watermarkPaginationBackwardAndForward_noDupNoSkipAndGapDetection() {
        PacketInspector inspector = new PacketInspector(200);
        for (int i = 1; i <= 260; i++) {
            inspector.recordRawAt(1_000_000L + i * 10L, i % 2 == 0 ? "S2C" : "C2S", "minecraft:test_" + i, "dev.test.Pkt", null);
        }

        // Backward traversal from newest to oldest
        List<Long> backwardIds = new ArrayList<>();
        String cursor = null;
        int pages = 0;
        while (pages++ < 10) {
            JsonObject args = new JsonObject();
            args.addProperty("limit", 50);
            args.addProperty("includeFields", false);
            if (cursor != null) args.addProperty("cursor", cursor);
            JsonObject res = inspector.query(args);
            assertTrue(res.get("ok").getAsBoolean());
            assertEquals("id_watermark", res.get("cursor_mode").getAsString());
            assertFalse(res.get("bufferGap").getAsBoolean(), "Valid backward page should not report gap");
            JsonArray pkts = res.getAsJsonArray("packets");
            List<Long> pageIds = new ArrayList<>();
            for (int i = 0; i < pkts.size(); i++) {
                pageIds.add(pkts.get(i).getAsJsonObject().get("id").getAsLong());
            }
            backwardIds.addAll(0, pageIds);
            cursor = res.has("next_cursor") ? res.get("next_cursor").getAsString() : null;
            if (cursor == null) break;
        }
        assertEquals(200, backwardIds.size());
        Set<Long> uniqueBack = new LinkedHashSet<>(backwardIds);
        assertEquals(200, uniqueBack.size(), "Zero duplicates on backward traversal");
        assertEquals(61L, backwardIds.get(0));
        assertEquals(260L, backwardIds.get(199));

        // Forward traversal starting from id 60
        List<Long> forwardIds = new ArrayList<>();
        cursor = "e1:a:60";
        pages = 0;
        while (pages++ < 10) {
            JsonObject args = new JsonObject();
            args.addProperty("limit", 50);
            args.addProperty("cursor", cursor);
            JsonObject res = inspector.query(args);
            assertTrue(res.get("ok").getAsBoolean());
            assertEquals("a", res.get("active_cursor_direction").getAsString());
            JsonArray pkts = res.getAsJsonArray("packets");
            for (int i = 0; i < pkts.size(); i++) {
                forwardIds.add(pkts.get(i).getAsJsonObject().get("id").getAsLong());
            }
            cursor = res.has("next_cursor") ? res.get("next_cursor").getAsString() : null;
            if (cursor == null) break;
        }
        assertEquals(200, forwardIds.size());
        assertEquals(backwardIds, forwardIds, "Forward and backward traversals must match exactly");

        // Gap when backward watermark is evicted (< oldestId 61)
        JsonObject gapArgs = new JsonObject();
        gapArgs.addProperty("cursor", "e1:b:50");
        JsonObject gapRes = inspector.query(gapArgs);
        assertTrue(gapRes.get("bufferGap").getAsBoolean());
        assertEquals("ring_overflow", gapRes.get("gapReason").getAsString());

        // Gap when epoch changes
        inspector.clear();
        JsonObject epochArgs = new JsonObject();
        epochArgs.addProperty("cursor", "e1:b:200");
        JsonObject epochRes = inspector.query(epochArgs);
        assertTrue(epochRes.get("bufferGap").getAsBoolean());
        assertEquals("explicit_clear", epochRes.get("gapReason").getAsString());

        // Backward gap parity helper
        BufferIntegrity.BufferSnapshot snap = new BufferIntegrity.BufferSnapshot(260L, 61L, 2L, 60L, 200, 200);
        assertFalse(BufferIntegrity.evaluateBackwardGap(snap, 180L, 2L).bufferGap());
        assertTrue(BufferIntegrity.evaluateBackwardGap(snap, 60L, 2L).bufferGap());
        assertEquals("explicit_clear", BufferIntegrity.evaluateBackwardGap(snap, 180L, 1L).gapReason());

        // Lowercase direction filter works
        inspector.recordRawAt(2_000_000L, "S2C", "minecraft:keep_alive", "KeepAlive", null);
        inspector.recordRawAt(2_000_010L, "C2S", "minecraft:move", "Move", null);
        JsonObject dirArgs = new JsonObject();
        dirArgs.addProperty("direction", "s2c");
        JsonObject dirRes = inspector.query(dirArgs);
        assertEquals(1, dirRes.get("matched").getAsInt());

        // Parity check: EventMonitor and LogCaptureAppender backward valid cursor has no false positive gap
        EventMonitor em = new EventMonitor(200);
        for (int i = 0; i < 5; i++) em.emit("tick_test", new JsonObject());
        JsonObject emArgs = new JsonObject();
        emArgs.addProperty("cursor", "e1:b:5");
        assertFalse(em.query(emArgs).get("bufferGap").getAsBoolean());
        LogCaptureAppender lc = new LogCaptureAppender(200);
        JsonObject lcArgs = new JsonObject();
        lcArgs.addProperty("cursor", "e1:b:10");
        assertFalse(lc.query(lcArgs, "INFO").get("bufferGap").getAsBoolean());
    }

    @Test
    void packetInspector_summaryBucketsGlobAndApproxBytes() {
        PacketInspector inspector = new PacketInspector(200);
        long base = 10_000_000L; // aligned to 1s boundary
        JsonObject sampleFields = new JsonObject();
        sampleFields.addProperty("payload", "abcdef");
        // Second 1: 20 burst packets
        for (int i = 0; i < 20; i++) {
            inspector.recordRawAt(base + 1_000L + i * 10L, "S2C", "minecraft:keep_alive", "KeepAlive", sampleFields);
        }
        // Seconds 2..5: 2 packets each
        for (int s = 2; s <= 5; s++) {
            inspector.recordRawAt(base + s * 1_000L + 10L, "S2C", "minecraft:keep_alive", "KeepAlive", sampleFields);
            inspector.recordRawAt(base + s * 1_000L + 20L, "S2C", "minecraft:keep_alive", "KeepAlive", sampleFields);
        }
        // Noise chunk packets to exclude via glob
        inspector.recordRawAt(base + 1_500L, "S2C", "minecraft:level_chunk_with_light", "LevelChunkPacket", null);
        inspector.recordRawAt(base + 2_500L, "S2C", "minecraft:chunk_batch_start", "ChunkBatchStart", null);

        JsonObject args = new JsonObject();
        args.addProperty("summary_only", true);
        args.addProperty("bucket_sec", 1);
        JsonArray excl = new JsonArray();
        excl.add("*chunk*");
        args.add("exclude_types", excl);
        JsonObject res = inspector.query(args);

        assertTrue(res.get("ok").getAsBoolean());
        assertTrue(res.get("summary_only").getAsBoolean());
        assertEquals(1, res.get("bucket_sec").getAsInt());
        assertEquals(28, res.get("matched").getAsInt());
        assertEquals(20.0, res.get("peak_per_sec").getAsDouble(), 0.01);
        assertEquals(5.6, res.get("avg_per_sec").getAsDouble(), 0.01);
        assertEquals(20.0, res.get("p95_per_sec").getAsDouble(), 0.01);
        assertTrue(res.get("approx_bytes_per_sec").getAsDouble() > 0.0);
        assertTrue(res.getAsJsonArray("sample_buckets").size() >= 5);

        // Substring and glob helper parity
        assertTrue(PacketInspector.matchesGlob("minecraft:keep_alive", "keep_alive"));
        assertTrue(PacketInspector.matchesGlob("minecraft:level_chunk_with_light", "*chunk*"));
        assertFalse(PacketInspector.matchesGlob("minecraft:keep_alive", "*chunk*"));
    }

    @Test
    void textNormalizer_statusReloadMissingInvalidAndMultiCodepoint(@TempDir Path tempDir) throws Exception {
        try {
            assertEquals(0, TextNormalizer.loadCustomGlyphs(null));
            assertEquals("none", TextNormalizer.getCustomGlyphSource());

            Path missing = tempDir.resolve("does_not_exist.json");
            assertEquals(0, TextNormalizer.loadCustomGlyphs(missing));
            assertTrue(TextNormalizer.getCustomGlyphSource().startsWith("missing:"));

            Path badJson = tempDir.resolve("bad.json");
            Files.writeString(badJson, "{broken", StandardCharsets.UTF_8);
            assertEquals(0, TextNormalizer.loadCustomGlyphs(badJson));
            assertTrue(TextNormalizer.getCustomGlyphSource().startsWith("error:"));

            Path glyphFile = tempDir.resolve("mcmcp_glyphs.json");
            Files.writeString(glyphFile, "{\"\\uE010\":\"gold\",\"ab\":\"skip_me\"}", StandardCharsets.UTF_8);
            assertEquals(1, TextNormalizer.loadCustomGlyphs(glyphFile));
            assertEquals(1, TextNormalizer.getCustomGlyphCount());
            assertEquals(1, TextNormalizer.getCustomGlyphSkippedCount());
            assertEquals(glyphFile.toString(), TextNormalizer.getCustomGlyphSource());
            assertEquals("50 gold", TextNormalizer.normalize("50 \uE010"));
            JsonObject status = TextNormalizer.getCustomGlyphStatus();
            assertEquals(1, status.get("count").getAsInt());
            assertEquals(1, status.get("skipped").getAsInt());
        } finally {
            TextNormalizer.loadCustomGlyphs(null);
        }
    }

    @Test
    void actionSimulator_pureMetricsAndControlKeyStopReasons() {
        JsonObject reached = ActionSimulator.buildLookMetrics(10f, 5f, 40f, -15f, 40f, -15f, 450_000L, null);
        assertEquals(30.0, reached.get("delta_yaw").getAsDouble(), 0.01);
        assertEquals(-20.0, reached.get("delta_pitch").getAsDouble(), 0.01);
        assertEquals(0.0, reached.get("final_yaw_err").getAsDouble(), 0.001);
        assertEquals(0.0, reached.get("final_pitch_err").getAsDouble(), 0.001);
        assertEquals(0.45, reached.get("elapsed_ms").getAsDouble(), 0.001);
        assertEquals("reached", reached.get("stop_reason").getAsString());

        JsonObject partial = ActionSimulator.buildLookMetrics(0f, 0f, 90f, 0f, 45f, 0f, 1_200_000L, null);
        assertEquals(45.0, partial.get("final_yaw_err").getAsDouble(), 0.01);
        assertEquals("partial", partial.get("stop_reason").getAsString());

        JsonObject clamped = ActionSimulator.buildLookMetrics(0f, 0f, 0f, 120f, 0f, 90f, 100_000L, null);
        assertEquals("clamped", clamped.get("stop_reason").getAsString());

        assertEquals(0.5, ActionSimulator.applyEasing(0.5, "linear"), 0.001);
        assertEquals(0.875, ActionSimulator.applyEasing(0.5, "cubic_out"), 0.001);
        assertEquals(1.0, ActionSimulator.applyEasing(1.0, "spring"), 0.001);

        assertEquals("scheduled", ActionSimulator.resolveControlKeyStopReason("hold", false, null));
        assertEquals("scheduled", ActionSimulator.resolveControlKeyStopReason("tap", false, null));
        assertEquals("released", ActionSimulator.resolveControlKeyStopReason("release", false, null));
        assertEquals("cancelled", ActionSimulator.resolveControlKeyStopReason("release_all", false, null));
        assertEquals("completed", ActionSimulator.resolveControlKeyStopReason("hold", true, "completed"));
        assertEquals("kill_switch", ActionSimulator.resolveControlKeyStopReason("hold", true, "kill_switch"));
        assertEquals(1000L, ActionSimulator.computeExpectedDurationMs("hold", 20));
        assertEquals(-1L, ActionSimulator.computeExpectedDurationMs("hold", -1));
    }

    @Test
    void schemaParity_declaresV172Parameters() throws Exception {
        String src = Files.readString(Path.of("src/main/java/dev/mcmcp/mcp/McpToolRegistrar.java"), StandardCharsets.UTF_8);
        assertTrue(src.contains("entry(\"cursor\""));
        assertTrue(src.contains("entry(\"offset\""));
        assertTrue(src.contains("entry(\"bucket_sec\""));
        assertTrue(src.contains("entry(\"reload_glyphs\""));
        assertTrue(src.contains("customGlyphs"));
        assertTrue(src.contains("entry(\"duration_ms\""));
        assertTrue(src.contains("entry(\"easing\""));
        assertTrue(src.contains("entry(\"max_deg_per_sec\""));
        assertTrue(src.contains("entry(\"wait\""));
    }
}
