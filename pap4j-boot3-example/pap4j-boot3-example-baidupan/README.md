# pap4j-boot3-example-baidupan

百度网盘开放平台（<https://pan.baidu.com/union>）**命令行极速下载器**：一条命令完成 登录 → 流式边列边下 → 批量直链 → 多文件并发 + 大文件分片并行续传 → 实时速率与监控报告。只做 **下载 + 监控**。

## 依赖与体量

- 4 个核心类（`BaiduPanDownloader` / `SegmentedDownloader` / `BaiduPanClient` / `DownloadMonitor`）。
- HTTP：`httpclient5`；JSON：`jackson-databind`；日志：`slf4j`。**三者版本全部由 `spring-boot-starter-parent` 的 BOM 管理，pom 里不写版本**。
- shade 后单个可执行 jar（含依赖）。

## 1. 前置条件

1. 在 <https://pan.baidu.com/union> 创建应用，拿到 **AppKey(API Key)** 与 **SecretKey**。
2. 开放平台应用**只能访问 `/apps/<应用目录名>` 下的文件**：先把要下载的文件整理到该目录。
3. JDK 17+。

## 2. 打包

```bash
mvn -pl pap4j-boot3-example/pap4j-boot3-example-baidupan -am -DskipTests package
```

产物：`pap4j-boot3-example/pap4j-boot3-example-baidupan/target/pap4j-boot3-example-baidupan-0.0.5.jar`

## 3. 运行

```bash
java -jar pap4j-boot3-example-baidupan-0.0.5.jar \
     --key=你的API_KEY \
     --secret=你的SECRET_KEY \
     --dir=/apps/你的应用目录名 \
     --concurrency=6 \
     --split=4
```

不传 `--out` 时下载到**当前目录**；首次运行按终端提示在浏览器输入授权码，之后复用 `~/.pap4j/baidupan/token-<hash>.json`。

## 4. 参数

| 参数 | 说明 | 默认 |
| --- | --- | --- |
| `--key <API_KEY>` | 应用 API Key | 必填 |
| `--secret <SECRET_KEY>` | 应用 Secret Key | 必填 |
| `--dir </apps/xxx>` | 远端目录 | 必填 |
| `--out <本地目录>` | 下载目录 | 当前目录 |
| `--report <文件>` | 监控报告 | `./download-report.json` |
| `--concurrency <N>` | 文件级并发数（适合大量书页/图片） | `6` |
| `--split <N>` | 大文件分片并发数（支持 Work Stealing） | `4` |
| `--split-threshold <MiB>` | 启用分片并发的文件大小阈值（MiB） | `8` |
| `-h`, `--help` | 帮助 | — |

退出码：`0` 成功（含跳过）、`1` 有失败、`2` 参数错误。

## 5. 流式并行与断点续传

- **流式边列边下**：目录按页拉取，每拉回一页立刻校验本地文件并批量（最多 100 个/批）取 `dlink` 投递下载，有界队列背压控制内存，海量书页无需干等全量列目录。
- **本地已存在秒过**：已完整落盘的文件在请求 `filemetas` 前直接跳过，不消耗直链配额。
- **双层并行 + 动态窃取**：多文件并发 + 大文件（`>= split-threshold`）分片 `Range` 并发；先完成的分片自动对半切分最慢分片的剩余区间（Work Stealing），消除长尾卡顿。
- **并行断点续传**：小文件写 `<文件名>.part`，大文件附带 `<文件名>.part.meta` 记录各分片区间与偏移并定时原子落盘；中断后**重跑同一条命令**即精准续传。
- **超时与重试**：不人为限制低速，仅靠 120s 无响应超时兜底；有进展时自动重置重试次数；直链 403/410 自动刷新 `dlink`；API 429/5xx 指数退避重试。

## 6. 进度与监控

- 进度行：扫描中显示 `[扫描中] 完成/已发现+`，扫描完成后自动切回精确百分比与 `ETA`，并展示 3 秒滑动窗口实时速率与活跃任务数。
- `download-report.json`：保留全部文件明细，运行中每 5 秒节流原子落盘一次，结束与 `Ctrl+C` 强制兜底写盘。

## 7. 说明

- **速度取决于会员状态**：开放平台走官方下载链路，SVIP 配合并发可吃满带宽；非会员建议将 `--concurrency` 控制在 `4~8`，避免过高并发触发风控。
- `errno -6 / 111`（token 失效）线程安全自动刷新并重放请求。
- 中文乱码：`chcp 65001`，或加 `-Dsun.stdout.encoding=UTF-8 -Dsun.stderr.encoding=UTF-8`。
- Git Bash 里 `--dir=/apps/xxx` 可能被 MSYS 改写，用 `MSYS_NO_PATHCONV=1`，或写 `--dir=//apps/xxx`。
- 更多日志：`-Dorg.slf4j.simpleLogger.defaultLogLevel=info`。
- 联调可把 `-Dbaidupan.oauth.url` / `-Dbaidupan.xpan.url` 指向本地桩服务（默认官方地址）。
