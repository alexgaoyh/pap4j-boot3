package cn.net.pap.common.exe;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import sun.misc.Unsafe;

import java.lang.reflect.Field;

/**
 * 可执行程序主入口.
 * <p>
 * 打包为 exe 后供外部通过 ProcessBuilder 调用.
 * 执行成功退出码为 0，发生异常退出码为 1.
 */
public class ExeApplication {

    private static final Logger log = LoggerFactory.getLogger(ExeApplication.class);

    /**
     * 主函数入口.
     *
     * @param args 命令行参数
     */
    public static void main(String[] args) {
        int exitCode = run(args);
        System.exit(exitCode);
    }

    /**
     * 执行业务逻辑.
     *
     * @param args 命令行参数
     * @return 退出码：0 为成功，非 0 为异常
     */
    public static int run(String[] args) {
        try {
            log.info("[Exe-Main] Application started with {} args.", args != null ? args.length : 0);
            // 待补充的具体业务逻辑

            // 问题：子进程存活且既不输出也不退出，管道写端未关且无数据，导致父进程 read 永久阻塞等不到 EOF。  Thread.sleep(Long.MAX_VALUE);
            // 问题：子进程输出过量撑满内核管道缓冲区（或串行读取 stdout/stderr），反向堵死子进程引发父子互锁。  boolean flag = true; while (flag) { log.info("{}", "A".repeat(4096)); }

            return 0;
        } catch (Exception e) {
            log.error("[Exe-Main] Application encountered exception: ", e);
            return 1;
        }
    }

    /**
     * 触发 JVM 原生级硬崩溃，用于本模块遗留问题的手工排查，当前不在主流程中调用.
     * <p>
     * <b>背景（要解决的问题）</b>
     * <p>
     * 本模块的 exe 是供外部父进程通过 {@link ProcessBuilder} 拉起的子进程。父进程通常要读子进程的
     * stdout/stderr 并把管道读到 EOF，才能确认“子进程结束了”。一旦子进程死得不够正常，父进程就可能
     * 永远读不到 EOF，卡死在 read 上：
     * <ul>
     *   <li>子进程存活且既不输出也不退出 → 管道写端未关且无数据，父进程 read 永久阻塞；</li>
     *   <li>子进程输出过量撑满内核管道缓冲区（或父进程串行读 stdout/stderr）→ 反向堵死子进程，父子互锁；</li>
     *   <li>子进程是 JVM 级硬崩溃（native crash）→ 不走 Java 异常机制，不执行 finally，不返回正常退出码，
     *       只留下 {@code hs_err_pid<pid>.log} 和一个被信号杀掉的非 0 退出码（Windows 常见 0xC0000005，
     *       Linux 常见 134/139）。</li>
     * </ul>
     * 前两种可以用 {@code Thread.sleep(Long.MAX_VALUE)}、灌日志等方式模拟，但第三种<b>无法</b>用
     * try-catch、{@code System.exit}、抛 {@link Error} 或 {@code Runtime.halt} 造出来——它们都还是“正常的 JVM
     * 退出路径”，父进程照样能拿到退出码和干净的 EOF，测不出“崩溃”与“正常结束”的差别。
     * <p>
     * <b>实现方式</b>
     * <p>
     * 通过反射拿到 {@code sun.misc.Unsafe#theUnsafe} 实例，再调用 {@code Unsafe#putAddress(long, long)}
     * 向非法地址 {@code 0} 写入数据，让 JVM 在 native 层触发 SIGSEGV/访问违例。这是真实的内存访问违规，
     * 因此 HotSpot 会走它自己的致命错误处理路径：输出 “A fatal error has been detected by the Java Runtime
     * Environment” 横幅、生成 {@code hs_err_pid<pid>.log}、在 Linux 上可能还产生 core dump，最后进程被直接终止。
     * <p>
     * <b>预期现象（可据此写断言/人工核对）</b>
     * <ul>
     *   <li>stdout/stderr 出现 fatal error 横幅与栈信息，随后管道 EOF；</li>
     *   <li>进程退出码非 0，且不是本类约定返回的 1；</li>
     *   <li>当前工作目录下新增 {@code hs_err_pid<pid>.log}（可用 {@code -XX:ErrorFile} 指定位置）。</li>
     * </ul>
     * 由此可以验证父进程侧是否真的能识别“子进程已经崩了”：靠非 0 退出码判定、靠 EOF 结束读取、
     * 靠 {@code hs_err_pid} 日志做现场取证，而不是一直阻塞等待，也不会把崩溃误判成业务失败。
     * <p>
     * <b>使用说明</b>
     * <p>
     * 仅供手工验证使用：未提供命令行开关，主流程和单元测试都不调用它，避免 CI 环境意外产生
     * {@code hs_err_pid} 日志、core dump 或导致构建进程被信号杀死。需要复现时，临时在
     * {@link #run(String[])} 中调用一次即可（或本地写个临时 main），验证完立刻去掉。
     * <p>
     * <b>风险提示</b>
     * <ul>
     *   <li>这是不可捕获、不可恢复的崩溃，调用后当前 JVM 必死，不能放在 try-catch 里“兜住”；</li>
     *   <li>依赖 JDK 内部类 {@code sun.misc.Unsafe}，高版本 JDK 收紧模块访问后反射可能失败
     *       （需 {@code --add-opens java.base/jdk.internal.misc=ALL-UNNAMED} 之类参数），失败时抛
     *       {@link ReflectiveOperationException}，此时不会发生崩溃，调用方需自行判断。</li>
     * </ul>
     *
     * @throws ReflectiveOperationException 反射获取 {@code theUnsafe} 字段或其实例失败时抛出（此时不会真正崩溃）
     */
    @SuppressWarnings("unused")
    private static void triggerNativeCrash() throws ReflectiveOperationException {
        log.warn("[Exe-Main] Triggering native JVM crash via Unsafe...");
        Field field = Unsafe.class.getDeclaredField("theUnsafe");
        field.setAccessible(true);
        Unsafe unsafe = (Unsafe) field.get(null);
        unsafe.putAddress(0L, 0L);
    }

}
