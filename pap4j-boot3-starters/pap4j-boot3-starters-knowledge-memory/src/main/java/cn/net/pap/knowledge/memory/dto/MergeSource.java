package cn.net.pap.knowledge.memory.dto;

/**
 * 压缩摘要知识点的原始来源块信息。
 *
 * @param chunkId     原始知识点主键
 * @param docKey      原始知识点所属文档标识
 * @param status      原始知识点状态（压缩后通常为 archived）
 * @param startOffset 在原文快照中的起始字符偏移（含）
 * @param endOffset   在原文快照中的结束字符偏移（不含）
 * @param lineStart   原文起始行号（从 1 开始）
 * @param lineEnd     原文结束行号（从 1 开始）
 * @param text        原始知识点文本
 */
public record MergeSource(long chunkId, String docKey, String status,
                          int startOffset, int endOffset, int lineStart, int lineEnd, String text) {
}
