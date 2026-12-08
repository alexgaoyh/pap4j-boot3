package cn.net.pap.example.portsadapters.port;

import cn.net.pap.example.portsadapters.domain.Account;

import java.util.Optional;

/**
 * 账户端口（出站端口）：由内核定义、被外部实现，这是依赖倒置的落点。
 */
public interface AccountPort {

    /**
     * 加载账户。
     *
     * @param accountId 账户标识
     * @return 账户，不存在时为空
     */
    Optional<Account> loadAccount(String accountId);

    /**
     * 保存账户最新状态。
     *
     * @param account 账户
     */
    void updateAccount(Account account);
}
