package cn.net.pap.common.core.util;

import cn.net.pap.common.core.dto.ProcessResult;
import cn.net.pap.common.core.listener.ProcessLifecycleListener;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.Charset;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 建议优先使用  org.apache.commons commons-exec
 * 静态外部进程工具类
 * 注意：ExecutorService 由外部传入，调用方负责 shutdown
 */
public class ProcessPoolUtil {

    private static final Logger log = LoggerFactory.getLogger(ProcessPoolUtil.class);

    // 防止 OOM，限制最大读取日志大小（例如：最大 5MB）
    public static final int MAX_OUTPUT_LENGTH = 5 * 1024 * 1024;

    /**
     * 执行通用的外部系统命令 (List 形式)
     * 例如: Arrays.asList("magick", "input.jpg", "-resize", "100x100", "output.jpg")
     *
     * @param command    命令列表（第一个元素是可执行程序，后面是参数）
     * @param timeoutSec 超时时间(秒)
     * @param executor   外部传入的线程池，用于异步读取流
     * @return 进程执行结果
     */
    public static ProcessResult runCommand(List<String> command, long timeoutSec, ExecutorService executor) {
        return runCommand(command, timeoutSec, executor, null);
    }

    /**
     * 带生命周期回调的执行。
     * <p>
     * 与上面的区别只有一点：进程<b>刚启动</b>时会把 pid 交给调用方。这是进程存活期间唯一能拿到 pid 的时机，
     * 调用方可以借此把它写进磁盘/业务表，JVM 崩溃后依然能对账。
     * </p>
     *
     * @param command    命令列表
     * @param timeoutSec 超时时间(秒)，<=0 表示不限时
     * @param executor   外部传入的线程池，用于异步读取流
     * @param listener   生命周期回调，null 表示不需要回调
     * @return 进程执行结果
     */
    public static ProcessResult runCommand(List<String> command, long timeoutSec, ExecutorService executor,
                                           ProcessLifecycleListener listener) {
        if (executor == null) {
            throw new IllegalArgumentException("ExecutorService 不能为空，必须由外部传入！");
        }
        if (command == null || command.isEmpty()) {
            throw new IllegalArgumentException("执行命令不能为空！");
        }
        return run(command, timeoutSec, executor, listener);
    }

    private static ProcessResult run(List<String> command, long timeoutSec, ExecutorService executor, ProcessLifecycleListener listener) {
        Process process = null;
        Long pid = null;
        Long pidStartMillis = null;
        // 使用线程安全的 StringBuffer 替代 StringBuilder
        StringBuffer out = new StringBuffer();
        AtomicBoolean isOomRisk = new AtomicBoolean(false);
        // 将 streamReaderFuture 提升到外层定义，是为了在 finally 块中能够统一、安全地对其进行 cancel(true)。
        // 这样无论是正常执行结束、进程超时(timeout)、主线程被中断(InterruptedException)，还是发生其他异常，
        // 都能保证异步读取日志的线程被正确通知退出并释放，防止线程池中的 Worker 线程泄露。
        Future<?> streamReaderFuture = null;

        try {
            // ==================== 避坑说明：操作系统进程管道与死锁防护 ====================
            // 1. 为什么必须主动抽流或使用 DISCARD：
            //    子进程的 stdout/stderr 受操作系统管道缓冲区大小限制（Windows 约 4KB，Linux 约 64KB）。
            //    若子进程输出超出缓冲区而父进程未消费，子进程写管道将阻塞挂起；此时若调用 waitFor() 会导致永久死锁。
            // 2. 方案选择：
            //    - 场景 A（需要日志/输出，如当前工具类）：使用 .redirectErrorStream(true) 合并流，
            //      并由下方外部线程池 executor 异步实时读取消费（如下实现）。
            //    - 场景 B（纯执行文件输出/无需日志）：可直接配置 .redirectOutput(ProcessBuilder.Redirect.DISCARD)
            //      和 .redirectError(ProcessBuilder.Redirect.DISCARD)，从内核层丢弃输出，无需消耗线程读流即可杜绝死锁。
            // ==============================================================================
            process = new ProcessBuilder(command).redirectErrorStream(true).start();
            final Process finalProcess = process;

            pid = process.pid();
            try {
                pidStartMillis = process.info().startInstant().map(java.time.Instant::toEpochMilli).orElse(null);
            } catch (Exception e) {
                log.warn("[ProcessPoolUtil] 获取进程启动时间失败, pid: {}", pid, e);
            }

            // 进程已启动：这是唯一能在「进程还活着」时拿到 pid 的时机，交给调用方自行处理
            if (listener != null) {
                listener.onStarted(pid, pidStartMillis, command);
            }

            // 处理跨平台运行时的流编码问题
            boolean isWindows = System.getProperty("os.name").toLowerCase().contains("win");
            String charsetName = isWindows ? System.getProperty("sun.jnu.encoding", "GBK") : "UTF-8";
            Charset charset = Charset.forName(charsetName);

            // 1. 将读取任务提交给外部传入的线程池，并获取 Future 句柄
            streamReaderFuture = executor.submit(() -> {
                try (BufferedReader reader = new BufferedReader(new InputStreamReader(finalProcess.getInputStream(), charset))) {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        if (out.length() < MAX_OUTPUT_LENGTH) {
                            out.append(line).append('\n');
                        } else if (!isOomRisk.get()) {
                            out.append("\n[WARNING] Output truncated due to exceeding max length.\n");
                            isOomRisk.set(true);
                        }

                        // 响应 Future.cancel(true) 发出的中断信号
                        if (Thread.currentThread().isInterrupted()) {
                            break;
                        }
                    }
                } catch (Exception e) {
                    // 当底层流被关闭时正常抛出异常，不再作为 Error 打印，防止日志噪音
                    log.error("[ProcessPoolUtil] 读取流结束或被主动关闭", e);
                }
            });

            boolean isFinished;
            if (timeoutSec > 0) {
                isFinished = process.waitFor(timeoutSec, TimeUnit.SECONDS);
                if (!isFinished) {
                    log.warn("[ProcessPoolUtil] 进程执行超时，准备强杀: {}", command);
                    if (listener != null) {
                        listener.onFinished(pid, false, -1, true);
                    }
                    return new ProcessResult(false, -1, out + "\nTIMEOUT_OR_KILLED", pid, pidStartMillis, true);
                }
            } else {
                // 这个方法会响应中断并抛出 InterruptedException
                process.waitFor();
                isFinished = true;
            }

            // 3. 进程正常结束，等待读取线程稍微收尾，最多等 1 秒
            try {
                streamReaderFuture.get(1, TimeUnit.SECONDS);
            } catch (TimeoutException e) {
                // 如果 1 秒还没读完（极少发生），强行取消任务，防止阻塞主线程
                log.error("[ProcessPoolUtil] 等待读取线程收尾超时，强制取消读取任务", e);
                streamReaderFuture.cancel(true);
            } catch (Exception ignored) {
                // 忽略 ExecutionException 和 InterruptedException
            }

            if (listener != null) {
                listener.onFinished(pid, isFinished, process.exitValue(), false);
            }
            return new ProcessResult(isFinished, process.exitValue(), out.toString(), pid, pidStartMillis, false);

        } catch (InterruptedException e) {
            log.error("[ProcessPoolUtil] 收到主线程中断信号，正在强杀子进程...", e);
            // 重新设置中断状态，好让上层调用者（如线程池）知道线程已被中断
            Thread.currentThread().interrupt();
            if (listener != null) {
                listener.onFinished(pid, false, -1, false);
            }
            return new ProcessResult(false, -1, out + "\nEXECUTION_INTERRUPTED", pid, pidStartMillis, false);

        } catch (Exception e) {
            log.error("[ProcessPoolUtil] 执行外部命令失败: {}", command, e);
            if (listener != null) {
                listener.onFinished(pid, false, -1, false);
            }
            return new ProcessResult(false, -1, out + "\nERROR: " + e.getMessage(), pid, pidStartMillis, false);
        } finally {
            if (process != null) {

                if (process.isAlive()) {
                    // 递归获取所有子进程并强杀。 如果传入的命令是一个脚本（例如 sh script.sh 或 cmd /c script.bat），
                    // 脚本内部可能又启动了其他耗时的子进程（如 ffmpeg, magick 等）。 当超时发生时，普通的 process.destroyForcibly() 只会杀死外层的 shell 进程，
                    // 导致内部真正耗时的子进程变成孤儿进程(Orphan Process)在后台继续消耗 CPU 和内存。
                    process.descendants().forEach(ProcessHandle::destroyForcibly);

                    // 最后强杀直接启动的父进程本身
                    process.destroyForcibly();
                    try {
                        // 等待底层的进程真正被 OS 回收，防止僵尸进程残留
                        process.waitFor(1, TimeUnit.SECONDS);
                    } catch (InterruptedException ignored) {
                    }
                }

                // 后关闭流，触发底层 SIGPIPE，防止进程死前挣扎向缓冲区继续写入导致挂起
                closeQuietly(process.getInputStream());
                closeQuietly(process.getOutputStream());
                closeQuietly(process.getErrorStream());

            }
            if (streamReaderFuture != null && !streamReaderFuture.isDone()) {
                streamReaderFuture.cancel(true);
            }
        }
    }

    private static void closeQuietly(java.io.Closeable closeable) {
        if (closeable != null) {
            try {
                closeable.close();
            } catch (Exception ignored) {
            }
        }
    }

}
