# pap4j-boot3-example-baidupan

百度网盘开放平台（<https://pan.baidu.com/union>）**命令行下载器**：一条命令完成 登录 → 列目录 → 断点续传下载 → 进度 → 监控报告。只做 **下载 + 监控**。

## 依赖与体量

- 3 个类、约 800 行（`BaiduPanDownloader` / `BaiduPanClient` / `DownloadMonitor`）。
- HTTP：`httpclient5`；JSON：`jackson-databind`；日志：`slf4j`。**三者版本全部由 `spring-boot-starter-parent` 的 BOM 管理，pom 里不写版本**。
- shade 后单个可执行 jar（含依赖，约 4.6 MB）。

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
     --dir=/apps/你的应用目录名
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
| `-h`, `--help` | 帮助 | — |

退出码：`0` 成功（含跳过）、`1` 有失败、`2` 参数错误。

## 5. 断点续传与重试

- 下载中写 `<文件名>.part`，字节数到位后改名为正式文件；中断后**重跑同一条命令**即从断点继续。
- `.part` 大于远端大小 → 丢弃重下；服务端忽略 `Range`（返回 200）→ 自动从头重下。
- 网络异常/直链过期 → 重新取 dlink 重试，最多 3 次；响应超时 120s（避免"卡死"）。

## 6. 进度与监控

进度行（交互终端原地刷新，重定向时每 5 秒一行）：

```
[ 42%] 3/10  128.4 MiB/305.0 MiB  2.3 MiB/s  ETA 01:14  big.zip 26%
[3/10] [OK]   88.1 MiB  01:02  /apps/pap/big.zip
```

`download-report.json`（每完成一个文件落盘一次，Ctrl+C 也会兜底写一次）：

```json
{
  "startedAt": "2026-11-23T07:30:11.512Z",
  "finishedAt": "2026-11-23T07:32:41.004Z",
  "elapsedMillis": 149492,
  "totalFiles": 12,
  "totalBytes": 1073741824,
  "transferredBytes": 1073741824,
  "averageBytesPerSecond": 7181445.21,
  "done": 11, "skipped": 1, "failed": 0, "retries": 2,
  "files": [
    {"path": "/apps/pap/demo.iso", "size": 104857600, "transferred": 104857600,
     "status": "DONE", "elapsedMillis": 8123, "error": null}
  ]
}
```

## 7. 说明

- **速度取决于会员状态**：开放平台走普通下载链路，非会员会被限速；单线程顺序下载，不绕过限速。
- `errno -6 / 111`（token 失效）自动刷新并重放请求。
- 中文乱码：`chcp 65001`，或加 `-Dsun.stdout.encoding=UTF-8 -Dsun.stderr.encoding=UTF-8`。
- Git Bash 里 `--dir=/apps/xxx` 可能被 MSYS 改写，用 `MSYS_NO_PATHCONV=1`，或写 `--dir=//apps/xxx`。
- 更多日志：`-Dorg.slf4j.simpleLogger.defaultLogLevel=info`。
- 联调可把 `-Dbaidupan.oauth.url` / `-Dbaidupan.xpan.url` 指向本地桩服务（默认官方地址）。

## 8. 测试

`mvn -pl pap4j-boot3-example/pap4j-boot3-example-baidupan test`（8 个用例）：断点续传 / 忽略 Range 回退 / 已完整跳过 / 重试耗尽、进度与报告字段、本地路径穿越防护、端到端联调（OAuth + 递归 list + filemetas + dlink 全桩化）。
