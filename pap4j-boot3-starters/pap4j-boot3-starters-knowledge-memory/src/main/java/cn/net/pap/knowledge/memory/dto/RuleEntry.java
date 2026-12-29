package cn.net.pap.knowledge.memory.dto;

/**
 * 过程记忆规则条目。
 *
 * @param id        规则主键
 * @param scope     所属作用域
 * @param key       规则键（同作用域内唯一）
 * @param content   规则内容
 * @param category  规则类别，可为 null
 * @param authority 权威度（0~1）
 * @param status    规则状态（active / archived）
 * @param createdAt 创建时间（毫秒时间戳）
 * @param updatedAt 更新时间（毫秒时间戳）
 */
public record RuleEntry(long id, String scope, String key, String content, String category,
                        double authority, String status, long createdAt, long updatedAt) {
}
