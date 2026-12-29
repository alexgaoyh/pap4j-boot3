package cn.net.pap.knowledge.memory.service;

import cn.net.pap.knowledge.memory.dto.ProvenanceReport;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * 出处校验：快照指纹、偏移回链、三类索引一致性与磁盘源文件对账。
 */
final class ProvenanceVerifier {

    private static final Logger log = LoggerFactory.getLogger(ProvenanceVerifier.class);
    private static final String STATUS_ACTIVE = "active";
    private static final String SOURCE_COMPACT = "compact";

    private final JdbcTemplate jdbcTemplate;
    private final boolean vec0;

    /**
     * 创建出处校验器。
     *
     * @param jdbcTemplate JDBC 模板
     * @param vec0         是否启用 vec0
     */
    ProvenanceVerifier(JdbcTemplate jdbcTemplate, boolean vec0) {
        this.jdbcTemplate = jdbcTemplate;
        this.vec0 = vec0;
    }

    /**
     * 执行出处校验。
     *
     * @param root 可选的源文档根目录
     * @return 校验报告
     */
    ProvenanceReport verify(Path root) {
        List<String> problems = new ArrayList<>();
        List<VerifyDoc> docs = jdbcTemplate.query(
                "SELECT id, doc_key, content, content_hash, status, source FROM doc",
                (rs, rowNum) -> new VerifyDoc(rs.getLong(1), rs.getString(2), rs.getString(3),
                        rs.getString(4), rs.getString(5), rs.getString(6)));
        int checkedDocs = 0;
        for (VerifyDoc doc : docs) {
            checkedDocs++;
            if (!MemorySupport.sha256(doc.content()).equals(doc.contentHash())) {
                problems.add("doc.content_hash 不一致: docKey=" + doc.docKey() + ", docId=" + doc.id());
            }
        }
        List<VerifyChunk> chunks = jdbcTemplate.query(
                "SELECT c.id, c.doc_id, c.doc_key, c.text, c.text_hash, c.start_offset, c.end_offset, "
                        + "c.scope, d.scope, d.content "
                        + "FROM chunk c LEFT JOIN doc d ON d.id = c.doc_id",
                (rs, rowNum) -> new VerifyChunk(rs.getLong(1), rs.getLong(2), rs.getString(3), rs.getString(4),
                        rs.getString(5), rs.getInt(6), rs.getInt(7), rs.getString(8), rs.getString(9),
                        rs.getString(10)));
        int checkedChunks = 0;
        for (VerifyChunk chunk : chunks) {
            checkedChunks++;
            if (chunk.content() == null) {
                problems.add("chunk " + chunk.id() + " 无所属文档: docId=" + chunk.docId());
                continue;
            }
            if (!Objects.equals(chunk.scope(), chunk.docScope())) {
                problems.add("chunk " + chunk.id() + " scope 与所属文档不一致: docKey=" + chunk.docKey());
            }
            if (chunk.start() < 0 || chunk.end() > chunk.content().length() || chunk.start() > chunk.end()) {
                problems.add("chunk " + chunk.id() + " 偏移越界: [" + chunk.start() + "," + chunk.end() + ") docKey="
                        + chunk.docKey());
            } else if (!chunk.content().substring(chunk.start(), chunk.end()).strip()
                    .equals(chunk.text().strip())) {
                problems.add("chunk " + chunk.id() + " 偏移回链不一致: docKey=" + chunk.docKey());
            }
            if (!MemorySupport.sha256(chunk.text()).equals(chunk.textHash())) {
                problems.add("chunk " + chunk.id() + " text_hash 不一致: docKey=" + chunk.docKey());
            }
        }
        problems.addAll(jdbcTemplate.query(
                "SELECT c.id, c.doc_key FROM chunk c JOIN doc d ON d.id = c.doc_id "
                        + "WHERE c.status = 'active' AND d.status <> 'active'",
                (rs, rowNum) -> "active chunk " + rs.getLong(1) + " 所属文档非 active: docKey="
                        + rs.getString(2)));
        checkIndexConsistency(problems);
        checkAuxiliaryTables(problems);
        if (root != null) {
            checkDiskFiles(root, docs, problems);
        }
        return new ProvenanceReport(checkedDocs, checkedChunks, problems);
    }

    private void checkAuxiliaryTables(List<String> problems) {
        List<Long> badEvents = jdbcTemplate.queryForList(
                "SELECT id FROM event_log WHERE action IS NULL OR trim(action) = '' OR scope IS NULL "
                        + "OR trim(scope) = '' OR ts IS NULL", Long.class);
        for (Long eventId : badEvents) {
            problems.add("event_log 记录字段不完整: id=" + eventId);
        }
        List<Long> danglingConflicts = jdbcTemplate.queryForList(
                "SELECT id FROM conflict WHERE status = 'pending' AND ("
                        + "new_chunk_id NOT IN (SELECT id FROM chunk) OR old_chunk_id NOT IN (SELECT id FROM chunk))",
                Long.class);
        for (Long conflictId : danglingConflicts) {
            problems.add("conflict 待确认记录引用不存在的知识点: id=" + conflictId);
        }
        problems.addAll(jdbcTemplate.query(
                "SELECT id, status FROM conflict WHERE status IS NULL OR status NOT IN ('pending', 'resolved')",
                (rs, rowNum) -> "conflict 状态非法: id=" + rs.getLong(1) + ", status=" + rs.getString(2)));
        List<Long> pendingInactive = jdbcTemplate.queryForList(
                "SELECT cf.id FROM conflict cf JOIN chunk nc ON nc.id = cf.new_chunk_id "
                        + "JOIN chunk oc ON oc.id = cf.old_chunk_id WHERE cf.status = 'pending' "
                        + "AND (nc.status <> 'active' OR oc.status <> 'active')",
                Long.class);
        for (Long conflictId : pendingInactive) {
            problems.add("pending conflict 引用非 active 知识点: id=" + conflictId);
        }
        List<Long> mergeOrphans = jdbcTemplate.queryForList(
                "SELECT m.summary_chunk_id FROM chunk_merge m "
                        + "LEFT JOIN chunk sc ON sc.id = m.summary_chunk_id "
                        + "LEFT JOIN chunk oc ON oc.id = m.source_chunk_id "
                        + "WHERE sc.id IS NULL OR oc.id IS NULL", Long.class);
        for (Long mergeOrphan : mergeOrphans) {
            problems.add("chunk_merge 存在孤儿行: summary_chunk_id=" + mergeOrphan);
        }
        List<Long> badRules = jdbcTemplate.queryForList(
                "SELECT id FROM rule WHERE rule_key IS NULL OR trim(rule_key) = '' OR scope IS NULL "
                        + "OR trim(scope) = '' OR content IS NULL OR status IS NULL", Long.class);
        for (Long ruleId : badRules) {
            problems.add("rule 记录字段不完整: id=" + ruleId);
        }
        Long badSessionRows = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM session_kv WHERE scope IS NULL OR trim(scope) = '' "
                        + "OR session_key IS NULL OR trim(session_key) = '' "
                        + "OR kv_key IS NULL OR trim(kv_key) = '' OR value IS NULL", Long.class);
        if (badSessionRows != null && badSessionRows > 0) {
            problems.add("session_kv 存在字段不完整记录: count=" + badSessionRows);
        }
        List<Long> badRetrievalLogs = jdbcTemplate.queryForList(
                "SELECT id FROM retrieval_log WHERE scope IS NULL OR trim(scope) = '' OR query IS NULL",
                Long.class);
        for (Long logId : badRetrievalLogs) {
            problems.add("retrieval_log 记录字段不完整: id=" + logId);
        }
        List<Long> badChunkEntities = jdbcTemplate.queryForList(
                "SELECT ce.chunk_id FROM chunk_entity ce LEFT JOIN chunk c ON c.id = ce.chunk_id "
                        + "LEFT JOIN entity e ON e.id = ce.entity_id WHERE c.id IS NULL OR e.id IS NULL",
                Long.class);
        for (Long chunkId : badChunkEntities) {
            problems.add("chunk_entity 存在孤儿行: chunk_id=" + chunkId);
        }
        List<Long> badRelations = jdbcTemplate.queryForList(
                "SELECT r.id FROM entity_relation r LEFT JOIN entity f ON f.id = r.from_entity_id "
                        + "LEFT JOIN entity t ON t.id = r.to_entity_id WHERE f.id IS NULL OR t.id IS NULL",
                Long.class);
        for (Long relationId : badRelations) {
            problems.add("entity_relation 存在孤儿实体引用: id=" + relationId);
        }
        List<Long> staleRelationSources = jdbcTemplate.queryForList(
                "SELECT id FROM entity_relation WHERE source_chunk_id IS NOT NULL "
                        + "AND source_chunk_id NOT IN (SELECT id FROM chunk)", Long.class);
        for (Long relationId : staleRelationSources) {
            problems.add("entity_relation source_chunk_id 失效: id=" + relationId);
        }
        List<Long> scopeMismatchRelations = jdbcTemplate.queryForList(
                "SELECT r.id FROM entity_relation r JOIN entity f ON f.id = r.from_entity_id "
                        + "JOIN entity t ON t.id = r.to_entity_id WHERE r.scope <> f.scope OR r.scope <> t.scope",
                Long.class);
        for (Long relationId : scopeMismatchRelations) {
            problems.add("entity_relation 作用域与实体不一致: id=" + relationId);
        }
    }

    private void checkIndexConsistency(List<String> problems) {
        Set<Long> activeIds = new HashSet<>(jdbcTemplate.queryForList(
                "SELECT id FROM chunk WHERE status = 'active'", Long.class));
        Set<Long> vecIds = new HashSet<>(jdbcTemplate.queryForList("SELECT chunk_id FROM chunk_vec", Long.class));
        for (Long id : activeIds) {
            if (!vecIds.contains(id)) {
                problems.add("active chunk " + id + " 缺少 chunk_vec 向量行");
            }
        }
        for (Long id : vecIds) {
            if (!activeIds.contains(id)) {
                problems.add("chunk_vec 存在孤儿行: chunk_id=" + id);
            }
        }
        Set<Long> ftsIds = new HashSet<>(jdbcTemplate.queryForList("SELECT rowid FROM chunk_fts", Long.class));
        for (Long id : activeIds) {
            if (!ftsIds.contains(id)) {
                problems.add("active chunk " + id + " 缺少 chunk_fts 行");
            }
        }
        for (Long id : ftsIds) {
            if (!activeIds.contains(id)) {
                problems.add("chunk_fts 存在孤儿行: rowid=" + id);
            }
        }
        if (vec0) {
            Set<Long> vec0Ids = new HashSet<>(jdbcTemplate.queryForList(
                    "SELECT chunk_id FROM chunk_vec0", Long.class));
            for (Long id : activeIds) {
                if (!vec0Ids.contains(id)) {
                    problems.add("active chunk " + id + " 缺少 chunk_vec0 行");
                }
            }
            for (Long id : vec0Ids) {
                if (!activeIds.contains(id)) {
                    problems.add("chunk_vec0 存在孤儿行: chunk_id=" + id);
                }
            }
        }
    }

    private void checkDiskFiles(Path root, List<VerifyDoc> docs, List<String> problems) {
        Path base = root.toAbsolutePath().normalize();
        for (VerifyDoc doc : docs) {
            if (!STATUS_ACTIVE.equals(doc.status()) || SOURCE_COMPACT.equals(doc.source())) {
                continue;
            }
            Path file = base.resolve(doc.docKey());
            if (!Files.isRegularFile(file)) {
                problems.add("源文件不存在: docKey=" + doc.docKey());
                continue;
            }
            try {
                String diskContent = MemorySupport.normalizeContent(
                        Files.readString(file, StandardCharsets.UTF_8));
                if (!MemorySupport.sha256(diskContent).equals(doc.contentHash())) {
                    problems.add("源文件已变更未重新入库: docKey=" + doc.docKey());
                }
            } catch (IOException e) {
                log.error("读取源文件失败: {}", file, e);
                problems.add("源文件读取失败: docKey=" + doc.docKey());
            }
        }
    }

    /**
     * 出处校验用文档行。
     */
    private record VerifyDoc(long id, String docKey, String content, String contentHash, String status,
                             String source) {
    }

    /**
     * 出处校验用知识点行。
     */
    private record VerifyChunk(long id, long docId, String docKey, String text, String textHash,
                               int start, int end, String scope, String docScope, String content) {
    }

}
