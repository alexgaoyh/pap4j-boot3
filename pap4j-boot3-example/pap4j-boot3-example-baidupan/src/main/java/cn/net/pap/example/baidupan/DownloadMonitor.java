package cn.net.pap.example.baidupan;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 下载监控：进度行 + 指标 + JSON 报告。终端输出全项目只在本类出现。
 */
final class DownloadMonitor {

    private static final Logger log = LoggerFactory.getLogger(DownloadMonitor.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final long RENDER_MILLIS = 500L;
    private static final long PLAIN_MILLIS = 5_000L;
    private static final int LINE_WIDTH = 110;
    private static final String[] UNITS = {"KiB", "MiB", "GiB", "TiB", "PiB"};

    private final PrintStream out;
    private final boolean interactive;
    private final Path reportFile;
    private final Instant startedAt = Instant.now();
    private final List<Record> records = new ArrayList<>(64);

    private int totalFiles;
    private long totalBytes;
    private int finished;
    private int done;
    private int skipped;
    private int failed;
    private long retries;
    private long bytes;
    private String currentPath = "";
    private long currentSize;
    private long currentBytes;
    private long lastRenderAt;

    DownloadMonitor(Path reportFile) {
        this(reportFile, stdout(), System.console() != null);
    }

    static PrintStream stdout() {
        return System.out;
    }

    DownloadMonitor(Path reportFile, PrintStream out, boolean interactive) {
        this.reportFile = reportFile;
        this.out = out;
        this.interactive = interactive;
    }

    synchronized void notice(String line) {
        clearProgress();
        out.println(line);
        out.flush();
    }

    synchronized void start(int files, long bytes) {
        this.totalFiles = Math.max(0, files);
        this.totalBytes = Math.max(0L, bytes);
        render(true);
    }

    synchronized void fileStarted(String path, long size) {
        this.currentPath = path;
        this.currentSize = Math.max(0L, size);
        this.currentBytes = 0L;
        render(true);
    }

    synchronized void addBytes(long delta) {
        if (delta > 0L) {
            bytes += delta;
            currentBytes += delta;
            render(false);
        }
    }

    synchronized void countRetry() {
        retries++;
    }

    synchronized void fileFinished(String path, long fileBytes, Status status, long elapsedMillis, String error) {
        finished++;
        switch (status) {
            case DONE -> done++;
            case SKIPPED -> skipped++;
            case FAILED -> failed++;
        }
        records.add(new Record(path, currentSize, fileBytes, status, elapsedMillis, error));
        clearProgress();
        out.println(String.format(Locale.ROOT, "[%d/%d] %-6s %s  %s  %s%s", finished, totalFiles, mark(status),
                bytes(fileBytes), duration(elapsedMillis / 1000L), path,
                error == null || error.isBlank() ? "" : " -> " + error));
        out.flush();
    }

    synchronized void writeReport() {
        if (reportFile == null) {
            return;
        }
        ObjectNode root = MAPPER.createObjectNode()
                .put("startedAt", startedAt.toString())
                .put("finishedAt", Instant.now().toString())
                .put("elapsedMillis", elapsedMillis())
                .put("totalFiles", totalFiles)
                .put("totalBytes", totalBytes)
                .put("transferredBytes", bytes)
                .put("averageBytesPerSecond", Math.round(averageSpeed() * 100.0) / 100.0)
                .put("done", done)
                .put("skipped", skipped)
                .put("failed", failed)
                .put("retries", retries);
        var files = root.putArray("files");
        for (Record record : records) {
            files.addObject()
                    .put("path", record.path())
                    .put("size", record.size())
                    .put("transferred", record.bytes())
                    .put("status", record.status().name())
                    .put("elapsedMillis", record.elapsedMillis())
                    .put("error", record.error());
        }
        Path absolute = reportFile.toAbsolutePath();
        try {
            if (absolute.getParent() != null) {
                Files.createDirectories(absolute.getParent());
            }
            Path temp = absolute.resolveSibling(absolute.getFileName() + ".tmp");
            Files.writeString(temp, MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(root));
            Files.move(temp, absolute, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            log.error("[BaiduPan-Monitor] 写入监控报告失败: {}", absolute, e);
        }
    }

    synchronized void summary() {
        clearProgress();
        out.println("""

                === 下载结束 ===
                文件: %d 个 (完成 %d / 跳过 %d / 失败 %d)
                数据: %s / 预期 %s   重试 %d 次
                耗时: %s   平均速度: %s
                监控报告: %s""".formatted(totalFiles, done, skipped, failed, bytes(bytes), bytes(totalBytes), retries,
                duration(elapsedMillis() / 1000L), speed(averageSpeed()),
                reportFile == null ? "-" : reportFile.toAbsolutePath()));
        out.flush();
    }

    synchronized void close() {
        clearProgress();
        out.flush();
    }

    private void render(boolean force) {
        long now = System.currentTimeMillis();
        if (!force && now - lastRenderAt < (interactive ? RENDER_MILLIS : PLAIN_MILLIS)) {
            return;
        }
        lastRenderAt = now;
        double average = averageSpeed();
        int percent = totalBytes <= 0L ? 0 : (int) Math.min(100L, bytes * 100L / totalBytes);
        long eta = average <= 0.0 || bytes >= totalBytes ? -1L : (long) ((totalBytes - bytes) / average);
        int filePercent = currentSize <= 0L ? 0 : (int) Math.min(100L, currentBytes * 100L / currentSize);
        String line = String.format(Locale.ROOT, "[%3d%%] %d/%d  %s/%s  %s  ETA %s  %s %d%%", percent, finished,
                totalFiles, bytes(bytes), bytes(totalBytes), speed(average), duration(eta),
                fileName(currentPath), filePercent);
        if (interactive) {
            out.print("\r" + line + " ".repeat(Math.max(0, LINE_WIDTH - line.length())));
        } else {
            out.println(line);
        }
        out.flush();
    }

    private void clearProgress() {
        if (interactive) {
            out.print("\r" + " ".repeat(LINE_WIDTH) + "\r");
            out.flush();
        }
    }

    private long elapsedMillis() {
        return Math.max(0L, System.currentTimeMillis() - startedAt.toEpochMilli());
    }

    private double averageSpeed() {
        long elapsed = elapsedMillis();
        return elapsed <= 0L ? 0.0 : bytes * 1000.0 / elapsed;
    }

    private static String mark(Status status) {
        return switch (status) {
            case DONE -> "[OK]";
            case SKIPPED -> "[SKIP]";
            case FAILED -> "[FAIL]";
        };
    }

    private static String fileName(String path) {
        int slash = path.lastIndexOf('/');
        return slash >= 0 ? path.substring(slash + 1) : path;
    }

    static String bytes(long value) {
        if (value < 1024L) {
            return Math.max(0L, value) + " B";
        }
        double current = value;
        int unit = -1;
        while (current >= 1024.0 && unit < UNITS.length - 1) {
            current /= 1024.0;
            unit++;
        }
        return String.format(Locale.ROOT, "%.1f %s", current, UNITS[unit]);
    }

    static String speed(double bytesPerSecond) {
        return bytesPerSecond <= 0.0 ? "--/s" : bytes((long) bytesPerSecond) + "/s";
    }

    static String duration(long seconds) {
        if (seconds < 0L) {
            return "--:--";
        }
        long hours = seconds / 3600L;
        long minutes = seconds % 3600L / 60L;
        long rest = seconds % 60L;
        return hours > 0L
                ? String.format(Locale.ROOT, "%d:%02d:%02d", hours, minutes, rest)
                : String.format(Locale.ROOT, "%02d:%02d", minutes, rest);
    }

    enum Status { DONE, SKIPPED, FAILED }

    private record Record(String path, long size, long bytes, Status status, long elapsedMillis, String error) {
    }
}
