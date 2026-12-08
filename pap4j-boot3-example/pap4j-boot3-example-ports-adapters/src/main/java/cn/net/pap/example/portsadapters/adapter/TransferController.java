package cn.net.pap.example.portsadapters.adapter;

import cn.net.pap.example.portsadapters.domain.InsufficientBalanceException;
import cn.net.pap.example.portsadapters.domain.Money;
import cn.net.pap.example.portsadapters.port.TransferCommand;
import cn.net.pap.example.portsadapters.port.TransferResult;
import cn.net.pap.example.portsadapters.port.TransferUseCase;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * 转账控制器（入站适配器）：把 HTTP 翻译成内核语言，只调用入站端口。
 */
@RestController
public class TransferController {

    /**
     * 日志对象。
     */
    private static final Logger LOG = LoggerFactory.getLogger(TransferController.class);

    /**
     * 入站端口。
     */
    private final TransferUseCase transferUseCase;

    /**
     * 构造控制器。
     *
     * @param transferUseCase 转账用例端口
     */
    public TransferController(TransferUseCase transferUseCase) {
        this.transferUseCase = transferUseCase;
    }

    /**
     * 发起转账。
     *
     * @param fromAccountId 转出账户标识
     * @param toAccountId   转入账户标识
     * @param amount        金额字面量，如 {@code 100.00}
     * @return 转账结果
     */
    @PostMapping("/accounts/send/{fromAccountId}/{toAccountId}/{amount}")
    public TransferResult sendMoney(@PathVariable String fromAccountId,
                                    @PathVariable String toAccountId,
                                    @PathVariable String amount) {
        LOG.info("转账请求: {} -> {}，金额 {}", fromAccountId, toAccountId, amount);
        return transferUseCase.transfer(new TransferCommand(
                fromAccountId, toAccountId, Money.of(amount)));
    }

    /**
     * 余额不足翻译成 409。
     *
     * @param ex 余额不足异常
     * @return 错误响应
     */
    @ExceptionHandler(InsufficientBalanceException.class)
    @ResponseStatus(HttpStatus.CONFLICT)
    public ApiError onInsufficientBalance(InsufficientBalanceException ex) {
        LOG.warn("转账被拒绝: {}", ex.getMessage());
        return new ApiError("INSUFFICIENT_BALANCE", ex.getMessage());
    }

    /**
     * 参数非法（金额非正、账户不存在、同账户互转）翻译成 400。
     *
     * @param ex 参数异常
     * @return 错误响应
     */
    @ExceptionHandler(IllegalArgumentException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public ApiError onIllegalArgument(IllegalArgumentException ex) {
        LOG.warn("请求非法: {}", ex.getMessage());
        return new ApiError("INVALID_REQUEST", ex.getMessage());
    }

    /**
     * 错误响应体。
     *
     * @param code    错误码
     * @param message 错误描述
     */
    public record ApiError(String code, String message) {
    }
}
