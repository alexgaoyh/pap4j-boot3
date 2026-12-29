package cn.net.pap.knowledge.memory.dto;

/**
 * 会话记忆 KV 条目。
 *
 * @param scope      所属作用域
 * @param sessionKey 会话标识
 * @param key        KV 键
 * @param value      KV 值
 * @param expiresAt  过期时间（毫秒时间戳），null 表示永不过期
 * @param updatedAt  更新时间（毫秒时间戳）
 */
public record SessionValue(String scope, String sessionKey, String key, String value,
                           Long expiresAt, long updatedAt) {
}
