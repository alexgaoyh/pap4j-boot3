package cn.net.pap.knowledge.memory.service;

import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;

/**
 * 知识点状态迁移统一入口：更新状态、维护向量/全文索引、关闭悬挂冲突与清理图谱关联。
 */
final class ChunkLifecycle {

    private static final String STATUS_SUPERSEDED = "superseded";
    private static final String STATUS_EXPIRED = "expired";
    private static final String STATUS_ARCHIVED = "archived";
    private static final String ACTOR_SYSTEM = "system";
    private static final String ACTION_CONFLICT_RESOLVED = "conflict.resolved";
    private static final String CONFLICT_STATUS_PENDING = "pending";
    private static final String CONFLICT_STATUS_RESOLVED = "resolved";
    private static final String RESOLUTION_OBSOLETE = "obsolete";

    private final JdbcTemplate jdbcTemplate;
    private final EventLogStore eventLogStore;
    private final GraphStore graphStore;
    private final boolean vec0;

    /**
     * 创建知识点生命周期管理器。
     *
     * @param jdbcTemplate  JDBC 模板
     * @param eventLogStore 事件日志存储
     * @param graphStore    图谱存储
     * @param vec0          是否启用 vec0
     */
    ChunkLifecycle(JdbcTemplate jdbcTemplate, EventLogStore eventLogStore, GraphStore graphStore, boolean vec0) {
        this.jdbcTemplate = jdbcTemplate;
        this.eventLogStore = eventLogStore;
        this.graphStore = graphStore;
        this.vec0 = vec0;
    }

    /**
     * 将知识点置为 superseded 并移出索引、关闭关联冲突、清理图谱关联。
     *
     * @param chunkIds     知识点主键列表
     * @param supersededBy 覆盖方主键，可为 null
     */
    void markSuperseded(List<Long> chunkIds, Long supersededBy) {
        if (chunkIds.isEmpty()) {
            return;
        }
        if (supersededBy == null) {
            jdbcTemplate.batchUpdate("UPDATE chunk SET status = ? WHERE id = ?",
                    chunkIds.stream().map(id -> new Object[]{STATUS_SUPERSEDED, id}).toList());
        } else {
            jdbcTemplate.batchUpdate("UPDATE chunk SET status = ?, superseded_by = ? WHERE id = ?",
                    chunkIds.stream().map(id -> new Object[]{STATUS_SUPERSEDED, supersededBy, id}).toList());
        }
        afterDeactivate(chunkIds);
    }

    /**
     * 将知识点置为 expired 并移出索引、关闭关联冲突、清理图谱关联。
     *
     * @param chunkIds 知识点主键列表
     */
    void markExpired(List<Long> chunkIds) {
        if (chunkIds.isEmpty()) {
            return;
        }
        jdbcTemplate.batchUpdate("UPDATE chunk SET status = ? WHERE id = ?",
                chunkIds.stream().map(id -> new Object[]{STATUS_EXPIRED, id}).toList());
        afterDeactivate(chunkIds);
    }

    /**
     * 将知识点置为 archived 并移出索引、关闭关联冲突、清理图谱关联。
     *
     * @param chunkIds 知识点主键列表
     */
    void markArchived(List<Long> chunkIds) {
        if (chunkIds.isEmpty()) {
            return;
        }
        jdbcTemplate.batchUpdate("UPDATE chunk SET status = ? WHERE id = ?",
                chunkIds.stream().map(id -> new Object[]{STATUS_ARCHIVED, id}).toList());
        afterDeactivate(chunkIds);
    }

    /**
     * 移出向量与全文索引行。
     *
     * @param chunkIds 知识点主键列表
     */
    void removeIndexRows(List<Long> chunkIds) {
        if (chunkIds.isEmpty()) {
            return;
        }
        List<Object[]> args = chunkIds.stream().map(id -> new Object[]{id}).toList();
        jdbcTemplate.batchUpdate("DELETE FROM chunk_vec WHERE chunk_id = ?", args);
        jdbcTemplate.batchUpdate("DELETE FROM chunk_fts WHERE rowid = ?", args);
        if (vec0) {
            jdbcTemplate.batchUpdate("DELETE FROM chunk_vec0 WHERE chunk_id = ?", args);
        }
    }

    /**
     * 关闭指定知识点关联的 pending 冲突（置 resolved + obsolete）。
     *
     * @param chunkIds 知识点主键列表
     */
    void obsoleteConflictsForChunks(List<Long> chunkIds) {
        if (chunkIds.isEmpty()) {
            return;
        }
        long now = System.currentTimeMillis();
        for (Long chunkId : chunkIds) {
            List<ConflictRow> rows = jdbcTemplate.query(
                    "SELECT id, scope, new_chunk_id, old_chunk_id, status FROM conflict "
                            + "WHERE status = 'pending' AND (new_chunk_id = ? OR old_chunk_id = ?)",
                    (rs, rowNum) -> new ConflictRow(rs.getLong(1), rs.getString(2), rs.getLong(3),
                            rs.getLong(4), rs.getString(5)), chunkId, chunkId);
            for (ConflictRow row : rows) {
                int updated = jdbcTemplate.update(
                        "UPDATE conflict SET status = ?, resolution = ?, resolved_by = ?, resolved_at = ? "
                                + "WHERE id = ? AND status = ?",
                        CONFLICT_STATUS_RESOLVED, RESOLUTION_OBSOLETE, ACTOR_SYSTEM, now, row.id(),
                        CONFLICT_STATUS_PENDING);
                if (updated > 0) {
                    refreshConflictFlag(row.newChunkId());
                    refreshConflictFlag(row.oldChunkId());
                    eventLogStore.record(row.scope(), ACTOR_SYSTEM, ACTION_CONFLICT_RESOLVED, "conflict",
                            String.valueOf(row.id()), EventLogStore.payload("conflictId", row.id(),
                                    "resolution", RESOLUTION_OBSOLETE, "newChunkId", row.newChunkId(),
                                    "oldChunkId", row.oldChunkId()));
                }
            }
        }
    }

    /**
     * 根据是否仍有 pending 冲突刷新知识点的 suspect_conflict 标志。
     *
     * @param chunkId 知识点主键
     */
    void refreshConflictFlag(long chunkId) {
        Long pending = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM conflict WHERE status = 'pending' "
                        + "AND (new_chunk_id = ? OR old_chunk_id = ?)",
                Long.class, chunkId, chunkId);
        jdbcTemplate.update("UPDATE chunk SET suspect_conflict = ? WHERE id = ?",
                pending != null && pending > 0 ? 1 : 0, chunkId);
    }

    private void afterDeactivate(List<Long> chunkIds) {
        removeIndexRows(chunkIds);
        obsoleteConflictsForChunks(chunkIds);
        graphStore.cleanupForChunks(chunkIds);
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
