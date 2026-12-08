package cn.net.pap.example.portsadapters.port;

import cn.net.pap.example.portsadapters.domain.Money;

/**
 * 转账指令（入站端口的数据载体）。
 *
 * @param fromAccountId 转出账户标识
 * @param toAccountId   转入账户标识
 * @param amount        转账金额
 */
public record TransferCommand(String fromAccountId, String toAccountId, Money amount) {
}
