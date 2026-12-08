package cn.net.pap.example.portsadapters.domain;

import java.math.BigDecimal;
import java.util.Objects;

/**
 * 账户实体：余额不足不允许出账的规则写在 {@link #debit} 里，任何入口都无法绕过。
 *
 * <p>没有任何框架注解，也不知道数据存在内存还是数据库。</p>
 */
public class Account {

    /**
     * 账户标识。
     */
    private final String accountId;

    /**
     * 户名。
     */
    private final String owner;

    /**
     * 余额，恒 >= 0。
     */
    private BigDecimal balance;

    /**
     * 构造账户。
     *
     * @param accountId 账户标识
     * @param owner     户名
     * @param balance   初始余额
     */
    public Account(String accountId, String owner, BigDecimal balance) {
        if (accountId == null || accountId.isBlank()) {
            throw new IllegalArgumentException("账户标识不能为空");
        }
        if (owner == null || owner.isBlank()) {
            throw new IllegalArgumentException("户名不能为空");
        }
        Objects.requireNonNull(balance, "余额不能为 null");
        if (balance.signum() < 0) {
            throw new IllegalArgumentException("初始余额不能为负数");
        }
        this.accountId = accountId;
        this.owner = owner;
        this.balance = balance;
    }

    /**
     * 出账。
     *
     * @param amount 出账金额
     * @throws InsufficientBalanceException 余额不足时抛出
     */
    public void debit(BigDecimal amount) {
        if (balance.compareTo(amount) < 0) {
            throw new InsufficientBalanceException(accountId, balance, amount);
        }
        this.balance = this.balance.subtract(amount);
    }

    /**
     * 入账。
     *
     * @param amount 入账金额
     */
    public void credit(BigDecimal amount) {
        this.balance = this.balance.add(amount);
    }

    /**
     * 获取账户标识。
     *
     * @return 账户标识
     */
    public String getAccountId() {
        return accountId;
    }

    /**
     * 获取户名。
     *
     * @return 户名
     */
    public String getOwner() {
        return owner;
    }

    /**
     * 获取余额。
     *
     * @return 余额
     */
    public BigDecimal getBalance() {
        return balance;
    }
}
