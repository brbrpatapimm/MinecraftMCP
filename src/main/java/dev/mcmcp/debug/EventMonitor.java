package dev.mcmcp.debug;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.mcmcp.core.BufferIntegrity;
import dev.mcmcp.core.QueryHelper;
import dev.mcmcp.core.TelemetryWriter;
import dev.mcmcp.core.TextNormalizer;
import java.util.ArrayList;
import java.util.List;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientEntityEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.message.v1.ClientReceiveMessageEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.registries.BuiltInRegistries;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;

public final class EventMonitor {
    public record ClientEvent(
            long id,
            long timestampMs,
            String type,
            JsonObject data
    ) {
        public JsonObject toJson() {
            JsonObject o = new JsonObject();
            o.addProperty("id", id);
            o.addProperty("timestampMs", timestampMs);
            o.addProperty("type", type);
            o.add("data", data);
            return o;
        }
    }

    private final int maxEntries;
    private final Deque<ClientEvent> buffer = new ArrayDeque<>();
    private long nextId = 1L;
    private long bufferEpoch = 1L;
    private long evictedCount = 0L;
    private long totalRecorded = 0L;
    private volatile TelemetryWriter telemetryWriter = null;
    private volatile SymbolResolver symbolResolver = null;

    private volatile String lastScreenClass = null;
    private volatile String lastScreenTitle = null;
    private String lastDimension = null;
    private float lastHealth = -1f;
    private boolean lastDead = false;

    public void setSymbolResolver(SymbolResolver symbolResolver) { this.symbolResolver = symbolResolver; }

    public EventMonitor(int maxEntries) {
        this.maxEntries = Math.max(200, maxEntries);
    }

    public void registerFabricHooks() {
        ClientReceiveMessageEvents.CHAT.register((message, signedMessage, sender, params, receptionTimestamp) -> {
            JsonObject data = new JsonObject();
            data.addProperty("message", message.getString());
            if (sender != null) {
                data.addProperty("sender", sender.name());
                data.addProperty("senderUuid", sender.id().toString());
            }
            emit("chat_message", data);
        });

        ClientReceiveMessageEvents.GAME.register((message, overlay) -> {
            JsonObject data = new JsonObject();
            data.addProperty("message", message.getString());
            data.addProperty("overlay", overlay);
            emit(overlay ? "actionbar_message" : "game_message", data);
        });

        ClientPlayConnectionEvents.JOIN.register((handler, sender, client) -> {
            JsonObject data = new JsonObject();
            if (client.getCurrentServer() != null) {
                data.addProperty("server", client.getCurrentServer().ip);
                data.addProperty("serverName", client.getCurrentServer().name);
            } else {
                data.addProperty("singleplayer", true);
            }
            emit("world_join", data);
        });

        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> {
            JsonObject data = new JsonObject();
            emit("world_disconnect", data);
            lastDimension = null;
            lastHealth = -1f;
            lastDead = false;
        });

        ClientEntityEvents.ENTITY_LOAD.register((entity, world) -> {
            if (entity == null) return;
            JsonObject data = new JsonObject();
            data.addProperty("entityId", entity.getId());
            data.addProperty("type", BuiltInRegistries.ENTITY_TYPE.getKey(entity.getType()).toString());
            data.addProperty("name", entity.getName().getString());
            data.addProperty("x", Math.round(entity.getX() * 100.0) / 100.0);
            data.addProperty("y", Math.round(entity.getY() * 100.0) / 100.0);
            data.addProperty("z", Math.round(entity.getZ() * 100.0) / 100.0);
            emit("entity_load", data);
        });

        ClientEntityEvents.ENTITY_UNLOAD.register((entity, world) -> {
            if (entity == null) return;
            JsonObject data = new JsonObject();
            data.addProperty("entityId", entity.getId());
            data.addProperty("type", BuiltInRegistries.ENTITY_TYPE.getKey(entity.getType()).toString());
            emit("entity_unload", data);
        });

        ClientTickEvents.END_CLIENT_TICK.register(this::onClientTick);
    }

    private void onClientTick(Minecraft mc) {
        Screen screen = mc.screen;
        String screenClass = screen != null ? screen.getClass().getName() : null;
        if (!Objects.equals(screenClass, lastScreenClass)) {
            JsonObject data = new JsonObject();
            SymbolResolver sr = this.symbolResolver;
            String curReadable = (screenClass != null && sr != null) ? sr.formatClassName(screenClass) : screenClass;
            String prevReadable = (lastScreenClass != null && sr != null) ? sr.formatClassName(lastScreenClass) : lastScreenClass;
            data.addProperty("previous", prevReadable);
            data.addProperty("current", curReadable);
            data.addProperty("screen_class", curReadable);
            data.addProperty("screen_class_raw", screenClass);
            String screenTitle = screen != null ? screen.getTitle().getString() : null;
            if (screenTitle != null) {
                data.addProperty("title", TextNormalizer.stripFormatting(screenTitle));
                data.addProperty("title_raw", screenTitle);
                data.addProperty("title_normalized", TextNormalizer.normalize(screenTitle));
            }
            emit("screen_change", data);
            lastScreenClass = screenClass;
            lastScreenTitle = screenTitle;
        }

        LocalPlayer player = mc.player;
        if (player != null && mc.level != null) {
            String dim = mc.level.dimension().identifier().toString();
            if (!Objects.equals(dim, lastDimension)) {
                JsonObject data = new JsonObject();
                data.addProperty("previous", lastDimension);
                data.addProperty("current", dim);
                emit("dimension_change", data);
                lastDimension = dim;
            }

            float health = player.getHealth();
            if (lastHealth >= 0f && Math.abs(health - lastHealth) >= 0.01f) {
                JsonObject data = new JsonObject();
                data.addProperty("previous", lastHealth);
                data.addProperty("current", health);
                data.addProperty("delta", health - lastHealth);
                emit(health < lastHealth ? "player_damage" : "player_heal", data);
            }
            lastHealth = health;

            boolean dead = player.isDeadOrDying();
            if (dead && !lastDead) {
                JsonObject data = new JsonObject();
                data.addProperty("x", player.getX());
                data.addProperty("y", player.getY());
                data.addProperty("z", player.getZ());
                emit("player_death", data);
            }
            lastDead = dead;
        }
    }

    public synchronized JsonObject configurePersistence(boolean enabled, String format, String sessionId) {
        stopPersistence();
        if (enabled) {
            this.telemetryWriter = new TelemetryWriter(sessionId, format);
        }
        return getPersistenceStatus();
    }

    public synchronized void stopPersistence() {
        TelemetryWriter w = this.telemetryWriter;
        if (w != null) {
            w.flush();
            w.close();
            this.telemetryWriter = null;
        }
    }

    public JsonObject getPersistenceStatus() {
        TelemetryWriter w = this.telemetryWriter;
        JsonObject out = new JsonObject();
        out.addProperty("persist_to_file", w != null);
        if (w != null) {
            out.addProperty("output_file", w.getOutputFile().toString());
            out.addProperty("format", w.getFormat());
            out.addProperty("session_id", w.getSessionId());
            out.addProperty("written_count", w.getWrittenCount());
            out.addProperty("dropped_count", w.getDroppedCount());
        }
        return out;
    }

    public void emit(String type, JsonObject data) {
        long now = System.currentTimeMillis();
        JsonObject safeData = data != null ? data : new JsonObject();
        ClientEvent ev;
        synchronized (buffer) {
            long id = nextId++;
            totalRecorded++;
            ev = new ClientEvent(id, now, type, safeData);
            while (buffer.size() >= maxEntries) {
                buffer.removeFirst();
                evictedCount++;
            }
            buffer.addLast(ev);
        }
        TelemetryWriter w = this.telemetryWriter;
        if (w != null) {
            if ("csv".equals(w.getFormat())) {
                String line = ev.id() + "," + ev.timestampMs() + ","
                        + TelemetryWriter.escapeCsv(ev.type()) + ","
                        + TelemetryWriter.escapeCsv(ev.data().toString());
                w.writeCsvRow("id,timestamp_ms,type,data", line);
            } else {
                w.writeJson(ev.toJson());
            }
        }
    }

    private BufferIntegrity.BufferSnapshot snapshotLocked() {
        Long oldest = buffer.isEmpty() ? null : buffer.peekFirst().id();
        return new BufferIntegrity.BufferSnapshot(Math.max(0L, nextId - 1L), oldest, bufferEpoch, evictedCount, maxEntries, buffer.size());
    }

    public JsonObject query(String typeFilter, String regexFilter, long sinceId, int limit) {
        return query(typeFilter, regexFilter, sinceId, limit, null);
    }

    public JsonObject query(JsonObject args) {
        String typeFilter = QueryHelper.resolveStringAlias(args, "", "type", "event_type", "eventType");
        String regexFilter = QueryHelper.resolveStringAlias(args, "", "regex");
        long sinceId = QueryHelper.resolveLongAlias(args, -1L, "sinceId", "since_id");
        long sinceTs = QueryHelper.resolveLongAlias(args, 0L, "since_ts", "sinceTs");
        Long expectedEpoch = QueryHelper.resolveNullableLongAlias(args, "expectedEpoch", "expected_epoch");
        int safeLimit = QueryHelper.resolveMaxItems(args, 200, 2000);
        String rawCursor = QueryHelper.resolveStringAlias(args, "", "cursor");
        QueryHelper.WatermarkCursor watermark = QueryHelper.parseWatermarkCursor(rawCursor);
        boolean hasOffset = args != null && ((args.has("offset") && !args.get("offset").isJsonNull()) || (!rawCursor.isEmpty() && watermark == null));
        int offset = QueryHelper.resolveOffset(args);
        boolean compact = QueryHelper.resolveBoolAlias(args, false, "compact");
        List<String> fields = QueryHelper.parseStringList(args, "fields");
        return queryInternal(typeFilter, regexFilter, sinceId, sinceTs, safeLimit, offset, hasOffset, watermark, expectedEpoch, compact, fields);
    }

    public JsonObject query(String typeFilter, String regexFilter, long sinceId, int limit, Long expectedEpoch) {
        return queryInternal(typeFilter, regexFilter, sinceId, 0L, Math.max(1, Math.min(limit <= 0 ? 50 : limit, 2000)), 0, false, null, expectedEpoch, false, List.of());
    }

    private JsonObject queryInternal(String typeFilter, String regexFilter, long sinceId, long sinceTs, int safeLimit, int offset, boolean hasOffset, QueryHelper.WatermarkCursor watermark, Long expectedEpoch, boolean compact, List<String> fields) {
        String typeLower = (typeFilter == null || typeFilter.isBlank()) ? null : typeFilter.toLowerCase(Locale.ROOT);
        Pattern pattern = (regexFilter == null || regexFilter.isBlank()) ? null : Pattern.compile(regexFilter, Pattern.CASE_INSENSITIVE);
        JsonArray items = new JsonArray();
        int matchedCount;
        long totalRec;
        Long firstTs = null;
        Long lastTs = null;
        BufferIntegrity.BufferSnapshot snap;
        BufferIntegrity.GapReport gap;
        List<ClientEvent> snapshot;
        synchronized (buffer) {
            snap = snapshotLocked();
            totalRec = totalRecorded;
            if (watermark != null && watermark.direction() == 'b') {
                gap = BufferIntegrity.evaluateBackwardGap(snap, watermark.id(), watermark.epoch());
            } else {
                long gapSinceId = (watermark != null && watermark.direction() == 'a') ? watermark.id() : sinceId;
                Long gapEpoch = watermark != null ? Long.valueOf(watermark.epoch()) : expectedEpoch;
                gap = BufferIntegrity.evaluateGap(snap, gapSinceId, gapEpoch);
            }
            snapshot = new ArrayList<>(buffer);
        }
        List<ClientEvent> allMatched = new ArrayList<>();
        for (ClientEvent ev : snapshot) {
            if (ev.id() <= sinceId) continue;
            if (sinceTs > 0L && ev.timestampMs() < sinceTs) continue;
            if (watermark != null) {
                if (watermark.direction() == 'b' && ev.id() >= watermark.id()) continue;
                if (watermark.direction() == 'a' && ev.id() <= watermark.id()) continue;
            }
            if (typeLower != null && !ev.type().toLowerCase(Locale.ROOT).contains(typeLower)) continue;
            if (pattern != null && !pattern.matcher(ev.data().toString()).find() && !pattern.matcher(ev.type()).find()) continue;
            allMatched.add(ev);
        }
        matchedCount = allMatched.size();
        int startIdx;
        int endIdx;
        if (watermark != null && watermark.direction() == 'a') {
            startIdx = 0;
            endIdx = Math.min(matchedCount, safeLimit);
        } else if (hasOffset) {
            startIdx = Math.min(offset, matchedCount);
            endIdx = Math.min(matchedCount, startIdx + safeLimit);
        } else {
            startIdx = Math.max(0, matchedCount - safeLimit);
            endIdx = matchedCount;
        }
        Long firstReturnedId = null;
        Long lastReturnedId = null;
        for (int i = startIdx; i < endIdx; i++) {
            ClientEvent ev = allMatched.get(i);
            if (firstTs == null) firstTs = ev.timestampMs();
            lastTs = ev.timestampMs();
            if (firstReturnedId == null) firstReturnedId = ev.id();
            lastReturnedId = ev.id();
            if (compact) {
                JsonObject o = new JsonObject();
                o.addProperty("id", ev.id());
                o.addProperty("timestampMs", ev.timestampMs());
                o.addProperty("type", ev.type());
                items.add(o);
            } else {
                items.add(ev.toJson());
            }
        }
        if (!fields.isEmpty()) items = QueryHelper.projectArray(items, fields);
        boolean hasOlder = startIdx > 0;
        boolean hasNewer = endIdx < matchedCount;
        boolean truncated = hasOlder || hasNewer || (watermark == null && !hasOffset && snap.evictedCount() > 0L);
        String nextCursor = (hasOlder && firstReturnedId != null)
                ? QueryHelper.makeWatermarkCursor(snap.bufferEpoch(), 'b', firstReturnedId)
                : (hasNewer && lastReturnedId != null ? QueryHelper.makeWatermarkCursor(snap.bufferEpoch(), 'a', lastReturnedId) : null);
        String prevCursor = (lastReturnedId != null)
                ? QueryHelper.makeWatermarkCursor(snap.bufferEpoch(), 'a', lastReturnedId)
                : null;
        JsonObject res = new JsonObject();
        res.addProperty("ok", true);
        res.addProperty("cursor_mode", "id_watermark");
        BufferIntegrity.attachMetadata(res, snap, gap);
        if (gap.bufferGap()) {
            res.addProperty("gap_detected", true);
            if (gap.gapReason() != null) res.addProperty("gap_reason", gap.gapReason());
        }
        QueryHelper.attachTruncationMetadata(res, totalRec, snap.evictedCount(), items.size(), truncated, nextCursor, firstTs, lastTs);
        if (prevCursor != null) res.addProperty("prev_cursor", prevCursor);
        res.addProperty("matched", matchedCount);
        res.addProperty("returned", items.size());
        TelemetryWriter w = this.telemetryWriter;
        if (w != null) res.addProperty("output_file", w.getOutputFile().toString());
        res.add("events", items);
        return res;
    }

    public String getLastScreenClass() {
        return lastScreenClass;
    }

    public String getLastScreenTitle() {
        return lastScreenTitle;
    }

    public JsonArray getRecentCompact(int limit) {
        int safe = Math.max(1, Math.min(limit <= 0 ? 5 : limit, 20));
        JsonArray arr = new JsonArray();
        synchronized (buffer) {
            int skip = Math.max(0, buffer.size() - safe);
            int idx = 0;
            for (ClientEvent ev : buffer) {
                if (idx++ < skip) continue;
                JsonObject o = new JsonObject();
                o.addProperty("id", ev.id());
                o.addProperty("timestampMs", ev.timestampMs());
                o.addProperty("type", ev.type());
                arr.add(o);
            }
        }
        return arr;
    }

    public void clear() {
        synchronized (buffer) {
            buffer.clear();
            bufferEpoch++;
        }
    }
}