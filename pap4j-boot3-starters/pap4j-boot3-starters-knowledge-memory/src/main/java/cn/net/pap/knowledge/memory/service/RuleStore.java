package cn.net.pap.knowledge.memory.service;

import cn.net.pap.knowledge.memory.dto.RuleEntry;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * 过程记忆规则存储：规则精确匹配层，不依赖向量索引。
 */
final class RuleStore {

    private static final String ACTION_RULE_PUT = "rule.put";
    private static final String ACTION_RULE_DELETED = "rule.deleted";
    private static final String RULE_STATUS_ACTIVE = "active";
    private static final String RULE_STATUS_ARCHIVED = "archived";
    private static final String ACTOR_API = "api";

    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate transactionTemplate;
    private final EventLogStore eventLogStore;

    /**
     * 创建规则存储。
     *
     * @param jdbcTemplate        JDBC 模板
     * @param transactionTemplate 事务模板
     * @param eventLogStore       事件日志存储
     */
    RuleStore(JdbcTemplate jdbcTemplate, TransactionTemplate transactionTemplate, EventLogStore eventLogStore) {
        this.jdbcTemplate = jdbcTemplate;
        this.transactionTemplate = transactionTemplate;
        this.eventLogStore = eventLogStore;
    }

    /**
     * 新增或更新规则。
     *
     * @param scope    作用域
     * @param key      规则键
     * @param content  规则内容
     * @param category 规则类别
     * @return 保存后的规则条目
     */
    RuleEntry putRule(String scope, String key, String content, String category) {
        String effectiveKey = requireRuleKey(key);
        Objects.requireNonNull(content, "content");
        RuleEntry result = transactionTemplate.execute(status -> {
            long now = System.currentTimeMillis();
            RuleEntry existing = selectRule(scope, effectiveKey);
            long ruleId;
            if (existing == null) {
                List<Long> ids = jdbcTemplate.query(
                        "INSERT INTO rule(scope, rule_key, content, category, authority, status, created_at, updated_at) "
                                + "VALUES (?, ?, ?, ?, 1.0, ?, ?, ?) RETURNING id",
                        ps -> {
                            ps.setString(1, scope);
                            ps.setString(2, effectiveKey);
                            ps.setString(3, content);
                            ps.setString(4, category);
                            ps.setString(5, RULE_STATUS_ACTIVE);
                            ps.setLong(6, now);
                            ps.setLong(7, now);
                        },
                        (rs, rowNum) -> rs.getLong(1));
                if (ids.isEmpty()) {
                    throw new IllegalStateException("插入 rule 未返回自增主键");
                }
                ruleId = ids.get(0);
            } else {
                ruleId = existing.id();
                jdbcTemplate.update(
                        "UPDATE rule SET content = ?, category = ?, status = ?, updated_at = ? WHERE id = ?",
                        content, category, RULE_STATUS_ACTIVE, now, ruleId);
            }
            RuleEntry saved = selectRuleById(ruleId);
            eventLogStore.record(scope, ACTOR_API, ACTION_RULE_PUT, "rule", String.valueOf(ruleId),
                    EventLogStore.payload("key", effectiveKey, "category", category));
            return saved;
        });
        return result;
    }

    /**
     * 查询规则（包含 archived 历史条目）。
     *
     * @param scope 作用域
     * @param key   规则键
     * @return 规则条目，不存在时返回 null
     */
    RuleEntry getRule(String scope, String key) {
        return selectRule(scope, requireRuleKey(key));
    }

    /**
     * 列出作用域内 active 规则。
     *
     * @param scope    作用域
     * @param category 规则类别
     * @return 规则列表
     */
    List<RuleEntry> listRules(String scope, String category) {
        if (category == null) {
            return jdbcTemplate.query(
                    "SELECT id, scope, rule_key, content, category, authority, status, created_at, updated_at "
                            + "FROM rule WHERE scope = ? AND status = ? ORDER BY id",
                    (rs, rowNum) -> mapRuleEntry(rs), scope, RULE_STATUS_ACTIVE);
        }
        return jdbcTemplate.query(
                "SELECT id, scope, rule_key, content, category, authority, status, created_at, updated_at "
                        + "FROM rule WHERE scope = ? AND category = ? AND status = ? ORDER BY id",
                (rs, rowNum) -> mapRuleEntry(rs), scope, category, RULE_STATUS_ACTIVE);
    }

    /**
     * 软删除规则（置 archived）。
     *
     * @param scope 作用域
     * @param key   规则键
     * @return true 表示存在 active 规则并已归档
     */
    boolean deleteRule(String scope, String key) {
        String effectiveKey = requireRuleKey(key);
        Boolean deleted = transactionTemplate.execute(status -> {
            RuleEntry existing = selectRule(scope, effectiveKey);
            if (existing == null || !RULE_STATUS_ACTIVE.equals(existing.status())) {
                return false;
            }
            long now = System.currentTimeMillis();
            int updated = jdbcTemplate.update(
                    "UPDATE rule SET status = ?, updated_at = ? WHERE id = ? AND status = ?",
                    RULE_STATUS_ARCHIVED, now, existing.id(), RULE_STATUS_ACTIVE);
            if (updated == 0) {
                return false;
            }
            eventLogStore.record(scope, ACTOR_API, ACTION_RULE_DELETED, "rule", String.valueOf(existing.id()),
                    EventLogStore.payload("key", effectiveKey));
            return true;
        });
        return Boolean.TRUE.equals(deleted);
    }

    /**
     * 规则精确匹配。
     *
     * @param scope 作用域
     * @param text  待匹配文本
     * @return 命中的 active 规则列表
     */
    List<RuleEntry> matchRules(String scope, String text) {
        if (text == null || text.isEmpty()) {
            return List.of();
        }
        String lowerText = text.toLowerCase(Locale.ROOT);
        List<RuleEntry> matched = new ArrayList<>();
        for (RuleEntry rule : listRules(scope, null)) {
            if (matchesRuleKey(lowerText, rule.key().toLowerCase(Locale.ROOT))) {
                matched.add(rule);
            }
        }
        matched.sort(Comparator.comparingInt((RuleEntry rule) -> rule.key().length()).reversed()
                .thenComparingLong(RuleEntry::id));
        return matched;
    }

    private static String requireRuleKey(String key) {
        Objects.requireNonNull(key, "key");
        String trimmed = key.trim();
        if (trimmed.isEmpty()) {
            throw new IllegalArgumentException("key 不能为空");
        }
        return trimmed;
    }

    private RuleEntry selectRule(String scope, String key) {
        List<RuleEntry> list = jdbcTemplate.query(
                "SELECT id, scope, rule_key, content, category, authority, status, created_at, updated_at "
                        + "FROM rule WHERE scope = ? AND rule_key = ? LIMIT 1",
                (rs, rowNum) -> mapRuleEntry(rs), scope, key);
        return list.isEmpty() ? null : list.get(0);
    }

    private RuleEntry selectRuleById(long ruleId) {
        List<RuleEntry> list = jdbcTemplate.query(
                "SELECT id, scope, rule_key, content, category, authority, status, created_at, updated_at "
                        + "FROM rule WHERE id = ?",
                (rs, rowNum) -> mapRuleEntry(rs), ruleId);
        return list.isEmpty() ? null : list.get(0);
    }

    private static RuleEntry mapRuleEntry(ResultSet rs) throws SQLException {
        return new RuleEntry(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4),
                rs.getString(5), rs.getDouble(6), rs.getString(7), rs.getLong(8), rs.getLong(9));
    }

    private static boolean matchesRuleKey(String lowerText, String lowerKey) {
        if (lowerKey.isEmpty()) {
            return false;
        }
        int fromIndex = 0;
        while (true) {
            int index = lowerText.indexOf(lowerKey, fromIndex);
            if (index < 0) {
                return false;
            }
            boolean leftOk = !isAsciiWordChar(lowerKey.charAt(0))
                    || index == 0
                    || !isAsciiWordChar(lowerText.charAt(index - 1));
            int end = index + lowerKey.length();
            boolean rightOk = !isAsciiWordChar(lowerKey.charAt(lowerKey.length() - 1))
                    || end == lowerText.length()
                    || !isAsciiWordChar(lowerText.charAt(end));
            if (leftOk && rightOk) {
                return true;
            }
            fromIndex = index + 1;
        }
    }

    private static boolean isAsciiWordChar(char c) {
        return (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_';
    }

}
