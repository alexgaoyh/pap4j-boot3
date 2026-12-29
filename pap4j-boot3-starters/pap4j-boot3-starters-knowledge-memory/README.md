# pap4j-boot3-starters-knowledge-memory

本地/离线部署的软件工程文档知识记忆库（SQLite 单文件 + 向量 + FTS5 混合检索），支持知识治理与长期记忆分层。

## 核心能力

- **文档入库与出处回链**：按 frontmatter / 文件名日期 / 正文日期 / mtime 解析文档时间；切块记录偏移、行号与原文快照，`verifyProvenance` 可事后校验指纹、偏移、索引与磁盘对账。
- **时间覆盖**：知识点级混合检索候选 + 3-gram Jaccard / 向量相似度判定，新时间覆盖旧时间；旧时间后到不反向覆盖；`supersede` 与 frontmatter `supersedes` 显式优先；低置信度不删旧知识。
- **冲突治理**：低置信度写入 `conflict` 待确认队列，支持 `new_wins` / `old_wins` / `keep_both` 裁决与审计事件，悬挂冲突自动关闭。
- **生命周期与记忆 GC**：软状态 active/superseded/expired/archived；全局与按来源 `ttlBySource` 过期；`sweepExpired`、`archiveExpired`、`renew`、`confirm`、`confirmDoc`；`compact` 生成确定性摘要并归档原始碎片，保留 `chunk_merge` 来源关系。
- **检索与排序**：向量（sqlite-vec vec0，失败自动降级 JVM 余弦）+ FTS5 trigram + RRF；权威度/置信度小权重因子；`SearchOptions` 支持作用域、历史、冲突过滤、最低权威度/置信度与图谱扩展。
- **三类记忆**：情景记忆 `event_log` + `timeline`/`recentEvents`；语义记忆混合检索 + 轻量图谱（实体/关系/`relatedChunks`/`expandGraph`）；过程记忆 `rule` 精确匹配；会话记忆 `session_kv` 精确匹配；工作记忆 `buildContext(tokenBudget)`。
- **检索评估**：`searchWithLog`、`recordFeedback`、`listRetrievalLogs`、`evaluate`（召回率与旧知识混入率）。
- **作用域隔离**：`scope` 贯穿文档、知识点、冲突、事件、规则、会话、检索日志、图谱与检索。

## 配置（`knowledge-memory.*`）

| 配置项 | 默认值 | 说明 |
|---|---|---|
| `enabled` | `true` | 是否启用自动装配 |
| `db-path` | `data/knowledge-memory.db` | SQLite 文件路径 |
| `dim` | `1024` | 向量维度（换模型需重建库） |
| `chunk-size` | `800` | 单块最大字符数 |
| `default-ttl-days` | `0` | 默认有效期天数，<=0 不过期 |
| `ttl-by-source` | 空 | 按 source 精确匹配的 TTL 天数，<=0 不过期 |
| `match-high-threshold` | `0.35` | 同名结论覆盖阈值（词元 3-gram Jaccard） |
| `match-low-threshold` | `0.20` | 疑似冲突阈值 |
| `vec-extension` | 自动 | 自定义 sqlite-vec 扩展路径 |

## 验证命令

```bash
mvn -pl pap4j-boot3-starters/pap4j-boot3-starters-knowledge-memory \
  -Dgit-commit-id-maven-plugin.skip=true test checkstyle:check
```

示例真实语料验证（默认关闭）：

```bash
mvn -pl pap4j-boot3-example/pap4j-boot3-example-spring-ai \
  -Dgit-commit-id-maven-plugin.skip=true -Dknowledge.memory.validation=true \
  -Dtest=KnowledgeMemoryValidationTest,KnowledgeMemoryChineseValidationTest test
```
