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
            JsonObject fields,
            int approxBytes
    ) {
        public PacketRecord(long id, long timestampMs, String direction, String packetId, String className, JsonObject fields) {
            this(id, timestampMs, direction, packetId, className, fields, 0);
        }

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
        return recordRawAt(System.currentTimeMillis(), direction, packetTypeId, className, fields);
    }

    public PacketRecord recordRawAt(long timestampMs, String direction, String packetTypeId, String className, JsonObject fields) {
        int approxBytes = estimateApproxBytes(packetTypeId, className, fields);
        PacketRecord rec;
        synchronized (buffer) {
            long id = nextId++;
            totalRecorded++;
            rec = new PacketRecord(id, timestampMs, direction, packetTypeId, className, fields, approxBytes);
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

    public static int estimateApproxBytes(String packetId, String className, JsonObject fields) {
        int n = (packetId != null ? packetId.length() : 0) + (className != null ? className.length() : 0);
        if (fields != null) n += fields.toString().length();
        return n;
    }

    public static boolean matchesGlob(String value, String pattern) {
        if (value == null || pattern == null) return false;
        String v = value.toLowerCase(Locale.ROOT);
        String p = pattern.toLowerCase(Locale.ROOT);
        if (p.isEmpty()) return true;
        if (p.indexOf('*') < 0) return v.contains(p);
        int vi = 0, pi = 0, starIdx = -1, matchIdx = 0;
        while (vi < v.length()) {
            if (pi < p.length() && p.charAt(pi) == v.charAt(vi)) { vi++; pi++; }
            else if (pi < p.length() && p.charAt(pi) == '*') { starIdx = pi++; matchIdx = vi; }
            else if (starIdx != -1) { pi = starIdx + 1; vi = ++matchIdx; }
            else return false;
        }
        while (pi < p.length() && p.charAt(pi) == '*') pi++;
        return pi == p.length();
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
        String rawCursor = QueryHelper.resolveStringAlias(args, "", "cursor");
        QueryHelper.WatermarkCursor watermark = QueryHelper.parseWatermarkCursor(rawCursor);
        boolean hasOffset = args != null && ((args.has("offset") && !args.get("offset").isJsonNull())
                || (!rawCursor.isEmpty() && watermark == null));
        int offset = QueryHelper.resolveOffset(args);
        int bucketSec = (int) Math.max(1L, Math.min(60L, QueryHelper.resolveLongAlias(args, 1L, "bucket_sec", "bucketSec")));
        List<String> fields = QueryHelper.parseStringList(args, "fields");
        return queryInternal(directionFilter, nameFilter, containsFilter, regexFilter, types, excludeTypes, sinceId, sinceMs, safeLimit, offset, hasOffset, watermark, rawCursor, includeFields, expectedEpoch, compact, summaryOnly, bucketSec, fields);
    }

    public JsonObject query(String directionFilter, String nameFilter, String regexFilter, long sinceId, int limit, boolean includeFields, Long expectedEpoch, boolean compact) {
        return queryInternal(directionFilter, nameFilter, "", regexFilter, List.of(), List.of(), sinceId, 0L, Math.max(1, Math.min(limit <= 0 ? 50 : limit, 2000)), 0, false, null, "", includeFields, expectedEpoch, compact, false, 1, List.of());
    }

    private JsonObject queryInternal(String directionFilter, String nameFilter, String containsFilter, String regexFilter, List<String> types, List<String> excludeTypes, long sinceId, long sinceMs, int safeLimit, int offset, boolean hasOffset, QueryHelper.WatermarkCursor watermark, String rawCursor, boolean includeFields, Long expectedEpoch, boolean compact, boolean summaryOnly, int bucketSec, List<String> fields) {
        String dirUpper = (directionFilter == null || directionFilter.isBlank()) ? null : directionFilter.toUpperCase(Locale.ROOT).trim();
        String nameLower = (nameFilter == null || nameFilter.isBlank()) ? null : nameFilter.toLowerCase(Locale.ROOT).trim();
        String containsLower = (containsFilter == null || containsFilter.isBlank()) ? null : containsFilter.toLowerCase(Locale.ROOT).trim();
        List<String> typesLower = types.stream().map(t -> t.toLowerCase(Locale.ROOT)).toList();
        List<String> exclLower = excludeTypes.stream().map(t -> t.toLowerCase(Locale.ROOT)).toList();
        Pattern pattern = (regexFilter == null || regexFilter.isBlank()) ? null : Pattern.compile(regexFilter, Pattern.CASE_INSENSITIVE);
        JsonArray items = new JsonArray();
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
            if (watermark != null && watermark.direction() == 'b') {
                gap = BufferIntegrity.evaluateBackwardGap(snap, watermark.id(), watermark.epoch());
            } else {
                long gapSinceId = (watermark != null && watermark.direction() == 'a') ? watermark.id() : sinceId;
                Long gapEpoch = watermark != null ? Long.valueOf(watermark.epoch()) : expectedEpoch;
                gap = BufferIntegrity.evaluateGap(snap, gapSinceId, gapEpoch);
            }
            snapshot = new ArrayList<>(buffer);
        }
        List<PacketRecord> allMatched = new ArrayList<>();
        for (PacketRecord rec : snapshot) {
            if (rec.id() <= sinceId) continue;
            if (sinceMs > 0L && rec.timestampMs() < sinceMs) continue;
            if (watermark != null) {
                if (watermark.direction() == 'b' && rec.id() >= watermark.id()) continue;
                if (watermark.direction() == 'a' && rec.id() <= watermark.id()) continue;
            }
            if (dirUpper != null && !dirUpper.equals("ALL") && !rec.direction().equalsIgnoreCase(dirUpper)) continue;
            String pidLower = rec.packetId().toLowerCase(Locale.ROOT);
            String clsLower = rec.className().toLowerCase(Locale.ROOT);
            if (nameLower != null && !pidLower.contains(nameLower) && !clsLower.contains(nameLower)) continue;
            if (!typesLower.isEmpty() && typesLower.stream().noneMatch(t -> matchesGlob(pidLower, t) || matchesGlob(clsLower, t))) continue;
            if (!exclLower.isEmpty() && exclLower.stream().anyMatch(t -> matchesGlob(pidLower, t) || matchesGlob(clsLower, t))) continue;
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
        }
        matchedCount = allMatched.size();
        if (!summaryOnly) {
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
                PacketRecord r = allMatched.get(i);
                if (firstReturnedId == null) firstReturnedId = r.id();
                lastReturnedId = r.id();
                items.add(r.toJson(includeFields, compact));
            }
            if (!fields.isEmpty()) items = QueryHelper.projectArray(items, fields);
            boolean hasOlder = startIdx > 0;
            boolean hasNewer = endIdx < matchedCount;
            boolean truncated = hasOlder || hasNewer || (watermark == null && !hasOffset && snap.evictedCount() > 0L);
            String nextCursor = (hasOlder && firstReturnedId != null)
                    ? QueryHelper.makeWatermarkCursor(snap.bufferEpoch(), 'b', firstReturnedId)
                    : (hasNewer && lastReturnedId != null ? QueryHelper.makeWatermarkCursor(snap.bufferEpoch(), 'a', lastReturnedId) : null);
            String prevCursor = (lastReturnedId != null) ? QueryHelper.makeWatermarkCursor(snap.bufferEpoch(), 'a', lastReturnedId) : null;
            JsonObject res = new JsonObject();
            res.addProperty("ok", true);
            res.addProperty("cursor_mode", "id_watermark");
            if (rawCursor != null && !rawCursor.isEmpty()) res.addProperty("cursor_echo", rawCursor);
            if (watermark != null) res.addProperty("active_cursor_direction", String.valueOf(watermark.direction()));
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
        long bucketMs = bucketSec * 1000L;
        Map<Long, long[]> globalBuckets = new HashMap<>();
        Map<String, Map<Long, long[]>> typeBuckets = new HashMap<>();
        long minBucket = Long.MAX_VALUE;
        long maxBucket = Long.MIN_VALUE;
        long totalBytes = 0L;
        for (PacketRecord rec : allMatched) {
            long bk = Math.floorDiv(rec.timestampMs(), bucketMs);
            if (bk < minBucket) minBucket = bk;
            if (bk > maxBucket) maxBucket = bk;
            int bytes = Math.max(0, rec.approxBytes());
            totalBytes += bytes;
            long[] gb = globalBuckets.computeIfAbsent(bk, k -> new long[2]);
            gb[0] += 1L;
            gb[1] += bytes;
            String tKey = rec.direction() + ":" + rec.packetId();
            long[] tb = typeBuckets.computeIfAbsent(tKey, k -> new HashMap<>()).computeIfAbsent(bk, k -> new long[2]);
            tb[0] += 1L;
            tb[1] += bytes;
        }
        long spanBuckets = globalBuckets.isEmpty() ? 1L : Math.max(1L, maxBucket - minBucket + 1L);
        double windowSec = spanBuckets * (double) bucketSec;
        double[] globalRates = computeRateMetrics(globalBuckets, minBucket, maxBucket, spanBuckets, bucketSec);
        record TypeSummary(String key, long count, long bytes, double[] rates) {}
        List<TypeSummary> typeSummaries = new ArrayList<>(typeBuckets.size());
        for (Map.Entry<String, Map<Long, long[]>> e : typeBuckets.entrySet()) {
            long tc = 0L, tb = 0L;
            for (long[] pair : e.getValue().values()) { tc += pair[0]; tb += pair[1]; }
            typeSummaries.add(new TypeSummary(e.getKey(), tc, tb, computeRateMetrics(e.getValue(), minBucket, maxBucket, spanBuckets, bucketSec)));
        }
        typeSummaries.sort(Comparator.comparingLong(TypeSummary::count).reversed().thenComparing(TypeSummary::key));
        JsonArray summaryArr = new JsonArray();
        for (int i = 0; i < Math.min(safeLimit, typeSummaries.size()); i++) {
            TypeSummary ts = typeSummaries.get(i);
            JsonObject row = new JsonObject();
            row.addProperty("packet", ts.key());
            row.addProperty("count", ts.count());
            row.addProperty("per_sec", ts.rates()[0]);
            row.addProperty("avg_per_sec", ts.rates()[0]);
            row.addProperty("peak_per_sec", ts.rates()[1]);
            row.addProperty("p95_per_sec", ts.rates()[2]);
            row.addProperty("approx_bytes_total", ts.bytes());
            row.addProperty("approx_bytes_per_sec", round2(ts.bytes() / windowSec));
            summaryArr.add(row);
        }
        JsonArray sampleBuckets = new JsonArray();
        globalBuckets.entrySet().stream()
                .sorted(Comparator.comparingLong((Map.Entry<Long, long[]> e) -> e.getValue()[0]).reversed()
                        .thenComparing(Comparator.comparingLong((Map.Entry<Long, long[]> e) -> e.getKey()).reversed()))
                .limit(20)
                .forEach(e -> {
                    JsonObject b = new JsonObject();
                    b.addProperty("bucket_ts", e.getKey() * bucketMs);
                    b.addProperty("count", e.getValue()[0]);
                    b.addProperty("approx_bytes", e.getValue()[1]);
                    sampleBuckets.add(b);
                });
        JsonObject res = new JsonObject();
        res.addProperty("ok", true);
        res.addProperty("summary_only", true);
        res.addProperty("bucket_sec", bucketSec);
        res.addProperty("window_sec", round2(windowSec));
        res.addProperty("avg_per_sec", globalRates[0]);
        res.addProperty("peak_per_sec", globalRates[1]);
        res.addProperty("p95_per_sec", globalRates[2]);
        res.addProperty("approx_bytes_total", totalBytes);
        res.addProperty("approx_bytes_per_sec", round2(totalBytes / windowSec));
        res.add("sample_buckets", sampleBuckets);
        BufferIntegrity.attachMetadata(res, snap, gap);
        QueryHelper.attachTruncationMetadata(res, totalRec, snap.evictedCount(), summaryArr.size(), typeSummaries.size() > safeLimit, null, firstTs, lastTs);
        res.addProperty("matched", matchedCount);
        res.addProperty("returned", summaryArr.size());
        res.add("summary", summaryArr);
        return res;
    }

    private static double[] computeRateMetrics(Map<Long, long[]> buckets, long minBucket, long maxBucket, long spanBuckets, int bucketSec) {
        if (buckets == null || buckets.isEmpty()) return new double[]{0.0, 0.0, 0.0};
        double windowSec = spanBuckets * (double) bucketSec;
        long total = 0L, peak = 0L;
        List<Long> counts;
        if (spanBuckets <= 3600L) {
            counts = new ArrayList<>((int) spanBuckets);
            for (long bk = minBucket; bk <= maxBucket; bk++) {
                long[] pair = buckets.get(bk);
                long c = pair != null ? pair[0] : 0L;
                total += c;
                if (c > peak) peak = c;
                counts.add(c);
            }
        } else {
            counts = new ArrayList<>(buckets.size());
            for (long[] pair : buckets.values()) {
                long c = pair[0];
                total += c;
                if (c > peak) peak = c;
                counts.add(c);
            }
        }
        counts.sort(Long::compare);
        int p95Idx = Math.min(counts.size() - 1, Math.max(0, (int) Math.ceil(0.95 * counts.size()) - 1));
        return new double[]{round2(total / windowSec), round2(peak / (double) bucketSec), round2(counts.get(p95Idx) / (double) bucketSec)};
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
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