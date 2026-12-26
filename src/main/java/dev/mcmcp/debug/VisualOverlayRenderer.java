package dev.mcmcp.debug;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.mcmcp.config.McpConfig;
import dev.mcmcp.core.JsonUtil;
import dev.mcmcp.core.SafetyGuard;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.fabricmc.fabric.api.client.rendering.v1.world.WorldRenderEvents;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.gizmos.GizmoProperties;
import net.minecraft.gizmos.GizmoStyle;
import net.minecraft.gizmos.Gizmos;
import net.minecraft.gizmos.TextGizmo;
import net.minecraft.resources.Identifier;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.IntSupplier;

public final class VisualOverlayRenderer {
    public enum ShapeType { BOX, LINE, ARROW, POINT, TEXT3D, CROSSHAIR_LINE, ENTITY_BOX }

    public record ShapeOverlay(
            String id,
            ShapeType type,
            double x1, double y1, double z1,
            double x2, double y2, double z2,
            String text,
            int argbColor,
            int fillColor,
            float width,
            boolean alwaysOnTop,
            long expiresAtMs
    ) {}

    public record HudEntry(
            String id,
            String text,
            int argbColor,
            long expiresAtMs
    ) {}

    private final Map<String, ShapeOverlay> shapes = new ConcurrentHashMap<>();
    private final Map<String, HudEntry> hudLines = new ConcurrentHashMap<>();
    private final McpConfig config;
    private final SafetyGuard safetyGuard;
    private final IntSupplier activeScriptCountSupplier;
    private volatile boolean perfHudEnabled = false;
    private volatile float lastYawSample = Float.NaN;
    private volatile float lastPitchSample = Float.NaN;
    private volatile long lastSampleNs = 0L;
    private volatile float lastYawVel = 0f;
    private volatile float lastPitchVel = 0f;
    private volatile double lastFrameMs = 0.0;
    private final double[] frameTimesMs = new double[120];
    private int frameTimeIdx = 0;
    private int frameTimeCount = 0;

    public VisualOverlayRenderer(McpConfig config, SafetyGuard safetyGuard, IntSupplier activeScriptCountSupplier) {
        this.config = config;
        this.safetyGuard = safetyGuard;
        this.activeScriptCountSupplier = activeScriptCountSupplier;
    }

    public void register() {
        WorldRenderEvents.END_EXTRACTION.register(ctx -> render3DOverlays());
        HudElementRegistry.addLast(
                Identifier.fromNamespaceAndPath("mcmcp", "debug_hud"),
                this::renderHud
        );
    }

    public JsonObject setOverlay(JsonObject args) {
        String id = JsonUtil.getString(args, "id", "ov_" + System.nanoTime());
        String rawKind = (args != null && args.has("kind"))
                ? JsonUtil.getString(args, "kind", "box")
                : JsonUtil.getString(args, "type", "box");
        String typeStr = rawKind.trim().toUpperCase(java.util.Locale.ROOT);
        long durationMs = (args != null && args.has("ttlMs"))
                ? JsonUtil.getInt(args, "ttlMs", 10000)
                : JsonUtil.getInt(args, "durationMs", 10000);
        long expiresAt = durationMs <= 0 ? Long.MAX_VALUE : System.currentTimeMillis() + durationMs;
        int color = parseColor(JsonUtil.getString(args, "color", "#FF00E5FF"), 0xFF00E5FF);
        int fill = parseColor(JsonUtil.getString(args, "fillColor", "#3300E5FF"), 0x00000000);
        float width = JsonUtil.getFloat(args, "width", 2.0f);
        boolean alwaysOnTop = JsonUtil.getBool(args, "alwaysOnTop", true);

        if ("PERF_HUD".equals(typeStr)) {
            perfHudEnabled = JsonUtil.getBool(args, "enabled", true);
            JsonObject res = JsonUtil.ok("Perf HUD overlay updated");
            res.addProperty("kind", "perf_hud");
            res.addProperty("enabled", perfHudEnabled);
            return res;
        }
        if ("HUD".equals(typeStr) || "HUD_TEXT".equals(typeStr)) {
            String text = JsonUtil.getString(args, "text", "");
            hudLines.put(id, new HudEntry(id, text, color, expiresAt));
            JsonObject res = JsonUtil.ok("HUD overlay updated");
            res.addProperty("id", id);
            res.addProperty("kind", "hud");
            return res;
        }

        ShapeType type = switch (typeStr) {
            case "BOX", "" -> ShapeType.BOX;
            case "LINE" -> ShapeType.LINE;
            case "ARROW" -> ShapeType.ARROW;
            case "POINT" -> ShapeType.POINT;
            case "TEXT", "LABEL", "TEXT3D" -> ShapeType.TEXT3D;
            case "CROSSHAIR_LINE" -> ShapeType.CROSSHAIR_LINE;
            case "ENTITY_BOX" -> ShapeType.ENTITY_BOX;
            default -> null;
        };
        if (type == null) {
            return JsonUtil.error(
                    "Invalid overlay kind '" + rawKind + "'. Valid values: box, line, arrow, point, text3d, crosshair_line, entity_box, perf_hud, hud.",
                    "Pass kind='hud' or 'perf_hud' for 2D HUD overlays, or box/line/arrow/point/text3d/crosshair_line/entity_box for 3D gizmos."
            );
        }

        double x1 = JsonUtil.getDouble(args, "x", JsonUtil.getDouble(args, "minX", JsonUtil.getDouble(args, "x1", 0)));
        double y1 = JsonUtil.getDouble(args, "y", JsonUtil.getDouble(args, "minY", JsonUtil.getDouble(args, "y1", 0)));
        double z1 = JsonUtil.getDouble(args, "z", JsonUtil.getDouble(args, "minZ", JsonUtil.getDouble(args, "z1", 0)));
        double x2 = JsonUtil.getDouble(args, "maxX", JsonUtil.getDouble(args, "x2", x1 + 1.0));
        double y2 = JsonUtil.getDouble(args, "maxY", JsonUtil.getDouble(args, "y2", y1 + 1.0));
        double z2 = JsonUtil.getDouble(args, "maxZ", JsonUtil.getDouble(args, "z2", z1 + 1.0));
        String text = JsonUtil.getString(args, "text", "");

        if ((args == null || !args.has("fillColor")) && type == ShapeType.BOX) {
            fill = (color & 0x00FFFFFF) | 0x33000000;
        }

        shapes.put(id, new ShapeOverlay(id, type, x1, y1, z1, x2, y2, z2, text, color, fill, width, alwaysOnTop, expiresAt));
        JsonObject res = JsonUtil.ok("3D overlay set");
        res.addProperty("id", id);
        res.addProperty("kind", type.name().toLowerCase(java.util.Locale.ROOT));
        res.addProperty("type", type.name());
        res.addProperty("activeShapes", shapes.size());
        return res;
    }

    public JsonObject clearOverlay(JsonObject args) {
        String id = JsonUtil.getString(args, "id", "");
        if (!id.isEmpty()) {
            boolean removed = shapes.remove(id) != null || hudLines.remove(id) != null;
            JsonObject res = JsonUtil.ok(removed ? "Removed overlay " + id : "Overlay not found: " + id);
            res.addProperty("removed", removed);
            return res;
        }
        int total = shapes.size() + hudLines.size();
        shapes.clear();
        hudLines.clear();
        perfHudEnabled = false;
        JsonObject res = JsonUtil.ok("Cleared all overlays");
        res.addProperty("cleared", total);
        return res;
    }

    public void clearAll() {
        shapes.clear();
        hudLines.clear();
    }

    public JsonObject listOverlays() {
        pruneExpired();
        JsonArray arr = new JsonArray();
        for (ShapeOverlay s : shapes.values()) {
            JsonObject o = new JsonObject();
            o.addProperty("id", s.id());
            o.addProperty("type", s.type().name());
            o.addProperty("text", s.text());
            arr.add(o);
        }
        for (HudEntry h : hudLines.values()) {
            JsonObject o = new JsonObject();
            o.addProperty("id", h.id());
            o.addProperty("type", "HUD");
            o.addProperty("text", h.text());
            arr.add(o);
        }
        JsonObject res = new JsonObject();
        res.addProperty("ok", true);
        res.addProperty("count", arr.size());
        res.add("overlays", arr);
        return res;
    }

    private void pruneExpired() {
        long now = System.currentTimeMillis();
        shapes.entrySet().removeIf(e -> e.getValue().expiresAtMs() < now);
        hudLines.entrySet().removeIf(e -> e.getValue().expiresAtMs() < now);
    }

    private void render3DOverlays() {
        if (shapes.isEmpty()) return;
        pruneExpired();
        if (shapes.isEmpty()) return;

        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null || mc.levelRenderer == null) return;

        try (Gizmos.TemporaryCollection ignored = mc.levelRenderer.collectPerFrameGizmos()) {
            for (ShapeOverlay s : shapes.values()) {
                GizmoProperties props = switch (s.type()) {
                    case BOX -> {
                        AABB box = new AABB(
                                Math.min(s.x1(), s.x2()), Math.min(s.y1(), s.y2()), Math.min(s.z1(), s.z2()),
                                Math.max(s.x1(), s.x2()), Math.max(s.y1(), s.y2()), Math.max(s.z1(), s.z2())
                        );
                        GizmoStyle style = (s.fillColor() >>> 24) > 0
                                ? GizmoStyle.strokeAndFill(s.argbColor(), s.width(), s.fillColor())
                                : GizmoStyle.stroke(s.argbColor(), s.width());
                        yield Gizmos.cuboid(box, style);
                    }
                    case LINE -> Gizmos.line(new Vec3(s.x1(), s.y1(), s.z1()), new Vec3(s.x2(), s.y2(), s.z2()), s.argbColor(), s.width());
                    case ARROW -> Gizmos.arrow(new Vec3(s.x1(), s.y1(), s.z1()), new Vec3(s.x2(), s.y2(), s.z2()), s.argbColor(), s.width());
                    case CROSSHAIR_LINE -> Gizmos.line(mc.player != null ? mc.player.getEyePosition(1.0f).add(mc.player.getViewVector(1.0f).scale(0.5)) : new Vec3(s.x1(), s.y1(), s.z1()), new Vec3(s.x2(), s.y2(), s.z2()), s.argbColor(), s.width());
                    case ENTITY_BOX -> {
                        int eid = (int) Math.round(s.x1());
                        net.minecraft.world.entity.Entity ent = mc.level != null ? mc.level.getEntity(eid) : null;
                        AABB box = ent != null ? ent.getBoundingBox() : new AABB(s.x1(), s.y1(), s.z1(), s.x2(), s.y2(), s.z2());
                        yield Gizmos.cuboid(box, GizmoStyle.strokeAndFill(s.argbColor(), s.width(), s.fillColor()));
                    }
                    case POINT -> Gizmos.point(new Vec3(s.x1(), s.y1(), s.z1()), s.argbColor(), Math.max(4.0f, s.width() * 3.0f));
                    case TEXT3D -> Gizmos.billboardText(
                            s.text().isEmpty() ? s.id() : s.text(),
                            new Vec3(s.x1(), s.y1(), s.z1()),
                            TextGizmo.Style.forColorAndCentered(s.argbColor()).withScale(Math.max(0.2f, s.width() * 0.25f))
                    );
                };
                if (props != null && s.alwaysOnTop()) {
                    props.setAlwaysOnTop();
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private void renderHud(GuiGraphics graphics, DeltaTracker deltaTracker) {
        if (hudLines.isEmpty() && !perfHudEnabled) return;
        Minecraft mc = Minecraft.getInstance();
        if (mc.font == null || mc.options.hideGui) return;
        pruneExpired();
        if (hudLines.isEmpty() && !perfHudEnabled) return;

        int y = 20;
        if (perfHudEnabled && mc.player != null) {
            long nowNs = System.nanoTime();
            float yaw = mc.player.getYRot();
            float pitch = mc.player.getXRot();
            if (lastSampleNs > 0L && nowNs > lastSampleNs) {
                double dtMs = (nowNs - lastSampleNs) / 1_000_000.0;
                if (dtMs > 0.01 && dtMs < 5000.0) {
                    lastFrameMs = dtMs;
                    frameTimesMs[frameTimeIdx] = dtMs;
                    frameTimeIdx = (frameTimeIdx + 1) % frameTimesMs.length;
                    if (frameTimeCount < frameTimesMs.length) frameTimeCount++;
                    double invSec = 1000.0 / dtMs;
                    if (!Float.isNaN(lastYawSample)) {
                        lastYawVel = (float) (net.minecraft.util.Mth.wrapDegrees(yaw - lastYawSample) * invSec);
                    }
                    if (!Float.isNaN(lastPitchSample)) {
                        lastPitchVel = (float) ((pitch - lastPitchSample) * invSec);
                    }
                }
            }
            lastYawSample = yaw;
            lastPitchSample = pitch;
            lastSampleNs = nowNs;
            double onePctLowFps = computeOnePercentLowFps(mc.getFps());
            int entities = mc.level != null ? mc.level.getEntityCount() : 0;
            int scripts = activeScriptCountSupplier != null ? activeScriptCountSupplier.getAsInt() : 0;
            String guardState = safetyGuard == null ? "" : (safetyGuard.isKillSwitchActive() ? " KILL" : (safetyGuard.isLeaseActive() ? " LEASE" : ""));
            String perf = String.format(java.util.Locale.ROOT,
                    "FPS:%d 1%%:%.0f %.1fms yaw:%.0f/s pit:%.0f/s ent:%d scr:%d%s",
                    mc.getFps(), onePctLowFps, lastFrameMs, lastYawVel, lastPitchVel, entities, scripts, guardState);
            int pw = mc.font.width(perf);
            graphics.fill(4, y - 2, 4 + pw + 8, y + 10, 0x880B0F17);
            graphics.drawString(mc.font, perf, 8, y, 0xFF00E5FF, true);
            y += 12;
        }
        List<HudEntry> entries = new ArrayList<>(hudLines.values());
        for (HudEntry h : entries) {
            if (h.text() == null || h.text().isEmpty()) continue;
            int w = mc.font.width(h.text());
            graphics.fill(4, y - 2, 4 + w + 8, y + 10, 0x880B0F17);
            graphics.drawString(mc.font, h.text(), 8, y, h.argbColor(), true);
            y += 12;
        }
    }

    private double computeOnePercentLowFps(int fallbackFps) {
        if (frameTimeCount == 0) return fallbackFps;
        double[] copy = new double[frameTimeCount];
        System.arraycopy(frameTimesMs, 0, copy, 0, frameTimeCount);
        java.util.Arrays.sort(copy);
        int idx = Math.min(copy.length - 1, (int) Math.floor(copy.length * 0.99));
        double p99Ms = copy[idx];
        return p99Ms > 0.01 ? 1000.0 / p99Ms : fallbackFps;
    }

    public static int parseColor(String hex, int fallback) {
        if (hex == null || hex.isBlank()) return fallback;
        String clean = hex.trim();
        if (clean.startsWith("#")) clean = clean.substring(1);
        if (clean.startsWith("0x") || clean.startsWith("0X")) clean = clean.substring(2);
        try {
            long val = Long.parseLong(clean, 16);
            if (clean.length() <= 6) {
                return (int) (0xFF000000L | val);
            }
            return (int) val;
        } catch (NumberFormatException e) {
            return fallback;
        }
    }
}