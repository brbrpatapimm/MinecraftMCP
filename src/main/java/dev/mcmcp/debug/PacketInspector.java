package dev.mcmcp.debug;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import dev.mcmcp.core.BufferIntegrity;
import dev.mcmcp.core.QueryHelper;
import net.minecraft.network.protocol.Packet;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;

public final class PacketInspector {
    public record PacketRecord(
            long id,
            long timestampMs,
            String direction,
            String packetId,
            String className,
            JsonObject fields
    ) {
        public JsonObject toJson(boolean includeFields) {
            return toJson(includeFields, false);
        }

        public JsonObject toJson(boolean includeFields, boolean compact) {
            JsonObject o = new JsonObject();
            o.addProperty("id", id);
            o.addProperty("direction", direction);
            o.addProperty("packetId", packetId);
            if (!compact) {
                o.addProperty("timestampMs", timestampMs);
                o.addProperty("className", className);
                if (includeFields && fields != null) {
                    o.add("fields", fields);
                }
            }
            return o;
        }
    }

    private static final ConcurrentHashMap<Class<?>, Field[]> FIELD_CACHE = new ConcurrentHashMap<>();

    @FunctionalInterface
    public interface PacketListener {
        void onPacket(PacketRecord record);
    }

    public record PacketScanResult(PacketRecord matched, BufferIntegrity.BufferSnapshot snapshot, BufferIntegrity.GapReport gap) {}

    private final int maxEntries;
    private final Deque<PacketRecord> buffer = new ArrayDeque<>();
    private long nextId = 1L;
    private long bufferEpoch = 1L;
    private long evictedCount = 0L;
    private long totalRecorded = 0L;
    private final AtomicBoolean captureEnabled = new AtomicBoolean(true);
    private final AtomicBoolean captureFields;
    private final ConcurrentHashMap<String, AtomicLong> countsByPacket = new ConcurrentHashMap<>();
    private final AtomicLong totalInbound = new AtomicLong(0);
    private final AtomicLong totalOutbound = new AtomicLong(0);
    private final java.util.concurrent.CopyOnWriteArrayList<PacketListener> listeners = new java.util.concurrent.CopyOnWriteArrayList<>();

    public PacketInspector(int maxEntries) {
        this(maxEntries, false);
    }

    public PacketInspector(int maxEntries, boolean captureFieldsDefault) {
        this.maxEntries = Math.max(200, maxEntries);
        this.captureFields = new AtomicBoolean(captureFieldsDefault);
    }

    public void addListener(PacketListener listener) {
        if (listener != null) listeners.add(listener);
    }

    public void removeListener(PacketListener listener) {
        listeners.remove(listener);
    }

        public JsonArray getRecentCompact(int limit) {
        int safe = Math.max(1, Math.min(limit <= 0 ? 5 : limit, 20));
        JsonArray arr = new JsonArray();
        synchronized (buffer) {
            int skip = Math.max(0, buffer.size() - safe);
            int idx = 0;
            for (PacketRecord rec : buffer) {
                if (idx++ < skip) continue;
                arr.add(rec.toJson(false, true));
            }
        }
        return arr;
    }

    public long getLatestId() {
        synchronized (buffer) {
            return Math.max(0L, nextId - 1L);
        }
    }

    public BufferIntegrity.BufferSnapshot getBufferSnapshot() {
        synchronized (buffer) {
            return snapshotLocked();
        }
    }

    private BufferIntegrity.BufferSnapshot snapshotLocked() {
        Long oldest = buffer.isEmpty() ? null : buffer.peekFirst().id();
        return new BufferIntegrity.BufferSnapshot(Math.max(0L, nextId - 1L), oldest, bufferEpoch, evictedCount, maxEntries, buffer.size());
    }

    public PacketScanResult scanFirstSince(long sinceId, Long expectedEpoch, String dirUpper, String filterLower) {
        synchronized (buffer) {
            BufferIntegrity.BufferSnapshot snap = snapshotLocked();
            BufferIntegrity.GapReport gap = BufferIntegrity.evaluateGap(snap, sinceId, expectedEpoch);
            PacketRecord found = null;
            if (sinceId >= 0) {
                for (PacketRecord rec : buffer) {
                    if (rec.id() <= sinceId) continue;
                    if (dirUpper != null && !dirUpper.isEmpty() && !"ALL".equals(dirUpper)
                            && !rec.direction().equalsIgnoreCase(dirUpper)) {
                        continue;
                    }
                    if (filterLower != null && !filterLower.isEmpty()
                            && !rec.packetId().toLowerCase(Locale.ROOT).contains(filterLower)
                            && !rec.className().toLowerCase(Locale.ROOT).contains(filterLower)) {
                        continue;
                    }
                    found = rec;
                    break;
                }
            }
            return new PacketScanResult(found, snap, gap);
        }
    }

    /**
     * Finds the earliest buffered packet strictly newer than sinceId matching direction and filter.
     * Used by EventWaiter to avoid race conditions when a packet arrives between two tool turns.
     */
    public PacketRecord findFirstSince(long sinceId, String dirUpper, String filterLower) {
        return scanFirstSince(sinceId, null, dirUpper, filterLower).matched();
    }

    public void setCaptureEnabled(boolean enabled) {
        captureEnabled.set(enabled);
    }

    public boolean isCaptureEnabled() {
        return captureEnabled.get();
    }

    public void setCaptureFields(boolean enabled) {
        captureFields.set(enabled);
    }

    public boolean isCaptureFieldsEnabled() {
        return captureFields.get();
    }

    public void record(String direction, Packet<?> packet) {
        if (!captureEnabled.get() || packet == null) return;

        if ("S2C".equals(direction)) {
            totalInbound.incrementAndGet();
        } else {
            totalOutbound.incrementAndGet();
        }

        String packetTypeId;
        try {
            packetTypeId = String.valueOf(packet.type().id());
        } catch (Throwable t) {
            packetTypeId = packet.getClass().getSimpleName();
        }

        String className = packet.getClass().getName();
        String statKey = direction + ":" + packetTypeId;
        countsByPacket.computeIfAbsent(statKey, k -> new AtomicLong(0)).incrementAndGet();

        JsonObject fields = captureFields.get() ? extractShallowFields(packet) : null;
        recordRaw(direction, packetTypeId, className, fields);
    }

    public PacketRecord recordRaw(String direction, String packetTypeId, String className, JsonObject fields) {
        long now = System.currentTimeMillis();
        PacketRecord rec;
        synchronized (buffer) {
            long id = nextId++;
            totalRecorded++;
            rec = new PacketRecord(id, now, direction, packetTypeId, className, fields);
            while (buffer.size() >= maxEntries) {
                buffer.removeFirst();
                evictedCount++;
            }
            buffer.addLast(rec);
        }
        for (PacketListener listener : listeners) {
            try {
                listener.onPacket(rec);
            } catch (Throwable ignored) {
            }
        }
        return rec;
    }

    public JsonObject query(String directionFilter, String nameFilter, String regexFilter, long sinceId, int limit, boolean includeFields) {
        return query(directionFilter, nameFilter, regexFilter, sinceId, limit, includeFields, null);
    }

    public JsonObject query(String directionFilter, String nameFilter, String regexFilter, long sinceId, int limit, boolean includeFields, Long expectedEpoch) {
        return query(directionFilter, nameFilter, regexFilter, sinceId, limit, includeFields, expectedEpoch, false);
    }

    public JsonObject query(JsonObject args) {
        String directionFilter = QueryHelper.resolveStringAlias(args, "ALL", "direction");
        String nameFilter = QueryHelper.resolveStringAlias(args, "", "name");
        String containsFilter = QueryHelper.resolveStringAlias(args, "", "contains");
        String regexFilter = QueryHelper.resolveStringAlias(args, "", "regex");
        List<String> types = QueryHelper.parseStringList(args, "types", "include_types");
        List<String> excludeTypes = QueryHelper.parseStringList(args, "exclude_types", "excludeTypes");
        long sinceId = QueryHelper.resolveLongAlias(args, -1L, "sinceId", "since_id");
        long sinceMs = QueryHelper.resolveLongAlias(args, 0L, "since_ms", "sinceMs");
        Long expectedEpoch = QueryHelper.resolveNullableLongAlias(args, "expectedEpoch", "expected_epoch");
        int safeLimit = QueryHelper.resolveMaxItems(args, 80, 2000);
        boolean includeFields = QueryHelper.resolveBoolAlias(args, true, "includeFields", "include_fields");
        boolean compact = QueryHelper.resolveBoolAlias(args, false, "compact");
        boolean summaryOnly = QueryHelper.resolveBoolAlias(args, false, "summary_only", "summaryOnly");
        boolean hasCursor = args != null && ((args.has("offset") && !args.get("offset").isJsonNull()) || (args.has("cursor") && !args.get("cursor").isJsonNull()));
        int offset = QueryHelper.resolveOffset(args);
        List<String> fields = QueryHelper.parseStringList(args, "fields");
        return queryInternal(directionFilter, nameFilter, containsFilter, regexFilter, types, excludeTypes, sinceId, sinceMs, safeLimit, offset, hasCursor, includeFields, expectedEpoch, compact, summaryOnly, fields);
    }

    public JsonObject query(String directionFilter, String nameFilter, String regexFilter, long sinceId, int limit, boolean includeFields, Long expectedEpoch, boolean compact) {
        return queryInternal(directionFilter, nameFilter, "", regexFilter, List.of(), List.of(), sinceId, 0L, Math.max(1, Math.min(limit <= 0 ? 50 : limit, 2000)), 0, false, includeFields, expectedEpoch, compact, false, List.of());
    }

    private JsonObject queryInternal(String directionFilter, String nameFilter, String containsFilter, String regexFilter, List<String> types, List<String> excludeTypes, long sinceId, long sinceMs, int safeLimit, int offset, boolean hasCursor, boolean includeFields, Long expectedEpoch, boolean compact, boolean summaryOnly, List<String> fields) {
        String dirUpper = (directionFilter == null || directionFilter.isBlank()) ? null : directionFilter.toUpperCase(Locale.ROOT).trim();
        String nameLower = (nameFilter == null || nameFilter.isBlank()) ? null : nameFilter.toLowerCase(Locale.ROOT).trim();
        String containsLower = (containsFilter == null || containsFilter.isBlank()) ? null : containsFilter.toLowerCase(Locale.ROOT).trim();
        List<String> typesLower = types.stream().map(t -> t.toLowerCase(Locale.ROOT)).toList();
        List<String> exclLower = excludeTypes.stream().map(t -> t.toLowerCase(Locale.ROOT)).toList();
        Pattern pattern = (regexFilter == null || regexFilter.isBlank()) ? null : Pattern.compile(regexFilter, Pattern.CASE_INSENSITIVE);

        JsonArray items = new JsonArray();
        Map<String, Long> summaryCounts = new HashMap<>();
        int matchedCount;
        long totalRec;
        Long firstTs = null;
        Long lastTs = null;
        BufferIntegrity.BufferSnapshot snap;
        BufferIntegrity.GapReport gap;

        List<PacketRecord> snapshot;
        synchronized (buffer) {
            snap = snapshotLocked();
            totalRec = totalRecorded;
            gap = BufferIntegrity.evaluateGap(snap, sinceId, expectedEpoch);
            snapshot = new ArrayList<>(buffer);
        }
        List<PacketRecord> allMatched = new ArrayList<>();
        for (PacketRecord rec : snapshot) {
            if (rec.id() <= sinceId) continue;
            if (sinceMs > 0L && rec.timestampMs() < sinceMs) continue;
            if (dirUpper != null && !dirUpper.equals("ALL") && !rec.direction().equals(dirUpper)) continue;
            String pidLower = rec.packetId().toLowerCase(Locale.ROOT);
            String clsLower = rec.className().toLowerCase(Locale.ROOT);
            if (nameLower != null && !pidLower.contains(nameLower) && !clsLower.contains(nameLower)) continue;
            if (!typesLower.isEmpty() && typesLower.stream().noneMatch(t -> pidLower.contains(t) || clsLower.contains(t))) continue;
            if (!exclLower.isEmpty() && exclLower.stream().anyMatch(t -> pidLower.contains(t) || clsLower.contains(t))) continue;
            if (containsLower != null) {
                boolean hit = pidLower.contains(containsLower) || clsLower.contains(containsLower)
                        || (rec.fields() != null && rec.fields().toString().toLowerCase(Locale.ROOT).contains(containsLower));
                if (!hit) continue;
            }
            if (pattern != null) {
                boolean hit = pattern.matcher(rec.packetId()).find()
                        || pattern.matcher(rec.className()).find()
                        || (rec.fields() != null && pattern.matcher(rec.fields().toString()).find());
                if (!hit) continue;
            }
            allMatched.add(rec);
            if (firstTs == null) firstTs = rec.timestampMs();
            lastTs = rec.timestampMs();
            if (summaryOnly) {
                summaryCounts.merge(rec.direction() + ":" + rec.packetId(), 1L, Long::sum);
            }
        }
        matchedCount = allMatched.size();
        if (!summaryOnly) {
            int startIdx = hasCursor ? Math.min(offset, matchedCount) : Math.max(0, matchedCount - safeLimit);
            int endIdx = Math.min(matchedCount, startIdx + safeLimit);
            Long firstReturnedId = null;
            Long lastReturnedId = null;
            for (int i = startIdx; i < endIdx; i++) {
                PacketRecord r = allMatched.get(i);
                if (firstReturnedId == null) firstReturnedId = r.id();
                lastReturnedId = r.id();
                items.add(r.toJson(includeFields, compact));
            }
            if (!fields.isEmpty()) items = QueryHelper.projectArray(items, fields);
            boolean hasOlder = startIdx > 0;
            boolean hasNewer = endIdx < matchedCount;
            boolean truncated = hasOlder || hasNewer || (!hasCursor && snap.evictedCount() > 0L);
            String nextCursor = (hasOlder && firstReturnedId != null)
                    ? QueryHelper.makeWatermarkCursor(snap.bufferEpoch(), 'b', firstReturnedId)
                    : (hasNewer && lastReturnedId != null ? QueryHelper.makeWatermarkCursor(snap.bufferEpoch(), 'a', lastReturnedId) : null);
            String prevCursor = (lastReturnedId != null)
                    ? QueryHelper.makeWatermarkCursor(snap.bufferEpoch(), 'a', lastReturnedId)
                    : null;

            JsonObject res = new JsonObject();
            res.addProperty("ok", true);
            res.addProperty("cursor_mode", "id_watermark");
            res.addProperty("captureEnabled", captureEnabled.get());
            res.addProperty("captureFieldsEnabled", captureFields.get());
            BufferIntegrity.attachMetadata(res, snap, gap);
            if (gap.bufferGap()) {
                res.addProperty("gap_detected", true);
                if (gap.gapReason() != null) res.addProperty("gap_reason", gap.gapReason());
            }
            QueryHelper.attachTruncationMetadata(res, totalRec, snap.evictedCount(), items.size(), truncated, nextCursor, firstTs, lastTs);
            if (prevCursor != null) res.addProperty("prev_cursor", prevCursor);
            res.addProperty("totalInbound", totalInbound.get());
            res.addProperty("totalOutbound", totalOutbound.get());
            res.addProperty("matched", matchedCount);
            res.addProperty("returned", items.size());
            res.add("packets", items);
            return res;
        }

        double spanSec = (firstTs != null && lastTs != null && lastTs > firstTs) ? Math.max(0.05, (lastTs - firstTs) / 1000.0) : 1.0;
        JsonArray summaryArr = new JsonArray();
        summaryCounts.entrySet().stream()
                .sorted(Comparator.comparingLong((Map.Entry<String, Long> e) -> e.getValue()).reversed())
                .limit(safeLimit)
                .forEach(e -> {
                    JsonObject row = new JsonObject();
                    row.addProperty("packet", e.getKey());
                    row.addProperty("count", e.getValue());
                    row.addProperty("per_sec", Math.round((e.getValue() / spanSec) * 100.0) / 100.0);
                    summaryArr.add(row);
                });
        JsonObject res = new JsonObject();
        res.addProperty("ok", true);
        res.addProperty("summary_only", true);
        res.addProperty("window_sec", Math.round(spanSec * 100.0) / 100.0);
        BufferIntegrity.attachMetadata(res, snap, gap);
        QueryHelper.attachTruncationMetadata(res, totalRec, snap.evictedCount(), summaryArr.size(), summaryCounts.size() > safeLimit, null, firstTs, lastTs);
        res.addProperty("matched", matchedCount);
        res.addProperty("returned", summaryArr.size());
        res.add("summary", summaryArr);
        return res;
    }

    public JsonObject getStats(int topN) {
        int safeTop = Math.max(1, Math.min(topN <= 0 ? 30 : topN, 200));
        JsonObject res = new JsonObject();
        res.addProperty("captureEnabled", captureEnabled.get());
        res.addProperty("captureFieldsEnabled", captureFields.get());
        res.addProperty("totalInbound", totalInbound.get());
        res.addProperty("totalOutbound", totalOutbound.get());
        res.addProperty("uniqueTypes", countsByPacket.size());

        JsonArray top = new JsonArray();
        countsByPacket.entrySet().stream()
                .sorted(Comparator.comparingLong((Map.Entry<String, AtomicLong> e) -> e.getValue().get()).reversed())
                .limit(safeTop)
                .forEach(e -> {
                    JsonObject row = new JsonObject();
                    row.addProperty("packet", e.getKey());
                    row.addProperty("count", e.getValue().get());
                    top.add(row);
                });
        res.add("topPackets", top);
        return res;
    }

    public void clear() {
        synchronized (buffer) {
            buffer.clear();
            bufferEpoch++;
        }
        countsByPacket.clear();
        totalInbound.set(0);
        totalOutbound.set(0);
    }

    private static Field[] getCachedInstanceFields(Class<?> root) {
        return FIELD_CACHE.computeIfAbsent(root, clazz -> {
            List<Field> result = new ArrayList<>(16);
            Class<?> cur = clazz;
            while (cur != null && cur != Object.class && result.size() < 16) {
                for (Field f : cur.getDeclaredFields()) {
                    if (result.size() >= 16) break;
                    if (Modifier.isStatic(f.getModifiers())) continue;
                    try {
                        f.setAccessible(true);
                        result.add(f);
                    } catch (Throwable ignored) {
                    }
                }
                cur = cur.getSuperclass();
            }
            return result.toArray(new Field[0]);
        });
    }

    static JsonObject extractShallowFields(Object obj) {
        JsonObject out = new JsonObject();
        for (Field f : getCachedInstanceFields(obj.getClass())) {
            try {
                out.add(f.getName(), summarizeValue(f.get(obj)));
            } catch (Throwable ignored) {
            }
        }
        return out;
    }

    private static JsonElement summarizeValue(Object val) {
        if (val == null) return JsonNull.INSTANCE;
        if (val instanceof Number n) return new JsonPrimitive(n);
        if (val instanceof Boolean b) return new JsonPrimitive(b);
        if (val instanceof Character c) return new JsonPrimitive(String.valueOf(c));
        if (val instanceof CharSequence s) {
            String str = s.toString();
            return new JsonPrimitive(str.length() > 160 ? str.substring(0, 160) + "..." : str);
        }
        if (val instanceof Enum<?> e) return new JsonPrimitive(e.name());
        if (val instanceof Collection<?> col) {
            return new JsonPrimitive(col.getClass().getSimpleName() + "[size=" + col.size() + "]");
        }
        if (val instanceof Map<?, ?> map) {
            return new JsonPrimitive(map.getClass().getSimpleName() + "[size=" + map.size() + "]");
        }
        if (val instanceof byte[] arr) {
            return new JsonPrimitive("byte[" + arr.length + "]");
        }
        if (val.getClass().isArray()) {
            return new JsonPrimitive(val.getClass().getComponentType().getSimpleName() + "[" + java.lang.reflect.Array.getLength(val) + "]");
        }
        try {
            String str = String.valueOf(val);
            if (str.length() > 160) str = str.substring(0, 160) + "...";
            return new JsonPrimitive(str);
        } catch (Throwable t) {
            return new JsonPrimitive(val.getClass().getSimpleName());
        }
    }
}