package cn.net.pap.common.core.util;

import cn.net.pap.common.core.dto.ProcessResult;
import cn.net.pap.common.core.listener.ProcessLifecycleListener;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class ProcessPoolUtilTest {

    private static ExecutorService executor;

    @BeforeAll
    static void init() {
        executor = Executors.newFixedThreadPool(2);
    }

    @AfterAll
    static void cleanup() {
        if (executor != null) {
            executor.shutdownNow();
        }
    }

    @Test
    public void testRunEchoCommand() {
        boolean isWindows = System.getProperty("os.name").toLowerCase().contains("win");
        List<String> command = isWindows ? List.of("cmd.exe", "/c", "echo Hello Core Process")
                : List.of("sh", "-c", "echo Hello Core Process");

        ProcessResult result = ProcessPoolUtil.runCommand(command, 5, executor);
        assertTrue(result.isFinished(), "命令应执行完成");
        assertEquals(0, result.getExitCode(), "退出码应为 0");
        assertTrue(result.getOutput().contains("Hello Core Process"), "应输出对应回显内容");
    }

    @Test
    public void testLifecycleListener() {
        boolean isWindows = System.getProperty("os.name").toLowerCase().contains("win");
        List<String> command = isWindows ? List.of("cmd.exe", "/c", "echo Hello Listener")
                : List.of("sh", "-c", "echo Hello Listener");

        // 记录回调顺序与入参，回调拿到的 pid 必须与返回结果一致
        List<String> events = new ArrayList<>();
        ProcessResult result = ProcessPoolUtil.runCommand(command, 5, executor, new ProcessLifecycleListener() {
            @Override
            public void onStarted(Long pid, Long startMillis, List<String> cmd) {
                events.add("started:" + pid);
            }

            @Override
            public void onFinished(Long pid, boolean finished, int exitCode, boolean timedOut) {
                events.add("finished:" + pid + ":" + exitCode + ":" + timedOut);
            }
        });

        assertTrue(result.isFinished(), "命令应执行完成");
        assertEquals(List.of("started:" + result.getPid(), "finished:" + result.getPid() + ":0:false"), events,
                "回调应按 started -> finished 顺序触发，且 pid 与退出码正确");
    }
}
