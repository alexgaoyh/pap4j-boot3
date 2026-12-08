package cn.net.pap.example.portsadapters.domain;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * 领域规则测试：无 Spring、无数据库，直接 new。
 */
class AccountTest {

    /**
     * 余额充足可扣款。
     */
    @Test
    void debitShouldSucceed() {
        Account account = new Account("A-1", "张三", new BigDecimal("100.00"));

        account.debit(new BigDecimal("40.00"));

        assertEquals(0, account.getBalance().compareTo(new BigDecimal("60.00")));
    }

    /**
     * 余额不足被实体拦下，余额不变。
     */
    @Test
    void debitShouldFailWhenBalanceIsNotEnough() {
        Account account = new Account("A-1", "张三", new BigDecimal("100.00"));

        assertThrows(InsufficientBalanceException.class, () -> account.debit(new BigDecimal("100.01")));
        assertEquals(0, account.getBalance().compareTo(new BigDecimal("100.00")));
    }

    /**
     * 金额必须为正。
     */
    @Test
    void moneyMustBePositive() {
        assertThrows(IllegalArgumentException.class, () -> Money.of("0"));
        assertThrows(IllegalArgumentException.class, () -> Money.of("-1"));
    }
}
