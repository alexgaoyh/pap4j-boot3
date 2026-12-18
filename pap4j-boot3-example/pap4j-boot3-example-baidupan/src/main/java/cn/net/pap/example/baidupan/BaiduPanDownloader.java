package cn.net.pap.example.baidupan;

import cn.net.pap.example.baidupan.BaiduPanClient.RemoteFile;

import org.apache.hc.client5.http.classic.HttpClient;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManager;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.core5.http.io.SocketConfig;
import org.apache.hc.core5.util.Timeout;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.Phaser;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 百度网盘开放平台命令行下载器。
 *
 * <p>一条命令：设备码登录 → 流式边列边下 → 批量直链 → 多文件并发 + 大文件分片续传 → 进度与监控报告。</p>
 *
 * <pre>
 * java -jar pap4j-boot3-example-baidupan.jar --key=API_KEY --secret=SECRET_KEY --dir=/apps/xxx
 * </pre>
 *
 * @author alexgaoyh
 */
public final class BaiduPanDownloader {

    static {
        System.setProperty("org.slf4j.simpleLogger.defaultLogLevel",
                System.getProperty("org.slf4j.simpleLogger.defaultLogLevel", "warn"));
        System.setProperty("org.slf4j.simpleLogger.showDateTime", "true");
        System.setProperty("org.slf4j.simpleLogger.dateTimeFormat", "yyyy-MM-dd HH:mm:ss");
        System.setProperty("org.slf4j.simpleLogger.showThreadName", "false");
    }

    private static final Logger log = LoggerFactory.getLogger(BaiduPanDownloader.class);

    private static final int DEFAULT_CONCURRENCY = 6;
    private static final int DEFAULT_SPLIT = 4;
    private static final int DEFAULT_SPLIT_THRESHOLD_MIB = 8;
    private static final int SOCKET_RCV_BUFFER = 1024 * 1024;
    private static final long BYTES_PER_MIB = 1024L * 1024L;
    private static final long MILLIS_PER_NANO = 1_000_000L;

    private BaiduPanDownloader() {
    }

    /**
     * 命令行入口。
     *
     * @param args --key --secret --dir [--out] [--report] [--concurrency] [--split] [--split-threshold] [--help]
     */
    public static void main(String[] args) {
        Options options;
        try {
            options = Options.parse(args);
        } catch (IllegalArgumentException e) {
            log.error("[BaiduPan-Main] 参数解析失败", e);
            DownloadMonitor.stdout().println("参数错误: " + e.getMessage() + System.lineSeparator() + Options.USAGE);
            System.exit(2);
            return;
        }
        if (options.help()) {
            DownloadMonitor.stdout().println(Options.USAGE);
            return;
        }
        DownloadMonitor monitor = new DownloadMonitor(options.report());
        int failed = 1;
        int maxConns = Math.max(32, options.concurrency() * options.split() * 2);
        try (CloseableHttpClient http = newHttpClient(maxConns)) {
            BaiduPanClient client = new BaiduPanClient(http, options.key(), options.secret(), monitor);
            monitor.notice("远端 " + options.dir() + " -> 本地 " + options.out()
                    + " (并发=" + options.concurrency() + ", 分片=" + options.split()
                    + ", 阈值=" + options.splitThresholdMiB() + "MiB)");
            client.login();
            Runtime.getRuntime().addShutdownHook(new Thread(monitor::writeReport, "baidupan-report-flush"));
            failed = downloadStreaming(http, monitor, client, options);
            monitor.markFinished(failed > 0);
            monitor.summary();
        } catch (IOException | BaiduPanClient.ApiException e) {
            log.error("[BaiduPan-Main] 执行失败", e);
            monitor.notice("执行失败: " + e.getMessage());
            monitor.markFinished(true);
        } finally {
            monitor.close();
        }
        if (failed > 0) {
            System.exit(1);
        }
    }

    static int downloadStreaming(HttpClient http, DownloadMonitor monitor, BaiduPanClient client, Options options)
            throws IOException {
        int concurrency = options.concurrency();
        int split = options.split();
        ThreadPoolExecutor filePool = newBoundedPool("baidupan-file-", concurrency, concurrency * 16);
        ThreadPoolExecutor segPool = newBoundedPool("baidupan-seg-", concurrency * split, concurrency * split * 4);
        SegmentedDownloader engine = new SegmentedDownloader(
                http, monitor, segPool, split, options.splitThresholdMiB() * BYTES_PER_MIB);
        Semaphore backpressure = new Semaphore(Math.max(16, concurrency * 16));
        Phaser inFlight = new Phaser(1);
        AtomicInteger failedCount = new AtomicInteger();
        AtomicInteger discoveredTotal = new AtomicInteger();
        try {
            client.walkTree(options.dir(), page -> handlePage(
                    page, monitor, client, options, engine, filePool, backpressure, inFlight,
                    failedCount, discoveredTotal));
            monitor.markScanComplete();
            inFlight.arriveAndAwaitAdvance();
            if (discoveredTotal.get() == 0) {
                monitor.notice("远端目录下没有文件");
            }
            return failedCount.get();
        } finally {
            shutdownPool(filePool);
            shutdownPool(segPool);
        }
    }

    static int downloadAll(HttpClient http, DownloadMonitor monitor, BaiduPanClient client, Options options,
                           List<RemoteFile> files) {
        int concurrency = options.concurrency();
        int split = options.split();
        ThreadPoolExecutor filePool = newBoundedPool("baidupan-file-", concurrency, Math.max(16, concurrency * 16));
        ThreadPoolExecutor segPool = newBoundedPool("baidupan-seg-", concurrency * split, concurrency * split * 4);
        SegmentedDownloader engine = new SegmentedDownloader(
                http, monitor, segPool, split, options.splitThresholdMiB() * BYTES_PER_MIB);
        Semaphore backpressure = new Semaphore(Math.max(16, concurrency * 16));
        Phaser inFlight = new Phaser(1);
        AtomicInteger failedCount = new AtomicInteger();
        AtomicInteger discoveredTotal = new AtomicInteger();
        try {
            handlePage(files, monitor, client, options, engine, filePool, backpressure, inFlight,
                    failedCount, discoveredTotal);
            monitor.markScanComplete();
            inFlight.arriveAndAwaitAdvance();
            return failedCount.get();
        } finally {
            shutdownPool(filePool);
            shutdownPool(segPool);
        }
    }

    static Result download(HttpClient http, DownloadMonitor monitor, RemoteFile file, Path target, Dlink dlink)
            throws IOException {
        SegmentedDownloader engine = new SegmentedDownloader(
                http, monitor, null, 1, DEFAULT_SPLIT_THRESHOLD_MIB * BYTES_PER_MIB);
        return engine.download(file, target, null, dlink);
    }

    private static void handlePage(List<RemoteFile> page, DownloadMonitor monitor, BaiduPanClient client,
                                   Options options, SegmentedDownloader engine, ExecutorService filePool,
                                   Semaphore backpressure, Phaser inFlight,
                                   AtomicInteger failedCount, AtomicInteger discoveredTotal) {
        long pageBytes = page.stream().mapToLong(RemoteFile::size).sum();
        discoveredTotal.addAndGet(page.size());
        monitor.addDiscovered(page.size(), pageBytes);

        List<RemoteFile> pending = new ArrayList<>(page.size());
        for (RemoteFile file : page) {
            if (!tryFastSkip(file, options, monitor, failedCount)) {
                pending.add(file);
            }
        }
        for (int from = 0; from < pending.size(); from += BaiduPanClient.MAX_BATCH_DLINK) {
            List<RemoteFile> batch = pending.subList(from, Math.min(pending.size(), from + BaiduPanClient.MAX_BATCH_DLINK));
            Map<Long, String> prefetched = prefetchDlinks(client, batch);
            for (RemoteFile file : batch) {
                submitFileTask(file, prefetched.get(file.fsId()), monitor, client, options, engine,
                        filePool, backpressure, inFlight, failedCount);
            }
        }
    }

    private static boolean tryFastSkip(RemoteFile file, Options options, DownloadMonitor monitor,
                                       AtomicInteger failedCount) {
        try {
            Path target = localPath(options.out(), options.dir(), file.path());
            if (SegmentedDownloader.isCompleted(target, file.size())) {
                monitor.addExistingBytes(file.size());
                monitor.fileFinished(file.path(), file.size(), file.size(), DownloadMonitor.Status.SKIPPED, 0L, null);
                return true;
            }
            return false;
        } catch (IOException | IllegalArgumentException e) {
            failedCount.incrementAndGet();
            log.error("[BaiduPan-Main] 校验本地路径失败: {}", file.path(), e);
            monitor.fileFinished(file.path(), file.size(), 0L, DownloadMonitor.Status.FAILED, 0L, e.getMessage());
            return true;
        }
    }

    private static Map<Long, String> prefetchDlinks(BaiduPanClient client, List<RemoteFile> batch) {
        List<Long> fsIds = new ArrayList<>(batch.size());
        for (RemoteFile file : batch) {
            if (file.size() > 0L) {
                fsIds.add(file.fsId());
            }
        }
        if (fsIds.isEmpty()) {
            return Map.of();
        }
        try {
            return client.dlinks(fsIds);
        } catch (IOException | RuntimeException e) {
            log.error("[BaiduPan-Main] 批量获取 dlink 失败，将回退单文件获取", e);
            return Map.of();
        }
    }

    private static void submitFileTask(RemoteFile file, String prefetchedLink, DownloadMonitor monitor,
                                       BaiduPanClient client, Options options, SegmentedDownloader engine,
                                       ExecutorService filePool, Semaphore backpressure, Phaser inFlight,
                                       AtomicInteger failedCount) {
        try {
            backpressure.acquire();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.error("[BaiduPan-Main] 任务提交被中断: {}", file.path(), e);
            failedCount.incrementAndGet();
            monitor.fileFinished(file.path(), file.size(), 0L, DownloadMonitor.Status.FAILED, 0L, "任务提交被中断");
            return;
        }
        inFlight.register();
        filePool.execute(() -> {
            long startNanos = System.nanoTime();
            monitor.fileStarted(file.path(), file.size());
            try {
                Path target = localPath(options.out(), options.dir(), file.path());
                Result result = engine.download(file, target, prefetchedLink, client::dlink);
                monitor.fileFinished(file.path(), file.size(), result.bytes(),
                        result.skipped() ? DownloadMonitor.Status.SKIPPED : DownloadMonitor.Status.DONE,
                        (System.nanoTime() - startNanos) / MILLIS_PER_NANO, null);
            } catch (IOException | RuntimeException e) {
                failedCount.incrementAndGet();
                log.error("[BaiduPan-Main] 下载失败: {}", file.path(), e);
                monitor.fileFinished(file.path(), file.size(), 0L, DownloadMonitor.Status.FAILED,
                        (System.nanoTime() - startNanos) / MILLIS_PER_NANO, e.getMessage());
            } finally {
                backpressure.release();
                inFlight.arriveAndDeregister();
            }
        });
    }

    static Path localPath(Path outDir, String remoteDir, String remotePath) {
        String prefix = remoteDir.endsWith("/") ? remoteDir : remoteDir + "/";
        if (!remotePath.startsWith(prefix)) {
            throw new IllegalArgumentException("远端路径不在指定目录下: " + remotePath);
        }
        Path base = outDir.toAbsolutePath().normalize();
        Path target = base;
        for (String segment : remotePath.substring(prefix.length()).split("/")) {
            if (segment.isEmpty() || ".".equals(segment)) {
                continue;
            }
            if ("..".equals(segment)) {
                throw new IllegalArgumentException("非法远端路径: " + remotePath);
            }
            target = target.resolve(segment.replaceAll("[<>:\"|?*\\p{Cntrl}]", "_"));
        }
        Path normalized = target.normalize();
        if (!normalized.startsWith(base) || normalized.equals(base)) {
            throw new IllegalArgumentException("非法远端路径: " + remotePath);
        }
        return normalized;
    }

    static CloseableHttpClient newHttpClient() {
        return newHttpClient(64);
    }

    static CloseableHttpClient newHttpClient(int maxConnectionsPerRoute) {
        int perRoute = Math.max(16, maxConnectionsPerRoute);
        PoolingHttpClientConnectionManager cm = PoolingHttpClientConnectionManagerBuilder.create()
                .setMaxConnPerRoute(perRoute)
                .setMaxConnTotal(perRoute * 2)
                .setDefaultSocketConfig(SocketConfig.custom()
                        .setRcvBufSize(SOCKET_RCV_BUFFER)
                        .setTcpNoDelay(true)
                        .build())
                .setDefaultConnectionConfig(ConnectionConfig.custom()
                        .setConnectTimeout(Timeout.ofSeconds(30))
                        .setSocketTimeout(Timeout.ofSeconds(120))
                        .build())
                .build();
        return HttpClients.custom()
                .setConnectionManager(cm)
                .disableContentCompression()
                .setDefaultRequestConfig(RequestConfig.custom()
                        .setConnectionRequestTimeout(Timeout.ofSeconds(60))
                        .setResponseTimeout(Timeout.ofSeconds(120))
                        .build())
                .build();
    }

    private static ThreadPoolExecutor newBoundedPool(String prefix, int workers, int queueCapacity) {
        AtomicInteger seq = new AtomicInteger(1);
        ThreadFactory factory = runnable -> {
            Thread thread = new Thread(runnable, prefix + seq.getAndIncrement());
            thread.setDaemon(true);
            return thread;
        };
        return new ThreadPoolExecutor(workers, workers, 60L, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(Math.max(16, queueCapacity)), factory,
                new ThreadPoolExecutor.CallerRunsPolicy());
    }

    private static void shutdownPool(ExecutorService pool) {
        pool.shutdown();
        try {
            if (!pool.awaitTermination(10L, TimeUnit.SECONDS)) {
                pool.shutdownNow();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.error("[BaiduPan-Pool] 等待线程池关闭被中断", e);
            pool.shutdownNow();
        }
    }

    @FunctionalInterface
    interface Dlink {

        String get(long fsId) throws IOException;
    }

    record Result(long bytes, boolean skipped) {
    }

    record Options(String key, String secret, String dir, Path out, Path report,
                   int concurrency, int split, int splitThresholdMiB, boolean help) {

        private static final String USAGE = """
                百度网盘开放平台命令行下载器（流式边列边下 + 并发分片 + 断点续传 + 监控）

                用法:
                  java -jar pap4j-boot3-example-baidupan.jar --key <API_KEY> --secret <SECRET_KEY> --dir </apps/xxx> [选项]

                参数:
                  --key <API_KEY>          应用 API Key
                  --secret <SECRET_KEY>    应用 Secret Key
                  --dir </apps/xxx>        远端目录（开放平台仅允许 /apps/<应用目录名>）
                  --out <本地目录>          下载目录，默认当前目录
                  --report <文件>           监控报告，默认 ./download-report.json
                  --concurrency <N>        文件级并发数，默认 6
                  --split <N>              大文件分片并发数，默认 4
                  --split-threshold <MiB>  启用分片的文件大小阈值（MiB），默认 8
                  -h, --help               显示帮助

                断点续传: 下载中的文件为 <文件名>.part（大文件附带 .part.meta），中断后重跑同一条命令即可续传。
                退出码:   0 成功(含跳过) / 1 有失败 / 2 参数错误
                """;

        static Options parse(String[] args) {
            Map<String, String> values = new HashMap<>(16);
            for (int i = 0; i < args.length; i++) {
                String arg = args[i];
                if ("-h".equals(arg) || "--help".equals(arg)) {
                    return new Options("", "", "", Path.of("."), Path.of("download-report.json"),
                            DEFAULT_CONCURRENCY, DEFAULT_SPLIT, DEFAULT_SPLIT_THRESHOLD_MIB, true);
                }
                int eq = arg.indexOf('=');
                String name = eq > 0 ? arg.substring(0, eq) : arg;
                if (!name.startsWith("--")) {
                    throw new IllegalArgumentException("无法识别的参数: " + arg);
                }
                values.put(name, eq > 0 ? arg.substring(eq + 1) : (i + 1 < args.length ? args[++i] : ""));
            }
            String dir = normalizeDir(required(values.get("--dir"), "--dir"));
            int concurrency = positiveInt(values.get("--concurrency"), DEFAULT_CONCURRENCY, "--concurrency");
            int split = positiveInt(values.get("--split"), DEFAULT_SPLIT, "--split");
            int threshold = positiveInt(values.get("--split-threshold"), DEFAULT_SPLIT_THRESHOLD_MIB,
                    "--split-threshold");
            return new Options(required(values.get("--key"), "--key"), required(values.get("--secret"), "--secret"),
                    dir, Path.of(values.getOrDefault("--out", ".")).toAbsolutePath().normalize(),
                    Path.of(values.getOrDefault("--report", "download-report.json")).toAbsolutePath().normalize(),
                    concurrency, split, threshold, false);
        }

        private static String normalizeDir(String raw) {
            String dir = raw.replace('\\', '/');
            while (dir.startsWith("//")) {
                dir = dir.substring(1);
            }
            dir = dir.startsWith("/") ? dir : "/" + dir;
            while (dir.length() > 1 && dir.endsWith("/")) {
                dir = dir.substring(0, dir.length() - 1);
            }
            return dir;
        }

        private static String required(String value, String option) {
            if (value == null || value.isBlank()) {
                throw new IllegalArgumentException("缺少必填参数 " + option);
            }
            return value.trim();
        }

        private static int positiveInt(String value, int defaultValue, String option) {
            if (value == null || value.isBlank()) {
                return defaultValue;
            }
            try {
                int parsed = Integer.parseInt(value.trim());
                if (parsed <= 0) {
                    throw new IllegalArgumentException(option + " 必须为正整数: " + value);
                }
                return parsed;
            } catch (NumberFormatException e) {
                log.error("[BaiduPan-Options] 参数格式错误: {}={}", option, value, e);
                throw new IllegalArgumentException(option + " 格式错误: " + value, e);
            }
        }
    }
}
