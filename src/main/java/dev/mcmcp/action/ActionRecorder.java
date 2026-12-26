package dev.mcmcp.action;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.mcmcp.core.JsonUtil;
import dev.mcmcp.core.QueryHelper;
import dev.mcmcp.core.TelemetryWriter;
import dev.mcmcp.debug.TelemetryRecorder;
import dev.mcmcp.scan.HudContextScanner;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.world.phys.Vec3;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Lightweight client-side action recorder for demonstrating tasks & generating runnable E2E test specs.
 * Zero per-tick overhead when recording is inactive.
 */
public final class ActionRecorder {
    private static final int MAX_STEPS = 250;

    public record RecordedStep(long elapsedMs, String kind, JsonObject detail) {
        public JsonObject toJson() {
            JsonObject o = new JsonObject();
            o.addProperty("elapsedMs", elapsedMs);
            o.addProperty("kind", kind);
            o.add("detail", detail);
            return o;
        }
    }

    private record ExportWriteResult(Path path, String error) {}

    private final HudContextScanner hudScanner;
    private final Path exportDirOverride;
    private final int maxSteps;
    private final List<RecordedStep> steps = new ArrayList<>();
    private volatile boolean recording = false;
    private volatile long startedAtMs = 0L;
    private volatile String sessionName = "recorded_flow";
    private boolean truncated = false;
    private int droppedSteps = 0;
    private volatile boolean persistToFile = false;
    private volatile TelemetryWriter stepWriter = null;
    private volatile Path lastPersistedDir = null;
    private volatile String lastPersistedSessionId = null;
    private volatile String lastPersistedFormat = "jsonl";
    private volatile Path lastPersistedOutputFile = null;
    private volatile TelemetryRecorder telemetryRecorder = null;
    private volatile long totalRecordedSteps = 0L;

    private String lastScreen = "none";
    private int lastHotbarSlot = -1;
    private Vec3 lastWaypoint = null;

    public ActionRecorder(HudContextScanner hudScanner) {
        this(hudScanner, null, MAX_STEPS);
    }

    public ActionRecorder(HudContextScanner hudScanner, Path exportDirOverride, int maxSteps) {
        this.hudScanner = hudScanner;
        this.exportDirOverride = exportDirOverride;
        this.maxSteps = Math.max(1, maxSteps);
    }

    public void setTelemetryRecorder(TelemetryRecorder telemetryRecorder) { this.telemetryRecorder = telemetryRecorder; }

    public void registerHooks() {
        ClientTickEvents.END_CLIENT_TICK.register(this::onClientTick);
        if (hudScanner != null) {
            hudScanner.addChatListener(entry -> {
                if (!recording) return;
                JsonObject d = new JsonObject();
                d.addProperty("seq", entry.seq());
                d.addProperty("text", entry.text());
                addStep("chat_received", d);
            });
        }
    }

    public JsonObject handle(JsonObject args) {
        String action = JsonUtil.getString(args, "action", "status").toLowerCase(Locale.ROOT).trim();
        return switch (action) {
            case "start" -> start(
                    QueryHelper.resolveStringAlias(args, "recorded_flow", "name", "session_id", "sessionId"),
                    QueryHelper.resolveBoolAlias(args, false, "persist_to_file", "persistToFile"),
                    QueryHelper.resolveStringAlias(args, "jsonl", "format")
            );
            case "stop" -> stop(JsonUtil.getBool(args, "export", true));
            case "status" -> status();
            case "export_e2e", "export" -> exportE2e(JsonUtil.getString(args, "name", sessionName));
            case "telemetry_start" -> {
                TelemetryRecorder tr = this.telemetryRecorder;
                if (tr == null) yield JsonUtil.error("TelemetryRecorder is not initialized.");
                yield tr.start(
                        QueryHelper.resolveStringAlias(args, "telemetry_" + System.currentTimeMillis(), "session_id", "sessionId", "name"),
                        QueryHelper.resolveStringAlias(args, "jsonl", "format"),
                        QueryHelper.resolveBoolAlias(args, false, "per_frame", "perFrame")
                );
            }
            case "telemetry_stop" -> {
                TelemetryRecorder tr = this.telemetryRecorder;
                yield tr != null ? tr.stop() : JsonUtil.error("TelemetryRecorder is not initialized.");
            }
            case "telemetry_status" -> {
                TelemetryRecorder tr = this.telemetryRecorder;
                yield tr != null ? tr.status() : JsonUtil.error("TelemetryRecorder is not initialized.");
            }
            default -> JsonUtil.error(
                    "Unknown record_actions action: '" + action + "'.",
                    "Valid actions: start, stop, status, export_e2e, telemetry_start, telemetry_stop, telemetry_status."
            );
        };
    }

    public synchronized JsonObject start(String name) {
        return start(name, false, "jsonl");
    }

    public synchronized JsonObject start(String name, boolean persist, String format) {
        closeStepWriterLocked();
        steps.clear();
        sessionName = sanitizeFileName(name);
        startedAtMs = System.currentTimeMillis();
        truncated = false;
        droppedSteps = 0;
        totalRecordedSteps = 0L;
        lastScreen = "none";
        lastHotbarSlot = -1;
        lastWaypoint = null;
        this.persistToFile = persist;
        this.lastPersistedDir = null;
        this.lastPersistedSessionId = null;
        this.lastPersistedFormat = "jsonl";
        this.lastPersistedOutputFile = null;
        if (persist) {
            this.stepWriter = (exportDirOverride != null) ? new TelemetryWriter(exportDirOverride, sessionName, format, TelemetryWriter.DEFAULT_MAX_FILE_BYTES) : new TelemetryWriter(sessionName, format);
            this.lastPersistedDir = this.stepWriter.getBaseDir();
            this.lastPersistedSessionId = this.stepWriter.getSessionId();
            this.lastPersistedFormat = this.stepWriter.getFormat();
            this.lastPersistedOutputFile = this.stepWriter.getOutputFile();
        }
        recording = true;
        JsonObject res = new JsonObject();
        res.addProperty("ok", true);
        res.addProperty("recording", true);
        res.addProperty("name", sessionName);
        res.addProperty("maxSteps", persist ? -1 : maxSteps);
        res.addProperty("persist_to_file", persist);
        if (this.stepWriter != null) {
            res.addProperty("output_file", this.stepWriter.getOutputFile().toString());
            res.addProperty("format", this.stepWriter.getFormat());
        }
        return res;
    }

    private void closeStepWriterLocked() {
        if (stepWriter != null) {
            stepWriter.flush();
            stepWriter.close();
            stepWriter = null;
        }
    }

    public synchronized JsonObject stop(boolean export) {
        boolean wasRecording = recording;
        recording = false;
        String persistedPath = stepWriter != null ? stepWriter.getOutputFile().toString() : (lastPersistedOutputFile != null ? lastPersistedOutputFile.toString() : null);
        closeStepWriterLocked();
        JsonObject res = buildSummaryJson();
        if (persistedPath != null) res.addProperty("output_file", persistedPath);
        res.addProperty("wasRecording", wasRecording);
        if (export && (!steps.isEmpty() || totalRecordedSteps > 0L)) {
            ExportWriteResult writeRes = writeE2eSpec(sessionName, buildE2eSpec(sessionName));
            if (writeRes.path() != null) {
                res.addProperty("exportedPath", writeRes.path().toAbsolutePath().toString());
            } else {
                res.addProperty("ok", false);
                res.addProperty("errorCode", "IO_ERROR");
                res.addProperty("error", "Recording stopped, but failed to write E2E spec: " + writeRes.error());
            }
        }
        return res;
    }

    public synchronized JsonObject status() {
        return buildSummaryJson();
    }

    public synchronized JsonObject exportE2e(String name) {
        String clean = sanitizeFileName(name);
        JsonObject spec = buildE2eSpec(clean);
        ExportWriteResult writeRes = writeE2eSpec(clean, spec);
        if (writeRes.path() == null) {
            JsonObject err = JsonUtil.errorWithCode(
                    "IO_ERROR",
                    "Failed to write E2E spec '" + clean + "': " + writeRes.error(),
                    "Check filesystem permissions and path availability for mcmcp_tests."
            );
            err.addProperty("name", clean);
            err.addProperty("stepCount", steps.size());
            err.addProperty("truncated", truncated);
            err.addProperty("droppedSteps", droppedSteps);
            err.add("spec", spec);
            return err;
        }
        JsonObject res = new JsonObject();
        res.addProperty("ok", true);
        res.addProperty("name", clean);
        boolean memCapped = persistToFile && steps.size() >= maxSteps && totalRecordedSteps > steps.size();
        res.addProperty("stepCount", Math.max(steps.size(), (int) Math.min(Integer.MAX_VALUE, totalRecordedSteps)));
        res.addProperty("in_memory_steps", steps.size());
        res.addProperty("memory_capped", memCapped);
        res.addProperty("truncated", truncated);
        res.addProperty("droppedSteps", droppedSteps);
        res.addProperty("total_recorded", totalRecordedSteps);
        res.addProperty("persist_to_file", persistToFile);
        if (lastPersistedOutputFile != null) res.addProperty("output_file", lastPersistedOutputFile.toString());
        res.addProperty("maxSteps", persistToFile ? -1 : maxSteps);
        res.addProperty("exportedPath", writeRes.path().toAbsolutePath().toString());
        res.add("spec", spec);
        return res;
    }

    /**
     * Hook for deterministic JUnit tests without a live Minecraft client.
     */
    public synchronized void addStepForTest(String kind, JsonObject detail) {
        addStep(kind, detail);
    }

    private synchronized void addStep(String kind, JsonObject detail) {
        if (!recording) return;
        JsonObject safeDetail = detail != null ? detail : new JsonObject();
        if (!safeDetail.has("source")) {
            String src = "chat_received".equals(kind) ? "mod" : (ActionSimulator.isAnyVirtualInputActive() ? "mcp" : "manual");
            safeDetail.addProperty("source", src);
        }
        long elapsed = Math.max(0L, System.currentTimeMillis() - startedAtMs);
        RecordedStep step = new RecordedStep(elapsed, kind, safeDetail);
        totalRecordedSteps++;
        if (persistToFile && stepWriter != null) {
            if ("csv".equals(stepWriter.getFormat())) {
                String line = elapsed + "," + TelemetryWriter.escapeCsv(kind) + "," + TelemetryWriter.escapeCsv(JsonUtil.getString(safeDetail, "source", "manual")) + "," + TelemetryWriter.escapeCsv(safeDetail.toString());
                stepWriter.writeCsvRow("elapsed_ms,kind,source,detail", line);
            } else {
                stepWriter.writeJson(step.toJson());
            }
            if (steps.size() < maxSteps) {
                steps.add(step);
            }
            return;
        }
        if (steps.size() >= maxSteps) {
            truncated = true;
            droppedSteps++;
            return;
        }
        steps.add(step);
    }

    private void onClientTick(Minecraft mc) {
        if (!recording) return;
        String screenNow = mc.screen != null ? mc.screen.getClass().getSimpleName() : "none";
        String screenTitle = (mc.screen != null && mc.screen.getTitle() != null)
                ? HudContextScanner.sanitizeText(mc.screen.getTitle().getString())
                : null;
        Integer slotNow = mc.player != null ? mc.player.getInventory().getSelectedSlot() : null;
        Vec3 posNow = mc.player != null ? mc.player.position() : null;

        synchronized (this) {
            if (!recording) return;
            if (!screenNow.equals(lastScreen)) {
                JsonObject d = new JsonObject();
                d.addProperty("from", lastScreen);
                d.addProperty("to", screenNow);
                if (screenTitle != null) {
                    d.addProperty("title", screenTitle);
                }
                lastScreen = screenNow;
                addStep("screen_change", d);
            }

            if (slotNow != null) {
                if (lastHotbarSlot != -1 && slotNow != lastHotbarSlot) {
                    JsonObject d = new JsonObject();
                    d.addProperty("fromSlot", lastHotbarSlot);
                    d.addProperty("toSlot", slotNow);
                    addStep("select_slot", d);
                }
                lastHotbarSlot = slotNow;
            }

            if (posNow != null) {
                if (lastWaypoint == null || posNow.distanceToSqr(lastWaypoint) >= 4.0) {
                    JsonObject d = new JsonObject();
                    d.addProperty("x", JsonUtil.round3(posNow.x));
                    d.addProperty("y", JsonUtil.round3(posNow.y));
                    d.addProperty("z", JsonUtil.round3(posNow.z));
                    lastWaypoint = posNow;
                    addStep("waypoint", d);
                }
            }
        }
    }

    private JsonObject buildSummaryJson() {
        JsonObject res = new JsonObject();
        res.addProperty("ok", true);
        res.addProperty("recording", recording);
        res.addProperty("name", sessionName);
        boolean memCapped = persistToFile && steps.size() >= maxSteps && totalRecordedSteps > steps.size();
        res.addProperty("stepCount", steps.size());
        res.addProperty("in_memory_steps", steps.size());
        res.addProperty("memory_capped", memCapped);
        res.addProperty("maxSteps", persistToFile ? -1 : maxSteps);
        res.addProperty("truncated", truncated);
        res.addProperty("droppedSteps", droppedSteps);
        res.addProperty("total_recorded", totalRecordedSteps);
        res.addProperty("persist_to_file", persistToFile);
        if (lastPersistedOutputFile != null) res.addProperty("output_file", lastPersistedOutputFile.toString());
        JsonArray arr = new JsonArray();
        for (RecordedStep s : steps) {
            arr.add(s.toJson());
        }
        res.add("steps", arr);
        return res;
    }

        private List<RecordedStep> resolveStepsForExportLocked() {
        if (!persistToFile || !"jsonl".equalsIgnoreCase(lastPersistedFormat) || lastPersistedDir == null || lastPersistedSessionId == null) {
            return steps;
        }
        if (stepWriter != null) {
            stepWriter.flush();
        }
        List<Path> files = TelemetryWriter.listSessionFiles(lastPersistedDir, lastPersistedSessionId, "jsonl");
        if (files.isEmpty()) {
            return steps;
        }
        List<RecordedStep> loaded = new ArrayList<>();
        for (Path f : files) {
            try (var reader = Files.newBufferedReader(f, StandardCharsets.UTF_8)) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (line.isBlank()) continue;
                    try {
                        JsonElement el = JsonParser.parseString(line);
                        if (!el.isJsonObject()) continue;
                        JsonObject obj = el.getAsJsonObject();
                        long elapsed = JsonUtil.getLong(obj, "elapsedMs", 0L);
                        String kind = JsonUtil.getString(obj, "kind", "");
                        JsonObject detail = obj.has("detail") && obj.get("detail").isJsonObject()
                                ? obj.getAsJsonObject("detail") : new JsonObject();
                        if (!kind.isEmpty()) {
                            loaded.add(new RecordedStep(elapsed, kind, detail));
                        }
                    } catch (Exception ignored) {}
                }
            } catch (Exception ignored) {}
        }
        return loaded.isEmpty() ? steps : loaded;
    }

    public synchronized JsonObject buildE2eSpec(String name) {
        JsonObject spec = new JsonObject();
        spec.addProperty("name", name);
        spec.addProperty("schemaVersion", 1);
        spec.addProperty("specKind", "recorded_draft");
        spec.addProperty("screenshotOnFailure", true);
        boolean memCapped = persistToFile && steps.size() >= maxSteps && totalRecordedSteps > steps.size();
        spec.addProperty("in_memory_steps", steps.size());
        spec.addProperty("memory_capped", memCapped);
        spec.addProperty("total_recorded", totalRecordedSteps);
        spec.addProperty("truncated", truncated);
        spec.addProperty("droppedSteps", droppedSteps);
        List<RecordedStep> sourceSteps = resolveStepsForExportLocked();
        JsonArray e2eSteps = new JsonArray();
        JsonArray skippedUnknown = new JsonArray();
        for (RecordedStep s : sourceSteps) {
            switch (s.kind()) {
                case "select_slot" -> {
                    JsonObject step = new JsonObject();
                    step.addProperty("tool", "interact_world");
                    JsonObject a = new JsonObject();
                    a.addProperty("action", "select_slot");
                    a.addProperty("hotbarSlot", JsonUtil.getInt(s.detail(), "toSlot", 0));
                    step.add("arguments", a);
                    e2eSteps.add(step);
                }
                case "waypoint" -> {
                    JsonObject moveStep = new JsonObject();
                    moveStep.addProperty("tool", "move_to");
                    JsonObject a = new JsonObject();
                    a.addProperty("x", JsonUtil.getDouble(s.detail(), "x", 0));
                    a.addProperty("y", JsonUtil.getDouble(s.detail(), "y", 0));
                    a.addProperty("z", JsonUtil.getDouble(s.detail(), "z", 0));
                    a.addProperty("pathfind", true);
                    moveStep.add("arguments", a);
                    e2eSteps.add(moveStep);

                    JsonObject waitStep = new JsonObject();
                    waitStep.addProperty("tool", "wait_for");
                    JsonObject wa = new JsonObject();
                    wa.addProperty("event", "move_done");
                    wa.addProperty("timeoutMs", 10000);
                    waitStep.add("arguments", wa);
                    e2eSteps.add(waitStep);
                }
                case "screen_change" -> {
                    String from = JsonUtil.getString(s.detail(), "from", "none");
                    String to = JsonUtil.getString(s.detail(), "to", "none");
                    if (!"none".equals(to)) {
                        JsonObject step = new JsonObject();
                        step.addProperty("tool", "wait_for");
                        JsonObject a = new JsonObject();
                        a.addProperty("event", "gui_open");
                        a.addProperty("filter", to);
                        a.addProperty("timeoutMs", 4000);
                        step.add("arguments", a);
                        e2eSteps.add(step);
                    } else if (!"none".equals(from)) {
                        JsonObject step = new JsonObject();
                        step.addProperty("tool", "wait_for");
                        JsonObject a = new JsonObject();
                        a.addProperty("event", "gui_close");
                        a.addProperty("timeoutMs", 4000);
                        step.add("arguments", a);
                        e2eSteps.add(step);
                    }
                }
                case "chat_received" -> {
                    String txt = JsonUtil.getString(s.detail(), "text", "");
                    if (!txt.isBlank()) {
                        JsonObject step = new JsonObject();
                        step.addProperty("assertChatContains", txt.length() > 60 ? txt.substring(0, 60) : txt);
                        e2eSteps.add(step);
                    }
                }
                default -> skippedUnknown.add(s.toJson());
            }
        }
        spec.add("steps", e2eSteps);
        if (!skippedUnknown.isEmpty()) {
            spec.addProperty("skippedUnsupportedCount", skippedUnknown.size());
        }
        return spec;
    }

    private ExportWriteResult writeE2eSpec(String name, JsonObject spec) {
        try {
            Path dir = (exportDirOverride != null
                    ? exportDirOverride
                    : FabricLoader.getInstance().getConfigDir().resolve("mcmcp_tests"))
                    .toAbsolutePath().normalize();
            Files.createDirectories(dir);
            Path file = dir.resolve(name + ".json").toAbsolutePath().normalize();
            if (!file.startsWith(dir)) {
                return new ExportWriteResult(null, "Refusing to write outside mcmcp_tests directory");
            }
            Files.writeString(file, JsonUtil.PRETTY_GSON.toJson(spec), StandardCharsets.UTF_8);
            return new ExportWriteResult(file, null);
        } catch (Throwable t) {
            String msg = t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName();
            return new ExportWriteResult(null, msg);
        }
    }

    private static String sanitizeFileName(String raw) {
        if (raw == null || raw.isBlank()) return "recorded_flow";
        String clean = raw.trim()
                .replaceAll("[^a-zA-Z0-9._-]", "_")
                .replace("..", "_")
                .replaceAll("^\\.+", "");
        return clean.isEmpty() ? "recorded_flow" : clean;
    }
}