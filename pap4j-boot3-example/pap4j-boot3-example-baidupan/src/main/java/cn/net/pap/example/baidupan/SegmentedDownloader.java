package cn.net.pap.example.baidupan;

import cn.net.pap.example.baidupan.BaiduPanClient.RemoteFile;
import cn.net.pap.example.baidupan.BaiduPanDownloader.Dlink;
import cn.net.pap.example.baidupan.BaiduPanDownloader.Result;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import org.apache.hc.client5.http.classic.HttpClient;
import org.apache.hc.client5.http.classic.methods.HttpGet;
import org.apache.hc.client5.http.impl.classic.CloseableHttpResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 单文件下载引擎：小文件单流续传，大文件多分片并行 + Work Stealing 动态窃取 + .part.meta 并行续传。
 */
final class SegmentedDownloader {

    private static final Logger log = LoggerFactory.getLogger(SegmentedDownloader.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final String USER_AGENT = "pan.baidu.com";
    private static final int BUFFER_SIZE = 256 * 1024;
    private static final int MAX_ATTEMPTS = 3;
    private static final long BASE_RETRY_MILLIS = 1_000L;
    private static final long MIN_STEAL_BYTES = 2L * 1024L * 1024L;
    private static final long META_FLUSH_MILLIS = 2_000L;
    private static final int HTTP_OK = 200;
    private static final int HTTP_PARTIAL = 206;
    private static final int HTTP_FORBIDDEN = 403;
    private static final int HTTP_GONE = 410;
    private static final int HTTP_RANGE_NOT_SATISFIABLE = 416;

    private static final OpenOption[] APPEND_OPTIONS = {
            StandardOpenOption.WRITE, StandardOpenOption.CREATE, StandardOpenOption.APPEND};
    private static final OpenOption[] REWRITE_OPTIONS = {
            StandardOpenOption.WRITE, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING};

    private final HttpClient http;
    private final DownloadMonitor monitor;
    private final ExecutorService segmentExecutor;
    private final int splitCount;
    private final long splitThresholdBytes;

    SegmentedDownloader(HttpClient http, DownloadMonitor monitor, ExecutorService segmentExecutor,
                        int splitCount, long splitThresholdBytes) {
        this.http = http;
        this.monitor = monitor;
        this.segmentExecutor = segmentExecutor;
        this.splitCount = Math.max(1, splitCount);
        this.splitThresholdBytes = Math.max(1L, splitThresholdBytes);
    }

    Result download(RemoteFile file, Path target, String initialDlink, Dlink dlinkSupplier) throws IOException {
        if (isCompleted(target, file.size())) {
            monitor.addExistingBytes(file.size());
            return new Result(file.size(), true);
        }
        if (target.getParent() != null) {
            Files.createDirectories(target.getParent());
        }
        if (file.size() == 0L) {
            Files.write(target, new byte[0]);
            return new Result(0L, false);
        }
        Path part = target.resolveSibling(target.getFileName() + ".part");
        Path meta = target.resolveSibling(target.getFileName() + ".part.meta");
        boolean useSegmented = splitCount > 1 && segmentExecutor != null && file.size() >= splitThresholdBytes;
        if (useSegmented) {
            try {
                return downloadSegmented(file, target, part, meta, initialDlink, dlinkSupplier);
            } catch (RangeNotSupportedException e) {
                log.error("[BaiduPan-Seg] 服务端忽略 Range，降级为单流下载: {}", file.path(), e);
                Files.deleteIfExists(meta);
            }
        }
        return downloadSingle(file, target, part, initialDlink, dlinkSupplier);
    }

    static boolean isCompleted(Path target, long expectedSize) throws IOException {
        if (!Files.isRegularFile(target)) {
            return false;
        }
        return expectedSize >= 0L && Files.size(target) == expectedSize;
    }

    private Result downloadSingle(RemoteFile file, Path target, Path part, String initialDlink, Dlink dlinkSupplier)
            throws IOException {
        long offset = resumeOffset(part, file.size());
        if (offset > 0L) {
            monitor.addExistingBytes(offset);
        }
        String currentLink = initialDlink;
        for (int attempt = 1; ; attempt++) {
            long beforeOffset = offset;
            try {
                if (currentLink == null || currentLink.isEmpty()) {
                    currentLink = dlinkSupplier.get(file.fsId());
                }
                transferSingle(file, part, offset, currentLink);
                long size = Files.size(part);
                if (file.size() > 0L && size != file.size()) {
                    throw new IOException("下载不完整: " + size + " / " + file.size());
                }
                Files.move(part, target, StandardCopyOption.REPLACE_EXISTING);
                return new Result(size, false);
            } catch (IOException | RuntimeException e) {
                log.error("[BaiduPan-Download] 第 {}/{} 次失败: {}", attempt, MAX_ATTEMPTS, file.path(), e);
                currentLink = null;
                long prevOffset = offset;
                offset = resumeOffset(part, file.size());
                if (offset < prevOffset) {
                    monitor.rollbackBytes(prevOffset - offset);
                }
                if (offset > beforeOffset) {
                    attempt = 0;
                } else if (attempt >= MAX_ATTEMPTS) {
                    throw e instanceof IOException io ? io : new IOException(e.getMessage(), e);
                }
                monitor.countRetry();
                sleep(BASE_RETRY_MILLIS * Math.max(1, attempt));
            }
        }
    }

    private void transferSingle(RemoteFile file, Path part, long offset, String dlink) throws IOException {
        HttpGet get = new HttpGet(dlink);
        get.setHeader("User-Agent", USER_AGENT);
        if (offset > 0L) {
            get.setHeader("Range", "bytes=" + offset + "-");
        }
        try (CloseableHttpResponse response = (CloseableHttpResponse) http.execute(get)) {
            int status = response.getCode();
            if (status == HTTP_RANGE_NOT_SATISFIABLE && offset > 0L && offset >= file.size()) {
                return;
            }
            if (status != HTTP_OK && status != HTTP_PARTIAL) {
                throw new HttpStatusException(status, readErrorBody(response));
            }
            boolean append = status == HTTP_PARTIAL && offset > 0L;
            if (!append && offset > 0L) {
                monitor.rollbackBytes(offset);
            }
            streamToSingleFile(response, part, append);
        }
    }

    private void streamToSingleFile(CloseableHttpResponse response, Path part, boolean append)
            throws IOException {
        try (InputStream in = response.getEntity().getContent();
             OutputStream out = new BufferedOutputStream(
                     Files.newOutputStream(part, append ? APPEND_OPTIONS : REWRITE_OPTIONS), BUFFER_SIZE)) {
            byte[] buffer = new byte[BUFFER_SIZE];
            int read;
            while ((read = in.read(buffer)) >= 0) {
                out.write(buffer, 0, read);
                monitor.addBytes(read);
            }
        }
    }

    private Result downloadSegmented(RemoteFile file, Path target, Path part, Path meta,
                                     String initialDlink, Dlink dlinkSupplier) throws IOException {
        SegmentPlan plan = loadOrCreatePlan(file, part, meta);
        long alreadyDone = plan.completedBytes();
        if (alreadyDone > 0L) {
            monitor.addExistingBytes(alreadyDone);
        }
        AtomicReference<String> sharedLink = new AtomicReference<>(
                initialDlink == null || initialDlink.isEmpty() ? dlinkSupplier.get(file.fsId()) : initialDlink);
        AtomicBoolean cancelled = new AtomicBoolean(false);
        AtomicReference<Throwable> firstError = new AtomicReference<>();
        CopyOnWriteArrayList<HttpGet> activeGets = new CopyOnWriteArrayList<>();

        try (FileChannel channel = FileChannel.open(part, StandardOpenOption.CREATE, StandardOpenOption.WRITE)) {
            runSegmentWorkers(file, plan, channel, meta, sharedLink, dlinkSupplier, cancelled, firstError, activeGets);
            saveMeta(meta, plan);
            if (firstError.get() != null) {
                rethrowSegmentError(firstError.get());
            }
            if (!plan.isAllCompleted() || channel.size() != file.size()) {
                throw new IOException("分片下载不完整: " + plan.completedBytes() + " / " + file.size());
            }
        }
        Files.deleteIfExists(meta);
        Files.move(part, target, StandardCopyOption.REPLACE_EXISTING);
        return new Result(file.size(), false);
    }

    private void runSegmentWorkers(RemoteFile file, SegmentPlan plan, FileChannel channel, Path meta,
                                   AtomicReference<String> sharedLink, Dlink dlinkSupplier,
                                   AtomicBoolean cancelled, AtomicReference<Throwable> firstError,
                                   CopyOnWriteArrayList<HttpGet> activeGets) {
        List<Segment> initial = plan.pendingSegments();
        if (initial.isEmpty()) {
            return;
        }
        int workerCount = Math.min(splitCount, initial.size());
        List<Future<?>> futures = new ArrayList<>(Math.max(0, workerCount - 1));
        for (int i = 1; i < workerCount; i++) {
            Segment seg = initial.get(i);
            futures.add(segmentExecutor.submit(() -> runWorkerLoop(
                    file, plan, seg, channel, meta, sharedLink, dlinkSupplier, cancelled, firstError, activeGets)));
        }
        runWorkerLoop(file, plan, initial.get(0), channel, meta, sharedLink, dlinkSupplier,
                cancelled, firstError, activeGets);
        awaitFutures(futures, firstError);
    }

    private void runWorkerLoop(RemoteFile file, SegmentPlan plan, Segment firstSegment, FileChannel channel,
                               Path meta, AtomicReference<String> sharedLink, Dlink dlinkSupplier,
                               AtomicBoolean cancelled, AtomicReference<Throwable> firstError,
                               CopyOnWriteArrayList<HttpGet> activeGets) {
        Segment current = firstSegment;
        while (current != null && !cancelled.get()) {
            try {
                downloadOneSegment(file, plan, current, channel, meta, sharedLink, dlinkSupplier,
                        cancelled, activeGets);
                current = plan.nextOrSteal();
            } catch (Throwable t) {
                log.error("[BaiduPan-Seg] 分片工作线程异常中止: {}", file.path(), t);
                firstError.compareAndSet(null, t);
                if (cancelled.compareAndSet(false, true)) {
                    activeGets.forEach(HttpGet::abort);
                }
                return;
            }
        }
    }

    private void downloadOneSegment(RemoteFile file, SegmentPlan plan, Segment seg, FileChannel channel,
                                    Path meta, AtomicReference<String> sharedLink, Dlink dlinkSupplier,
                                    AtomicBoolean cancelled, CopyOnWriteArrayList<HttpGet> activeGets)
            throws IOException {
        for (int attempt = 1; ; attempt++) {
            long start = seg.current.get();
            long end = seg.end.get();
            if (start > end || cancelled.get()) {
                return;
            }
            String link = sharedLink.get();
            try {
                transferSegment(seg, channel, plan, meta, link, cancelled, activeGets);
                if (seg.current.get() > seg.end.get() || cancelled.get()) {
                    return;
                }
                throw new IOException("分片提前结束: " + seg.current.get() + " / " + seg.end.get());
            } catch (RangeNotSupportedException e) {
                log.error("[BaiduPan-Seg] 分片请求不支持 Range: {}", file.path(), e);
                throw e;
            } catch (IOException | RuntimeException e) {
                log.error("[BaiduPan-Seg] 分片下载失败 {}/{}: {} [{}-{}]", attempt, MAX_ATTEMPTS, file.path(), start, end, e);
                if (cancelled.get()) {
                    throw e instanceof IOException io ? io : new IOException(e.getMessage(), e);
                }
                if (seg.current.get() > start) {
                    attempt = 0;
                } else if (attempt >= MAX_ATTEMPTS) {
                    throw e instanceof IOException io ? io : new IOException(e.getMessage(), e);
                }
                monitor.countRetry();
                if (isLinkExpired(e)) {
                    refreshSharedLink(file.fsId(), link, sharedLink, dlinkSupplier);
                }
                sleep(BASE_RETRY_MILLIS * Math.max(1, attempt));
            }
        }
    }

    private void transferSegment(Segment seg, FileChannel channel, SegmentPlan plan, Path meta,
                                 String dlink, AtomicBoolean cancelled,
                                 CopyOnWriteArrayList<HttpGet> activeGets) throws IOException {
        long reqStart = seg.current.get();
        long reqEnd = seg.end.get();
        if (reqStart > reqEnd) {
            return;
        }
        HttpGet get = new HttpGet(dlink);
        get.setHeader("User-Agent", USER_AGENT);
        get.setHeader("Range", "bytes=" + reqStart + "-" + reqEnd);
        activeGets.add(get);
        try (CloseableHttpResponse response = (CloseableHttpResponse) http.execute(get)) {
            int status = response.getCode();
            if (status == HTTP_OK) {
                get.abort();
                throw new RangeNotSupportedException();
            }
            if (status != HTTP_PARTIAL) {
                throw new HttpStatusException(status, readErrorBody(response));
            }
            streamSegmentBody(get, response, seg, channel, plan, meta, cancelled);
        } finally {
            activeGets.remove(get);
        }
    }

    private void streamSegmentBody(HttpGet get, CloseableHttpResponse response, Segment seg,
                                   FileChannel channel, SegmentPlan plan, Path meta,
                                   AtomicBoolean cancelled) throws IOException {
        byte[] buffer = new byte[BUFFER_SIZE];
        try (InputStream in = response.getEntity().getContent()) {
            int read;
            while (!cancelled.get() && (read = in.read(buffer)) >= 0) {
                long pos = seg.current.get();
                long remaining = seg.end.get() - pos + 1L;
                if (remaining <= 0L) {
                    get.abort();
                    return;
                }
                int toWrite = (int) Math.min(read, remaining);
                writeFully(channel, ByteBuffer.wrap(buffer, 0, toWrite), pos);
                seg.current.addAndGet(toWrite);
                monitor.addBytes(toWrite);
                plan.saveIfDue(meta);
                if (toWrite < read || seg.current.get() > seg.end.get()) {
                    get.abort();
                    return;
                }
            }
        }
    }

    private static void writeFully(FileChannel channel, ByteBuffer buf, long position) throws IOException {
        long pos = position;
        while (buf.hasRemaining()) {
            pos += channel.write(buf, pos);
        }
    }

    private void refreshSharedLink(long fsId, String staleLink, AtomicReference<String> sharedLink,
                                   Dlink dlinkSupplier) throws IOException {
        synchronized (sharedLink) {
            if (staleLink != null && !staleLink.equals(sharedLink.get())) {
                return;
            }
            sharedLink.set(dlinkSupplier.get(fsId));
        }
    }

    private SegmentPlan loadOrCreatePlan(RemoteFile file, Path part, Path meta) throws IOException {
        if (Files.isRegularFile(part) && Files.isRegularFile(meta)) {
            SegmentPlan loaded = tryLoadMeta(meta, file.fsId(), file.size());
            if (loaded != null) {
                return loaded;
            }
        }
        Files.deleteIfExists(part);
        Files.deleteIfExists(meta);
        return SegmentPlan.create(file.fsId(), file.size(), splitCount);
    }

    private static SegmentPlan tryLoadMeta(Path meta, long fsId, long fileSize) {
        try {
            JsonNode root = MAPPER.readTree(Files.readString(meta));
            if (root.path("fsId").asLong() != fsId || root.path("fileSize").asLong() != fileSize) {
                return null;
            }
            List<Segment> segments = new ArrayList<>(16);
            for (JsonNode item : root.path("segments")) {
                long start = item.path("start").asLong();
                long end = item.path("end").asLong();
                long current = item.path("current").asLong();
                if (start < 0L || end >= fileSize || current < start || current > end + 1L) {
                    return null;
                }
                segments.add(new Segment(start, end, current));
            }
            return segments.isEmpty() ? null : new SegmentPlan(fsId, fileSize, segments);
        } catch (IOException | RuntimeException e) {
            log.error("[BaiduPan-Seg] 读取断点元数据失败，将重新分片: {}", meta, e);
            return null;
        }
    }

    private static void saveMeta(Path meta, SegmentPlan plan) {
        ObjectNode root = MAPPER.createObjectNode()
                .put("fsId", plan.fsId)
                .put("fileSize", plan.fileSize);
        ArrayNode arr = root.putArray("segments");
        synchronized (plan.stealLock) {
            for (Segment seg : plan.segments) {
                arr.addObject()
                        .put("start", seg.start)
                        .put("end", seg.end.get())
                        .put("current", seg.current.get());
            }
        }
        try {
            Path temp = meta.resolveSibling(meta.getFileName() + ".tmp");
            Files.writeString(temp, MAPPER.writeValueAsString(root));
            Files.move(temp, meta, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            log.error("[BaiduPan-Seg] 写入断点元数据失败: {}", meta, e);
        }
    }

    private static void awaitFutures(List<Future<?>> futures, AtomicReference<Throwable> firstError) {
        for (Future<?> future : futures) {
            try {
                future.get();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                log.error("[BaiduPan-Seg] 等待分片任务被中断", e);
                firstError.compareAndSet(null, e);
            } catch (Exception e) {
                log.error("[BaiduPan-Seg] 分片任务执行异常", e);
                firstError.compareAndSet(null, e.getCause() != null ? e.getCause() : e);
            }
        }
    }

    private static void rethrowSegmentError(Throwable error) throws IOException {
        if (error instanceof RangeNotSupportedException rns) {
            throw rns;
        }
        if (error instanceof IOException io) {
            throw io;
        }
        throw new IOException(error.getMessage(), error);
    }

    private static boolean isLinkExpired(Throwable e) {
        return e instanceof HttpStatusException hse
                && (hse.status == HTTP_FORBIDDEN || hse.status == HTTP_GONE);
    }

    private static String readErrorBody(CloseableHttpResponse response) throws IOException {
        return response.getEntity() == null ? ""
                : new String(response.getEntity().getContent().readNBytes(2048), StandardCharsets.UTF_8);
    }

    private static long resumeOffset(Path part, long remoteSize) throws IOException {
        if (!Files.isRegularFile(part)) {
            return 0L;
        }
        long length = Files.size(part);
        if (length == 0L || (remoteSize > 0L && length > remoteSize)) {
            Files.deleteIfExists(part);
            return 0L;
        }
        return length;
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.error("[BaiduPan-Download] 重试等待被中断", e);
        }
    }

    private static final class Segment {
        final long start;
        final AtomicLong end;
        final AtomicLong current;
        final AtomicBoolean claimed = new AtomicBoolean(false);

        Segment(long start, long end, long current) {
            this.start = start;
            this.end = new AtomicLong(end);
            this.current = new AtomicLong(current);
        }

        long remaining() {
            return Math.max(0L, end.get() - current.get() + 1L);
        }
    }

    private static final class SegmentPlan {
        final long fsId;
        final long fileSize;
        final CopyOnWriteArrayList<Segment> segments;
        final Object stealLock = new Object();
        final AtomicLong lastSavedAt = new AtomicLong(System.currentTimeMillis());

        SegmentPlan(long fsId, long fileSize, List<Segment> segments) {
            this.fsId = fsId;
            this.fileSize = fileSize;
            this.segments = new CopyOnWriteArrayList<>(segments);
        }

        static SegmentPlan create(long fsId, long fileSize, int count) {
            int parts = (int) Math.min(count, Math.max(1L, fileSize / (1024L * 1024L)));
            long chunk = fileSize / parts;
            List<Segment> list = new ArrayList<>(parts);
            for (int i = 0; i < parts; i++) {
                long start = i * chunk;
                long end = (i == parts - 1) ? fileSize - 1L : (start + chunk - 1L);
                list.add(new Segment(start, end, start));
            }
            return new SegmentPlan(fsId, fileSize, list);
        }

        List<Segment> pendingSegments() {
            List<Segment> pending = new ArrayList<>(segments.size());
            synchronized (stealLock) {
                for (Segment seg : segments) {
                    if (seg.remaining() > 0L && seg.claimed.compareAndSet(false, true)) {
                        pending.add(seg);
                    }
                }
            }
            return pending;
        }

        Segment nextOrSteal() {
            synchronized (stealLock) {
                for (Segment seg : segments) {
                    if (seg.remaining() > 0L && seg.claimed.compareAndSet(false, true)) {
                        return seg;
                    }
                }
                Segment largest = null;
                long maxRem = 0L;
                for (Segment seg : segments) {
                    long rem = seg.remaining();
                    if (rem > maxRem) {
                        maxRem = rem;
                        largest = seg;
                    }
                }
                if (largest == null || maxRem < MIN_STEAL_BYTES) {
                    return null;
                }
                long cur = largest.current.get();
                long oldEnd = largest.end.get();
                long mid = cur + (oldEnd - cur + 1L) / 2L;
                if (mid <= cur || mid > oldEnd) {
                    return null;
                }
                largest.end.set(mid - 1L);
                Segment stolen = new Segment(mid, oldEnd, mid);
                stolen.claimed.set(true);
                segments.add(stolen);
                return stolen;
            }
        }

        long completedBytes() {
            long sum = 0L;
            synchronized (stealLock) {
                for (Segment seg : segments) {
                    sum += Math.max(0L, seg.current.get() - seg.start);
                }
            }
            return sum;
        }

        boolean isAllCompleted() {
            synchronized (stealLock) {
                for (Segment seg : segments) {
                    if (seg.remaining() > 0L) {
                        return false;
                    }
                }
            }
            return true;
        }

        void saveIfDue(Path meta) {
            long now = System.currentTimeMillis();
            long prev = lastSavedAt.get();
            if (now - prev >= META_FLUSH_MILLIS && lastSavedAt.compareAndSet(prev, now)) {
                saveMeta(meta, this);
            }
        }
    }

    private static final class RangeNotSupportedException extends IOException {
        private static final long serialVersionUID = 1L;
    }

    private static final class HttpStatusException extends IOException {
        private static final long serialVersionUID = 1L;
        final int status;

        HttpStatusException(int status, String body) {
            super("HTTP " + status + ": " + body);
            this.status = status;
        }
    }
}
