package cn.net.pap.knowledge.memory.service;

import cn.net.pap.knowledge.memory.dto.SessionValue;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Objects;

/**
 * 会话记忆 KV 存储：精确匹配读写与过期清理。
 */
final class SessionStore {

    private final JdbcTemplate jdbcTemplate;

    /**
     * 创建会话存储。
     *
     * @param jdbcTemplate JDBC 模板
     */
    SessionStore(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    /**
     * 写入会话 KV（upsert）。
     *
     * @param scope      作用域
     * @param sessionKey 会话标识
     * @param key        KV 键
     * @param value      KV 值
     * @param ttlSeconds 有效期秒数
     * @return 写入后的会话值
     */
    SessionValue putSessionValue(String scope, String sessionKey, String key, String value, Long ttlSeconds) {
        String effectiveSession = requireNonBlank(sessionKey, "sessionKey");
        String effectiveKey = requireNonBlank(key, "key");
        Objects.requireNonNull(value, "value");
        long now = System.currentTimeMillis();
        Long expiresAt = ttlSeconds != null && ttlSeconds > 0 ? now + ttlSeconds * 1000L : null;
        jdbcTemplate.update(
                "INSERT INTO session_kv(scope, session_key, kv_key, value, expires_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?) "
                        + "ON CONFLICT(scope, session_key, kv_key) DO UPDATE SET "
                        + "value = excluded.value, expires_at = excluded.expires_at, updated_at = excluded.updated_at",
                ps -> {
                    ps.setString(1, scope);
                    ps.setString(2, effectiveSession);
                    ps.setString(3, effectiveKey);
                    ps.setString(4, value);
                    if (expiresAt == null) {
                        ps.setNull(5, java.sql.Types.INTEGER);
                    } else {
                        ps.setLong(5, expiresAt);
                    }
                    ps.setLong(6, now);
                });
        return new SessionValue(scope, effectiveSession, effectiveKey, value, expiresAt, now);
    }

    /**
     * 读取会话 KV，过期时惰性删除并返回 null。
     *
     * @param scope      作用域
     * @param sessionKey 会话标识
     * @param key        KV 键
     * @return 会话值或 null
     */
    SessionValue getSessionValue(String scope, String sessionKey, String key) {
        String effectiveSession = requireNonBlank(sessionKey, "sessionKey");
        String effectiveKey = requireNonBlank(key, "key");
        List<SessionValue> rows = jdbcTemplate.query(
                "SELECT scope, session_key, kv_key, value, expires_at, updated_at FROM session_kv "
                        + "WHERE scope = ? AND session_key = ? AND kv_key = ?",
                (rs, rowNum) -> mapSessionValue(rs), scope, effectiveSession, effectiveKey);
        if (rows.isEmpty()) {
            return null;
        }
        SessionValue value = rows.get(0);
        long now = System.currentTimeMillis();
        if (value.expiresAt() != null && value.expiresAt() <= now) {
            jdbcTemplate.update(
                    "DELETE FROM session_kv WHERE scope = ? AND session_key = ? AND kv_key = ? "
                            + "AND expires_at IS NOT NULL AND expires_at <= ?",
                    scope, effectiveSession, effectiveKey, now);
            return null;
        }
        return value;
    }

    /**
     * 列出未过期的会话 KV。
     *
     * @param scope      作用域
     * @param sessionKey 会话标识
     * @return 会话值列表
     */
    List<SessionValue> listSessionValues(String scope, String sessionKey) {
        String effectiveSession = requireNonBlank(sessionKey, "sessionKey");
        long now = System.currentTimeMillis();
        return jdbcTemplate.query(
                "SELECT scope, session_key, kv_key, value, expires_at, updated_at FROM session_kv "
                        + "WHERE scope = ? AND session_key = ? AND (expires_at IS NULL OR expires_at > ?) "
                        + "ORDER BY kv_key",
                (rs, rowNum) -> mapSessionValue(rs), scope, effectiveSession, now);
    }

    /**
     * 删除会话 KV。
     *
     * @param scope      作用域
     * @param sessionKey 会话标识
     * @param key        KV 键
     * @return true 表示原本存在并已删除
     */
    boolean deleteSessionValue(String scope, String sessionKey, String key) {
        String effectiveSession = requireNonBlank(sessionKey, "sessionKey");
        String effectiveKey = requireNonBlank(key, "key");
        int deleted = jdbcTemplate.update(
                "DELETE FROM session_kv WHERE scope = ? AND session_key = ? AND kv_key = ?",
                scope, effectiveSession, effectiveKey);
        return deleted > 0;
    }

    /**
     * 清理已过期的会话 KV。
     *
     * @param now 当前时间（毫秒时间戳）
     * @return 清理数量
     */
    int sweepExpiredSessionValues(long now) {
        return jdbcTemplate.update(
                "DELETE FROM session_kv WHERE expires_at IS NOT NULL AND expires_at <= ?", now);
    }

    private static String requireNonBlank(String value, String name) {
        Objects.requireNonNull(value, name);
        String trimmed = value.trim();
        if (trimmed.isEmpty()) {
            throw new IllegalArgumentException(name + " 不能为空");
        }
        return trimmed;
    }

    private static SessionValue mapSessionValue(ResultSet rs) throws SQLException {
        long expiresValue = rs.getLong(5);
        Long expiresAt = rs.wasNull() ? null : expiresValue;
        return new SessionValue(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4),
                expiresAt, rs.getLong(6));
    }

}
