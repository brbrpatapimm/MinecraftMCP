package dev.mcmcp.core;

import com.google.gson.JsonObject;
import net.fabricmc.loader.api.FabricLoader;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;

/**
 * Thread-safe streaming JSONL / CSV writer with path-traversal protection and size-based file rotation.
 */
public final class TelemetryWriter implements AutoCloseable {
    public static final long DEFAULT_MAX_FILE_BYTES = 25L * 1024L * 1024L;

    private final Path baseDir;
    private final String sessionId;
    private final String format;
    private final long maxFileBytes;
    private final Object lock = new Object();

    private BufferedWriter writer;
    private Path currentFile;
    private long bytesWrittenInCurrent = 0L;
    private final AtomicLong writtenCount = new AtomicLong(0L);
    private final AtomicLong droppedCount = new AtomicLong(0L);
    private final AtomicLong rotationCount = new AtomicLong(0L);
    private volatile String lastError = null;
    private boolean headerWritten = false;

    public TelemetryWriter(String sessionId, String format) {
        this(defaultTelemetryDir(), sessionId, format, DEFAULT_MAX_FILE_BYTES);
    }

    public TelemetryWriter(Path baseDir, String sessionId, String format, long maxFileBytes) {
        this.baseDir = baseDir.toAbsolutePath().normalize();
        this.sessionId = sanitizeSessionId(sessionId);
        this.format = "csv".equalsIgnoreCase(format) ? "csv" : "jsonl";
        this.maxFileBytes = Math.max(4096L, maxFileBytes);
        this.currentFile = this.baseDir.resolve(this.sessionId + "." + this.format).toAbsolutePath().normalize();
    }

    public static Path defaultTelemetryDir() {
        return FabricLoader.getInstance().getConfigDir().resolve("mcmcp_telemetry").toAbsolutePath().normalize();
    }

    public static String sanitizeSessionId(String raw) {
        if (raw == null || raw.isBlank()) {
            return "session_" + System.currentTimeMillis();
        }
        String clean = raw.trim()
                .replaceAll("[^a-zA-Z0-9._-]", "_")
                .replace("..", "_")
                .replaceAll("^\\.+", "");
        if (clean.isEmpty()) {
            return "session_" + System.currentTimeMillis();
        }
        return clean.length() > 64 ? clean.substring(0, 64) : clean;
    }

    public Path getBaseDir() {
        return baseDir;
    }

    public Path getOutputFile() {
        return currentFile;
    }

    public static List<Path> listSessionFiles(Path baseDir, String sessionId, String format) {
        if (baseDir == null || !Files.isDirectory(baseDir)) return List.of();
        Path normBase = baseDir.toAbsolutePath().normalize();
        String safeSession = sanitizeSessionId(sessionId);
        String ext = "csv".equalsIgnoreCase(format) ? "csv" : "jsonl";
        String prefix = safeSession + ".";
        String suffix = "." + ext;
        List<Path> rotated = new ArrayList<>();
        try (Stream<Path> stream = Files.list(normBase)) {
            stream.forEach(p -> {
                String name = p.getFileName().toString();
                if (!name.startsWith(prefix) || !name.endsWith(suffix)) return;
                String mid = name.substring(prefix.length(), name.length() - suffix.length());
                try {
                    Integer.parseInt(mid);
                    rotated.add(p.toAbsolutePath().normalize());
                } catch (NumberFormatException ignored) {}
            });
        } catch (IOException ignored) {}
        rotated.sort(Comparator.comparingInt(p -> {
            String name = p.getFileName().toString();
            String mid = name.substring(prefix.length(), name.length() - suffix.length());
            return Integer.parseInt(mid);
        }));
        Path active = normBase.resolve(safeSession + suffix).toAbsolutePath().normalize();
        if (active.startsWith(normBase) && Files.isRegularFile(active)) {
            rotated.add(active);
        }
        return rotated;
    }

    public String getOutputFileRelativeHint() {
        return "config/mcmcp_telemetry/" + currentFile.getFileName().toString();
    }

    public String getSessionId() {
        return sessionId;
    }

    public String getFormat() {
        return format;
    }

    public long getWrittenCount() {
        return writtenCount.get();
    }

    public long getDroppedCount() {
        return droppedCount.get();
    }

    public long getRotationCount() {
        return rotationCount.get();
    }

    public String getLastError() {
        return lastError;
    }

    public boolean writeJson(JsonObject obj) {
        if (obj == null) return false;
        return writeLine(JsonUtil.COMPACT_GSON.toJson(obj), null);
    }

    public boolean writeCsvRow(String csvHeader, String csvLine) {
        if (csvLine == null) return false;
        return writeLine(csvLine, csvHeader);
    }

    public boolean writeLine(String line) {
        return writeLine(line, null);
    }

    private boolean writeLine(String line, String csvHeader) {
        if (line == null) return false;
        String payload = line + "\n";
        byte[] bytes = payload.getBytes(StandardCharsets.UTF_8);
        synchronized (lock) {
            try {
                if (!currentFile.startsWith(baseDir)) {
                    throw new SecurityException("Refusing to write telemetry outside " + baseDir);
                }
                ensureOpenLocked();
                if (bytesWrittenInCurrent > 0 && bytesWrittenInCurrent + bytes.length > maxFileBytes) {
                    rotateLocked();
                }
                if (csvHeader != null && !headerWritten && bytesWrittenInCurrent == 0L) {
                    String hdr = csvHeader + "\n";
                    writer.write(hdr);
                    bytesWrittenInCurrent += hdr.getBytes(StandardCharsets.UTF_8).length;
                    headerWritten = true;
                }
                writer.write(payload);
                bytesWrittenInCurrent += bytes.length;
                if ((writtenCount.incrementAndGet() % 20L) == 0L) {
                    writer.flush();
                }
                lastError = null;
                return true;
            } catch (Throwable t) {
                droppedCount.incrementAndGet();
                lastError = t.getClass().getSimpleName() + ": " + (t.getMessage() != null ? t.getMessage() : "write failed");
                return false;
            }
        }
    }

    private void ensureOpenLocked() throws IOException {
        if (writer != null) return;
        Files.createDirectories(baseDir);
        if (Files.exists(currentFile)) {
            bytesWrittenInCurrent = Files.size(currentFile);
            headerWritten = bytesWrittenInCurrent > 0L;
        } else {
            bytesWrittenInCurrent = 0L;
            headerWritten = false;
        }
        writer = Files.newBufferedWriter(
                currentFile,
                StandardCharsets.UTF_8,
                StandardOpenOption.CREATE,
                StandardOpenOption.APPEND
        );
    }

    private void rotateLocked() throws IOException {
        if (writer != null) {
            try {
                writer.flush();
                writer.close();
            } catch (IOException ignored) {}
            writer = null;
        }
        long rot = rotationCount.incrementAndGet();
        Path rotated = baseDir.resolve(sessionId + "." + rot + "." + format).toAbsolutePath().normalize();
        if (rotated.startsWith(baseDir) && Files.exists(currentFile)) {
            Files.move(currentFile, rotated, StandardCopyOption.REPLACE_EXISTING);
        }
        bytesWrittenInCurrent = 0L;
        headerWritten = false;
        writer = Files.newBufferedWriter(
                currentFile,
                StandardCharsets.UTF_8,
                StandardOpenOption.CREATE,
                StandardOpenOption.TRUNCATE_EXISTING
        );
    }

    public void flush() {
        synchronized (lock) {
            if (writer != null) {
                try {
                    writer.flush();
                } catch (IOException t) {
                    lastError = t.getClass().getSimpleName() + ": " + t.getMessage();
                }
            }
        }
    }

    @Override
    public void close() {
        synchronized (lock) {
            if (writer != null) {
                try {
                    writer.flush();
                    writer.close();
                } catch (IOException ignored) {
                } finally {
                    writer = null;
                }
            }
        }
    }

    public static String escapeCsv(String value) {
        if (value == null) return "";
        if (value.indexOf(',') >= 0 || value.indexOf('"') >= 0 || value.indexOf('\n') >= 0 || value.indexOf('\r') >= 0) {
            return "\"" + value.replace("\"", "\"\"") + "\"";
        }
        return value;
    }

    public JsonObject toStatusJson() {
        JsonObject o = new JsonObject();
        o.addProperty("session_id", sessionId);
        o.addProperty("format", format);
        o.addProperty("output_file", currentFile.toString());
        o.addProperty("written_count", writtenCount.get());
        o.addProperty("dropped_count", droppedCount.get());
        o.addProperty("rotation_count", rotationCount.get());
        o.addProperty("bytes_in_current", bytesWrittenInCurrent);
        if (lastError != null) {
            o.addProperty("last_error", lastError);
        }
        return o;
    }
}