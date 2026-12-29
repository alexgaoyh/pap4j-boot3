package cn.net.pap.knowledge.memory.dto;

/**
 * 待确认或已裁决的知识点冲突记录。
 *
 * @param id          冲突主键
 * @param scope       所属作用域
 * @param newChunkId  新知识点主键
 * @param oldChunkId  旧知识点主键
 * @param newDocKey   新知识点所属文档标识，知识点已删除时可为 null
 * @param oldDocKey   旧知识点所属文档标识，知识点已删除时可为 null
 * @param newText     新知识点文本摘要（最多 120 字符，超出截断加省略号），可为 null
 * @param oldText     旧知识点文本摘要（最多 120 字符，超出截断加省略号），可为 null
 * @param reason      判定原因（包含 textSim / vecSim 等关键值）
 * @param status      冲突状态（pending / resolved）
 * @param resolution  裁决结果（new_wins / old_wins / keep_both / obsolete），未裁决时可为 null
 * @param resolvedBy  裁决人，未裁决时可为 null
 * @param resolvedAt  裁决时间（毫秒时间戳），未裁决时可为 null
 * @param createdAt   创建时间（毫秒时间戳）
 */
public record ConflictEntry(long id, String scope, long newChunkId, long oldChunkId,
                            String newDocKey, String oldDocKey, String newText, String oldText,
                            String reason, String status, String resolution, String resolvedBy,
                            Long resolvedAt, long createdAt) {
}
