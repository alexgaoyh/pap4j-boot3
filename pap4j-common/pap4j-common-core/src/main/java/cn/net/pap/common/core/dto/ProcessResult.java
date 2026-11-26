package cn.net.pap.common.core.dto;

/**
 * 外部命令执行结果。
 * <p>
 * 由 {@code ProcessPoolUtil.runCommand(...)} 在命令结束（或被强杀）后构造， 因此 {@link #pid} 反映的是<b>已经结束</b>的进程。
 */
public class ProcessResult {

    /**
     * 是否正常结束。false 表示未启动、被超时强杀、被线程中断或执行异常。
     */
    public volatile boolean finished = false;

    /**
     * 退出码。未正常结束时固定为 -1。
     */
    public volatile Integer exitCode;

    /**
     * 合并后的标准输出与标准错误（超长会被截断）。
     */
    public volatile String output;

    /**
     * 子进程 PID。
     * <p>
     * 为 null 表示命令未成功启动（此时 {@link #finished} 恒为 false）。
     * PID 会被操作系统复用，判断“是否仍是当初那个进程”时必须同时比对 {@link #pidStartMillis}。
     */
    public volatile Long pid;

    /**
     * 子进程启动时刻（epoch millis），用于与 {@link #pid} 一起区分“同一 PID 的不同进程”。
     * <p>
     * 少数平台 / 权限受限场景下取不到，此时为 null，意味着无法确认进程身份。
     */
    public volatile Long pidStartMillis;

    /**
     * 是否因超时被强杀。
     * <p>
     * 与 {@link #finished} 互斥：{@code timedOut == true} 时 {@link #finished} 必为 false。
     * <p>
     * 命名理由：本字段表达的是“结束原因”（过去时状态），与 {@link #finished} 词性一致；
     * 若命名为 {@code timeout}（名词），容易被误读为“超时时长”。
     * 注意：本字段与 {@link #finished}、{@link #exitCode} 共同描述同一个“结束原因”，
     * 如果将来再出现并列原因（如 interrupted），说明该用枚举而非多个 boolean，请及时重构。
     */
    public volatile boolean timedOut = false;

    public ProcessResult() {
    }

    /**
     * 构造处理结果。
     *
     * @param finished 是否完成
     * @param exitCode 退出码
     * @param output   输出内容
     */
    public ProcessResult(boolean finished, Integer exitCode, String output) {
        this.finished = finished;
        this.exitCode = exitCode;
        this.output = output;
    }

    /**
     * 构造携带进程身份信息的处理结果。
     *
     * @param finished       是否完成
     * @param exitCode       退出码
     * @param output         输出内容
     * @param pid            子进程 PID，未启动成功时为 null
     * @param pidStartMillis 子进程启动时刻（epoch millis），取不到时为 null
     * @param timedOut       是否因超时被强杀
     */
    public ProcessResult(boolean finished, Integer exitCode, String output,
                         Long pid, Long pidStartMillis, boolean timedOut) {
        this.finished = finished;
        this.exitCode = exitCode;
        this.output = output;
        this.pid = pid;
        this.pidStartMillis = pidStartMillis;
        this.timedOut = timedOut;
    }

    public boolean isFinished() {
        return finished;
    }

    public Integer getExitCode() {
        return exitCode;
    }

    public String getOutput() {
        return output;
    }

    /**
     * 获取子进程 PID。
     *
     * @return 子进程 PID，命令未成功启动时为 null
     */
    public Long getPid() {
        return pid;
    }

    /**
     * 获取子进程启动时刻。
     *
     * @return 子进程启动时刻（epoch millis），平台或权限不允许时为 null
     */
    public Long getPidStartMillis() {
        return pidStartMillis;
    }

    /**
     * 获取是否因超时被强杀。
     *
     * @return true 表示因超时被强杀
     */
    public boolean getTimedOut() {
        return timedOut;
    }

}
