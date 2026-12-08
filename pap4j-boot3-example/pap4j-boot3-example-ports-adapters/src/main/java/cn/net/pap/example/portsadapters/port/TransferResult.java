package cn.net.pap.example.portsadapters.port;

import java.math.BigDecimal;

/**
 * 转账结果。
 *
 * @param fromAccountId 转出账户标识
 * @param fromBalance   转出方转账后余额
 * @param toAccountId   转入账户标识
 * @param toBalance     转入方转账后余额
 * @param amount        转账金额
 */
public record TransferResult(String fromAccountId, BigDecimal fromBalance,
                             String toAccountId, BigDecimal toBalance,
                             BigDecimal amount) {
}
