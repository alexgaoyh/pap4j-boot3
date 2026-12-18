package cn.net.pap.example.baidupan;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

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
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

/**
 * 下载监控：流式并发进度行 + 实时速率 + 无歧义节流 JSON 报告。终端输出全项目只在本类出现。
 */
final class DownloadMonitor {

    private static final Logger log = LoggerFactory.getLogger(DownloadMonitor.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final long RENDER_MILLIS = 500L;
    private static final long PLAIN_MILLIS = 5_000L;
    private static final long REPORT_FLUSH_MILLIS = 5_000L;
    private static final long SPEED_WINDOW_MILLIS = 3_000L;
    private static final int LINE_WIDTH = 118;
    private static final String[] UNITS = {"KiB", "MiB", "GiB", "TiB", "PiB"};

    private final PrintStream out;
    private final boolean interactive;
    private final Path reportFile;
    private final Instant startedAt = Instant.now();
    private final List<Record> records = new ArrayList<>(256);
    private final Map<String, ActiveFile> activeFiles = new ConcurrentHashMap<>(32);

    private final LongAdder transferredBytes = new LongAdder();
    private final LongAdder progressBytes = new LongAdder();
    private final LongAdder retries = new LongAdder();
    private final AtomicInteger activeTasks = new AtomicInteger();
    private final AtomicLong lastRenderAt = new AtomicLong();
    private final AtomicLong lastReportAt = new AtomicLong(System.currentTimeMillis());

    private RunStatus runStatus = RunStatus.RUNNING;
    private Instant finishedAt;
    private int discoveredFiles;
    private long discoveredBytes;
    private boolean scanComplete;
    private int finished;
    private int done;
    private int skipped;
    private int failed;

    private long speedSampleTime = System.currentTimeMillis();
    private long speedSampleBytes;
    private double instantSpeed;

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
        this.discoveredFiles = Math.max(0, files);
        this.discoveredBytes = Math.max(0L, bytes);
        this.scanComplete = true;
        renderLocked(true);
    }

    synchronized void addDiscovered(int files, long bytes) {
        this.discoveredFiles += Math.max(0, files);
        this.discoveredBytes += Math.max(0L, bytes);
        renderLocked(false);
    }

    synchronized void markScanComplete() {
        this.scanComplete = true;
        renderLocked(true);
    }

    synchronized void markFinished(boolean hasFailure) {
        this.runStatus = hasFailure ? RunStatus.FAILED : RunStatus.COMPLETED;
        this.finishedAt = Instant.now();
        writeReport();
    }

    void fileStarted(String path, long size) {
        activeFiles.put(path, new ActiveFile(path, Math.max(0L, size), System.currentTimeMillis()));
        activeTasks.incrementAndGet();
        renderIfDue(false);
    }

    void addBytes(long delta) {
        if (delta > 0L) {
            transferredBytes.add(delta);
            progressBytes.add(delta);
            renderIfDue(false);
            writeReportIfDue();
        }
    }

    void addExistingBytes(long delta) {
        if (delta > 0L) {
            progressBytes.add(delta);
            renderIfDue(false);
        }
    }

    void rollbackBytes(long delta) {
        if (delta > 0L) {
            progressBytes.add(-delta);
        }
    }

    void countRetry() {
        retries.increment();
    }

    void fileFinished(String path, long expectedSize, long actualBytes, Status status,
                      long elapsedMillis, String error) {
        long reportTransferred = status == Status.SKIPPED ? 0L : Math.max(0L, actualBytes);
        synchronized (this) {
            if (activeFiles.remove(path) != null) {
                activeTasks.updateAndGet(v -> Math.max(0, v - 1));
            }
            finished++;
            switch (status) {
                case DONE -> done++;
                case SKIPPED -> skipped++;
                case FAILED -> failed++;
                case IN_PROGRESS -> {
                }
            }
            records.add(new Record(path, Math.max(0L, expectedSize), reportTransferred, status, elapsedMillis, error));
            clearProgress();
            String totalLabel = scanComplete ? String.valueOf(discoveredFiles) : discoveredFiles + "+";
            out.println(String.format(Locale.ROOT, "[%d/%s] %-6s %s  %s  %s%s", finished, totalLabel, mark(status),
                    bytes(actualBytes), duration(elapsedMillis / 1000L), path,
                    error == null || error.isBlank() ? "" : " -> " + error));
            out.flush();
        }
        writeReportIfDue();
    }

    void writeReportIfDue() {
        if (reportFile == null) {
            return;
        }
        long now = System.currentTimeMillis();
        long prev = lastReportAt.get();
        if (now - prev >= REPORT_FLUSH_MILLIS && lastReportAt.compareAndSet(prev, now)) {
            writeReport();
        }
    }

    synchronized void writeReport() {
        if (reportFile == null) {
            return;
        }
        lastReportAt.set(System.currentTimeMillis());
        ObjectNode root = buildReportNode();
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

    private ObjectNode buildReportNode() {
        long nowMillis = System.currentTimeMillis();
        ObjectNode root = MAPPER.createObjectNode()
                .put("status", runStatus.name())
                .put("scanComplete", scanComplete)
                .put("startedAt", startedAt.toString())
                .put("updatedAt", Instant.ofEpochMilli(nowMillis).toString());
        if (finishedAt != null) {
            root.put("finishedAt", finishedAt.toString());
        } else {
            root.putNull("finishedAt");
        }
        root.put("elapsedMillis", elapsedMillis())
                .put("totalFiles", discoveredFiles)
                .put("totalBytes", discoveredBytes)
                .put("transferredBytes", transferredBytes.sum())
                .put("averageBytesPerSecond", Math.round(averageSpeed() * 100.0) / 100.0)
                .put("done", done)
                .put("skipped", skipped)
                .put("failed", failed)
                .put("inProgress", activeFiles.size())
                .put("retries", retries.sum());
        ArrayNode files = root.putArray("files");
        for (Record record : records) {
            files.addObject()
                    .put("path", record.path())
                    .put("size", record.size())
                    .put("transferred", record.bytes())
                    .put("status", record.status().name())
                    .put("elapsedMillis", record.elapsedMillis())
                    .put("error", record.error());
        }
        for (ActiveFile active : activeFiles.values()) {
            files.addObject()
                    .put("path", active.path())
                    .put("size", active.size())
                    .put("transferred", 0L)
                    .put("status", Status.IN_PROGRESS.name())
                    .put("elapsedMillis", Math.max(0L, nowMillis - active.startedAtMillis()))
                    .putNull("error");
        }
        return root;
    }

    synchronized void summary() {
        clearProgress();
        out.println("""

                === 下载结束 ===
                状态: %s
                文件: %d 个 (完成 %d / 跳过 %d / 失败 %d)
                数据: 本次传输 %s / 总计 %s   重试 %d 次
                耗时: %s   平均速度: %s
                监控报告: %s""".formatted(runStatus.name(), discoveredFiles, done, skipped, failed,
                bytes(transferredBytes.sum()), bytes(discoveredBytes), retries.sum(),
                duration(elapsedMillis() / 1000L), speed(averageSpeed()),
                reportFile == null ? "-" : reportFile.toAbsolutePath()));
        out.flush();
    }

    synchronized void close() {
        clearProgress();
        out.flush();
    }

    private void renderIfDue(boolean force) {
        long now = System.currentTimeMillis();
        long interval = interactive ? RENDER_MILLIS : PLAIN_MILLIS;
        long prev = lastRenderAt.get();
        if (!force && now - prev < interval) {
            return;
        }
        if (force || lastRenderAt.compareAndSet(prev, now)) {
            synchronized (this) {
                renderLocked(force);
            }
        }
    }

    private void renderLocked(boolean force) {
        long now = System.currentTimeMillis();
        lastRenderAt.set(now);
        double currentSpeed = sampleInstantSpeed(now);
        long progressed = Math.max(0L, progressBytes.sum());
        String line;
        if (scanComplete) {
            int percent = discoveredBytes <= 0L ? 100
                    : (int) Math.min(100L, progressed * 100L / discoveredBytes);
            double etaSpeed = currentSpeed > 0.0 ? currentSpeed : averageSpeed();
            long eta = etaSpeed <= 0.0 || progressed >= discoveredBytes ? -1L
                    : (long) ((discoveredBytes - progressed) / etaSpeed);
            line = String.format(Locale.ROOT, "[%3d%%] %d/%d  %s/%s  %s  ETA %s  活跃 %d",
                    percent, finished, discoveredFiles, bytes(progressed), bytes(discoveredBytes),
                    speed(currentSpeed), duration(eta), activeTasks.get());
        } else {
            line = String.format(Locale.ROOT, "[扫描中] %d/%d+  %s/%s+  %s  活跃 %d",
                    finished, discoveredFiles, bytes(progressed), bytes(discoveredBytes),
                    speed(currentSpeed), activeTasks.get());
        }
        if (interactive) {
            out.print("\r" + line + " ".repeat(Math.max(0, LINE_WIDTH - line.length())));
        } else {
            out.println(line);
        }
        out.flush();
    }

    private double sampleInstantSpeed(long now) {
        long elapsed = now - speedSampleTime;
        long total = transferredBytes.sum();
        if (elapsed >= SPEED_WINDOW_MILLIS) {
            instantSpeed = Math.max(0L, total - speedSampleBytes) * 1000.0 / elapsed;
            speedSampleTime = now;
            speedSampleBytes = total;
        } else if (instantSpeed <= 0.0) {
            return averageSpeed();
        }
        return instantSpeed;
    }

    private void clearProgress() {
        if (interactive) {
            out.print("\r" + " ".repeat(LINE_WIDTH) + "\r");
            out.flush();
        }
    }

    private long elapsedMillis() {
        long end = finishedAt != null ? finishedAt.toEpochMilli() : System.currentTimeMillis();
        return Math.max(0L, end - startedAt.toEpochMilli());
    }

    private double averageSpeed() {
        long elapsed = elapsedMillis();
        return elapsed <= 0L ? 0.0 : transferredBytes.sum() * 1000.0 / elapsed;
    }

    private static String mark(Status status) {
        return switch (status) {
            case DONE -> "[OK]";
            case SKIPPED -> "[SKIP]";
            case FAILED -> "[FAIL]";
            case IN_PROGRESS -> "[RUN]";
        };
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

    enum RunStatus { RUNNING, COMPLETED, FAILED }

    enum Status { DONE, SKIPPED, FAILED, IN_PROGRESS }

    private record Record(String path, long size, long bytes, Status status, long elapsedMillis, String error) {
    }

    private record ActiveFile(String path, long size, long startedAtMillis) {
    }
}
