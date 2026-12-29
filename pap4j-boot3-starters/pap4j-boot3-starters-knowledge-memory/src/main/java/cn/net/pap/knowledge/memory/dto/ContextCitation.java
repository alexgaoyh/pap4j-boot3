package cn.net.pap.knowledge.memory.dto;

/**
 * 工作记忆上下文中的知识点引用信息。
 *
 * @param chunkId    知识点主键
 * @param docKey     所属文档逻辑标识
 * @param scope      所属作用域
 * @param lineStart  原文起始行号（从 1 开始）
 * @param lineEnd    原文结束行号（从 1 开始）
 * @param docTime    文档时间（毫秒时间戳）
 * @param score      工作记忆排序得分（已包含权威度、置信度、新近度与冲突惩罚）
 * @param authority  权威度（0~1）
 * @param confidence 置信度（0~1）
 * @param conflict   是否疑似冲突
 * @param status     知识点状态
 */
public record ContextCitation(long chunkId, String docKey, String scope,
                              int lineStart, int lineEnd, long docTime,
                              double score, double authority, double confidence,
                              boolean conflict, String status) {
}
