package cn.net.pap.knowledge.memory.service;

import cn.net.pap.knowledge.memory.dto.TimelineEvent;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;

/**
 * 情景记忆事件日志存储：负责 event_log 写入与时间线查询。
 */
final class EventLogStore {

    private final JdbcTemplate jdbcTemplate;

    /**
     * 创建事件日志存储。
     *
     * @param jdbcTemplate JDBC 模板
     */
    EventLogStore(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    /**
     * 写入一条事件记录。
     *
     * @param scope      作用域
     * @param actor      操作来源
     * @param action     动作标识
     * @param targetType 目标类型
     * @param targetId   目标标识
     * @param payload    附加信息
     */
    void record(String scope, String actor, String action, String targetType, String targetId, String payload) {
        long ts = System.currentTimeMillis();
        jdbcTemplate.update(
                "INSERT INTO event_log(scope, ts, actor, action, target_type, target_id, payload, created_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                scope, ts, actor, action, targetType, targetId, payload, ts);
    }

    /**
     * 时间线查询：按事件时间倒序返回时间区间内的事件。
     *
     * @param scope  作用域
     * @param fromTs 起始时间（含）
     * @param toTs   结束时间（含）
     * @param limit  条数上限
     * @return 事件列表
     */
    List<TimelineEvent> timeline(String scope, long fromTs, long toTs, int limit) {
        if (limit <= 0 || fromTs > toTs) {
            return List.of();
        }
        return jdbcTemplate.query(
                "SELECT id, scope, ts, actor, action, target_type, target_id, payload FROM event_log "
                        + "WHERE scope = ? AND ts >= ? AND ts <= ? ORDER BY ts DESC, id DESC LIMIT ?",
                (rs, rowNum) -> mapEvent(rs), scope, fromTs, toTs, limit);
    }

    /**
     * 最近事件：按事件时间倒序返回最新事件。
     *
     * @param scope 作用域
     * @param limit 条数上限
     * @return 事件列表
     */
    List<TimelineEvent> recentEvents(String scope, int limit) {
        if (limit <= 0) {
            return List.of();
        }
        return jdbcTemplate.query(
                "SELECT id, scope, ts, actor, action, target_type, target_id, payload FROM event_log "
                        + "WHERE scope = ? ORDER BY ts DESC, id DESC LIMIT ?",
                (rs, rowNum) -> mapEvent(rs), scope, limit);
    }

    /**
     * 组装 key=value; 形式的 payload 文本。
     *
     * @param pairs 交替出现的键值对
     * @return payload 文本，无键值对时返回 null
     */
    static String payload(Object... pairs) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i + 1 < pairs.length; i += 2) {
            if (sb.length() > 0) {
                sb.append(';');
            }
            sb.append(pairs[i]).append('=').append(pairs[i + 1]);
        }
        return sb.length() == 0 ? null : sb.toString();
    }

    private static TimelineEvent mapEvent(ResultSet rs) throws SQLException {
        return new TimelineEvent(rs.getLong(1), rs.getString(2), rs.getLong(3), rs.getString(4),
                rs.getString(5), rs.getString(6), rs.getString(7), rs.getString(8));
    }

}
