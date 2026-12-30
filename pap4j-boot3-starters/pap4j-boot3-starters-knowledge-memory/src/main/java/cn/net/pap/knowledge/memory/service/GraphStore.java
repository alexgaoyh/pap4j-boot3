package cn.net.pap.knowledge.memory.service;

import cn.net.pap.knowledge.memory.dto.EntityEntry;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * 知识图谱存储：实体、块关联、实体关系与图扩展候选。
 */
final class GraphStore {

    private static final String ACTOR_SYSTEM = "system";
    private static final String ACTOR_API = "api";
    private static final String ACTION_ENTITY_LINKED = "entity.linked";
    private static final String ACTION_ENTITY_RELATED = "entity.related";

    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate transactionTemplate;
    private final EventLogStore eventLogStore;

    /**
     * 创建图谱存储。
     *
     * @param jdbcTemplate        JDBC 模板
     * @param transactionTemplate 事务模板
     * @param eventLogStore       事件日志存储
     */
    GraphStore(JdbcTemplate jdbcTemplate, TransactionTemplate transactionTemplate, EventLogStore eventLogStore) {
        this.jdbcTemplate = jdbcTemplate;
        this.transactionTemplate = transactionTemplate;
        this.eventLogStore = eventLogStore;
    }

    /**
     * 解析文档 frontmatter entities 并关联到块。
     *
     * @param scope    作用域
     * @param content  文档全文
     * @param chunkIds 文档知识点主键列表
     * @param docKey   文档逻辑标识
     */
    void linkEntitiesFromContent(String scope, String content, List<Long> chunkIds, String docKey) {
        if (chunkIds.isEmpty()) {
            return;
        }
        List<EntityRef> refs = parseEntities(content);
        if (refs.isEmpty()) {
            return;
        }
        for (EntityRef ref : refs) {
            long entityId = ensureEntity(scope, ref.name(), ref.type());
            int linked = 0;
            for (Long chunkId : chunkIds) {
                linked += jdbcTemplate.update(
                        "INSERT OR IGNORE INTO chunk_entity(chunk_id, entity_id) VALUES (?, ?)",
                        chunkId, entityId);
            }
            if (linked > 0) {
                eventLogStore.record(scope, ACTOR_SYSTEM, ACTION_ENTITY_LINKED, "entity",
                        String.valueOf(entityId), EventLogStore.payload("docKey", docKey,
                                "entityName", ref.name(), "entityType", ref.type(), "chunks", linked));
            }
        }
    }

    /**
     * 显式将实体关联到知识点。
     *
     * @param scope      作用域
     * @param chunkId    知识点主键
     * @param entityName 实体名称
     * @param entityType 实体类型
     * @return true 表示关联成功
     */
    boolean addEntityToChunk(String scope, long chunkId, String entityName, String entityType) {
        String name = requireNonBlank(entityName, "entityName");
        String type = entityType == null || entityType.isBlank() ? "concept" : entityType.trim();
        Boolean linked = transactionTemplate.execute(status -> {
            Long count = jdbcTemplate.queryForObject(
                    "SELECT count(*) FROM chunk WHERE id = ? AND scope = ?", Long.class, chunkId, scope);
            if (count == null || count == 0) {
                return false;
            }
            long entityId = ensureEntity(scope, name, type);
            int inserted = jdbcTemplate.update(
                    "INSERT OR IGNORE INTO chunk_entity(chunk_id, entity_id) VALUES (?, ?)", chunkId, entityId);
            if (inserted > 0) {
                eventLogStore.record(scope, ACTOR_API, ACTION_ENTITY_LINKED, "entity",
                        String.valueOf(entityId), EventLogStore.payload("entityName", name,
                                "entityType", type, "chunkId", chunkId));
            }
            return true;
        });
        return Boolean.TRUE.equals(linked);
    }

    /**
     * 建立实体关系。
     *
     * @param scope         作用域
     * @param fromName      起点实体名称
     * @param relation      关系名
     * @param toName        终点实体名称
     * @param sourceChunkId 来源知识点主键
     * @return 新建关系主键
     */
    long relateEntities(String scope, String fromName, String relation, String toName, Long sourceChunkId) {
        String from = requireNonBlank(fromName, "fromName");
        String rel = requireNonBlank(relation, "relation");
        String to = requireNonBlank(toName, "toName");
        Long relationId = transactionTemplate.execute(status -> {
            if (sourceChunkId != null) {
                Long count = jdbcTemplate.queryForObject(
                        "SELECT count(*) FROM chunk WHERE id = ? AND scope = ?",
                        Long.class, sourceChunkId, scope);
                if (count == null || count == 0) {
                    throw new IllegalArgumentException("sourceChunkId 不存在或作用域不匹配: " + sourceChunkId);
                }
            }
            long fromId = ensureEntityByName(scope, from);
            long toId = ensureEntityByName(scope, to);
            long now = System.currentTimeMillis();
            List<Long> ids = jdbcTemplate.query(
                    "INSERT INTO entity_relation(scope, from_entity_id, to_entity_id, relation, source_chunk_id, "
                            + "created_at) VALUES (?, ?, ?, ?, ?, ?) RETURNING id",
                    ps -> {
                        ps.setString(1, scope);
                        ps.setLong(2, fromId);
                        ps.setLong(3, toId);
                        ps.setString(4, rel);
                        if (sourceChunkId == null) {
                            ps.setNull(5, java.sql.Types.INTEGER);
                        } else {
                            ps.setLong(5, sourceChunkId);
                        }
                        ps.setLong(6, now);
                    },
                    (rs, rowNum) -> rs.getLong(1));
            if (ids.isEmpty()) {
                throw new IllegalStateException("插入 entity_relation 未返回自增主键");
            }
            long newRelationId = ids.get(0);
            eventLogStore.record(scope, ACTOR_API, ACTION_ENTITY_RELATED, "entity_relation",
                    String.valueOf(newRelationId), EventLogStore.payload("from", from, "relation", rel,
                            "to", to, "sourceChunkId", sourceChunkId));
            return newRelationId;
        });
        return relationId == null ? 0L : relationId;
    }

    /**
     * 查询实体关联的活跃知识点主键列表。
     *
     * @param scope      作用域
     * @param entityName 实体名称
     * @param limit      返回条数上限
     * @return 活跃知识点主键列表
     */
    List<Long> relatedChunks(String scope, String entityName, int limit) {
        String name = requireNonBlank(entityName, "entityName");
        if (limit <= 0) {
            return List.of();
        }
        long now = System.currentTimeMillis();
        return jdbcTemplate.query(
                "SELECT DISTINCT ce.chunk_id FROM chunk_entity ce "
                        + "JOIN entity e ON e.id = ce.entity_id "
                        + "JOIN chunk c ON c.id = ce.chunk_id "
                        + "JOIN doc d ON d.id = c.doc_id "
                        + "WHERE e.scope = ? AND e.name = ? AND c.scope = ? AND c.status = 'active' "
                        + "AND (c.valid_to IS NULL OR c.valid_to > ?) AND d.status = 'active' "
                        + "AND (d.valid_to IS NULL OR d.valid_to > ?) ORDER BY ce.chunk_id LIMIT ?",
                (rs, rowNum) -> rs.getLong(1), scope, name, scope, now, now, limit);
    }

    /**
     * 查询实体的一跳关系邻居实体。
     *
     * @param scope      作用域
     * @param entityName 实体名称
     * @return 一跳关系邻居实体列表
     */
    List<EntityEntry> relatedEntities(String scope, String entityName) {
        String name = requireNonBlank(entityName, "entityName");
        return jdbcTemplate.query(
                "SELECT DISTINCT e.id, e.scope, e.name, e.type, e.created_at FROM entity e WHERE e.scope = ? "
                        + "AND e.id NOT IN (SELECT id FROM entity WHERE scope = ? AND name = ?) "
                        + "AND (e.id IN (SELECT r.to_entity_id FROM entity_relation r "
                        + "JOIN entity f ON f.id = r.from_entity_id WHERE f.scope = ? AND f.name = ?) "
                        + "OR e.id IN (SELECT r.from_entity_id FROM entity_relation r "
                        + "JOIN entity t ON t.id = r.to_entity_id WHERE t.scope = ? AND t.name = ?)) "
                        + "ORDER BY e.id",
                (rs, rowNum) -> new EntityEntry(rs.getLong(1), rs.getString(2), rs.getString(3),
                        rs.getString(4), rs.getLong(5)),
                scope, scope, name, scope, name, scope, name);
    }

    /**
     * 清理知识点关联的图谱数据，并将指向这些知识点为来源的关系来源置空。
     *
     * @param chunkIds 知识点主键列表
     */
    void cleanupForChunks(List<Long> chunkIds) {
        if (chunkIds.isEmpty()) {
            return;
        }
        for (Long chunkId : chunkIds) {
            jdbcTemplate.update("DELETE FROM chunk_entity WHERE chunk_id = ?", chunkId);
            jdbcTemplate.update("UPDATE entity_relation SET source_chunk_id = NULL WHERE source_chunk_id = ?",
                    chunkId);
        }
    }

    /**
     * 基于种子块关联实体做一跳图谱扩展，返回活跃知识点候选主键列表。
     * 候选顺序：**先一跳关联实体的知识点**（真正的图谱扩展，按文档时间新的优先），
     * 再种子实体自身的兄弟知识点（按关联实体数降序、文档时间降序）补足；
     * 只按主键排序会让名额被最早入库的块占满，而只取种子实体自身的块则会把关联实体永远挤在名额之外。
     *
     * @param scope        作用域，可为 null（跨全部作用域）
     * @param seedChunkIds 种子知识点主键列表
     * @param limit        返回条数上限
     * @param now          当前时间
     * @return 扩展候选知识点主键列表
     */
    List<Long> expandGraphCandidateIds(String scope, List<Long> seedChunkIds, int limit, long now) {
        if (seedChunkIds.isEmpty() || limit <= 0) {
            return List.of();
        }
        String seedIn = placeholders(seedChunkIds.size());
        List<Object> seedArgs = new ArrayList<>(seedChunkIds);
        String scopeCondition = "";
        if (scope != null) {
            scopeCondition = " AND e.scope = ?";
            seedArgs.add(scope);
        }
        List<Long> seedEntityIds = jdbcTemplate.queryForList(
                "SELECT DISTINCT ce.entity_id FROM chunk_entity ce JOIN entity e ON e.id = ce.entity_id "
                        + "WHERE ce.chunk_id IN (" + seedIn + ")" + scopeCondition,
                Long.class, seedArgs.toArray());
        if (seedEntityIds.isEmpty()) {
            return List.of();
        }
        String entityIn = placeholders(seedEntityIds.size());
        List<Object> relationArgs = new ArrayList<>(seedEntityIds);
        relationArgs.addAll(seedEntityIds);
        List<Long> relatedEntityIds = jdbcTemplate.queryForList(
                "SELECT DISTINCT to_entity_id FROM entity_relation WHERE from_entity_id IN (" + entityIn + ") "
                        + "UNION SELECT DISTINCT from_entity_id FROM entity_relation WHERE to_entity_id IN ("
                        + entityIn + ")",
                Long.class, relationArgs.toArray());
        Set<Long> seedEntitySet = new LinkedHashSet<>(seedEntityIds);
        List<Long> relatedOnly = relatedEntityIds.stream().filter(id -> !seedEntitySet.contains(id)).toList();

        Set<Long> result = new LinkedHashSet<>();
        if (!relatedOnly.isEmpty()) {
            result.addAll(chunksByEntities(scope, relatedOnly, limit, now, false));
        }
        if (result.size() < limit) {
            result.addAll(chunksByEntities(scope, seedEntityIds, limit, now, true));
        }
        return result.stream().limit(limit).toList();
    }

    /**
     * 按实体主键集合查询活跃知识点主键。
     *
     * @param scope      作用域，可为 null
     * @param entityIds  实体主键集合，不能为空
     * @param limit      条数上限
     * @param now        当前时间
     * @param byDensity  true 按「关联实体数降序」优先，false 按「文档时间降序」优先
     * @return 活跃知识点主键列表
     */
    private List<Long> chunksByEntities(String scope, List<Long> entityIds, int limit, long now, boolean byDensity) {
        String entityIn = placeholders(entityIds.size());
        List<Object> args = new ArrayList<>(entityIds);
        args.add(now);
        args.add(now);
        String chunkScopeCondition = "";
        if (scope != null) {
            chunkScopeCondition = " AND c.scope = ?";
            args.add(scope);
        }
        args.add(limit);
        String orderBy = byDensity
                ? " ORDER BY count(DISTINCT ce.entity_id) DESC, d.doc_time DESC, ce.chunk_id ASC"
                : " ORDER BY d.doc_time DESC, count(DISTINCT ce.entity_id) DESC, ce.chunk_id ASC";
        return jdbcTemplate.queryForList(
                "SELECT ce.chunk_id FROM chunk_entity ce JOIN chunk c ON c.id = ce.chunk_id "
                        + "JOIN doc d ON d.id = c.doc_id WHERE ce.entity_id IN (" + entityIn + ") "
                        + "AND c.status = 'active' AND (c.valid_to IS NULL OR c.valid_to > ?) "
                        + "AND d.status = 'active' AND (d.valid_to IS NULL OR d.valid_to > ?)"
                        + chunkScopeCondition + " GROUP BY ce.chunk_id" + orderBy + " LIMIT ?",
                Long.class, args.toArray());
    }

    private long ensureEntityByName(String scope, String name) {
        List<Long> existing = jdbcTemplate.queryForList(
                "SELECT id FROM entity WHERE scope = ? AND name = ? ORDER BY id LIMIT 1",
                Long.class, scope, name);
        if (!existing.isEmpty()) {
            return existing.get(0);
        }
        return ensureEntity(scope, name, "concept");
    }

    private long ensureEntity(String scope, String name, String type) {
        List<Long> existing = jdbcTemplate.queryForList(
                "SELECT id FROM entity WHERE scope = ? AND name = ? AND type = ? LIMIT 1",
                Long.class, scope, name, type);
        if (!existing.isEmpty()) {
            return existing.get(0);
        }
        long now = System.currentTimeMillis();
        List<Long> ids = jdbcTemplate.query(
                "INSERT INTO entity(scope, name, type, created_at) VALUES (?, ?, ?, ?) RETURNING id",
                ps -> {
                    ps.setString(1, scope);
                    ps.setString(2, name);
                    ps.setString(3, type);
                    ps.setLong(4, now);
                },
                (rs, rowNum) -> rs.getLong(1));
        if (ids.isEmpty()) {
            throw new IllegalStateException("插入 entity 未返回自增主键");
        }
        return ids.get(0);
    }

    private static String placeholders(int count) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < count; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append('?');
        }
        return sb.toString();
    }

    private static List<EntityRef> parseEntities(String content) {
        String block = FrontmatterSupport.extractFrontmatterBlock(content);
        if (block == null) {
            return List.of();
        }
        List<EntityRef> result = new ArrayList<>();
        boolean inList = false;
        for (String line : block.split("\n")) {
            String trimmed = line.trim();
            if (inList) {
                if (trimmed.startsWith("-")) {
                    addEntityRef(result, trimmed.substring(1));
                    continue;
                }
                inList = false;
            }
            int colon = trimmed.indexOf(':');
            if (colon <= 0) {
                continue;
            }
            if (!"entities".equalsIgnoreCase(trimmed.substring(0, colon).trim())) {
                continue;
            }
            String value = trimmed.substring(colon + 1).trim();
            if (value.isEmpty()) {
                inList = true;
            } else {
                for (String part : value.replace("[", "").replace("]", "").split("[,;]")) {
                    addEntityRef(result, part);
                }
            }
        }
        return result;
    }

    private static void addEntityRef(List<EntityRef> result, String raw) {
        String value = raw.trim();
        if (value.length() >= 2) {
            char first = value.charAt(0);
            char last = value.charAt(value.length() - 1);
            if ((first == '"' && last == '"') || (first == '\'' && last == '\'')) {
                value = value.substring(1, value.length() - 1).trim();
            }
        }
        if (value.isEmpty()) {
            return;
        }
        String name = value;
        String type = "concept";
        int separator = value.indexOf(':');
        if (separator < 0) {
            separator = value.indexOf('：');
        }
        if (separator > 0 && separator < value.length() - 1) {
            String candidateName = value.substring(0, separator).trim();
            String candidateType = value.substring(separator + 1).trim();
            if (!candidateName.isEmpty() && !candidateType.isEmpty()) {
                name = candidateName;
                type = candidateType;
            }
        }
        EntityRef ref = new EntityRef(name, type);
        if (!result.contains(ref)) {
            result.add(ref);
        }
    }

    private static String requireNonBlank(String value, String name) {
        Objects.requireNonNull(value, name);
        String trimmed = value.trim();
        if (trimmed.isEmpty()) {
            throw new IllegalArgumentException(name + " 不能为空");
        }
        return trimmed;
    }

    /**
     * 从 frontmatter entities 解析出的实体引用。
     *
     * @param name 实体名称
     * @param type 实体类型
     */
    private record EntityRef(String name, String type) {
    }

}
