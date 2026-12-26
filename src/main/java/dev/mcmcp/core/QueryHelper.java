package dev.mcmcp.core;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Shared token-efficiency, pagination, cursor, and field-projection helpers across all query tools.
 */
public final class QueryHelper {
    private QueryHelper() {}

    public static int resolveMaxItems(JsonObject args, int defaultLimit, int maxLimit) {
        int raw = defaultLimit;
        if (args != null) {
            if (args.has("max_items") && !args.get("max_items").isJsonNull()) {
                raw = args.get("max_items").getAsInt();
            } else if (args.has("maxItems") && !args.get("maxItems").isJsonNull()) {
                raw = args.get("maxItems").getAsInt();
            } else if (args.has("limit") && !args.get("limit").isJsonNull()) {
                raw = args.get("limit").getAsInt();
            } else if (args.has("maxResults") && !args.get("maxResults").isJsonNull()) {
                raw = args.get("maxResults").getAsInt();
            }
        }
        if (raw <= 0) raw = defaultLimit;
        return Math.max(1, Math.min(raw, maxLimit));
    }

    public static int resolveOffset(JsonObject args) {
        if (args == null) return 0;
        if (args.has("offset") && !args.get("offset").isJsonNull()) {
            try {
                return Math.max(0, args.get("offset").getAsInt());
            } catch (Exception ignored) {}
        }
        if (args.has("cursor") && !args.get("cursor").isJsonNull()) {
            return parseCursor(args.get("cursor").getAsString());
        }
        return 0;
    }

    public static int parseCursor(String cursor) {
        if (cursor == null || cursor.isBlank()) return 0;
        String clean = cursor.trim();
        int dash = clean.lastIndexOf('-');
        String numPart = dash >= 0 ? clean.substring(dash + 1) : clean;
        try {
            return Math.max(0, Integer.parseInt(numPart));
        } catch (NumberFormatException ignored) {
            return 0;
        }
    }

    public record WatermarkCursor(long epoch, char direction, long id) {}

    public static String makeCursor(long epoch, int nextOffset) {
        return epoch + "-" + nextOffset;
    }

    public static String makeWatermarkCursor(long epoch, char direction, long id) {
        char d = (direction == 'a') ? 'a' : 'b';
        return "e" + epoch + ":" + d + ":" + Math.max(0L, id);
    }

    public static WatermarkCursor parseWatermarkCursor(String cursor) {
        if (cursor == null || cursor.isBlank()) return null;
        String clean = cursor.trim();
        String[] parts = clean.split(":");
        if (parts.length != 3) return null;
        try {
            String ep = parts[0].startsWith("e") || parts[0].startsWith("E") ? parts[0].substring(1) : parts[0];
            long epoch = Long.parseLong(ep);
            String dStr = parts[1].toLowerCase(Locale.ROOT);
            char dir = "a".equals(dStr) ? 'a' : ("b".equals(dStr) ? 'b' : '?');
            if (dir == '?') return null;
            long id = Long.parseLong(parts[2]);
            return new WatermarkCursor(epoch, dir, id);
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    public static long resolveLongAlias(JsonObject args, long fallback, String... keys) {
        if (args == null || keys == null) return fallback;
        for (String key : keys) {
            if (args.has(key) && !args.get(key).isJsonNull()) {
                try {
                    return args.get(key).getAsLong();
                } catch (Exception ignored) {}
            }
        }
        return fallback;
    }

    public static Long resolveNullableLongAlias(JsonObject args, String... keys) {
        if (args == null || keys == null) return null;
        for (String key : keys) {
            if (args.has(key) && !args.get(key).isJsonNull()) {
                try {
                    return args.get(key).getAsLong();
                } catch (Exception ignored) {}
            }
        }
        return null;
    }

    public static String resolveStringAlias(JsonObject args, String fallback, String... keys) {
        if (args == null || keys == null) return fallback;
        for (String key : keys) {
            if (args.has(key) && !args.get(key).isJsonNull()) {
                String v = args.get(key).getAsString();
                if (v != null && !v.isBlank()) return v;
            }
        }
        return fallback;
    }

    public static boolean resolveBoolAlias(JsonObject args, boolean fallback, String... keys) {
        if (args == null || keys == null) return fallback;
        for (String key : keys) {
            if (args.has(key) && !args.get(key).isJsonNull()) {
                try {
                    return args.get(key).getAsBoolean();
                } catch (Exception ignored) {}
            }
        }
        return fallback;
    }

    public static List<String> parseStringList(JsonObject args, String... keys) {
        if (args == null || keys == null) return List.of();
        for (String key : keys) {
            if (!args.has(key) || args.get(key).isJsonNull()) continue;
            JsonElement el = args.get(key);
            List<String> out = new ArrayList<>();
            if (el.isJsonArray()) {
                for (JsonElement item : el.getAsJsonArray()) {
                    if (item != null && !item.isJsonNull()) {
                        String s = item.getAsString().trim();
                        if (!s.isEmpty()) out.add(s);
                    }
                }
            } else if (el.isJsonPrimitive()) {
                String raw = el.getAsString().trim();
                if (!raw.isEmpty()) {
                    for (String part : raw.split(",")) {
                        String p = part.trim();
                        if (!p.isEmpty()) out.add(p);
                    }
                }
            }
            if (!out.isEmpty()) return out;
        }
        return List.of();
    }

    public static JsonObject projectObject(JsonObject src, Set<String> fieldSet) {
        if (src == null || fieldSet == null || fieldSet.isEmpty()) return src;
        JsonObject out = new JsonObject();
        for (String k : src.keySet()) {
            if (fieldSet.contains(k) || fieldSet.contains(k.toLowerCase(Locale.ROOT))) {
                out.add(k, src.get(k));
            }
        }
        return out;
    }

    public static JsonArray projectArray(JsonArray src, List<String> fields) {
        if (src == null || fields == null || fields.isEmpty()) return src;
        Set<String> fieldSet = new LinkedHashSet<>();
        for (String f : fields) {
            fieldSet.add(f);
            fieldSet.add(f.toLowerCase(Locale.ROOT));
        }
        JsonArray out = new JsonArray();
        for (JsonElement el : src) {
            if (el != null && el.isJsonObject()) {
                out.add(projectObject(el.getAsJsonObject(), fieldSet));
            } else {
                out.add(el);
            }
        }
        return out;
    }

    public static void attachTruncationMetadata(
            JsonObject res,
            long totalRecorded,
            long evictedCount,
            int returnedCount,
            boolean truncated,
            String nextCursor,
            Long firstTs,
            Long lastTs
    ) {
        res.addProperty("total_recorded", totalRecorded);
        res.addProperty("evicted_count", evictedCount);
        res.addProperty("returned_count", returnedCount);
        res.addProperty("truncated", truncated);
        if (nextCursor != null && !nextCursor.isEmpty()) {
            res.addProperty("next_cursor", nextCursor);
        }
        if (firstTs != null) res.addProperty("first_ts", firstTs);
        if (lastTs != null) res.addProperty("last_ts", lastTs);
    }
}