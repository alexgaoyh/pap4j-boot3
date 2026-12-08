package cn.net.pap.example.portsadapters.application;

import cn.net.pap.example.portsadapters.domain.Account;
import cn.net.pap.example.portsadapters.port.AccountPort;
import cn.net.pap.example.portsadapters.port.TransferCommand;
import cn.net.pap.example.portsadapters.port.TransferResult;
import cn.net.pap.example.portsadapters.port.TransferUseCase;
import org.springframework.stereotype.Service;

/**
 * 转账用例实现：只做编排（取账户 → 调实体规则 → 落库 → 返回），
 * 不做业务判断（在 {@code Account} 里），也不做技术实现（在适配器里）。
 */
@Service
public class TransferService implements TransferUseCase {

    /**
     * 出站端口：由构造器注入，运行期是内存实现。
     */
    private final AccountPort accountPort;

    /**
     * 构造用例。
     *
     * @param accountPort 账户端口
     */
    public TransferService(AccountPort accountPort) {
        this.accountPort = accountPort;
    }

    /**
     * 执行转账。
     *
     * <p>{@code synchronized} 仅为内存实现下的 Demo 级简化，生产应由数据库事务保证。</p>
     *
     * @param command 转账指令
     * @return 转账结果
     */
    @Override
    public synchronized TransferResult transfer(TransferCommand command) {
        String fromId = command.fromAccountId();
        String toId = command.toAccountId();
        if (fromId.equals(toId)) {
            throw new IllegalArgumentException("转出账户与转入账户不能相同: " + fromId);
        }

        Account from = accountPort.loadAccount(fromId)
                .orElseThrow(() -> new IllegalArgumentException("账户不存在: " + fromId));
        Account to = accountPort.loadAccount(toId)
                .orElseThrow(() -> new IllegalArgumentException("账户不存在: " + toId));

        from.debit(command.amount().amount());
        to.credit(command.amount().amount());

        accountPort.updateAccount(from);
        accountPort.updateAccount(to);

        return new TransferResult(from.getAccountId(), from.getBalance(),
                to.getAccountId(), to.getBalance(), command.amount().amount());
    }
}
