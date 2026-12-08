# pap4j-boot3-example-ports-adapters

六边形架构 / 端口与适配器（Ports & Adapters）最小示例：一个「账户转账」场景，11 个类、约 350 行。

## 结构

```
src/main/java/cn/net/pap/example/portsadapters/
├── Pap4jBoot3ExamplePortsAdaptersApplication.java
├── domain/                              内核：零框架依赖
│   ├── Account.java                     实体（余额不足不允许出账）
│   ├── Money.java                       值对象（创建即校验）
│   └── InsufficientBalanceException.java
├── port/                                契约层
│   ├── TransferUseCase.java             入站端口：系统能做什么
│   ├── TransferCommand.java             入参
│   ├── TransferResult.java              出参
│   └── AccountPort.java                 出站端口：需要外部提供什么
├── application/
│   └── TransferService.java             用例编排，只依赖端口
└── adapter/                             技术细节
    ├── TransferController.java          HTTP 入口（含错误码翻译）
    └── InMemoryAccountPersistenceAdapter.java  存储出口
```

依赖方向只有一种：`adapter → application → port → domain`。

## 一次转账的路径

`POST /accounts/send/A-1001/A-2002/100.00`

1. `TransferController` 收路径参数 → `Money.of` 校验金额 → 组装 `TransferCommand`
2. 调 `TransferUseCase`（接口，不是实现类）
3. `TransferService` 校验同账户 → 通过 `AccountPort` 取两个账户
4. `Account.debit()` 余额不足抛异常（**业务规则只在这里**）
5. `AccountPort.updateAccount()` 两笔落库（运行期是内存实现）
6. 异常由 Controller 的 `@ExceptionHandler` 翻译成 409 / 400

## 端口对照

| 端口 | 方向 | 谁实现 | 谁调用 |
|---|---|---|---|
| `TransferUseCase` | 入站 | `TransferService` | `TransferController`（未来还可以是 MQ/gRPC 入口） |
| `AccountPort` | 出站 | `InMemoryAccountPersistenceAdapter` | `TransferService` |

## 运行

```bash
mvn -pl pap4j-boot3-example/pap4j-boot3-example-ports-adapters -am spring-boot:run -Dfile.encoding=UTF-8
```

种子账户：`A-1001` 张三 1000.00，`A-2002` 李四 200.00。

```bash
curl -X POST http://localhost:8091/accounts/send/A-1001/A-2002/100.00        # 200，返回双方余额
curl -X POST http://localhost:8091/accounts/send/A-1001/A-2002/99999999.00   # 409 余额不足
```

## 三个实验

| 实验 | 做法 | 结论 |
|---|---|---|
| 换存储 | 新写一个 `implements AccountPort` 的类（MyBatis/JPA 都行），去掉内存版上的 `@Component` | `domain`/`port`/`application` 一行不改 |
| 加入口 | 新写 `adapter/TransferMessageListener`，注入 `TransferUseCase` | 规则自动生效，内核不动 |
| 破坏边界 | 在 `Account` 上加一个 `@Service` | 提醒：`domain` 从此依赖 Spring，架构失效 |

## 测试

```bash
./.agent/agent-test.sh -pl pap4j-boot3-example/pap4j-boot3-example-ports-adapters -am test
```

| 测试类 | 内容 | 耗时 |
|---|---|---|
| `AccountTest` | 纯领域规则，直接 `new` | ~0.02 s |
| `TransferControllerTest` | 完整 Spring 上下文端到端 | ~3.5 s |

## 说明

- 本模块**刻意做了减法**：入站端口、出站端口各只保留 1 个样本；`common` 构造型注解、查询用例、事件端口、边界校验测试都已删除。想看更完整的 buckpal 式写法，可参考 <https://github.com/thombergs/buckpal>。
- 失真的地方：`TransferService#transfer` 用 `synchronized` 模拟原子性（生产应用数据库事务 + 乐观锁）；内存适配器返回账户副本，需显式 `updateAccount` 落库。
