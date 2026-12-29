package cn.net.pap.knowledge.memory.service;

import cn.net.pap.knowledge.memory.dto.RetrievalLogEntry;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

/**
 * 检索日志存储：记录查询命中与用户反馈。
 */
final class RetrievalLogStore {

    private final JdbcTemplate jdbcTemplate;

    /**
     * 创建检索日志存储。
     *
     * @param jdbcTemplate JDBC 模板
     */
    RetrievalLogStore(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    /**
     * 写入一条检索日志。
     *
     * @param scope     作用域
     * @param query     查询文本
     * @param hitIds    命中的知识点主键列表
     * @param createdAt 创建时间
     * @return 日志主键
     */
    long insertLog(String scope, String query, List<Long> hitIds, long createdAt) {
        List<Long> ids = jdbcTemplate.query(
                "INSERT INTO retrieval_log(scope, query, hit_chunk_ids, used_chunk_ids, rating, created_at) "
                        + "VALUES (?, ?, ?, NULL, NULL, ?) RETURNING id",
                ps -> {
                    ps.setString(1, scope);
                    ps.setString(2, query);
                    ps.setString(3, formatChunkIds(hitIds));
                    ps.setLong(4, createdAt);
                },
                (rs, rowNum) -> rs.getLong(1));
        if (ids.isEmpty()) {
            throw new IllegalStateException("插入 retrieval_log 未返回自增主键");
        }
        return ids.get(0);
    }

    /**
     * 记录检索反馈。
     *
     * @param logId        检索日志主键
     * @param usedChunkIds 使用的知识点主键列表
     * @param rating       评分
     * @return true 表示日志存在并已更新
     */
    boolean recordFeedback(long logId, List<Long> usedChunkIds, Integer rating) {
        RetrievalLogEntry existing = selectLog(logId);
        if (existing == null) {
            return false;
        }
        List<Long> effectiveUsed = usedChunkIds == null ? existing.usedChunkIds() : usedChunkIds;
        Integer effectiveRating = rating == null ? existing.rating() : rating;
        jdbcTemplate.update(
                "UPDATE retrieval_log SET used_chunk_ids = ?, rating = ? WHERE id = ?",
                formatChunkIds(effectiveUsed), effectiveRating, logId);
        return true;
    }

    /**
     * 查询检索日志。
     *
     * @param scope 作用域
     * @param limit 条数上限
     * @return 日志列表
     */
    List<RetrievalLogEntry> listLogs(String scope, int limit) {
        if (limit <= 0) {
            return List.of();
        }
        return jdbcTemplate.query(
                "SELECT id, scope, query, hit_chunk_ids, used_chunk_ids, rating, created_at "
                        + "FROM retrieval_log WHERE scope = ? ORDER BY created_at DESC, id DESC LIMIT ?",
                (rs, rowNum) -> mapLogEntry(rs), scope, limit);
    }

    private RetrievalLogEntry selectLog(long logId) {
        List<RetrievalLogEntry> list = jdbcTemplate.query(
                "SELECT id, scope, query, hit_chunk_ids, used_chunk_ids, rating, created_at "
                        + "FROM retrieval_log WHERE id = ?",
                (rs, rowNum) -> mapLogEntry(rs), logId);
        return list.isEmpty() ? null : list.get(0);
    }

    private static RetrievalLogEntry mapLogEntry(ResultSet rs) throws SQLException {
        long ratingValue = rs.getLong(6);
        Integer rating = rs.wasNull() ? null : (int) ratingValue;
        return new RetrievalLogEntry(rs.getLong(1), rs.getString(2), rs.getString(3),
                parseChunkIds(rs.getString(4)), parseChunkIds(rs.getString(5)), rating, rs.getLong(7));
    }

    private static String formatChunkIds(List<Long> ids) {
        if (ids == null || ids.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (Long id : ids) {
            if (id == null) {
                continue;
            }
            if (sb.length() > 0) {
                sb.append(',');
            }
            sb.append(id);
        }
        return sb.toString();
    }

    private static List<Long> parseChunkIds(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        List<Long> ids = new ArrayList<>();
        for (String part : raw.split(",")) {
            String trimmed = part.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            try {
                ids.add(Long.parseLong(trimmed));
            } catch (NumberFormatException ignored) {
                // 忽略非法数字片段，保持日志读取健壮
            }
        }
        return ids;
    }

}
