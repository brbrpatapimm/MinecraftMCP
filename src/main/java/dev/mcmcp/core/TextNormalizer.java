package dev.mcmcp.core;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * Normalizes Minecraft formatted text, RPG custom small-caps fonts, fullwidth characters,
 * and mathematical alphanumeric symbols into clean lowercase ASCII for reliable matching and token savings.
 */
public final class TextNormalizer {
    private static final Logger LOGGER = LoggerFactory.getLogger(TextNormalizer.class);
    private static final Pattern HEX_LEGACY = Pattern.compile("(?i)\u00A7x(?:\u00A7[0-9a-f]){6}");
    private static final Pattern LEGACY_CODE = Pattern.compile("\u00A7.");
    private static final Pattern MULTI_WS = Pattern.compile("\\s{2,}");

    private static final Map<Character, Character> SMALL_CAPS_MAP = buildSmallCapsMap();
    private static final Map<Integer, String> CUSTOM_GLYPH_MAP = new ConcurrentHashMap<>();
    private static volatile String customGlyphSource = "none";
    private static volatile int customGlyphSkippedCount = 0;

    private TextNormalizer() {}

    /**
     * Loads custom PUA/RPG font glyph mappings from a JSON object file (e.g. config/mcmcp_glyphs.json).
     */
    public static int loadCustomGlyphs(Path path) {
        CUSTOM_GLYPH_MAP.clear();
        customGlyphSkippedCount = 0;
        if (path == null) {
            customGlyphSource = "none";
            return 0;
        }
        if (!Files.isRegularFile(path)) {
            customGlyphSource = "missing:" + path;
            return 0;
        }
        try {
            String raw = Files.readString(path, StandardCharsets.UTF_8);
            JsonElement parsed = JsonParser.parseString(raw);
            if (!parsed.isJsonObject()) {
                customGlyphSource = "invalid:" + path;
                LOGGER.warn("[MCMCP] Custom glyphs file is not a JSON object: {}", path);
                return 0;
            }
            JsonObject obj = parsed.getAsJsonObject();
            int skipped = 0;
            for (Map.Entry<String, JsonElement> e : obj.entrySet()) {
                String key = e.getKey();
                if (key == null || key.isEmpty() || !e.getValue().isJsonPrimitive()) {
                    skipped++;
                    continue;
                }
                if (key.codePointCount(0, key.length()) > 1) {
                    skipped++;
                    continue;
                }
                int cp = key.codePointAt(0);
                CUSTOM_GLYPH_MAP.put(cp, e.getValue().getAsString());
            }
            customGlyphSkippedCount = skipped;
            customGlyphSource = path.toString();
            if (skipped > 0) {
                LOGGER.warn("[MCMCP] Skipped {} invalid/multi-codepoint entries while loading custom glyphs from {}", skipped, path);
            }
            return CUSTOM_GLYPH_MAP.size();
        } catch (Exception ex) {
            customGlyphSource = "error:" + path;
            LOGGER.warn("[MCMCP] Failed to load custom glyphs from {}: {}", path, ex.getMessage());
            return 0;
        }
    }

    public static int getCustomGlyphCount() {
        return CUSTOM_GLYPH_MAP.size();
    }

    public static String getCustomGlyphSource() {
        return customGlyphSource;
    }

    public static int getCustomGlyphSkippedCount() {
        return customGlyphSkippedCount;
    }

    public static JsonObject getCustomGlyphStatus() {
        JsonObject o = new JsonObject();
        o.addProperty("count", CUSTOM_GLYPH_MAP.size());
        o.addProperty("source", customGlyphSource);
        if (customGlyphSkippedCount > 0) {
            o.addProperty("skipped", customGlyphSkippedCount);
        }
        return o;
    }

    private static Map<Character, Character> buildSmallCapsMap() {
        Map<Character, Character> m = new HashMap<>();
        m.put('\u1D00', 'a');
        m.put('\u0299', 'b');
        m.put('\u1D04', 'c');
        m.put('\u1D05', 'd');
        m.put('\u1D07', 'e');
        m.put('\uA730', 'f');
        m.put('\u0262', 'g');
        m.put('\u029C', 'h');
        m.put('\u026A', 'i');
        m.put('\u1D0A', 'j');
        m.put('\u1D0B', 'k');
        m.put('\u029F', 'l');
        m.put('\u1D0D', 'm');
        m.put('\u0274', 'n');
        m.put('\u1D0F', 'o');
        m.put('\u1D18', 'p');
        m.put('\u01EB', 'q');
        m.put('\u01EA', 'q');
        m.put('\uA7AF', 'q');
        m.put('\u0280', 'r');
        m.put('\uA731', 's');
        m.put('\u1D1B', 't');
        m.put('\u1D1C', 'u');
        m.put('\u1D20', 'v');
        m.put('\u1D21', 'w');
        m.put('\u028F', 'y');
        m.put('\u1D22', 'z');
        // Common Cyrillic lookalikes and invisible spaces
        m.put('\u0430', 'a');
        m.put('\u0435', 'e');
        m.put('\u043E', 'o');
        m.put('\u0440', 'p');
        m.put('\u0441', 'c');
        m.put('\u0445', 'x');
        m.put('\u200B', ' ');
        m.put('\u00A0', ' ');
        return m;
    }

    public static String stripFormatting(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        String noHex = HEX_LEGACY.matcher(raw).replaceAll("");
        String stripped = LEGACY_CODE.matcher(noHex).replaceAll("");
        return MULTI_WS.matcher(stripped.replace('\r', ' ').replace('\n', ' ')).replaceAll(" ").trim();
    }

    public static String normalize(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        String stripped = stripFormatting(raw);
        if (stripped.isEmpty()) return "";
        StringBuilder sb = new StringBuilder(stripped.length());
        for (int i = 0; i < stripped.length(); ) {
            int cp = stripped.codePointAt(i);
            i += Character.charCount(cp);
            if (cp == '\uFE0F' || cp == '\u200C' || cp == '\u200D') {
                continue;
            }
            if (!CUSTOM_GLYPH_MAP.isEmpty()) {
                String custom = CUSTOM_GLYPH_MAP.get(cp);
                if (custom != null) {
                    sb.append(custom);
                    continue;
                }
            }
            if (cp <= 0xFFFF) {
                char c = (char) cp;
                Character mapped = SMALL_CAPS_MAP.get(c);
                if (mapped != null) {
                    sb.append(mapped);
                    continue;
                }
                if (cp >= 0xFF01 && cp <= 0xFF5E) {
                    sb.append((char) (cp - 0xFEE0));
                    continue;
                }
                int supDigit = mapSuperscriptDigit(c);
                if (supDigit >= 0) {
                    sb.append((char) ('0' + supDigit));
                    continue;
                }
                char subOrCircled = mapSubscriptOrCircled(c);
                if (subOrCircled != 0) {
                    sb.append(subOrCircled);
                    continue;
                }
            } else {
                char mathAscii = mapMathAlphanumeric(cp);
                if (mathAscii != 0) {
                    sb.append(mathAscii);
                    continue;
                }
            }
            sb.appendCodePoint(cp);
        }
        return MULTI_WS.matcher(sb.toString()).replaceAll(" ").trim().toLowerCase(Locale.ROOT);
    }

    private static int mapSuperscriptDigit(char c) {
        return switch (c) {
            case '\u2070' -> 0;
            case '\u00B9' -> 1;
            case '\u00B2' -> 2;
            case '\u00B3' -> 3;
            case '\u2074' -> 4;
            case '\u2075' -> 5;
            case '\u2076' -> 6;
            case '\u2077' -> 7;
            case '\u2078' -> 8;
            case '\u2079' -> 9;
            default -> -1;
        };
    }

    private static char mapSubscriptOrCircled(char c) {
        if (c >= '\u2080' && c <= '\u2089') {
            return (char) ('0' + (c - '\u2080'));
        }
        if (c == '\u24EA') return '0';
        if (c >= '\u2460' && c <= '\u2468') {
            return (char) ('1' + (c - '\u2460'));
        }
        if (c >= '\u24B6' && c <= '\u24CF') {
            return (char) ('a' + (c - '\u24B6'));
        }
        if (c >= '\u24D0' && c <= '\u24E9') {
            return (char) ('a' + (c - '\u24D0'));
        }
        return 0;
    }

    private static char mapMathAlphanumeric(int cp) {
        if (cp >= 0x1D400 && cp <= 0x1D6A3) {
            int offset = cp - 0x1D400;
            int idx = offset % 52;
            return idx < 26 ? (char) ('a' + idx) : (char) ('a' + (idx - 26));
        }
        if (cp >= 0x1D7CE && cp <= 0x1D7FF) {
            return (char) ('0' + ((cp - 0x1D7CE) % 10));
        }
        return 0;
    }
}