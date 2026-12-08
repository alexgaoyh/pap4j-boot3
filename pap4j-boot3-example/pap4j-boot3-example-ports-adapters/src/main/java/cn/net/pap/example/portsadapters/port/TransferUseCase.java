package cn.net.pap.example.portsadapters.port;

/**
 * 转账用例（入站端口）：系统能提供什么能力，由内核定义，外部适配器只能调用。
 */
public interface TransferUseCase {

    /**
     * 执行转账。
     *
     * @param command 转账指令
     * @return 转账结果
     * @throws cn.net.pap.example.portsadapters.domain.InsufficientBalanceException 余额不足时抛出
     * @throws IllegalArgumentException 参数非法、账户不存在、同账户互转时抛出
     */
    TransferResult transfer(TransferCommand command);
}
