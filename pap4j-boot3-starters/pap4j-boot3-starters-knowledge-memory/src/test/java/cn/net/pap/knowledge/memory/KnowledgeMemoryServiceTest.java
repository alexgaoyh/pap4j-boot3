package cn.net.pap.knowledge.memory;

import cn.net.pap.knowledge.memory.config.KnowledgeMemoryAutoConfiguration;
import cn.net.pap.knowledge.memory.config.KnowledgeMemoryProperties;
import cn.net.pap.knowledge.memory.dto.ConflictEntry;
import cn.net.pap.knowledge.memory.dto.ContextBundle;
import cn.net.pap.knowledge.memory.dto.ContextCitation;
import cn.net.pap.knowledge.memory.dto.EntityEntry;
import cn.net.pap.knowledge.memory.dto.EvalCase;
import cn.net.pap.knowledge.memory.dto.EvalReport;
import cn.net.pap.knowledge.memory.dto.KbHit;
import cn.net.pap.knowledge.memory.dto.MergeSource;
import cn.net.pap.knowledge.memory.dto.ProvenanceReport;
import cn.net.pap.knowledge.memory.dto.RetrievalLogEntry;
import cn.net.pap.knowledge.memory.dto.RuleEntry;
import cn.net.pap.knowledge.memory.dto.SearchOptions;
import cn.net.pap.knowledge.memory.dto.SearchResponse;
import cn.net.pap.knowledge.memory.dto.SessionValue;
import cn.net.pap.knowledge.memory.dto.SyncResult;
import cn.net.pap.knowledge.memory.dto.TimelineEvent;
import cn.net.pap.knowledge.memory.embedding.EmbeddingFunction;
import cn.net.pap.knowledge.memory.service.KnowledgeMemoryService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static cn.net.pap.knowledge.memory.KnowledgeMemoryTestSupport.*;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class KnowledgeMemoryServiceTest {

    @TempDir
    Path tempDir;

    /**
     * 测试用确定性向量函数：字符与相邻二字的哈希分桶，词面越接近向量越相似。
     */
    @Test
    void ingestAndSearchWithOffsets() throws SQLException {
        Path db = tempDir.resolve("search.db");
        try (KnowledgeMemoryService service = openService(db)) {
            service.ingest("payment/retry.md", "# 重试策略\n最大重试 5 次，采用指数退避。\n\n## 幂等设计\n使用唯一业务单号。", "git");
            List<KbHit> hits = service.search("支付 重试策略", 5);
            assertFalse(hits.isEmpty());
            assertEquals("payment/retry.md", hits.get(0).docKey());
            String content = selectDocContent(db, "payment/retry.md");
            assertNotNull(content);
            for (KbHit hit : hits) {
                assertEquals(hit.text(), content.substring(hit.startOffset(), hit.endOffset()),
                        "知识点文本必须等于原文快照对应偏移片段");
                assertTrue(hit.lineStart() >= 1);
                assertTrue(hit.lineEnd() >= hit.lineStart());
                assertEquals("active", hit.status());
            }
        }
    }

    @Test
    void docTimeParsingPriority() {
        Path db = tempDir.resolve("time.db");
        try (KnowledgeMemoryService service = openService(db)) {
            service.ingest("2023-02-01-frontmatter.md",
                    "---\ndate: 2024-03-05\n---\n# 标题\nfrontmatter日期优先：令牌桶限流策略", "s");
            service.ingest("2023-02-01-filename.md", "文件名日期次之：布隆过滤器缓存穿透", "s");
            service.ingest("header-date.md", "2021-06-01 系统设计说明：幂等设计使用唯一业务单号", "s");
            service.ingest("no-date.md", "没有任何日期信息的内容：服务降级与熔断策略", "s");

            assertEquals(epochOf(2024, 3, 5), service.search("令牌桶限流策略", 1).get(0).docTime());
            assertEquals(epochOf(2023, 2, 1), service.search("布隆过滤器缓存穿透", 1).get(0).docTime());
            assertEquals(epochOf(2021, 6, 1), service.search("幂等设计使用唯一业务单号", 1).get(0).docTime());
            assertTrue(service.search("服务降级与熔断策略", 1).get(0).docTime() > epochOf(2020, 1, 1));
        }
    }

    @Test
    void sameContentIsIdempotent() {
        Path db = tempDir.resolve("noop.db");
        try (KnowledgeMemoryService service = openService(db)) {
            service.ingest("a.md", "唯一内容：重试次数上限", "s1");
            long chunkId = service.search("重试次数上限", 1).get(0).chunkId();
            service.ingest("a.md", "唯一内容：重试次数上限", "s2");
            List<KbHit> hits = service.search("重试次数上限", 10);
            assertEquals(1, hits.size());
            assertEquals(chunkId, hits.get(0).chunkId());
        }
    }

    @Test
    void overwriteSameDocKeyReplacesOldChunks() {
        Path db = tempDir.resolve("overwrite.db");
        try (KnowledgeMemoryService service = openService(db)) {
            service.ingest("payment/retry.md", "支付模块重试策略：最大重试 3 次。", "v1");
            service.ingest("payment/retry.md", "支付模块重试策略：最大重试 5 次，采用指数退避。", "v2");
            List<KbHit> hits = service.search("支付模块重试策略", 10);
            assertFalse(hits.isEmpty());
            assertTrue(hits.stream().anyMatch(hit -> hit.text().contains("5 次")));
            assertTrue(hits.stream().noneMatch(hit -> hit.text().contains("3 次")));
        }
    }

    @Test
    void deleteRemovesDocument() {
        Path db = tempDir.resolve("delete.db");
        try (KnowledgeMemoryService service = openService(db)) {
            service.ingest("a.md", "支付模块重试策略说明", "s");
            service.ingest("b.md", "订单模块幂等设计说明", "s");
            assertTrue(service.delete("a.md"));
            assertFalse(service.delete("a.md"));
            List<KbHit> hits = service.search("支付模块重试策略说明 订单模块幂等设计说明", 10);
            assertFalse(hits.isEmpty());
            assertTrue(hits.stream().noneMatch(hit -> "a.md".equals(hit.docKey())));
            assertTrue(hits.stream().anyMatch(hit -> "b.md".equals(hit.docKey())));
        }
    }

    @Test
    void longDocumentIsSplitAndBlankInputsHandled() {
        Path db = tempDir.resolve("chunk.db");
        try (KnowledgeMemoryService service = openService(db, 20, null)) {
            service.ingest("long.md", "第一段知识内容超过二十个字符需要被切开处理。\n\n第二段也是独立的一段知识内容。", "s");
            assertTrue(service.search("第二段", 5).stream().anyMatch(hit -> hit.text().contains("第二段")));
            assertTrue(service.search("  ", 5).isEmpty());
            assertTrue(service.search("第二段", 0).isEmpty());
            assertFalse(service.delete("not-exists.md"));
        }
    }

    @Test
    void timeBasedCoverageSupersedesOldConclusion() throws SQLException {
        Path db = tempDir.resolve("coverage.db");
        long t1 = epochOf(2024, 1, 1);
        long t2 = epochOf(2024, 6, 1);
        try (KnowledgeMemoryService service = openService(db)) {
            service.ingest("a.md", "支付模块重试策略：最大重试 3 次，采用固定间隔重试。", "s", t1);
            service.ingest("b.md", "支付模块重试策略：最大重试 5 次，采用指数退避重试。", "s", t2);
            List<KbHit> hits = service.search("支付模块重试策略", 10);
            assertFalse(hits.isEmpty());
            assertTrue(hits.stream().anyMatch(hit -> "b.md".equals(hit.docKey()) && hit.text().contains("5 次")));
            assertTrue(hits.stream().noneMatch(hit -> hit.text().contains("3 次")));
            assertEquals("superseded", selectChunkStatus(db, "a.md", "最大重试 3 次"));
            assertEquals("active", selectChunkStatus(db, "b.md", "最大重试 5 次"));
        }
    }

    @Test
    void patchDocumentOnlySupersedesMatchedChunks() throws SQLException {
        Path db = tempDir.resolve("patch.db");
        long t1 = epochOf(2024, 1, 1);
        long t2 = epochOf(2024, 6, 1);
        try (KnowledgeMemoryService service = openService(db, 15, null)) {
            service.ingest("old.md", "重试策略：最大重试 3 次。\n\n幂等设计：使用唯一业务单号。", "s", t1);
            service.ingest("patch.md", "重试策略：最大重试 5 次。", "s", t2);
            assertEquals("superseded", selectChunkStatus(db, "old.md", "最大重试 3 次"));
            assertEquals("active", selectChunkStatus(db, "old.md", "幂等设计"));
            List<KbHit> hits = service.search("幂等设计 唯一业务单号", 5);
            assertTrue(hits.stream().anyMatch(hit -> "old.md".equals(hit.docKey())));
            assertTrue(service.search("重试策略", 10).stream().anyMatch(hit -> hit.text().contains("5 次")));
        }
    }

    @Test
    void newConclusionAddedWithoutSuperseding() throws SQLException {
        Path db = tempDir.resolve("add.db");
        long t1 = epochOf(2024, 1, 1);
        long t2 = epochOf(2024, 6, 1);
        try (KnowledgeMemoryService service = openService(db)) {
            service.ingest("old.md", "幂等设计：使用唯一业务单号。", "s", t1);
            service.ingest("new.md", "降级策略：超时后返回默认配置并记录日志。", "s", t2);
            assertEquals("active", selectChunkStatus(db, "old.md", "幂等设计"));
            assertEquals("active", selectChunkStatus(db, "new.md", "降级策略"));
            assertTrue(service.search("幂等设计 唯一业务单号", 5).stream()
                    .anyMatch(hit -> "old.md".equals(hit.docKey())));
            assertTrue(service.search("降级策略 超时 默认配置", 5).stream()
                    .anyMatch(hit -> "new.md".equals(hit.docKey())));
        }
    }

    @Test
    void olderDocArrivingLateDoesNotOverrideNewer() throws SQLException {
        Path db = tempDir.resolve("late.db");
        long t1 = epochOf(2024, 1, 1);
        long t2 = epochOf(2024, 6, 1);
        try (KnowledgeMemoryService service = openService(db)) {
            service.ingest("new.md", "支付模块重试策略：最大重试 5 次，采用指数退避重试。", "s", t2);
            service.ingest("old.md", "支付模块重试策略：最大重试 3 次，采用固定间隔重试。", "s", t1);
            List<KbHit> hits = service.search("支付模块重试策略", 10);
            assertTrue(hits.stream().anyMatch(hit -> hit.text().contains("5 次")));
            assertTrue(hits.stream().noneMatch(hit -> hit.text().contains("3 次")));
            assertEquals("superseded", selectChunkStatus(db, "old.md", "最大重试 3 次"));
            assertEquals("active", selectChunkStatus(db, "new.md", "最大重试 5 次"));
        }
    }

    @Test
    void lowConfidenceMarksSuspectConflictInsteadOfDeleting() throws SQLException {
        Path db = tempDir.resolve("conflict.db");
        long t1 = epochOf(2024, 1, 1);
        long t2 = epochOf(2024, 6, 1);
        try (KnowledgeMemoryService service = openService(db)) {
            service.ingest("old.md", "缓存穿透的解决方案：使用布隆过滤器。", "s", t1);
            service.ingest("new.md", "缓存击穿的解决方案：使用互斥锁。", "s", t2);
            assertEquals("active", selectChunkStatus(db, "old.md", "布隆过滤器"));
            assertEquals("active", selectChunkStatus(db, "new.md", "互斥锁"));
            List<KbHit> hits = service.search("缓存 解决方案", 10);
            assertTrue(hits.stream().anyMatch(hit -> "old.md".equals(hit.docKey()) && hit.conflict()));
            assertTrue(hits.stream().anyMatch(hit -> "new.md".equals(hit.docKey()) && hit.conflict()));
        }
    }

    @Test
    void explicitSupersedeApiCoversOldDocument() throws SQLException {
        Path db = tempDir.resolve("explicit.db");
        long t1 = epochOf(2024, 1, 1);
        long t2 = epochOf(2024, 6, 1);
        try (KnowledgeMemoryService service = openService(db)) {
            service.ingest("old.md", "旧结论：缓存使用本地内存实现。", "s", t1);
            service.ingest("new.md", "新结论：缓存改用 Redis 集群实现。", "s", t2);
            assertTrue(service.supersede("old.md", "new.md"));
            assertFalse(service.supersede("old.md", "new.md"));
            assertTrue(service.search("缓存使用本地内存", 5).stream()
                    .noneMatch(hit -> "old.md".equals(hit.docKey())));
            assertEquals("superseded", selectChunkStatus(db, "old.md", "本地内存"));
        }
    }

    @Test
    void frontmatterSupersedesTakesPriority() throws SQLException {
        Path db = tempDir.resolve("frontmatter.db");
        long t1 = epochOf(2024, 1, 1);
        try (KnowledgeMemoryService service = openService(db)) {
            service.ingest("legacy/design.md", "旧的设计结论：采用单体架构部署全部服务。", "s", t1);
            service.ingest("2024-05-01-new.md",
                    "---\nsupersedes: legacy/design.md\ndate: 2024-05-01\n---\n采用微服务架构拆分部署。", "s");
            assertEquals("superseded", selectChunkStatus(db, "legacy/design.md", "单体架构"));
            assertTrue(service.search("单体架构部署全部服务", 5).stream()
                    .noneMatch(hit -> "legacy/design.md".equals(hit.docKey())));
            assertTrue(service.search("微服务架构拆分部署", 5).stream()
                    .anyMatch(hit -> "2024-05-01-new.md".equals(hit.docKey())));
            assertEquals("superseded", selectDocStatus(db, "legacy/design.md"));
        }
    }

    @Test
    void syncDirectoryAddsSkipsUpdatesAndRemoves() throws Exception {
        Path root = tempDir.resolve("docs");
        Files.createDirectories(root.resolve("payment"));
        Path oldFile = root.resolve("payment/2024-01-01-retry.md");
        Files.writeString(oldFile, "支付模块重试策略：最大重试 3 次，采用固定间隔重试。", StandardCharsets.UTF_8);
        Path patchFile = root.resolve("2024-06-01-patch.md");
        Files.writeString(patchFile, "支付模块重试策略：最大重试 5 次，采用指数退避重试。", StandardCharsets.UTF_8);
        Files.createDirectories(root.resolve("node_modules"));
        Files.writeString(root.resolve("node_modules/ignored.md"), "不应入库", StandardCharsets.UTF_8);
        Path db = tempDir.resolve("sync.db");
        try (KnowledgeMemoryService service = openService(db)) {
            SyncResult first = service.syncDirectory(root);
            assertEquals(2, first.added());
            assertEquals(0, first.skipped());
            assertEquals(0, first.removed());
            List<KbHit> hits = service.search("支付模块重试策略", 10);
            assertTrue(hits.stream().anyMatch(hit -> hit.text().contains("5 次")));
            assertTrue(hits.stream().noneMatch(hit -> hit.text().contains("3 次")));

            SyncResult second = service.syncDirectory(root);
            assertEquals(0, second.added());
            assertEquals(2, second.skipped());

            Files.delete(oldFile);
            Files.writeString(root.resolve("2024-07-01-idempotency.md"),
                    "幂等设计：使用唯一业务单号。", StandardCharsets.UTF_8);
            SyncResult third = service.syncDirectory(root);
            assertEquals(1, third.added());
            assertEquals(1, third.skipped());
            assertEquals(1, third.removed());
            assertTrue(service.search("幂等设计 唯一业务单号", 5).stream()
                    .anyMatch(hit -> "2024-07-01-idempotency.md".equals(hit.docKey())));
        }
    }

    @Test
    void syncDirectoryFallsBackToFileMtime() throws Exception {
        Path root = tempDir.resolve("mtime-docs");
        Files.createDirectories(root);
        Path file = root.resolve("no-date.md");
        Files.writeString(file, "没有日期的文档：本地缓存策略说明。", StandardCharsets.UTF_8);
        long mtime = epochOf(2022, 3, 4);
        Files.setLastModifiedTime(file, FileTime.fromMillis(mtime));
        Path db = tempDir.resolve("mtime.db");
        try (KnowledgeMemoryService service = openService(db)) {
            service.syncDirectory(root);
            assertEquals(mtime, service.search("本地缓存策略说明", 1).get(0).docTime());
        }
    }

    @Test
    void expiredChunksFilteredAndSwept() throws SQLException {
        Path db = tempDir.resolve("ttl.db");
        try (KnowledgeMemoryService service = openServiceWithTtl(db, 1)) {
            long now = System.currentTimeMillis();
            service.ingest("a.md", "缓存策略：使用本地缓存并设置过期时间。", "s", now);
            assertFalse(service.search("缓存策略", 3).isEmpty());
            long future = now + 2 * 86_400_000L;
            assertEquals(1, service.sweepExpired(future));
            assertTrue(service.search("缓存策略", 3).isEmpty());
            assertEquals(0, service.sweepExpired(future));
            assertEquals("expired", selectChunkStatus(db, "a.md", "本地缓存"));
            assertTrue(service.verifyProvenance(null).ok());
        }
    }

    @Test
    void verifyProvenanceDetectsTamperAndOrphan() throws Exception {
        Path db = tempDir.resolve("verify.db");
        try (KnowledgeMemoryService service = openService(db)) {
            service.ingest("a.md", "支付模块重试策略：最大重试 5 次。", "s", epochOf(2024, 1, 1));
            ProvenanceReport okReport = service.verifyProvenance(null);
            assertTrue(okReport.ok());
            assertEquals(1, okReport.checkedDocs());
            try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + db.toAbsolutePath());
                 PreparedStatement ps = connection.prepareStatement(
                         "UPDATE chunk SET text = '被篡改的文本' WHERE doc_key = 'a.md'")) {
                ps.executeUpdate();
            }
            try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + db.toAbsolutePath());
                 PreparedStatement ps = connection.prepareStatement(
                         "INSERT INTO chunk_vec(chunk_id, embedding) VALUES (999999, zeroblob(8))")) {
                ps.executeUpdate();
            }
            ProvenanceReport report = service.verifyProvenance(null);
            assertFalse(report.ok());
            assertTrue(report.problems().stream().anyMatch(p -> p.contains("偏移回链不一致")));
            assertTrue(report.problems().stream().anyMatch(p -> p.contains("text_hash 不一致")));
            assertTrue(report.problems().stream().anyMatch(p -> p.contains("孤儿行")));
        }
    }

    @Test
    void verifyProvenanceReconcilesDiskFiles() throws Exception {
        Path root = tempDir.resolve("disk-docs");
        Files.createDirectories(root);
        Path file = root.resolve("design.md");
        Files.writeString(file, "设计文档：采用事件驱动架构。", StandardCharsets.UTF_8);
        Path db = tempDir.resolve("disk.db");
        try (KnowledgeMemoryService service = openService(db)) {
            service.syncDirectory(root);
            assertTrue(service.verifyProvenance(root).ok());
            Files.writeString(file, "设计文档：改为请求响应架构。", StandardCharsets.UTF_8);
            ProvenanceReport changed = service.verifyProvenance(root);
            assertTrue(changed.problems().stream().anyMatch(p -> p.contains("源文件已变更未重新入库")));
            Files.delete(file);
            ProvenanceReport missing = service.verifyProvenance(root);
            assertTrue(missing.problems().stream().anyMatch(p -> p.contains("源文件不存在")));
        }
    }

    @Test
    void migratesLegacySchemaAndKeepsDataSearchable() throws Exception {
        Path db = tempDir.resolve("legacy.db");
        String content = "历史文档：缓存穿透使用布隆过滤器解决。";
        long docTime = epochOf(2024, 1, 1);
        long recordedAt = System.currentTimeMillis();
        byte[] embedding = encodeVector(fakeEmbedder(64).embed(content));
        try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + db.toAbsolutePath());
             Statement st = connection.createStatement()) {
            st.execute("CREATE TABLE doc (id INTEGER PRIMARY KEY AUTOINCREMENT, doc_key TEXT NOT NULL, "
                    + "content TEXT NOT NULL, content_hash TEXT NOT NULL, source TEXT, doc_time INTEGER NOT NULL, "
                    + "recorded_at INTEGER NOT NULL, status TEXT NOT NULL DEFAULT 'active', valid_to INTEGER)");
            st.execute("CREATE TABLE chunk (id INTEGER PRIMARY KEY AUTOINCREMENT, doc_id INTEGER NOT NULL, "
                    + "doc_key TEXT NOT NULL, ordinal INTEGER NOT NULL, start_offset INTEGER NOT NULL, "
                    + "end_offset INTEGER NOT NULL, line_start INTEGER NOT NULL, line_end INTEGER NOT NULL, "
                    + "text TEXT NOT NULL, text_hash TEXT NOT NULL, status TEXT NOT NULL DEFAULT 'active', "
                    + "superseded_by INTEGER, suspect_conflict INTEGER NOT NULL DEFAULT 0, "
                    + "authority REAL NOT NULL DEFAULT 1.0, valid_to INTEGER, created_at INTEGER NOT NULL)");
            st.execute("CREATE TABLE chunk_vec (chunk_id INTEGER PRIMARY KEY, embedding BLOB NOT NULL)");
            st.execute("CREATE VIRTUAL TABLE chunk_fts USING fts5(text, tokenize='trigram')");
        }
        try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + db.toAbsolutePath())) {
            try (PreparedStatement ps = connection.prepareStatement(
                    "INSERT INTO doc(id, doc_key, content, content_hash, source, doc_time, recorded_at, status, valid_to) "
                            + "VALUES (1, ?, ?, ?, ?, ?, ?, 'active', NULL)")) {
                ps.setString(1, "legacy/design.md");
                ps.setString(2, content);
                ps.setString(3, sha256Hex(content));
                ps.setString(4, "legacy");
                ps.setLong(5, docTime);
                ps.setLong(6, recordedAt);
                ps.executeUpdate();
            }
            try (PreparedStatement ps = connection.prepareStatement(
                    "INSERT INTO chunk(id, doc_id, doc_key, ordinal, start_offset, end_offset, line_start, line_end, "
                            + "text, text_hash, status, superseded_by, suspect_conflict, authority, valid_to, created_at) "
                            + "VALUES (1, 1, ?, 0, 0, ?, 1, 1, ?, ?, 'active', NULL, 0, 1.0, NULL, ?)")) {
                ps.setString(1, "legacy/design.md");
                ps.setInt(2, content.length());
                ps.setString(3, content);
                ps.setString(4, sha256Hex(content));
                ps.setLong(5, recordedAt);
                ps.executeUpdate();
            }
            try (PreparedStatement ps = connection.prepareStatement(
                    "INSERT INTO chunk_vec(chunk_id, embedding) VALUES (1, ?)")) {
                ps.setBytes(1, embedding);
                ps.executeUpdate();
            }
            try (PreparedStatement ps = connection.prepareStatement(
                    "INSERT INTO chunk_fts(rowid, text) VALUES (1, ?)")) {
                ps.setString(1, content);
                ps.executeUpdate();
            }
        }
        try (KnowledgeMemoryService service = openService(db)) {
            assertTrue(service.verifyProvenance(null).ok());
            List<KbHit> hits = service.search("布隆过滤器", 5);
            assertFalse(hits.isEmpty());
            KbHit hit = hits.get(0);
            assertEquals("legacy/design.md", hit.docKey());
            assertEquals("default", hit.scope());
            assertEquals(1.0d, hit.authority());
            assertEquals(1.0d, hit.confidence());
            assertNull(hit.lastVerifiedAt());
            assertEquals(docTime, hit.docTime());
            assertTrue(service.search("布隆过滤器", 5, SearchOptions.of("other")).isEmpty());
            assertNotNull(service.putRule("default", "migrated-key", "迁移后规则", "process"));
            assertEquals("v", service.putSessionValue("default", "s1", "k", "v", null).value());
            assertTrue(service.addEntityToChunk("default", hit.chunkId(), "LegacyEntity", "concept"));
            assertTrue(service.relatedChunks("default", "LegacyEntity", 5).contains(hit.chunkId()));
            assertTrue(service.searchWithLog("default", "布隆过滤器", 5, null).logId() > 0);
            assertTrue(service.verifyProvenance(null).ok());
        }
        try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + db.toAbsolutePath());
             PreparedStatement ps = connection.prepareStatement(
                     "SELECT scope, confidence, last_verified_at FROM chunk WHERE id = 1");
             ResultSet rs = ps.executeQuery()) {
            assertTrue(rs.next());
            assertEquals("default", rs.getString(1));
            assertEquals(1.0d, rs.getDouble(2));
            assertNull(rs.getObject(3));
        }
    }

    @Test
    void scopeIsolatesSameDocKeyCoverageConflictAndDelete() throws SQLException {
        Path db = tempDir.resolve("scope.db");
        long t1 = epochOf(2024, 1, 1);
        long t2 = epochOf(2024, 6, 1);
        try (KnowledgeMemoryService service = openService(db)) {
            service.ingest("proj-a", "design.md", "支付模块重试策略：最大重试 3 次。", "s", t1);
            service.ingest("proj-b", "design.md", "支付模块重试策略：最大重试 5 次。", "s", t2);
            List<KbHit> hitsA = service.search("支付模块重试策略", 10, SearchOptions.of("proj-a"));
            assertTrue(hitsA.stream().anyMatch(hit -> "proj-a".equals(hit.scope())
                    && "design.md".equals(hit.docKey()) && hit.text().contains("3 次")));
            assertTrue(hitsA.stream().noneMatch(hit -> hit.text().contains("5 次")));
            List<KbHit> hitsB = service.search("支付模块重试策略", 10, SearchOptions.of("proj-b"));
            assertTrue(hitsB.stream().anyMatch(hit -> "proj-b".equals(hit.scope())
                    && hit.text().contains("5 次")));
            assertTrue(hitsB.stream().noneMatch(hit -> hit.text().contains("3 次")));
            assertTrue(service.search("支付模块重试策略", 10).isEmpty());
            assertEquals("active", selectScopedChunkStatus(db, "proj-a", "design.md", "3 次"));

            service.ingest("proj-a", "cache-a.md", "缓存穿透的解决方案：使用布隆过滤器。", "s", t1);
            service.ingest("proj-b", "cache-b.md", "缓存击穿的解决方案：使用互斥锁。", "s", t2);
            assertEquals(0, selectScopedConflict(db, "proj-b", "cache-b.md", "互斥锁"));
            assertEquals(0, selectScopedConflict(db, "proj-a", "cache-a.md", "布隆过滤器"));
            service.ingest("proj-a", "cache-a2.md", "缓存击穿的解决方案：使用互斥锁。", "s", t2);
            assertEquals(1, selectScopedConflict(db, "proj-a", "cache-a.md", "布隆过滤器"));
            assertEquals(0, selectScopedConflict(db, "proj-b", "cache-b.md", "互斥锁"));

            assertTrue(service.delete("proj-a", "design.md"));
            assertTrue(service.search("支付模块重试策略", 10, SearchOptions.of("proj-a")).stream()
                    .noneMatch(hit -> "design.md".equals(hit.docKey())));
            assertTrue(service.search("支付模块重试策略", 10, SearchOptions.of("proj-b")).stream()
                    .anyMatch(hit -> hit.text().contains("5 次")));
            assertFalse(service.delete("design.md"));
        }
    }

    @Test
    void syncDirectoryAndSweepExpiredAreScoped() throws Exception {
        Path root = tempDir.resolve("scope-docs");
        Files.createDirectories(root);
        Path file = root.resolve("a.md");
        Files.writeString(file, "没有日期的作用域文档：本地缓存策略说明。", StandardCharsets.UTF_8);
        Path db = tempDir.resolve("scope-sync.db");
        try (KnowledgeMemoryService service = openServiceWithTtl(db, 1)) {
            service.syncDirectory("proj-a", root);
            service.syncDirectory("proj-b", root);
            assertTrue(service.search("本地缓存策略说明", 5, SearchOptions.of("proj-a")).stream()
                    .anyMatch(hit -> "proj-a".equals(hit.scope())));
            assertTrue(service.search("本地缓存策略说明", 5, SearchOptions.of("proj-b")).stream()
                    .anyMatch(hit -> "proj-b".equals(hit.scope())));
            Files.delete(file);
            SyncResult result = service.syncDirectory("proj-a", root);
            assertEquals(1, result.removed());
            assertTrue(service.search("本地缓存策略说明", 5, SearchOptions.of("proj-a")).isEmpty());
            assertFalse(service.search("本地缓存策略说明", 5, SearchOptions.of("proj-b")).isEmpty());

            long future = System.currentTimeMillis() + 2 * 86_400_000L;
            assertEquals(1, service.sweepExpired(future));
            assertTrue(service.search("本地缓存策略说明", 5, SearchOptions.of("proj-b")).isEmpty());
        }
    }

    @Test
    void searchOptionsFilterConflictAndSupportAllScopesAndHistory() {
        Path db = tempDir.resolve("options.db");
        long t1 = epochOf(2024, 1, 1);
        long t2 = epochOf(2024, 6, 1);
        try (KnowledgeMemoryService service = openService(db)) {
            service.ingest("a.md", "缓存穿透的解决方案：使用布隆过滤器。", "s", t1);
            service.ingest("b.md", "缓存击穿的解决方案：使用互斥锁。", "s", t2);
            assertTrue(service.search("缓存 解决方案", 10).stream().anyMatch(KbHit::conflict));
            List<KbHit> withoutConflict = service.search("缓存 解决方案", 10,
                    new SearchOptions("default", false, false));
            assertTrue(withoutConflict.stream().noneMatch(KbHit::conflict));

            service.ingest("proj-a", "token.md", "幂等设计：使用唯一业务单号。", "s", t1);
            assertTrue(service.search("幂等设计 唯一业务单号", 5).stream()
                    .noneMatch(hit -> "proj-a".equals(hit.scope())));
            List<KbHit> all = service.search("幂等设计 唯一业务单号", 5, SearchOptions.allScopes());
            assertTrue(all.stream().anyMatch(hit -> "proj-a".equals(hit.scope())));

            service.ingest("old.md", "重试策略：最大重试 3 次。", "s", t1);
            service.ingest("new.md", "重试策略：最大重试 5 次。", "s", t2);
            assertTrue(service.search("最大重试 3 次", 10).stream()
                    .noneMatch(hit -> "old.md".equals(hit.docKey())));
            List<KbHit> history = service.search("最大重试 3 次", 10,
                    new SearchOptions("default", true, true));
            assertTrue(history.stream().anyMatch(hit -> "old.md".equals(hit.docKey())
                    && "superseded".equals(hit.status())));
        }
    }

    @Test
    void eventLogRecordsIngestTimelineAndIsScoped() {
        Path db = tempDir.resolve("events.db");
        long t1 = epochOf(2024, 1, 1);
        long t2 = epochOf(2024, 6, 1);
        try (KnowledgeMemoryService service = openService(db)) {
            long before = System.currentTimeMillis() - 1;
            service.ingest("proj-a", "a.md", "支付模块重试策略：最大重试 3 次。", "s", t1);
            service.ingest("proj-a", "a.md", "支付模块重试策略：最大重试 5 次。", "s", t2);
            service.ingest("proj-a", "a.md", "旧时间后到：最大重试 2 次。", "s", epochOf(2023, 1, 1));
            service.ingest("proj-a", "old.md", "缓存穿透的解决方案：使用布隆过滤器。", "s", t1);
            service.ingest("proj-a", "new.md", "缓存击穿的解决方案：使用互斥锁。", "s", t2);
            service.ingest("proj-b", "b.md", "其他作用域：消息队列幂等消费。", "s", t1);
            long after = System.currentTimeMillis() + 1;
            List<TimelineEvent> events = service.timeline("proj-a", before, after, 100);
            assertTrue(events.stream().anyMatch(event -> "doc.added".equals(event.action())
                    && event.payload() != null && event.payload().contains("docKey=a.md")));
            assertTrue(events.stream().anyMatch(event -> "doc.updated".equals(event.action())));
            assertTrue(events.stream().anyMatch(event -> "doc.stale".equals(event.action())));
            assertTrue(events.stream().anyMatch(event -> "chunk.superseded".equals(event.action())));
            assertTrue(events.stream().anyMatch(event -> "conflict.suspect".equals(event.action())));
            assertTrue(events.stream().anyMatch(event -> "doc.added".equals(event.action())
                    && event.payload() != null && event.payload().contains("docKey=new.md")));
            assertTrue(events.stream().noneMatch(event -> "proj-b".equals(event.scope())));
            List<TimelineEvent> recent = service.recentEvents("proj-a", 2);
            assertEquals(2, recent.size());
            assertTrue(recent.get(0).ts() >= recent.get(1).ts());
            assertTrue(recent.get(0).id() > recent.get(1).id() || recent.get(0).ts() > recent.get(1).ts());
            assertTrue(service.timeline("proj-a", after + 100_000, Long.MAX_VALUE, 10).isEmpty());
            assertTrue(service.timeline("proj-a", before, before - 1, 10).isEmpty());
            assertTrue(service.recentEvents("proj-a", 0).isEmpty());
        }
    }

    @Test
    void eventLogRecordsSupersedeDeleteAndExpire() {
        Path db = tempDir.resolve("lifecycle-events.db");
        try (KnowledgeMemoryService service = openServiceWithTtl(db, 1)) {
            long now = System.currentTimeMillis();
            service.ingest("proj-a", "old.md", "旧结论：缓存使用本地内存实现。", "s", now);
            service.ingest("proj-a", "new.md", "新结论：缓存改用 Redis 集群实现。", "s", now + 1000);
            assertTrue(service.supersede("proj-a", "old.md", "new.md"));
            assertTrue(service.delete("proj-a", "new.md"));
            service.ingest("proj-a", "ttl.md", "过期文档：布隆过滤器说明。", "s", now);
            long future = now + 2 * 86_400_000L;
            assertEquals(1, service.sweepExpired(future));
            List<TimelineEvent> events = service.recentEvents("proj-a", 100);
            assertTrue(events.stream().anyMatch(event -> "doc.superseded".equals(event.action())));
            assertTrue(events.stream().anyMatch(event -> "doc.deleted".equals(event.action())));
            assertTrue(events.stream().anyMatch(event -> "doc.expired".equals(event.action())));
            assertTrue(events.stream().anyMatch(event -> "chunk.expired".equals(event.action())));
            assertTrue(service.verifyProvenance(null).ok());
        }
    }

    private void prepareConflictDocs(KnowledgeMemoryService service, String scope) {
        long t1 = epochOf(2024, 1, 1);
        long t2 = epochOf(2024, 6, 1);
        service.ingest(scope, "cache-old.md", "缓存穿透的解决方案：使用布隆过滤器。", "s", t1);
        service.ingest(scope, "cache-new.md", "缓存击穿的解决方案：使用互斥锁。", "s", t2);
    }

    @Test
    void conflictNewWinsSupersedesOldAndClearsFlags() throws SQLException {
        Path db = tempDir.resolve("conflict-new-wins.db");
        try (KnowledgeMemoryService service = openService(db)) {
            prepareConflictDocs(service, "default");
            List<ConflictEntry> pending = service.listPendingConflicts("default");
            assertEquals(1, pending.size());
            ConflictEntry entry = pending.get(0);
            assertEquals("default", entry.scope());
            assertEquals("cache-new.md", entry.newDocKey());
            assertEquals("cache-old.md", entry.oldDocKey());
            assertEquals("pending", entry.status());
            assertNull(entry.resolution());
            assertNull(entry.resolvedAt());
            assertNotNull(entry.reason());
            assertTrue(entry.reason().contains("textSim"));
            assertTrue(entry.newText().contains("互斥锁"));
            assertTrue(entry.oldText().contains("布隆过滤器"));

            assertFalse(service.resolveConflict(999_999L, "new_wins", "tester"));
            assertTrue(service.resolveConflict(entry.id(), "new_wins", "tester"));
            assertFalse(service.resolveConflict(entry.id(), "new_wins", "tester"));
            assertTrue(service.listPendingConflicts("default").isEmpty());
            List<ConflictEntry> all = service.listConflicts("default", true);
            assertEquals(1, all.size());
            assertEquals("resolved", all.get(0).status());
            assertEquals("new_wins", all.get(0).resolution());
            assertEquals("tester", all.get(0).resolvedBy());
            assertNotNull(all.get(0).resolvedAt());

            assertEquals("superseded", selectChunkStatus(db, "cache-old.md", "布隆过滤器"));
            assertEquals("active", selectChunkStatus(db, "cache-new.md", "互斥锁"));
            assertEquals(entry.newChunkId(), selectSupersededBy(db, "cache-old.md"));
            assertEquals("superseded", selectDocStatus(db, "cache-old.md"));
            assertEquals("active", selectDocStatus(db, "cache-new.md"));
            assertTrue(service.search("布隆过滤器", 10).stream()
                    .noneMatch(hit -> "cache-old.md".equals(hit.docKey())));
            assertTrue(service.search("互斥锁", 10).stream()
                    .anyMatch(hit -> "cache-new.md".equals(hit.docKey()) && !hit.conflict()));
            assertTrue(service.recentEvents("default", 100).stream()
                    .anyMatch(event -> "conflict.resolved".equals(event.action())));
            assertTrue(service.verifyProvenance(null).ok());
        }
    }

    @Test
    void conflictOldWinsSupersedesNewChunk() throws SQLException {
        Path db = tempDir.resolve("conflict-old-wins.db");
        try (KnowledgeMemoryService service = openService(db)) {
            prepareConflictDocs(service, "default");
            ConflictEntry entry = service.listPendingConflicts("default").get(0);
            assertTrue(service.resolveConflict(entry.id(), "old_wins", "reviewer"));
            assertEquals("active", selectChunkStatus(db, "cache-old.md", "布隆过滤器"));
            assertEquals("superseded", selectChunkStatus(db, "cache-new.md", "互斥锁"));
            assertEquals(entry.oldChunkId(), selectSupersededBy(db, "cache-new.md"));
            assertEquals("active", selectDocStatus(db, "cache-old.md"));
            assertEquals("superseded", selectDocStatus(db, "cache-new.md"));
            assertTrue(service.search("互斥锁", 10).stream()
                    .noneMatch(hit -> "cache-new.md".equals(hit.docKey())));
            assertTrue(service.search("布隆过滤器", 10).stream()
                    .anyMatch(hit -> "cache-old.md".equals(hit.docKey()) && !hit.conflict()));
            assertEquals("old_wins", service.listConflicts("default", true).get(0).resolution());
            assertTrue(service.verifyProvenance(null).ok());
        }
    }

    @Test
    void conflictKeepBothClearsFlagsAndValidatesPolicy() throws SQLException {
        Path db = tempDir.resolve("conflict-keep-both.db");
        try (KnowledgeMemoryService service = openService(db)) {
            prepareConflictDocs(service, "default");
            ConflictEntry entry = service.listPendingConflicts("default").get(0);
            assertThrows(IllegalArgumentException.class,
                    () -> service.resolveConflict(entry.id(), "invalid_policy", "x"));
            assertEquals(1, service.listPendingConflicts("default").size());
            assertTrue(service.resolveConflict(entry.id(), "keep_both", "owner"));
            assertTrue(service.listPendingConflicts("default").isEmpty());
            assertEquals("active", selectChunkStatus(db, "cache-old.md", "布隆过滤器"));
            assertEquals("active", selectChunkStatus(db, "cache-new.md", "互斥锁"));
            assertEquals("active", selectDocStatus(db, "cache-old.md"));
            assertEquals("active", selectDocStatus(db, "cache-new.md"));
            assertEquals(0, selectScopedConflict(db, "default", "cache-old.md", "布隆过滤器"));
            assertEquals(0, selectScopedConflict(db, "default", "cache-new.md", "互斥锁"));
            List<KbHit> hits = service.search("缓存 解决方案 布隆过滤器 互斥锁", 10);
            assertTrue(hits.stream().anyMatch(hit -> "cache-old.md".equals(hit.docKey()) && !hit.conflict()));
            assertTrue(hits.stream().anyMatch(hit -> "cache-new.md".equals(hit.docKey()) && !hit.conflict()));
            assertEquals("keep_both", service.listConflicts("default", true).get(0).resolution());
            assertTrue(service.verifyProvenance(null).ok());
        }
    }

    @Test
    void conflictPendingScopedAndObsoletedByDelete() throws SQLException {
        Path db = tempDir.resolve("conflict-lifecycle.db");
        try (KnowledgeMemoryService service = openService(db)) {
            prepareConflictDocs(service, "default");
            prepareConflictDocs(service, "proj-a");
            assertEquals(2, service.listPendingConflicts().size());
            assertEquals(1, service.listPendingConflicts("proj-a").size());
            assertEquals("proj-a", service.listPendingConflicts("proj-a").get(0).scope());
            assertTrue(service.listPendingConflicts("proj-b").isEmpty());

            assertTrue(service.delete("proj-a", "cache-old.md"));
            assertTrue(service.listPendingConflicts("proj-a").isEmpty());
            List<ConflictEntry> resolved = service.listConflicts("proj-a", true);
            assertEquals(1, resolved.size());
            assertEquals("resolved", resolved.get(0).status());
            assertEquals("obsolete", resolved.get(0).resolution());
            assertEquals("system", resolved.get(0).resolvedBy());
            assertNotNull(resolved.get(0).resolvedAt());
            assertEquals(0, selectScopedConflict(db, "proj-a", "cache-new.md", "互斥锁"));
            assertTrue(service.verifyProvenance(null).ok());
        }
    }

    @Test
    void conflictObsoletedWhenChunksExpire() {
        Path db = tempDir.resolve("conflict-expire.db");
        try (KnowledgeMemoryService service = openServiceWithTtl(db, 1)) {
            long now = System.currentTimeMillis();
            service.ingest("cache-old.md", "缓存穿透的解决方案：使用布隆过滤器。", "s", now);
            service.ingest("cache-new.md", "缓存击穿的解决方案：使用互斥锁。", "s", now + 1000);
            assertEquals(1, service.listPendingConflicts("default").size());
            long future = now + 2 * 86_400_000L;
            assertEquals(2, service.sweepExpired(future));
            assertTrue(service.listPendingConflicts("default").isEmpty());
            List<ConflictEntry> resolved = service.listConflicts("default", true);
            assertEquals(1, resolved.size());
            assertEquals("obsolete", resolved.get(0).resolution());
            assertTrue(service.verifyProvenance(null).ok());
        }
    }

    @Test
    void frontmatterAuthorityParsedClampedAndSetAuthorityValidated() {
        Path db = tempDir.resolve("authority.db");
        try (KnowledgeMemoryService service = openService(db)) {
            service.ingest("auth07.md", "---\nauthority: 0.7\n---\n令牌桶限流策略说明。", "s");
            service.ingest("authHigh.md", "---\nauthority: 1.8\n---\n布隆过滤器缓存穿透说明。", "s");
            service.ingest("authBad.md", "---\nauthority: abc\n---\n熔断降级策略说明。", "s");
            service.ingest("authNeg.md", "---\nauthority: -0.2\n---\n幂等设计唯一单号说明。", "s");

            assertEquals(0.7d, findHit(service, "令牌桶限流策略", "auth07.md").authority());
            assertEquals(1.0d, findHit(service, "布隆过滤器缓存穿透", "authHigh.md").authority());
            assertEquals(1.0d, findHit(service, "熔断降级策略", "authBad.md").authority());
            assertEquals(0.0d, findHit(service, "幂等设计唯一单号", "authNeg.md").authority());
            KbHit hit = findHit(service, "令牌桶限流策略", "auth07.md");
            assertEquals(1.0d, hit.confidence());
            assertNull(hit.lastVerifiedAt());

            assertEquals(1, service.setAuthority("default", "auth07.md", 0.2d));
            assertEquals(0.2d, findHit(service, "令牌桶限流策略", "auth07.md").authority());
            assertEquals(0, service.setAuthority("default", "not-exists.md", 0.5d));
            assertThrows(IllegalArgumentException.class,
                    () -> service.setAuthority("default", "auth07.md", -0.1d));
            assertThrows(IllegalArgumentException.class,
                    () -> service.setAuthority("default", "auth07.md", 1.1d));
            assertTrue(service.recentEvents("default", 100).stream()
                    .anyMatch(event -> "doc.authority_updated".equals(event.action())));
            assertTrue(service.verifyProvenance(null).ok());
        }
    }

    @Test
    void authorityAndConfidenceWeightRankingWithoutOverridingRelevance() throws SQLException {
        Path db = tempDir.resolve("ranking.db");
        try (KnowledgeMemoryService service = openServiceWithEmbedder(db, constantEmbedder())) {
            service.ingest("doc-a.md", "策略 alpha", "s", epochOf(2024, 1, 1));
            service.ingest("doc-b.md", "策略 beta gamma delta", "s", epochOf(2024, 1, 1));
            List<KbHit> before = service.search("策略", 10);
            assertEquals(2, before.size());
            String firstDoc = before.get(0).docKey();
            String secondDoc = before.get(1).docKey();
            assertFalse(firstDoc.equals(secondDoc));

            assertEquals(1, service.setAuthority("default", firstDoc, 0.0d));
            updateChunkConfidence(db, firstDoc, 0.0d);
            List<KbHit> after = service.search("策略", 10);
            assertEquals(2, after.size());
            assertEquals(secondDoc, after.get(0).docKey());
            assertEquals(firstDoc, after.get(1).docKey());
            assertTrue(after.get(0).score() > after.get(1).score());
            assertEquals(0.0d, after.get(1).authority());
            assertEquals(0.0d, after.get(1).confidence());

            service.ingest("relevant.md", "retry strategy maximum retries five", "s");
            service.ingest("irrelevant.md", "unrelated content about caching layers", "s");
            service.setAuthority("default", "relevant.md", 0.0d);
            service.setAuthority("default", "irrelevant.md", 1.0d);
            List<KbHit> relevanceHits = service.search("retry strategy", 10);
            int relevantIndex = -1;
            int irrelevantIndex = -1;
            for (int i = 0; i < relevanceHits.size(); i++) {
                if ("relevant.md".equals(relevanceHits.get(i).docKey())) {
                    relevantIndex = i;
                } else if ("irrelevant.md".equals(relevanceHits.get(i).docKey())) {
                    irrelevantIndex = i;
                }
            }
            assertTrue(relevantIndex >= 0 && irrelevantIndex >= 0);
            assertTrue(relevantIndex < irrelevantIndex, "高权威低相关不应压过低权威高相关资料");
        }
    }

    @Test
    void searchOptionsFilterByMinAuthorityAndMinConfidence() throws SQLException {
        Path db = tempDir.resolve("thresholds.db");
        try (KnowledgeMemoryService service = openService(db)) {
            service.ingest("high.md", "支付重试策略。高权威文档额外补充：令牌桶限流算法与漏桶算法对比分析以及服务端限流实现细节说明。", "s");
            service.ingest("low.md", "支付重试策略。低权威文档额外补充：布隆过滤器原理与缓存穿透解决方案及分布式锁实现细节说明。", "s");
            service.setAuthority("default", "low.md", 0.2d);
            updateChunkConfidence(db, "low.md", 0.3d);

            List<KbHit> byAuthority = service.search("支付重试策略", 10,
                    new SearchOptions("default", false, true, 0.5d, 0.0d));
            assertTrue(byAuthority.stream().anyMatch(hit -> "high.md".equals(hit.docKey())));
            assertTrue(byAuthority.stream().noneMatch(hit -> "low.md".equals(hit.docKey())));
            List<KbHit> byConfidence = service.search("支付重试策略", 10,
                    new SearchOptions("default", false, true, 0.0d, 0.5d));
            assertTrue(byConfidence.stream().anyMatch(hit -> "high.md".equals(hit.docKey())));
            assertTrue(byConfidence.stream().noneMatch(hit -> "low.md".equals(hit.docKey())));
            List<KbHit> all = service.search("支付重试策略", 10);
            assertTrue(all.stream().anyMatch(hit -> "low.md".equals(hit.docKey())
                    && hit.authority() == 0.2d && hit.confidence() == 0.3d));
            assertThrows(IllegalArgumentException.class,
                    () -> new SearchOptions("default", false, true, -0.1d, 0.0d));
            assertThrows(IllegalArgumentException.class,
                    () -> new SearchOptions("default", false, true, 0.0d, 1.1d));
        }
    }

    @Test
    void confirmAndConfirmDocUpdateConfidenceAndLastVerifiedAt() throws SQLException {
        Path db = tempDir.resolve("confirm.db");
        try (KnowledgeMemoryService service = openService(db)) {
            service.ingest("a.md", "支付模块重试策略说明。", "s");
            KbHit hit = findHit(service, "支付模块重试策略", "a.md");
            long chunkId = hit.chunkId();
            updateChunkConfidence(db, "a.md", 0.5d);
            assertTrue(service.confirm(chunkId));
            KbHit confirmed = findHit(service, "支付模块重试策略", "a.md");
            assertEquals(0.55d, confirmed.confidence(), 0.0001d);
            assertNotNull(confirmed.lastVerifiedAt());
            assertTrue(service.confirm(chunkId));
            assertEquals(0.6d, findHit(service, "支付模块重试策略", "a.md").confidence(), 0.0001d);
            updateChunkConfidence(db, "a.md", 0.98d);
            assertTrue(service.confirm(chunkId));
            assertEquals(1.0d, findHit(service, "支付模块重试策略", "a.md").confidence(), 0.0001d);
            assertTrue(service.confirm(chunkId));
            assertEquals(1.0d, findHit(service, "支付模块重试策略", "a.md").confidence(), 0.0001d);
            assertFalse(service.confirm(999_999L));
            assertEquals(0, service.confirmDoc("default", "not-exists.md"));
            assertTrue(service.recentEvents("default", 100).stream()
                    .filter(event -> "chunk.confirmed".equals(event.action())).count() >= 4);
            assertTrue(service.verifyProvenance(null).ok());
        }
        Path db2 = tempDir.resolve("confirm-doc.db");
        try (KnowledgeMemoryService service = openService(db2, 10, null)) {
            service.ingest("multi.md", "第一段支付重试策略说明内容。第二段支付重试策略说明内容。", "s");
            int active = countActiveChunks(db2, "multi.md");
            assertTrue(active >= 2);
            updateChunkConfidence(db2, "multi.md", 0.5d);
            assertEquals(active, service.confirmDoc("default", "multi.md"));
            List<KbHit> hits = service.search("支付重试策略", 20);
            assertTrue(hits.stream().anyMatch(h -> "multi.md".equals(h.docKey())
                    && h.confidence() > 0.5d && h.lastVerifiedAt() != null));
        }
    }

    @Test
    void renewRestoresExpiredDocumentAndClearsTtl() throws SQLException {
        Path db = tempDir.resolve("renew.db");
        try (KnowledgeMemoryService service = openServiceWithTtl(db, 1)) {
            long now = System.currentTimeMillis();
            service.ingest("a.md", "缓存策略：使用本地缓存并设置过期时间。", "s", now);
            long future = now + 2 * 86_400_000L;
            assertEquals(1, service.sweepExpired(future));
            assertTrue(service.search("缓存策略", 5).isEmpty());
            assertEquals("expired", selectChunkStatus(db, "a.md", "本地缓存"));

            assertTrue(service.renew("default", "a.md", 5));
            assertEquals("active", selectDocStatus(db, "a.md"));
            assertEquals("active", selectChunkStatus(db, "a.md", "本地缓存"));
            Long validTo = selectDocValidTo(db, "a.md");
            assertNotNull(validTo);
            assertTrue(validTo > System.currentTimeMillis() + 4 * 86_400_000L);
            List<KbHit> restored = service.search("缓存策略", 5);
            assertTrue(restored.stream().anyMatch(hit -> "a.md".equals(hit.docKey())
                    && "active".equals(hit.status())));
            assertTrue(service.verifyProvenance(null).ok());
            assertTrue(service.recentEvents("default", 100).stream()
                    .anyMatch(event -> "doc.renewed".equals(event.action())));
            assertTrue(service.recentEvents("default", 100).stream()
                    .anyMatch(event -> "chunk.restored".equals(event.action())));

            assertTrue(service.renew("default", "a.md", 0));
            assertNull(selectDocValidTo(db, "a.md"));
            assertFalse(service.renew("default", "not-exists.md", 5));
            assertTrue(service.verifyProvenance(null).ok());
        }
    }

    @Test
    void ttlBySourceOverridesDefaultAndFallsBack() throws SQLException {
        Path db = tempDir.resolve("ttl-source.db");
        long day = 86_400_000L;
        long before = System.currentTimeMillis() - 1000;
        try (KnowledgeMemoryService service = openServiceWithTtlBySource(db, 1,
                Map.of("manual", 5, "forever", 0))) {
            long docTime = epochOf(2024, 1, 1);
            service.ingest("manual.md", "手动来源：令牌桶限流策略。", "manual", docTime);
            service.ingest("other.md", "其他来源：布隆过滤器缓存穿透。", "other", docTime);
            service.ingest("forever.md", "永久来源：幂等设计唯一单号。", "forever", docTime);
            service.ingest("nullsrc.md", "无来源说明：熔断降级策略。", null, docTime);
            long after = System.currentTimeMillis() + 1000;
            Long manual = selectDocValidTo(db, "manual.md");
            Long other = selectDocValidTo(db, "other.md");
            Long forever = selectDocValidTo(db, "forever.md");
            Long nullSource = selectDocValidTo(db, "nullsrc.md");
            assertNotNull(manual);
            assertTrue(manual > before + 4 * day && manual < after + 6 * day);
            assertNotNull(other);
            assertTrue(other > before + day / 2 && other < after + 2 * day);
            assertNull(forever);
            assertNotNull(nullSource);
            assertTrue(nullSource > before + day / 2 && nullSource < after + 2 * day);
        }
    }

    @Test
    void archiveExpiredMovesToArchivedWithThresholdAndIsIdempotent() throws SQLException {
        Path db = tempDir.resolve("archive.db");
        long day = 86_400_000L;
        try (KnowledgeMemoryService service = openServiceWithTtl(db, 1)) {
            long now = System.currentTimeMillis();
            service.ingest("a.md", "缓存策略：本地缓存过期归档说明。", "s", now);
            long future = now + 2 * day;
            assertEquals(1, service.sweepExpired(future));
            assertEquals(0, service.archiveExpired(future, 5));
            assertThrows(IllegalArgumentException.class, () -> service.archiveExpired(future, -1));
            assertEquals(1, service.archiveExpired(future, 0));
            assertEquals("archived", selectDocStatus(db, "a.md"));
            assertEquals("archived", selectScopedChunkStatus(db, "default", "a.md", "本地缓存"));
            assertEquals(0, service.archiveExpired(future, 0));
            assertTrue(service.search("缓存策略", 5).isEmpty());
            assertTrue(service.recentEvents("default", 100).stream()
                    .anyMatch(event -> "doc.archived".equals(event.action())));
            assertTrue(service.recentEvents("default", 100).stream()
                    .anyMatch(event -> "chunk.archived".equals(event.action())));
            assertTrue(service.verifyProvenance(null).ok());
        }
    }

    @Test
    void compactArchivesSourceWithBacklinksAndSkipsDiskReconcile() throws Exception {
        Path root = tempDir.resolve("compact-docs");
        Files.createDirectories(root);
        Path file = root.resolve("topic.md");
        String content = "支付模块重试策略：采用指数退避，最大重试 5 次。\n幂等设计：使用唯一业务单号保证安全。";
        Files.writeString(file, content, StandardCharsets.UTF_8);
        Path db = tempDir.resolve("compact.db");
        try (KnowledgeMemoryService service = openService(db, 30, null)) {
            service.syncDirectory(root);
            assertTrue(service.search("指数退避 重试", 10).stream()
                    .anyMatch(hit -> "topic.md".equals(hit.docKey())));
            assertEquals("topic.md#compact", service.compact("default", "topic.md", 200));
            assertEquals("archived", selectDocStatus(db, "topic.md"));
            assertEquals("archived", selectScopedChunkStatus(db, "default", "topic.md", "指数退避"));
            List<KbHit> activeHits = service.search("指数退避", 10);
            assertTrue(activeHits.stream().anyMatch(hit -> "topic.md#compact".equals(hit.docKey())
                    && "active".equals(hit.status())));
            assertTrue(activeHits.stream().noneMatch(hit -> "topic.md".equals(hit.docKey())));
            KbHit summaryHit = activeHits.stream()
                    .filter(hit -> "topic.md#compact".equals(hit.docKey())).findFirst().orElseThrow();
            List<MergeSource> sources = service.listMergeSources(summaryHit.chunkId());
            assertEquals(2, sources.size());
            for (MergeSource source : sources) {
                assertEquals("topic.md", source.docKey());
                assertEquals("archived", source.status());
                assertFalse(source.text().isEmpty());
                assertTrue(source.startOffset() >= 0);
                assertTrue(source.endOffset() > source.startOffset());
                assertTrue(source.lineStart() >= 1);
                assertTrue(source.lineEnd() >= source.lineStart());
            }
            List<KbHit> history = service.search("指数退避", 10,
                    new SearchOptions("default", true, true));
            assertTrue(history.stream().anyMatch(hit -> "topic.md".equals(hit.docKey())
                    && "archived".equals(hit.status())));
            assertTrue(service.verifyProvenance(root).ok());
            assertTrue(service.delete("default", "topic.md#compact"));
            assertTrue(service.listMergeSources(summaryHit.chunkId()).isEmpty());
            assertTrue(service.verifyProvenance(root).ok());
            assertNull(service.compact("default", "not-exists.md", 100));
            assertThrows(IllegalArgumentException.class, () -> service.compact("default", "topic.md", 0));
        }
    }

    @Test
    void compactSupportsCustomSummarizerTruncationAndDeterminism() {
        Path db = tempDir.resolve("compact-custom.db");
        try (KnowledgeMemoryService service = openService(db)) {
            service.ingest("custom.md", "自定义压缩源文档：支付重试策略与幂等设计。", "s");
            assertEquals("custom.md#compact",
                    service.compact("default", "custom.md", 6, texts -> "0123456789"));
            List<KbHit> hits = service.search("012345", 10);
            assertTrue(hits.stream().anyMatch(hit -> "custom.md#compact".equals(hit.docKey())
                    && "012345".equals(hit.text())));
            assertTrue(service.verifyProvenance(null).ok());

            String duplicate = "第一句令牌桶限流策略说明。第二句布隆过滤器缓存穿透说明。";
            service.ingest("scope-a", "dup.md", duplicate, "s");
            service.ingest("scope-b", "dup.md", duplicate, "s");
            assertEquals("dup.md#compact", service.compact("scope-a", "dup.md", 12));
            assertEquals("dup.md#compact", service.compact("scope-b", "dup.md", 12));
            KbHit hitA = service.search("令牌桶", 10, SearchOptions.of("scope-a")).stream()
                    .filter(hit -> "dup.md#compact".equals(hit.docKey())).findFirst().orElseThrow();
            KbHit hitB = service.search("令牌桶", 10, SearchOptions.of("scope-b")).stream()
                    .filter(hit -> "dup.md#compact".equals(hit.docKey())).findFirst().orElseThrow();
            assertFalse(hitA.text().isEmpty());
            assertTrue(hitA.text().length() <= 12);
            assertEquals(hitA.text(), hitB.text());
            assertTrue(service.verifyProvenance(null).ok());
        }
    }

    @Test
    void ruleCrudUpsertScopeIsolationAndSoftDelete() {
        Path db = tempDir.resolve("rules.db");
        try (KnowledgeMemoryService service = openService(db)) {
            RuleEntry created = service.putRule("default", "language", "回答使用中文", "preference");
            assertTrue(created.id() > 0);
            assertEquals("default", created.scope());
            assertEquals("language", created.key());
            assertEquals("回答使用中文", created.content());
            assertEquals("preference", created.category());
            assertEquals(1.0d, created.authority());
            assertEquals("active", created.status());
            assertTrue(created.createdAt() > 0);
            assertTrue(created.updatedAt() >= created.createdAt());
            RuleEntry fetched = service.getRule("default", "language");
            assertNotNull(fetched);
            assertEquals(created.id(), fetched.id());
            assertEquals(1, service.listRules("default", null).size());
            assertEquals(1, service.listRules("default", "preference").size());
            assertTrue(service.listRules("default", "other").isEmpty());

            RuleEntry updated = service.putRule("default", "language", "回答使用中文并引用出处", "preference");
            assertEquals(created.id(), updated.id());
            assertEquals(created.createdAt(), updated.createdAt());
            assertEquals("回答使用中文并引用出处", updated.content());
            assertEquals(1, service.listRules("default", null).size());
            assertTrue(updated.updatedAt() >= created.updatedAt());

            RuleEntry projectRule = service.putRule("proj-a", "language", "Reply in English", "preference");
            assertFalse(created.id() == projectRule.id());
            assertEquals("回答使用中文并引用出处", service.getRule("default", "language").content());
            assertEquals("Reply in English", service.getRule("proj-a", "language").content());
            assertEquals(1, service.listRules("default", null).size());
            assertEquals(1, service.listRules("proj-a", null).size());

            assertTrue(service.deleteRule("default", "language"));
            assertFalse(service.deleteRule("default", "language"));
            assertFalse(service.deleteRule("default", "missing"));
            RuleEntry archived = service.getRule("default", "language");
            assertNotNull(archived);
            assertEquals("archived", archived.status());
            assertTrue(service.listRules("default", null).isEmpty());
            assertTrue(service.matchRules("default", "请按 language 配置").isEmpty());
            RuleEntry reactivated = service.putRule("default", "language", "重新启用中文回答", "preference");
            assertEquals(created.id(), reactivated.id());
            assertEquals("active", reactivated.status());
            assertEquals(1, service.listRules("default", null).size());

            assertTrue(service.recentEvents("default", 100).stream()
                    .anyMatch(event -> "rule.put".equals(event.action())));
            assertTrue(service.recentEvents("default", 100).stream()
                    .anyMatch(event -> "rule.deleted".equals(event.action())));
            assertTrue(service.recentEvents("proj-a", 100).stream()
                    .anyMatch(event -> "rule.put".equals(event.action())));
            assertThrows(IllegalArgumentException.class, () -> service.putRule("default", "  ", "x", "c"));
            assertThrows(NullPointerException.class, () -> service.putRule("default", "k", null, "c"));
            assertTrue(service.verifyProvenance(null).ok());
        }
    }

    @Test
    void matchRulesWholeTokenSortingAndIsolation() {
        Path db = tempDir.resolve("rule-match.db");
        try (KnowledgeMemoryService service = openService(db)) {
            service.putRule("default", "java", "java rule", "lang");
            service.putRule("default", "javascript", "js rule", "lang");
            service.putRule("default", "重试策略", "retry rule", "cn");
            assertTrue(service.matchRules("default", "Use JAVA in production").stream()
                    .anyMatch(rule -> "java".equals(rule.key())));
            List<RuleEntry> jsOnly = service.matchRules("default", "Use javascript here");
            assertEquals(1, jsOnly.size());
            assertEquals("javascript", jsOnly.get(0).key());
            List<RuleEntry> single = service.matchRules("default", "请按重试策略执行");
            assertEquals(1, single.size());
            assertEquals("重试策略", single.get(0).key());
            List<RuleEntry> all = service.matchRules("default", "请按重试策略执行，javascript 与 JAVA");
            assertEquals(3, all.size());
            assertEquals("javascript", all.get(0).key());
            assertEquals(4, all.get(1).key().length());
            assertEquals(4, all.get(2).key().length());
            assertTrue(service.matchRules("default", "unrelated text").isEmpty());
            assertTrue(service.matchRules("proj-b", "java javascript 重试策略").isEmpty());
            assertTrue(service.search("java", 5).isEmpty());
            assertTrue(service.verifyProvenance(null).ok());
        }
    }

    @Test
    void buildContextAppliesRulesRecencyCitationsAndBudget() {
        Path db = tempDir.resolve("context.db");
        long now = epochOf(2025, 1, 1);
        try (KnowledgeMemoryService service = openService(db)) {
            service.putRule("default", "cache", "缓存必须设置过期时间", "rule");
            long recentTime = now - 86_400_000L;
            long oldTime = now - 800L * 86_400_000L;
            service.ingest("old.md",
                    "缓存策略 旧版说明：单机内存映射与定时刷新机制，适用于早期低并发部署场景。", "s", oldTime);
            service.ingest("recent.md",
                    "缓存策略 新版说明：两级缓存结合本地淘汰算法，提供完善监控指标与容量配置指引。", "s", recentTime);

            ContextBundle bundle = service.buildContext("default", "cache 缓存策略", 500, now);
            assertEquals(1, bundle.appliedRules().size());
            assertEquals("cache", bundle.appliedRules().get(0).key());
            assertTrue(bundle.text().contains("规则[cache]: 缓存必须设置过期时间"));
            assertFalse(bundle.truncated());
            assertFalse(bundle.citations().isEmpty());
            assertEquals("recent.md", bundle.citations().get(0).docKey());
            assertTrue(bundle.text().contains("[1] recent.md:"));
            ContextCitation first = bundle.citations().get(0);
            assertEquals("default", first.scope());
            assertEquals("active", first.status());
            assertEquals(1.0d, first.authority());
            assertEquals(1.0d, first.confidence());
            assertFalse(first.conflict());
            assertTrue(first.lineStart() >= 1);
            assertTrue(first.lineEnd() >= first.lineStart());
            assertTrue(first.docTime() > 0);
            assertTrue(first.score() > 0);
            assertTrue(bundle.usedTokens() > 0);
            assertTrue(bundle.usedTokens() <= 500);
            assertTrue(bundle.pendingConflictChunkIds().isEmpty());
            ContextCitation oldCitation = bundle.citations().stream()
                    .filter(citation -> "old.md".equals(citation.docKey())).findFirst().orElseThrow();
            assertTrue(first.score() > oldCitation.score(), "新近文档应排在老旧文档之前");

            ContextBundle tight = service.buildContext("default", "cache 缓存策略", 15, now);
            assertTrue(tight.usedTokens() <= 15);
            assertTrue(tight.truncated());
            assertEquals(1, tight.appliedRules().size());
            assertTrue(tight.citations().isEmpty());
            ContextBundle zero = service.buildContext("default", "cache 缓存策略", 0, now);
            assertEquals("", zero.text());
            assertTrue(zero.citations().isEmpty());
            assertFalse(zero.truncated());
            assertEquals(0, zero.usedTokens());
            ContextBundle blank = service.buildContext("default", "   ", 100, now);
            assertEquals("", blank.text());
            assertFalse(blank.truncated());
        }
    }

    @Test
    void buildContextDownweightsConflictsAndReportsPendingIds() {
        Path db = tempDir.resolve("context-conflict.db");
        long now = epochOf(2024, 12, 1);
        long day = 86_400_000L;
        try (KnowledgeMemoryService service = openService(db)) {
            service.ingest("old.md", "缓存穿透的解决方案：使用布隆过滤器。", "s", now - 2 * day);
            service.ingest("new.md", "缓存击穿的解决方案：使用互斥锁。", "s", now - day);
            List<KbHit> hits = service.search("缓存 解决方案", 10);
            assertTrue(hits.stream().anyMatch(KbHit::conflict));
            ContextBundle bundle = service.buildContext("default", "缓存 解决方案", 500, now);
            assertFalse(bundle.pendingConflictChunkIds().isEmpty());
            assertTrue(bundle.citations().stream().anyMatch(ContextCitation::conflict));
            for (ContextCitation citation : bundle.citations()) {
                if (citation.conflict()) {
                    KbHit hit = hits.stream()
                            .filter(candidate -> candidate.chunkId() == citation.chunkId())
                            .findFirst().orElseThrow();
                    assertTrue(citation.score() < hit.score(), "冲突块应被降权");
                    assertTrue(bundle.pendingConflictChunkIds().contains(citation.chunkId()));
                }
            }
            assertTrue(bundle.text().contains("待确认冲突"));
            ContextBundle other = service.buildContext("proj-x", "缓存 解决方案", 500, now);
            assertEquals("", other.text());
            assertTrue(other.citations().isEmpty());
            assertFalse(other.truncated());
        }
    }

    @Test
    void sessionKvCrudTtlExpiryAndScopeIsolation() throws SQLException {
        Path db = tempDir.resolve("session.db");
        try (KnowledgeMemoryService service = openService(db)) {
            long before = System.currentTimeMillis();
            SessionValue created = service.putSessionValue("default", "s1", "topic", "缓存策略", null);
            assertEquals("default", created.scope());
            assertEquals("s1", created.sessionKey());
            assertEquals("topic", created.key());
            assertEquals("缓存策略", created.value());
            assertNull(created.expiresAt());
            assertTrue(created.updatedAt() >= before);
            assertNotNull(service.getSessionValue("default", "s1", "topic"));
            assertEquals("缓存策略", service.getSessionValue("default", "s1", "topic").value());

            SessionValue updated = service.putSessionValue(" default ", " s1 ", "topic", "更新缓存策略", 60L);
            assertEquals("default", updated.scope());
            assertEquals("s1", updated.sessionKey());
            assertEquals("更新缓存策略", updated.value());
            assertNotNull(updated.expiresAt());
            assertTrue(updated.expiresAt() > before + 50_000L);
            assertEquals("更新缓存策略", service.getSessionValue("default", "s1", "topic").value());

            assertNull(service.putSessionValue("default", "s1", "lang", "中文", 0L).expiresAt());
            assertNull(service.putSessionValue("default", "s1", "negttl", "永久", -5L).expiresAt());

            service.putSessionValue("proj-a", "s1", "topic", "A 项目策略", null);
            service.putSessionValue("default", "s2", "topic", "另一个会话", null);
            assertEquals("更新缓存策略", service.getSessionValue("default", "s1", "topic").value());
            assertEquals("A 项目策略", service.getSessionValue("proj-a", "s1", "topic").value());
            assertEquals("另一个会话", service.getSessionValue("default", "s2", "topic").value());
            assertEquals(3, service.listSessionValues("default", "s1").size());
            assertEquals(1, service.listSessionValues("proj-a", "s1").size());
            assertEquals(1, service.listSessionValues("default", "s2").size());

            assertTrue(service.deleteSessionValue("default", "s1", "negttl"));
            assertFalse(service.deleteSessionValue("default", "s1", "negttl"));
            assertNull(service.getSessionValue("default", "s1", "negttl"));

            updateSessionExpiresAt(db, "default", "s1", "topic", 1L);
            assertNull(service.getSessionValue("default", "s1", "topic"));
            assertEquals(0, countSessionRows(db, "default", "s1", "topic"));

            service.putSessionValue("default", "s1", "topic", "再次写入", 60L);
            updateSessionExpiresAt(db, "default", "s1", "topic", 1L);
            assertEquals(1, service.listSessionValues("default", "s1").size());
            assertEquals(1, service.sweepExpiredSessionValues(System.currentTimeMillis()));
            assertEquals(0, countSessionRows(db, "default", "s1", "topic"));
            assertEquals(0, service.sweepExpiredSessionValues(System.currentTimeMillis()));

            assertThrows(IllegalArgumentException.class,
                    () -> service.putSessionValue("default", "  ", "k", "v", null));
            assertThrows(IllegalArgumentException.class,
                    () -> service.putSessionValue("default", "s1", "  ", "v", null));
            assertThrows(NullPointerException.class,
                    () -> service.putSessionValue("default", "s1", "k", null, null));
            assertTrue(service.search("缓存策略", 5).isEmpty());
            assertTrue(service.verifyProvenance(null).ok());
        }
    }

    @Test
    void searchWithLogRecordFeedbackAndListLogs() {
        Path db = tempDir.resolve("retrieval-log.db");
        try (KnowledgeMemoryService service = openService(db)) {
            service.ingest("pay.md", "支付模块重试策略：最大重试 5 次。", "s");
            service.ingest("idem.md", "幂等设计使用唯一业务单号。", "s");

            SearchResponse first = service.searchWithLog("default", "支付模块重试策略", 5,
                    SearchOptions.of("default"));
            assertTrue(first.logId() > 0);
            assertFalse(first.hits().isEmpty());
            List<Long> firstHitIds = first.hits().stream().map(KbHit::chunkId).toList();
            List<RetrievalLogEntry> logs = service.listRetrievalLogs("default", 10);
            assertEquals(1, logs.size());
            RetrievalLogEntry entry = logs.get(0);
            assertEquals(first.logId(), entry.id());
            assertEquals("default", entry.scope());
            assertEquals("支付模块重试策略", entry.query());
            assertEquals(firstHitIds, entry.hitChunkIds());
            assertTrue(entry.usedChunkIds().isEmpty());
            assertNull(entry.rating());
            assertTrue(entry.createdAt() > 0);

            long firstChunkId = firstHitIds.get(0);
            assertTrue(service.recordFeedback(first.logId(), List.of(firstChunkId), 5));
            RetrievalLogEntry afterFeedback = service.listRetrievalLogs("default", 10).get(0);
            assertEquals(List.of(firstChunkId), afterFeedback.usedChunkIds());
            assertEquals(5, afterFeedback.rating());
            assertTrue(service.recordFeedback(first.logId(), null, 4));
            RetrievalLogEntry afterRatingOnly = service.listRetrievalLogs("default", 10).get(0);
            assertEquals(List.of(firstChunkId), afterRatingOnly.usedChunkIds());
            assertEquals(4, afterRatingOnly.rating());
            assertFalse(service.recordFeedback(999_999L, List.of(1L), 5));

            SearchResponse second = service.searchWithLog("default", "幂等设计", 3, null);
            SearchResponse scoped = service.searchWithLog("proj-a", "支付模块重试策略", 3, null);
            assertTrue(scoped.logId() > second.logId());
            List<RetrievalLogEntry> defLogs = service.listRetrievalLogs("default", 10);
            assertEquals(2, defLogs.size());
            assertEquals(second.logId(), defLogs.get(0).id());
            assertEquals("幂等设计", defLogs.get(0).query());
            assertEquals(1, service.listRetrievalLogs("default", 1).size());
            assertEquals(second.logId(), service.listRetrievalLogs("default", 1).get(0).id());
            assertEquals(1, service.listRetrievalLogs("proj-a", 10).size());
            assertEquals(scoped.logId(), service.listRetrievalLogs("proj-a", 10).get(0).id());
            assertTrue(service.listRetrievalLogs("default", 0).isEmpty());
            assertThrows(IllegalArgumentException.class, () -> service.listRetrievalLogs("  ", 10));
            assertTrue(service.verifyProvenance(null).ok());
        }
    }

    @Test
    void evaluateComputesRecallAndStaleMixRate() {
        Path db = tempDir.resolve("evaluate.db");
        try (KnowledgeMemoryService service = openService(db)) {
            service.ingest("expected.md", "支付模块重试策略：最大重试 5 次。", "s", epochOf(2024, 6, 1));
            service.ingest("legacy-plan.md", "旧方案说明：支付重试策略仍为固定间隔重试与手工处理方式。", "s",
                    epochOf(2024, 1, 1));
            service.ingest("idem.md", "幂等设计使用唯一业务单号。", "s", epochOf(2024, 6, 1));

            List<EvalCase> cases = List.of(
                    new EvalCase("支付重试策略", Set.of("expected.md"), Set.of("legacy-plan.md")),
                    new EvalCase("幂等设计", Set.of("expected-idem.md"), Set.of()));
            EvalReport report = service.evaluate("default", cases, 5);
            assertEquals(2, report.totalCases());
            assertEquals(1.0d, report.cases().get(0).recall(), 0.0001d);
            assertTrue(report.cases().get(0).hitDocKeys().contains("expected.md"));
            assertTrue(report.cases().get(0).hitDocKeys().contains("legacy-plan.md"));
            assertTrue(report.cases().get(0).staleMixRate() > 0.0d);
            assertEquals(0.0d, report.cases().get(1).recall(), 0.0001d);
            assertEquals(0.0d, report.cases().get(1).staleMixRate(), 0.0001d);
            assertEquals((report.cases().get(0).recall() + report.cases().get(1).recall()) / 2,
                    report.avgRecall(), 0.0001d);
            assertEquals(report.cases().get(0).staleMixRate() / 2, report.avgStaleMixRate(), 0.0001d);

            EvalReport emptyExpectation = service.evaluate("default",
                    List.of(new EvalCase("支付重试策略", Set.of(), Set.of("legacy-plan.md"))), 5);
            assertEquals(1.0d, emptyExpectation.cases().get(0).recall(), 0.0001d);
            assertTrue(emptyExpectation.cases().get(0).staleMixRate() > 0.0d);

            EvalReport emptyCases = service.evaluate("default", List.of(), 5);
            assertEquals(0, emptyCases.totalCases());
            assertEquals(0.0d, emptyCases.avgRecall(), 0.0001d);
            assertEquals(0.0d, emptyCases.avgStaleMixRate(), 0.0001d);
            assertTrue(emptyCases.cases().isEmpty());

            EvalReport otherScope = service.evaluate("proj-x",
                    List.of(new EvalCase("支付重试策略", Set.of(), Set.of("legacy-plan.md"))), 5);
            assertEquals(1.0d, otherScope.cases().get(0).recall(), 0.0001d);
            assertEquals(0.0d, otherScope.cases().get(0).staleMixRate(), 0.0001d);
            assertTrue(otherScope.cases().get(0).hitDocKeys().isEmpty());
            assertThrows(NullPointerException.class, () -> service.evaluate("default", null, 5));
            assertTrue(service.verifyProvenance(null).ok());
        }
    }

    @Test
    void graphFrontmatterExtractionRelationsScopeAndDeleteCleanup() {
        Path db = tempDir.resolve("graph.db");
        long t1 = epochOf(2024, 1, 1);
        try (KnowledgeMemoryService service = openService(db)) {
            service.ingest("default", "a.md", "---\nentities: 支付模块:module, 重试策略\n---\n支付模块重试策略说明。",
                    "s", t1);
            service.ingest("default", "b.md",
                    "---\nentities:\n  - 支付模块:module\n  - Redis\n---\n缓存与支付模块协作说明。", "s", t1);
            List<Long> paymentChunks = service.relatedChunks("default", "支付模块", 10);
            assertEquals(2, paymentChunks.size());
            List<Long> retryChunks = service.relatedChunks("default", "重试策略", 10);
            assertEquals(1, retryChunks.size());
            assertTrue(service.relatedEntities("default", "支付模块").isEmpty());

            long relationId = service.relateEntities("default", "支付模块", "uses", "Redis", paymentChunks.get(0));
            assertTrue(relationId > 0);
            List<EntityEntry> neighbors = service.relatedEntities("default", "支付模块");
            assertEquals(1, neighbors.size());
            assertEquals("Redis", neighbors.get(0).name());
            assertEquals("concept", neighbors.get(0).type());
            List<EntityEntry> reverse = service.relatedEntities("default", "Redis");
            assertTrue(reverse.stream().anyMatch(entity -> "支付模块".equals(entity.name())
                    && "module".equals(entity.type())));

            service.ingest("proj-a", "a.md", "---\nentities: 支付模块:module\n---\n项目 A 专属支付模块文档内容。",
                    "s", t1);
            assertEquals(1, service.relatedChunks("proj-a", "支付模块", 10).size());
            assertEquals(2, service.relatedChunks("default", "支付模块", 10).size());
            assertTrue(service.relatedChunks("proj-b", "支付模块", 10).isEmpty());
            assertTrue(service.relatedEntities("proj-a", "支付模块").stream()
                    .noneMatch(entity -> "Redis".equals(entity.name())));

            long projChunkId = service.relatedChunks("proj-a", "支付模块", 10).get(0);
            assertTrue(service.addEntityToChunk("proj-a", projChunkId, "RateLimit", null));
            assertTrue(service.relatedChunks("proj-a", "RateLimit", 10).contains(projChunkId));
            assertFalse(service.addEntityToChunk("proj-a", 999_999L, "X", "concept"));
            assertThrows(IllegalArgumentException.class,
                    () -> service.relateEntities("proj-a", "A", "r", "B", 999_999L));
            assertTrue(service.recentEvents("default", 100).stream()
                    .anyMatch(event -> "entity.linked".equals(event.action())));
            assertTrue(service.recentEvents("default", 100).stream()
                    .anyMatch(event -> "entity.related".equals(event.action())));

            assertTrue(service.delete("default", "b.md"));
            assertEquals(1, service.relatedChunks("default", "支付模块", 10).size());
            assertTrue(service.relatedChunks("default", "Redis", 10).isEmpty());
            assertTrue(service.verifyProvenance(null).ok());
        }
    }

    @Test
    void searchExpandGraphAddsRelatedChunksOnlyWhenEnabled() {
        Path db = tempDir.resolve("graph-expand.db");
        EmbeddingFunction graphEmbedder = text -> {
            float[] vector = new float[64];
            String content = text == null ? "" : text;
            if (content.contains("seedterm")) {
                vector[0] = 1f;
            } else if (content.contains("target doc")) {
                vector[0] = -1f;
            } else {
                vector[1] = 1f;
            }
            return vector;
        };
        try (KnowledgeMemoryService service = openServiceWithEmbedder(db, graphEmbedder)) {
            long t1 = epochOf(2024, 1, 1);
            service.ingest("default", "seed.md", "---\nentities: graph-topic\n---\nseedterm 种子文档内容说明。",
                    "s", t1);
            service.ingest("default", "target.md", "---\nentities: graph-topic\n---\ntarget doc 关联目标文档内容说明。",
                    "s", t1);
            for (int i = 0; i < 22; i++) {
                service.ingest("default", "filler-" + i + ".md",
                        "filler content token" + i + " alpha" + (i * 7) + " beta" + (i * 11)
                                + " gamma" + (i * 13) + " delta" + (i * 17), "s", t1);
            }
            List<KbHit> defaultHits = service.search("seedterm", 5);
            assertFalse(defaultHits.isEmpty());
            assertTrue(defaultHits.stream().anyMatch(hit -> "seed.md".equals(hit.docKey())));
            assertTrue(defaultHits.stream().noneMatch(hit -> "target.md".equals(hit.docKey())));
            SearchOptions expand = new SearchOptions("default", false, true, 0.0d, 0.0d, true);
            List<KbHit> expanded = service.search("seedterm", 5, expand);
            assertTrue(expanded.stream().anyMatch(hit -> "target.md".equals(hit.docKey())));
            assertTrue(service.verifyProvenance(null).ok());
        }
    }

    @Test
    void verifyProvenanceDetectsGraphOrphans() throws SQLException {
        Path db = tempDir.resolve("graph-orphan.db");
        try (KnowledgeMemoryService service = openService(db)) {
            service.ingest("a.md", "图谱孤儿检查说明文档。", "s");
            long chunkId = service.search("图谱孤儿检查", 5).get(0).chunkId();
            assertTrue(service.addEntityToChunk("default", chunkId, "GraphEntity", "concept"));
            try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + db.toAbsolutePath());
                 PreparedStatement ps = connection.prepareStatement(
                         "SELECT id FROM entity WHERE scope = 'default' AND name = 'GraphEntity'");
                 ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next());
                long entityId = rs.getLong(1);
                try (PreparedStatement orphanLink = connection.prepareStatement(
                        "INSERT INTO chunk_entity(chunk_id, entity_id) VALUES (999999, ?)")) {
                    orphanLink.setLong(1, entityId);
                    orphanLink.executeUpdate();
                }
                try (PreparedStatement badSource = connection.prepareStatement(
                        "INSERT INTO entity_relation(scope, from_entity_id, to_entity_id, relation, source_chunk_id, "
                                + "created_at) VALUES ('default', ?, ?, 'self', 999999, 1)")) {
                    badSource.setLong(1, entityId);
                    badSource.setLong(2, entityId);
                    badSource.executeUpdate();
                }
                try (PreparedStatement badEntities = connection.prepareStatement(
                        "INSERT INTO entity_relation(scope, from_entity_id, to_entity_id, relation, source_chunk_id, "
                                + "created_at) VALUES ('default', 777777, 888888, 'bad', NULL, 1)")) {
                    badEntities.executeUpdate();
                }
            }
            ProvenanceReport report = service.verifyProvenance(null);
            assertFalse(report.ok());
            assertTrue(report.problems().stream().anyMatch(problem -> problem.contains("chunk_entity 存在孤儿行")));
            assertTrue(report.problems().stream().anyMatch(problem -> problem.contains("entity_relation 存在孤儿实体引用")));
            assertTrue(report.problems().stream().anyMatch(problem -> problem.contains("source_chunk_id 失效")));
        }
    }

    @Test
    void verifyProvenanceDetectsActiveChunkDocumentAndConflictStateProblems() throws SQLException {
        Path db = tempDir.resolve("verify-state.db");
        try (KnowledgeMemoryService service = openService(db)) {
            service.ingest("a.md", "支付模块重试策略：最大重试 5 次。", "s", epochOf(2024, 1, 1));
            service.ingest("old.md", "缓存穿透的解决方案：使用布隆过滤器。", "s", epochOf(2024, 1, 1));
            service.ingest("new.md", "缓存击穿的解决方案：使用互斥锁。", "s", epochOf(2024, 6, 1));
            assertFalse(service.listPendingConflicts("default").isEmpty());
            try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + db.toAbsolutePath());
                 Statement st = connection.createStatement()) {
                st.executeUpdate("UPDATE doc SET status = 'superseded' WHERE doc_key = 'a.md'");
                st.executeUpdate("UPDATE chunk SET status = 'superseded' "
                        + "WHERE doc_key = 'old.md' AND text LIKE '%布隆过滤器%'");
                st.executeUpdate("INSERT INTO conflict(scope, new_chunk_id, old_chunk_id, reason, status, created_at) "
                        + "VALUES ('default', (SELECT id FROM chunk WHERE doc_key = 'a.md' LIMIT 1), "
                        + "(SELECT id FROM chunk WHERE doc_key = 'a.md' LIMIT 1), 'manual', 'bogus', 1)");
                st.executeUpdate("INSERT INTO entity_relation(scope, from_entity_id, to_entity_id, relation, "
                        + "source_chunk_id, created_at) VALUES ('proj-x', 1, 2, 'rel', NULL, 1)");
                st.executeUpdate("INSERT INTO entity(scope, name, type, created_at) VALUES ('default', 'E1', 'concept', 1)");
                st.executeUpdate("INSERT INTO entity(scope, name, type, created_at) VALUES ('default', 'E2', 'concept', 1)");
                st.executeUpdate("UPDATE entity_relation SET from_entity_id = "
                        + "(SELECT id FROM entity WHERE name = 'E1' LIMIT 1), to_entity_id = "
                        + "(SELECT id FROM entity WHERE name = 'E2' LIMIT 1) WHERE relation = 'rel'");
            }
            ProvenanceReport report = service.verifyProvenance(null);
            assertFalse(report.ok());
            assertTrue(report.problems().stream().anyMatch(p -> p.contains("所属文档非 active")));
            assertTrue(report.problems().stream().anyMatch(p -> p.contains("pending conflict 引用非 active 知识点")));
            assertTrue(report.problems().stream().anyMatch(p -> p.contains("conflict 状态非法")));
            assertTrue(report.problems().stream().anyMatch(p -> p.contains("entity_relation 作用域与实体不一致")));
        }
    }

    @Test
    void fullFeatureRegressionAcrossLifecycle() {
        Path db = tempDir.resolve("full-regression.db");
        try (KnowledgeMemoryService service = openService(db)) {
            service.ingest("default", "base.md",
                    "---\nauthority: 0.8\nentities: 支付模块:module\n---\n"
                            + "支付模块重试策略：采用指数退避，最大重试 5 次。",
                    "manual", epochOf(2024, 1, 1));
            service.putRule("default", "review", "回答必须引用出处", "process");
            assertTrue(service.search("支付模块重试策略", 5).stream()
                    .anyMatch(hit -> "base.md".equals(hit.docKey())));

            service.putSessionValue("default", "s1", "topic", "支付重试", null);
            assertEquals("支付重试", service.getSessionValue("default", "s1", "topic").value());

            long chunkId = service.relatedChunks("default", "支付模块", 5).get(0);
            assertTrue(service.addEntityToChunk("default", chunkId, "RetryPolicy", "concept"));
            service.relateEntities("default", "支付模块", "uses", "RetryPolicy", chunkId);
            assertEquals(1, service.relatedEntities("default", "支付模块").stream()
                    .filter(entity -> "RetryPolicy".equals(entity.name())).count());

            ContextBundle bundle = service.buildContext("default", "review 支付模块重试策略", 300);
            assertEquals("review", bundle.appliedRules().get(0).key());
            assertFalse(bundle.citations().isEmpty());
            SearchResponse logged = service.searchWithLog("default", "支付模块重试策略", 5,
                    SearchOptions.of("default"));
            assertTrue(service.recordFeedback(logged.logId(),
                    List.of(logged.hits().get(0).chunkId()), 5));
            assertEquals(1, service.listRetrievalLogs("default", 10).size());
            EvalReport report = service.evaluate("default",
                    List.of(new EvalCase("支付模块重试策略", Set.of("base.md"), Set.of())), 5);
            assertEquals(1.0d, report.cases().get(0).recall(), 0.0001d);

            assertTrue(service.confirm(chunkId));
            service.ingest("default", "old-cache.md", "缓存穿透的解决方案：使用布隆过滤器。", "manual",
                    epochOf(2024, 1, 1));
            service.ingest("default", "new-cache.md", "缓存击穿的解决方案：使用互斥锁。", "manual",
                    epochOf(2024, 6, 1));
            ConflictEntry conflict = service.listPendingConflicts("default").get(0);
            assertTrue(service.resolveConflict(conflict.id(), "new_wins", "tester"));
            assertTrue(service.renew("default", "base.md", 30));
            assertEquals("base.md#compact", service.compact("default", "base.md", 100));
            assertTrue(service.verifyProvenance(null).ok());
            assertFalse(service.recentEvents("default", 100).isEmpty());
        }
    }

    @Test
    void autoConfigurationRegistersService() {
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(KnowledgeMemoryAutoConfiguration.class))
                .withBean(EmbeddingFunction.class, () -> fakeEmbedder(64))
                .withPropertyValues(
                        "knowledge-memory.db-path=" + tempDir.resolve("auto.db"),
                        "knowledge-memory.dim=64")
                .run(context -> {
                    assertTrue(context.containsBean("knowledgeMemoryService"));
                    KnowledgeMemoryService service = context.getBean(KnowledgeMemoryService.class);
                    service.ingest("a.md", "自动装配注册的知识库服务", "test");
                    assertFalse(service.search("自动装配", 3).isEmpty());
                });
    }

    @Test
    void bundledNativeExtensionLoadsOnSupportedPlatform() {
        String arch = System.getProperty("os.arch", "").toLowerCase();
        assumeTrue(arch.equals("amd64") || arch.equals("x86_64") || arch.equals("aarch64") || arch.equals("arm64"),
                "当前 CPU 架构无内嵌 sqlite-vec 扩展，跳过");
        Path db = tempDir.resolve("native.db");
        try (KnowledgeMemoryService service = openService(db)) {
            assertTrue(service.isVec0Enabled());
            service.ingest("a.md", "支付模块重试策略最大重试 5 次", "s");
            assertFalse(service.search("重试策略", 3).isEmpty());
        }
    }

    @Test
    void invalidExtensionFallsBackToCosineScan() {
        Path db = tempDir.resolve("fallback.db");
        try (KnowledgeMemoryService service = openService(db, 800, tempDir.resolve("not-exists/vec0.dll").toString())) {
            assertFalse(service.isVec0Enabled());
            service.ingest("a.md", "支付模块重试策略最大重试 5 次", "s");
            assertFalse(service.search("重试策略", 3).isEmpty());
        }
    }

}
