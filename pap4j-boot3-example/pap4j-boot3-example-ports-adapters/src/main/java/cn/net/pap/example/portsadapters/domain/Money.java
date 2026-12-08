package cn.net.pap.example.portsadapters.domain;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Objects;

/**
 * 金额值对象：创建即校验，非法金额无法被构造出来。
 *
 * @param amount 金额，必须大于 0，保留 2 位小数
 */
public record Money(BigDecimal amount) {

    /**
     * 金额小数位。
     */
    private static final int SCALE = 2;

    /**
     * 校验金额。
     *
     * @param amount 金额
     */
    public Money {
        Objects.requireNonNull(amount, "金额不能为 null");
        amount = amount.setScale(SCALE, RoundingMode.HALF_UP);
        if (amount.signum() <= 0) {
            throw new IllegalArgumentException("转账金额必须大于 0: " + amount.toPlainString());
        }
    }

    /**
     * 由字符串创建金额，避免浮点精度问题。
     *
     * @param amount 金额字面量，如 {@code "100.00"}
     * @return 金额
     */
    public static Money of(String amount) {
        return new Money(new BigDecimal(amount));
    }
}
