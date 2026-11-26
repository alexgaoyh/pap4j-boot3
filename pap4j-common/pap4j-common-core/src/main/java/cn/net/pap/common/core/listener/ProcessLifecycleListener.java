package cn.net.pap.common.core.listener;

import java.util.List;

/**
 * 外部命令生命周期回调。
 * <p>
 * 只解决一件事：{@code ProcessPoolUtil.runCommand(...)} 是同步的，进程存活期间调用方拿不到任何信息。
 * 有了本接口，就能在进程<b>刚启动</b>时拿到 pid，从而把它和自己的业务数据绑在一起
 * （落盘、建任务映射、告警等），JVM 万一崩溃也有据可查。
 * </p>
 *
 * <pre>{@code
 * ProcessPoolUtil.runCommand(cmd, 300, executor, new ProcessLifecycleListener() {
 *     @Override
 *     public void onStarted(Long pid, Long startMillis, List<String> command) {
 *         // 进程还活着，把 pid + startMillis 存到磁盘，用于下次启动时对账
 *     }
 * });
 * }</pre>
 *
 * <p><b>实现注意（两条红线）：</b></p>
 * <ol>
 *   <li><b>回调内必须自己 try-catch</b>。工具类不加保护，异常会冒到 {@code runCommand} 的 {@code catch (Exception)}
 *       分支，把一次正常的命令执行污染成 {@code finished=false} + {@code ERROR: xxx}。</li>
 *   <li><b>回调要快</b>。它跑在调用方线程上、且在 {@code waitFor} 之前，写库/发 MQ 这类操作请自行丢到异步线程。</li>
 * </ol>
 */
public interface ProcessLifecycleListener {

    /**
     * 子进程启动成功后调用一次。
     *
     * @param pid         子进程 PID，此处必有值
     * @param startMillis 子进程启动时刻（epoch millis），平台取不到时为 null
     * @param command     实际执行的命令（只读）
     */
    default void onStarted(Long pid, Long startMillis, List<String> command) {
    }

    /**
     * 进入终态时调用一次，包括超时被杀、线程中断、命令压根没启动成功。
     * （调用方自己抛异常时会被重复通知，工具不做保护，见类注释红线。）
     * <p>
     * 唯一需要调用方判断的是 {@code pid}：为 null 表示子进程从未启动成功（命令不存在、权限不足等），
     * 此时 {@code finished=false}、{@code exitCode=-1}。
     * </p>
     *
     * @param pid       子进程 PID，null 表示从未启动成功
     * @param finished  是否正常结束（与 timedOut 互斥）
     * @param exitCode  退出码，未正常结束时为 -1
     * @param timedOut  是否因超时被强杀
     */
    default void onFinished(Long pid, boolean finished, int exitCode, boolean timedOut) {
    }

}
