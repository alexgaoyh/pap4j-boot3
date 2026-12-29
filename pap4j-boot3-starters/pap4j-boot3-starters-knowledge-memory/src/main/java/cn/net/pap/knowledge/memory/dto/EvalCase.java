package cn.net.pap.knowledge.memory.dto;

import java.util.Set;

/**
 * 检索评估样例。
 *
 * @param query            查询文本
 * @param expectedDocKeys  期望命中的文档标识集合，可为 null（视为空集合）
 * @param staleDocKeys     不应命中的过期文档标识集合，可为 null（视为空集合）
 */
public record EvalCase(String query, Set<String> expectedDocKeys, Set<String> staleDocKeys) {
}
