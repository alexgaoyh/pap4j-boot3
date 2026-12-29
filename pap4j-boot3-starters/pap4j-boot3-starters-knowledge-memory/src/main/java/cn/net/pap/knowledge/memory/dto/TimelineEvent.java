package cn.net.pap.knowledge.memory.dto;

/**
 * 情景记忆事件（时间线条目）。
 *
 * @param id         事件主键
 * @param scope      所属作用域
 * @param ts         事件时间（毫秒时间戳）
 * @param actor      操作来源（如 system / api）
 * @param action     动作标识（如 doc.added、doc.superseded）
 * @param targetType 目标类型（如 doc / chunk）
 * @param targetId   目标标识
 * @param payload    附加信息（key=value; 形式文本），可为 null
 */
public record TimelineEvent(long id, String scope, long ts, String actor, String action,
                            String targetType, String targetId, String payload) {
}
