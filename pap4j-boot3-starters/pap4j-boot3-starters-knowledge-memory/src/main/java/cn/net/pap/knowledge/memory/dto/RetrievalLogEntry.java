package cn.net.pap.knowledge.memory.dto;

import java.util.List;

/**
 * 检索日志条目。
 *
 * @param id           日志主键
 * @param scope        所属作用域
 * @param query        查询文本
 * @param hitChunkIds  命中的知识点主键列表
 * @param usedChunkIds 反馈实际使用的知识点主键列表
 * @param rating       反馈评分，可为 null
 * @param createdAt    创建时间（毫秒时间戳）
 */
public record RetrievalLogEntry(long id, String scope, String query,
                                List<Long> hitChunkIds, List<Long> usedChunkIds,
                                Integer rating, long createdAt) {
}
