package cn.net.pap.example.portsadapters.adapter;

import cn.net.pap.example.portsadapters.domain.Account;
import cn.net.pap.example.portsadapters.port.AccountPort;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 内存版账户适配器（出站适配器）：实现内核定义的 {@link AccountPort}。
 *
 * <p>换成 MySQL 只需再写一个实现类，内核一行不用改。</p>
 */
@Component
public class InMemoryAccountPersistenceAdapter implements AccountPort {

    /**
     * 账户存储。
     */
    private final Map<String, Account> storage = new ConcurrentHashMap<>();

    /**
     * 初始化演示账户。
     */
    public InMemoryAccountPersistenceAdapter() {
        updateAccount(new Account("A-1001", "张三", new BigDecimal("1000.00")));
        updateAccount(new Account("A-2002", "李四", new BigDecimal("200.00")));
    }

    /**
     * 加载账户。
     *
     * @param accountId 账户标识
     * @return 账户副本，不存在时为空
     */
    @Override
    public Optional<Account> loadAccount(String accountId) {
        return Optional.ofNullable(storage.get(accountId))
                .map(it -> new Account(it.getAccountId(), it.getOwner(), it.getBalance()));
    }

    /**
     * 保存账户。
     *
     * @param account 账户
     */
    @Override
    public void updateAccount(Account account) {
        storage.put(account.getAccountId(),
                new Account(account.getAccountId(), account.getOwner(), account.getBalance()));
    }
}
