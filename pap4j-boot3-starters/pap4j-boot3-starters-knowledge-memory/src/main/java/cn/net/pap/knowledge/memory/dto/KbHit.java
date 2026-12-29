package cn.net.pap.knowledge.memory.dto;

/**
 * 检索命中的知识点。
 *
 * @param chunkId        知识点主键
 * @param docKey         所属文档逻辑标识（文件夹相对路径）
 * @param text           知识点文本
 * @param startOffset    在原文快照中的起始字符偏移（含）
 * @param endOffset      在原文快照中的结束字符偏移（不含）
 * @param lineStart      原文起始行号（从 1 开始）
 * @param lineEnd        原文结束行号（从 1 开始）
 * @param docTime        文档时间（毫秒时间戳）
 * @param status         知识点状态
 * @param score          融合得分（RRF），仅用于排序参考
 * @param conflict       是否与其他有效知识点构成未覆盖冲突
 * @param scope          所属作用域（项目/身份隔离标识）
 * @param authority      知识点权威度（0~1）
 * @param confidence     知识点置信度（0~1）
 * @param lastVerifiedAt 最近一次确认校验时间（毫秒时间戳），未确认为 null
 */
public record KbHit(long chunkId, String docKey, String text,
                    int startOffset, int endOffset, int lineStart, int lineEnd,
                    long docTime, String status, double score, boolean conflict,
                    String scope, double authority, double confidence, Long lastVerifiedAt) {
}
