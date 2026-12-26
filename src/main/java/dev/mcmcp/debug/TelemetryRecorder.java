package dev.mcmcp.debug;

import com.google.gson.JsonObject;
import dev.mcmcp.action.ActionSimulator;
import dev.mcmcp.core.JsonUtil;
import dev.mcmcp.core.TelemetryWriter;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.Vec3;

/**
 * High-frequency 20 Hz per-tick (optional per-frame) player telemetry recorder streaming
 * directly to JSONL or CSV files with 25 MB rotation and zero in-memory eviction.
 */
public final class TelemetryRecorder {
    private static final String CSV_HEADER =
            "timestamp_ms,tick,kind,source,x,y,z,vx,vy,vz,yaw,pitch,dyaw,dpitch,on_ground,sprinting,sneaking,key_w,key_a,key_s,key_d,key_jump,key_sprint,key_sneak,attack_fired,swing_hand,screen_class,screen_class_raw,container_id";

    private final SymbolResolver symbolResolver;
    private volatile boolean active = false;
    private volatile boolean includePerFrame = false;
    private volatile TelemetryWriter writer = null;
    private volatile long tickCount = 0L;
    private volatile long frameCount = 0L;
    private volatile long firstTs = 0L;
    private volatile long lastTs = 0L;
    private volatile float lastYaw = Float.NaN;
    private volatile float lastPitch = Float.NaN;
    private volatile int lastSwingTime = 0;

    public TelemetryRecorder(SymbolResolver symbolResolver) {
        this.symbolResolver = symbolResolver;
    }

    public void registerHooks() {
        ClientTickEvents.END_CLIENT_TICK.register(this::onClientTick);
    }

    public synchronized JsonObject start(String sessionId, String format, boolean perFrame) {
        stopWriterInternal();
        String sid = TelemetryWriter.sanitizeSessionId(sessionId);
        this.writer = new TelemetryWriter(sid, format);
        this.includePerFrame = perFrame;
        this.tickCount = 0L;
        this.frameCount = 0L;
        this.firstTs = 0L;
        this.lastTs = 0L;
        this.lastYaw = Float.NaN;
        this.lastPitch = Float.NaN;
        this.lastSwingTime = 0;
        this.active = true;

        JsonObject res = status();
        res.addProperty("ok", true);
        return res;
    }

    public synchronized JsonObject stop() {
        boolean wasActive = this.active;
        this.active = false;
        JsonObject res = status();
        res.addProperty("ok", true);
        res.addProperty("was_active", wasActive);
        stopWriterInternal();
        return res;
    }

    private void stopWriterInternal() {
        TelemetryWriter w = this.writer;
        if (w != null) {
            w.flush();
            w.close();
            this.writer = null;
        }
    }

    public boolean isActive() {
        return active;
    }

    public void onClientTick(Minecraft mc) {
        if (!active || mc == null) return;
        recordSample(mc, "tick");
    }

    public void onRenderFrame(Minecraft mc) {
        if (!active || !includePerFrame || mc == null) return;
        recordSample(mc, "frame");
    }

    private void recordSample(Minecraft mc, String kind) {
        TelemetryWriter w = this.writer;
        if (w == null) return;
        LocalPlayer player = mc.player;
        if (player == null) return;

        long now = System.currentTimeMillis();
        if (firstTs == 0L) firstTs = now;
        lastTs = now;
        if ("tick".equals(kind)) {
            tickCount++;
        } else {
            frameCount++;
        }

        Vec3 vel = player.getDeltaMovement();
        float yaw = player.getYRot();
        float pitch = player.getXRot();
        float dyaw = Float.isNaN(lastYaw) ? 0f : Mth.wrapDegrees(yaw - lastYaw);
        float dpitch = Float.isNaN(lastPitch) ? 0f : (pitch - lastPitch);
        lastYaw = yaw;
        lastPitch = pitch;

        boolean keyW = mc.options.keyUp.isDown();
        boolean keyA = mc.options.keyLeft.isDown();
        boolean keyS = mc.options.keyDown.isDown();
        boolean keyD = mc.options.keyRight.isDown();
        boolean keyJump = mc.options.keyJump.isDown();
        boolean keySprint = mc.options.keySprint.isDown();
        boolean keySneak = mc.options.keyShift.isDown();
        boolean attackDown = mc.options.keyAttack.isDown();

        boolean anyVirtual = ActionSimulator.isAnyVirtualInputActive();
        String source = anyVirtual ? "mcp" : "manual";

        boolean swinging = player.swinging;
        int curSwingTime = player.swingTime;
        boolean attackFired = attackDown || (swinging && curSwingTime < lastSwingTime) || (swinging && curSwingTime == 0);
        lastSwingTime = curSwingTime;
        String swingHand = swinging && player.swingingArm != null ? player.swingingArm.name() : "";

        String screenRaw = mc.screen != null ? mc.screen.getClass().getName() : "";
        String screenReadable = (!screenRaw.isEmpty() && symbolResolver != null)
                ? symbolResolver.formatClassName(screenRaw) : screenRaw;
        int containerId = (mc.screen instanceof AbstractContainerScreen<?> cs) ? cs.getMenu().containerId : -1;

        if ("csv".equals(w.getFormat())) {
            String row = now + "," + tickCount + "," + kind + "," + source + ","
                    + JsonUtil.round3(player.getX()) + "," + JsonUtil.round3(player.getY()) + "," + JsonUtil.round3(player.getZ()) + ","
                    + JsonUtil.round3(vel.x) + "," + JsonUtil.round3(vel.y) + "," + JsonUtil.round3(vel.z) + ","
                    + JsonUtil.round3(yaw) + "," + JsonUtil.round3(pitch) + "," + JsonUtil.round3(dyaw) + "," + JsonUtil.round3(dpitch) + ","
                    + player.onGround() + "," + player.isSprinting() + "," + player.isCrouching() + ","
                    + keyW + "," + keyA + "," + keyS + "," + keyD + "," + keyJump + "," + keySprint + "," + keySneak + ","
                    + attackFired + "," + TelemetryWriter.escapeCsv(swingHand) + ","
                    + TelemetryWriter.escapeCsv(screenReadable) + "," + TelemetryWriter.escapeCsv(screenRaw) + "," + containerId;
            w.writeCsvRow(CSV_HEADER, row);
        } else {
            JsonObject o = new JsonObject();
            o.addProperty("timestamp_ms", now);
            o.addProperty("tick", tickCount);
            o.addProperty("kind", kind);
            o.addProperty("source", source);
            o.addProperty("x", JsonUtil.round3(player.getX()));
            o.addProperty("y", JsonUtil.round3(player.getY()));
            o.addProperty("z", JsonUtil.round3(player.getZ()));
            o.addProperty("vx", JsonUtil.round3(vel.x));
            o.addProperty("vy", JsonUtil.round3(vel.y));
            o.addProperty("vz", JsonUtil.round3(vel.z));
            o.addProperty("yaw", JsonUtil.round3(yaw));
            o.addProperty("pitch", JsonUtil.round3(pitch));
            o.addProperty("dyaw", JsonUtil.round3(dyaw));
            o.addProperty("dpitch", JsonUtil.round3(dpitch));
            o.addProperty("on_ground", player.onGround());
            o.addProperty("sprinting", player.isSprinting());
            o.addProperty("sneaking", player.isCrouching());
            JsonObject keys = new JsonObject();
            keys.addProperty("W", keyW);
            keys.addProperty("A", keyA);
            keys.addProperty("S", keyS);
            keys.addProperty("D", keyD);
            keys.addProperty("jump", keyJump);
            keys.addProperty("sprint", keySprint);
            keys.addProperty("sneak", keySneak);
            o.add("keys", keys);
            o.addProperty("attack_fired", attackFired);
            o.addProperty("swing_hand", swingHand);
            if (!screenRaw.isEmpty()) {
                o.addProperty("screen_class", screenReadable);
                o.addProperty("screen_class_raw", screenRaw);
            }
            if (containerId >= 0) {
                o.addProperty("container_id", containerId);
            }
            w.writeJson(o);
        }
    }

    public JsonObject status() {
        JsonObject res = new JsonObject();
        res.addProperty("ok", true);
        res.addProperty("active", active);
        res.addProperty("include_per_frame", includePerFrame);
        res.addProperty("tick_count", tickCount);
        res.addProperty("frame_count", frameCount);
        if (firstTs > 0L) res.addProperty("first_ts", firstTs);
        if (lastTs > 0L) res.addProperty("last_ts", lastTs);
        TelemetryWriter w = this.writer;
        if (w != null) {
            res.addProperty("output_file", w.getOutputFile().toString());
            res.addProperty("format", w.getFormat());
            res.addProperty("session_id", w.getSessionId());
            res.addProperty("written_count", w.getWrittenCount());
            res.addProperty("dropped_events", w.getDroppedCount());
            res.addProperty("rotation_count", w.getRotationCount());
            if (w.getLastError() != null) {
                res.addProperty("last_error", w.getLastError());
            }
        } else {
            res.addProperty("dropped_events", 0L);
        }
        return res;
    }

    public void shutdown() {
        active = false;
        stopWriterInternal();
    }
}