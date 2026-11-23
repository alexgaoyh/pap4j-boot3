package cn.net.pap.example.baidupan;

import cn.net.pap.example.baidupan.BaiduPanClient.RemoteFile;

import org.apache.hc.client5.http.classic.HttpClient;
import org.apache.hc.client5.http.classic.methods.HttpGet;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.CloseableHttpResponse;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.core5.util.Timeout;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 百度网盘开放平台命令行下载器。
 *
 * <p>一条命令：设备码登录 → 递归列目录 → 断点续传下载（.part）→ 进度 → 监控报告。</p>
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

    private static final String USER_AGENT = "pan.baidu.com";
    private static final int BUFFER_SIZE = 256 * 1024;
    private static final int MAX_ATTEMPTS = 3;
    private static final long RETRY_SLEEP_MILLIS = 1_000L;
    private static final long MILLIS_PER_NANO = 1_000_000L;
    private static final OpenOption[] APPEND_OPTIONS = {
            StandardOpenOption.WRITE, StandardOpenOption.CREATE, StandardOpenOption.APPEND};
    private static final OpenOption[] REWRITE_OPTIONS = {
            StandardOpenOption.WRITE, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING};

    private BaiduPanDownloader() {
    }

    /**
     * 命令行入口。
     *
     * @param args --key --secret --dir [--out] [--report] [--help]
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
        try (CloseableHttpClient http = newHttpClient()) {
            BaiduPanClient client = new BaiduPanClient(http, options.key(), options.secret(), monitor);
            monitor.notice("远端 " + options.dir() + " -> 本地 " + options.out());
            client.login();
            List<RemoteFile> files = client.listTree(options.dir());
            if (files.isEmpty()) {
                monitor.notice("远端目录下没有文件");
                return;
            }
            long totalBytes = files.stream().mapToLong(RemoteFile::size).sum();
            monitor.notice("待下载: " + files.size() + " 个文件, 共 " + DownloadMonitor.bytes(totalBytes));
            monitor.start(files.size(), totalBytes);
            Runtime.getRuntime().addShutdownHook(new Thread(monitor::writeReport, "baidupan-report-flush"));
            failed = downloadAll(http, monitor, client, options, files);
            monitor.writeReport();
            monitor.summary();
        } catch (IOException | BaiduPanClient.ApiException e) {
            log.error("[BaiduPan-Main] 执行失败", e);
            monitor.notice("执行失败: " + e.getMessage());
        } finally {
            monitor.close();
        }
        if (failed > 0) {
            System.exit(1);
        }
    }

    static int downloadAll(HttpClient http, DownloadMonitor monitor, BaiduPanClient client, Options options,
                           List<RemoteFile> files) {
        int failed = 0;
        for (RemoteFile file : files) {
            monitor.fileStarted(file.path(), file.size());
            long startNanos = System.nanoTime();
            try {
                Result result = download(http, monitor, file,
                        localPath(options.out(), options.dir(), file.path()), client::dlink);
                monitor.fileFinished(file.path(), result.bytes(),
                        result.skipped() ? DownloadMonitor.Status.SKIPPED : DownloadMonitor.Status.DONE,
                        (System.nanoTime() - startNanos) / MILLIS_PER_NANO, null);
            } catch (IOException | RuntimeException e) {
                failed++;
                log.error("[BaiduPan-Main] 下载失败: {}", file.path(), e);
                monitor.fileFinished(file.path(), 0L, DownloadMonitor.Status.FAILED,
                        (System.nanoTime() - startNanos) / MILLIS_PER_NANO, e.getMessage());
            }
            monitor.writeReport();
        }
        return failed;
    }

    static Result download(HttpClient http, DownloadMonitor monitor, RemoteFile file, Path target, Dlink dlink)
            throws IOException {
        Path part = target.resolveSibling(target.getFileName() + ".part");
        if (Files.isRegularFile(target) && file.size() > 0L && Files.size(target) == file.size()) {
            return new Result(file.size(), true);
        }
        if (target.getParent() != null) {
            Files.createDirectories(target.getParent());
        }
        long offset = resumeOffset(part, file.size());
        for (int attempt = 1; ; attempt++) {
            try {
                transfer(http, monitor, file, part, offset, dlink.get(file.fsId()));
                long size = Files.size(part);
                if (file.size() > 0L && size != file.size()) {
                    throw new IOException("下载不完整: " + size + " / " + file.size());
                }
                Files.move(part, target, StandardCopyOption.REPLACE_EXISTING);
                return new Result(size, false);
            } catch (IOException | RuntimeException e) {
                if (attempt >= MAX_ATTEMPTS) {
                    throw e instanceof IOException io ? io : new IOException(e.getMessage(), e);
                }
                monitor.countRetry();
                log.error("[BaiduPan-Download] 第 {}/{} 次失败, 将重试: {}", attempt, MAX_ATTEMPTS, file.path(), e);
                sleep();
                offset = resumeOffset(part, file.size());
            }
        }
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
        return HttpClients.custom()
                .setDefaultRequestConfig(RequestConfig.custom()
                        .setConnectTimeout(Timeout.ofSeconds(30))
                        .setResponseTimeout(Timeout.ofSeconds(120))
                        .build())
                .build();
    }

    private static void transfer(HttpClient http, DownloadMonitor monitor, RemoteFile file, Path part, long offset,
                                 String dlink) throws IOException {
        HttpGet get = new HttpGet(dlink);
        get.setHeader("User-Agent", USER_AGENT);
        if (offset > 0L) {
            get.setHeader("Range", "bytes=" + offset + "-");
        }
        try (CloseableHttpResponse response = (CloseableHttpResponse) http.execute(get)) {
            int status = response.getCode();
            if (status == 416 && offset > 0L && offset >= file.size()) {
                return;
            }
            if (status != 200 && status != 206) {
                String body = response.getEntity() == null ? ""
                        : new String(response.getEntity().getContent().readNBytes(2048), StandardCharsets.UTF_8);
                throw new IOException("HTTP " + status + ": " + body);
            }
            try (InputStream in = response.getEntity().getContent();
                 OutputStream out = new BufferedOutputStream(
                         Files.newOutputStream(part, status == 206 && offset > 0L ? APPEND_OPTIONS : REWRITE_OPTIONS),
                         BUFFER_SIZE)) {
                byte[] buffer = new byte[BUFFER_SIZE];
                int read;
                while ((read = in.read(buffer)) >= 0) {
                    out.write(buffer, 0, read);
                    monitor.addBytes(read);
                }
            }
        }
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

    private static void sleep() {
        try {
            Thread.sleep(RETRY_SLEEP_MILLIS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.error("[BaiduPan-Download] 重试等待被中断", e);
        }
    }

    @FunctionalInterface
    interface Dlink {

        String get(long fsId) throws IOException;
    }

    record Result(long bytes, boolean skipped) {
    }

    record Options(String key, String secret, String dir, Path out, Path report, boolean help) {

        private static final String USAGE = """
                百度网盘开放平台命令行下载器（断点续传 + 进度 + 监控）

                用法:
                  java -jar pap4j-boot3-example-baidupan.jar --key <API_KEY> --secret <SECRET_KEY> --dir </apps/xxx> [选项]

                参数:
                  --key <API_KEY>       应用 API Key
                  --secret <SECRET_KEY> 应用 Secret Key
                  --dir </apps/xxx>     远端目录（开放平台仅允许 /apps/<应用目录名>）
                  --out <本地目录>       下载目录，默认当前目录
                  --report <文件>        监控报告，默认 ./download-report.json
                  -h, --help            显示帮助

                断点续传: 下载中的文件为 <文件名>.part，中断后重跑同一条命令即可续传。
                退出码:   0 成功(含跳过) / 1 有失败 / 2 参数错误
                """;

        static Options parse(String[] args) {
            Map<String, String> values = new HashMap<>(8);
            for (int i = 0; i < args.length; i++) {
                String arg = args[i];
                if ("-h".equals(arg) || "--help".equals(arg)) {
                    return new Options("", "", "", Path.of("."), Path.of("download-report.json"), true);
                }
                int eq = arg.indexOf('=');
                String name = eq > 0 ? arg.substring(0, eq) : arg;
                if (!name.startsWith("--")) {
                    throw new IllegalArgumentException("无法识别的参数: " + arg);
                }
                values.put(name, eq > 0 ? arg.substring(eq + 1) : (i + 1 < args.length ? args[++i] : ""));
            }
            String dir = required(values.get("--dir"), "--dir").replace('\\', '/');
            while (dir.startsWith("//")) {
                dir = dir.substring(1);
            }
            dir = dir.startsWith("/") ? dir : "/" + dir;
            while (dir.length() > 1 && dir.endsWith("/")) {
                dir = dir.substring(0, dir.length() - 1);
            }
            return new Options(required(values.get("--key"), "--key"), required(values.get("--secret"), "--secret"),
                    dir, Path.of(values.getOrDefault("--out", ".")).toAbsolutePath().normalize(),
                    Path.of(values.getOrDefault("--report", "download-report.json")).toAbsolutePath().normalize(), false);
        }

        private static String required(String value, String option) {
            if (value == null || value.isBlank()) {
                throw new IllegalArgumentException("缺少必填参数 " + option);
            }
            return value.trim();
        }
    }
}
