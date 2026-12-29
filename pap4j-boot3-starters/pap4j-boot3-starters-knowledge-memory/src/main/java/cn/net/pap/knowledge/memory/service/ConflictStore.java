package cn.net.pap.knowledge.memory.service;

import cn.net.pap.knowledge.memory.dto.ConflictEntry;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.List;

/**
 * 冲突记录存储与裁决：支持 new_wins / old_wins / keep_both 与自动关闭悬挂冲突。
 */
final class ConflictStore {

    private static final String ACTOR_SYSTEM = "system";
    private static final String ACTOR_API = "api";
    private static final String STATUS_ACTIVE = "active";
    private static final String STATUS_SUPERSEDED = "superseded";
    private static final String ACTION_CONFLICT_RESOLVED = "conflict.resolved";
    private static final String CONFLICT_STATUS_PENDING = "pending";
    private static final String CONFLICT_STATUS_RESOLVED = "resolved";
    private static final String POLICY_NEW_WINS = "new_wins";
    private static final String POLICY_OLD_WINS = "old_wins";
    private static final String POLICY_KEEP_BOTH = "keep_both";
    private static final int CONFLICT_TEXT_LIMIT = 120;

    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate transactionTemplate;
    private final EventLogStore eventLogStore;
    private final ChunkLifecycle chunkLifecycle;

    /**
     * 创建冲突存储。
     *
     * @param jdbcTemplate        JDBC 模板
     * @param transactionTemplate 事务模板
     * @param eventLogStore       事件日志存储
     * @param chunkLifecycle      知识点生命周期管理器
     */
    ConflictStore(JdbcTemplate jdbcTemplate, TransactionTemplate transactionTemplate,
                  EventLogStore eventLogStore, ChunkLifecycle chunkLifecycle) {
        this.jdbcTemplate = jdbcTemplate;
        this.transactionTemplate = transactionTemplate;
        this.eventLogStore = eventLogStore;
        this.chunkLifecycle = chunkLifecycle;
    }

    /**
     * 写入 pending 冲突（同 scope 同 new/old 对去重）。
     *
     * @param scope      作用域
     * @param newChunkId 新知识点主键
     * @param oldChunkId 旧知识点主键
     * @param reason     判定原因
     * @param now        当前时间
     * @return 冲突主键
     */
    long insertConflictIfAbsent(String scope, long newChunkId, long oldChunkId, String reason, long now) {
        Long activeCount = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM chunk WHERE id IN (?, ?) AND status = 'active'",
                Long.class, newChunkId, oldChunkId);
        if (activeCount == null || activeCount < 2) {
            return -1L;
        }
        List<Long> existing = jdbcTemplate.queryForList(
                "SELECT id FROM conflict WHERE scope = ? AND new_chunk_id = ? AND old_chunk_id = ? "
                        + "AND status = 'pending' LIMIT 1",
                Long.class, scope, newChunkId, oldChunkId);
        if (!existing.isEmpty()) {
            return existing.get(0);
        }
        List<Long> ids = jdbcTemplate.query(
                "INSERT INTO conflict(scope, new_chunk_id, old_chunk_id, reason, status, created_at) "
                        + "VALUES (?, ?, ?, ?, 'pending', ?) RETURNING id",
                ps -> {
                    ps.setString(1, scope);
                    ps.setLong(2, newChunkId);
                    ps.setLong(3, oldChunkId);
                    ps.setString(4, reason);
                    ps.setLong(5, now);
                },
                (rs, rowNum) -> rs.getLong(1));
        if (ids.isEmpty()) {
            throw new IllegalStateException("插入 conflict 未返回自增主键");
        }
        return ids.get(0);
    }

    /**
     * 查询全部作用域的 pending 冲突。
     *
     * @return 冲突列表
     */
    List<ConflictEntry> listPending() {
        return queryConflicts(null, true);
    }

    /**
     * 查询指定作用域的 pending 冲突。
     *
     * @param scope 作用域
     * @return 冲突列表
     */
    List<ConflictEntry> listPending(String scope) {
        return queryConflicts(scope, true);
    }

    /**
     * 查询指定作用域的冲突记录。
     *
     * @param scope           作用域
     * @param includeResolved 是否包含已裁决记录
     * @return 冲突列表
     */
    List<ConflictEntry> listConflicts(String scope, boolean includeResolved) {
        return queryConflicts(scope, !includeResolved);
    }

    /**
     * 裁决冲突。
     *
     * @param conflictId 冲突主键
     * @param policy     裁决策略
     * @param resolvedBy 裁决人
     * @return true 表示本次完成裁决
     */
    boolean resolve(long conflictId, String policy, String resolvedBy) {
        if (!POLICY_NEW_WINS.equals(policy) && !POLICY_OLD_WINS.equals(policy)
                && !POLICY_KEEP_BOTH.equals(policy)) {
            throw new IllegalArgumentException("不支持的冲突裁决策略: " + policy);
        }
        Boolean resolved = transactionTemplate.execute(status -> doResolve(conflictId, policy, resolvedBy));
        return Boolean.TRUE.equals(resolved);
    }

    private List<ConflictEntry> queryConflicts(String scope, boolean onlyPending) {
        StringBuilder sql = new StringBuilder("SELECT cf.id, cf.scope, cf.new_chunk_id, cf.old_chunk_id, "
                + "nc.doc_key, oc.doc_key, nc.text, oc.text, cf.reason, cf.status, cf.resolution, cf.resolved_by, "
                + "cf.resolved_at, cf.created_at FROM conflict cf "
                + "LEFT JOIN chunk nc ON nc.id = cf.new_chunk_id "
                + "LEFT JOIN chunk oc ON oc.id = cf.old_chunk_id WHERE 1 = 1 ");
        List<Object> args = new ArrayList<>();
        if (scope != null) {
            sql.append("AND cf.scope = ? ");
            args.add(scope);
        }
        if (onlyPending) {
            sql.append("AND cf.status = 'pending' ");
        }
        sql.append("ORDER BY cf.id DESC");
        return jdbcTemplate.query(sql.toString(), (rs, rowNum) -> {
            long resolvedAtValue = rs.getLong(13);
            Long resolvedAt = rs.wasNull() ? null : resolvedAtValue;
            return new ConflictEntry(rs.getLong(1), rs.getString(2), rs.getLong(3), rs.getLong(4),
                    rs.getString(5), rs.getString(6), truncateText(rs.getString(7)), truncateText(rs.getString(8)),
                    rs.getString(9), rs.getString(10), rs.getString(11), rs.getString(12), resolvedAt,
                    rs.getLong(14));
        }, args.toArray());
    }

    private boolean doResolve(long conflictId, String policy, String resolvedBy) {
        List<ConflictRow> rows = jdbcTemplate.query(
                "SELECT id, scope, new_chunk_id, old_chunk_id, status FROM conflict WHERE id = ?",
                (rs, rowNum) -> new ConflictRow(rs.getLong(1), rs.getString(2), rs.getLong(3),
                        rs.getLong(4), rs.getString(5)), conflictId);
        if (rows.isEmpty()) {
            return false;
        }
        ConflictRow row = rows.get(0);
        if (!CONFLICT_STATUS_PENDING.equals(row.status())) {
            return false;
        }
        long now = System.currentTimeMillis();
        int updated = jdbcTemplate.update(
                "UPDATE conflict SET status = ?, resolution = ?, resolved_by = ?, resolved_at = ? "
                        + "WHERE id = ? AND status = ?",
                CONFLICT_STATUS_RESOLVED, policy, resolvedBy, now, conflictId, CONFLICT_STATUS_PENDING);
        if (updated == 0) {
            return false;
        }
        if (POLICY_NEW_WINS.equals(policy)) {
            chunkLifecycle.markSuperseded(List.of(row.oldChunkId()), row.newChunkId());
            maybeMarkDocSupersededByChunk(row.oldChunkId());
        } else if (POLICY_OLD_WINS.equals(policy)) {
            chunkLifecycle.markSuperseded(List.of(row.newChunkId()), row.oldChunkId());
            maybeMarkDocSupersededByChunk(row.newChunkId());
        }
        chunkLifecycle.refreshConflictFlag(row.newChunkId());
        chunkLifecycle.refreshConflictFlag(row.oldChunkId());
        eventLogStore.record(row.scope(), resolvedBy == null ? ACTOR_API : resolvedBy, ACTION_CONFLICT_RESOLVED,
                "conflict", String.valueOf(conflictId),
                EventLogStore.payload("conflictId", conflictId, "policy", policy, "resolvedBy", resolvedBy,
                        "newChunkId", row.newChunkId(), "oldChunkId", row.oldChunkId()));
        return true;
    }

    private void maybeMarkDocSupersededByChunk(long chunkId) {
        List<Long> docIds = jdbcTemplate.queryForList("SELECT doc_id FROM chunk WHERE id = ?", Long.class, chunkId);
        if (docIds.isEmpty()) {
            return;
        }
        long docId = docIds.get(0);
        Long activeCount = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM chunk WHERE doc_id = ? AND status = 'active'", Long.class, docId);
        if (activeCount != null && activeCount == 0) {
            List<String> statuses = jdbcTemplate.queryForList(
                    "SELECT status FROM doc WHERE id = ?", String.class, docId);
            if (!statuses.isEmpty() && STATUS_ACTIVE.equals(statuses.get(0))) {
                jdbcTemplate.update("UPDATE doc SET status = ? WHERE id = ?", STATUS_SUPERSEDED, docId);
            }
        }
    }

    private static String truncateText(String text) {
        if (text == null || text.length() <= CONFLICT_TEXT_LIMIT) {
            return text;
        }
        return text.substring(0, CONFLICT_TEXT_LIMIT) + "...";
    }

    /**
     * 冲突记录行。
     *
     * @param id         冲突主键
     * @param scope      所属作用域
     * @param newChunkId 新知识点主键
     * @param oldChunkId 旧知识点主键
     * @param status     状态
     */
    private record ConflictRow(long id, String scope, long newChunkId, long oldChunkId, String status) {
    }

}
