package cn.net.pap.example.portsadapters.domain;

import java.math.BigDecimal;

/**
 * 余额不足异常：业务语言，不认识 HTTP。
 */
public class InsufficientBalanceException extends RuntimeException {

    /**
     * 序列化版本号。
     */
    private static final long serialVersionUID = 1L;

    /**
     * 构造异常。
     *
     * @param accountId 账户标识
     * @param balance   当前余额
     * @param amount    本次出账金额
     */
    public InsufficientBalanceException(String accountId, BigDecimal balance, BigDecimal amount) {
        super("账户[" + accountId + "]余额不足，当前 " + balance.toPlainString()
                + "，需要 " + amount.toPlainString());
    }
}
