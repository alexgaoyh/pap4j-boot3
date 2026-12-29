package cn.net.pap.knowledge.memory.dto;

/**
 * 知识图谱实体条目。
 *
 * @param id        实体主键
 * @param scope     所属作用域
 * @param name      实体名称
 * @param type      实体类型
 * @param createdAt 创建时间（毫秒时间戳）
 */
public record EntityEntry(long id, String scope, String name, String type, long createdAt) {
}
