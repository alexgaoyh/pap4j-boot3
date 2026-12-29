package cn.net.pap.knowledge.memory.dto;

import java.util.List;

/**
 * 工作记忆上下文包：按 token 预算裁剪后的规则与知识点上下文。
 *
 * @param text                    可直接拼入提示词的上下文文本（含规则与出处标记）
 * @param citations               实际装入上下文的知识点引用列表
 * @param truncated               是否因预算不足发生截断
 * @param usedTokens              已使用 token 估算值
 * @param appliedRules            实际装入上下文的匹配规则列表
 * @param pendingConflictChunkIds 已装入且带待确认冲突标记的知识点主键列表
 */
public record ContextBundle(String text, List<ContextCitation> citations, boolean truncated,
                            int usedTokens, List<RuleEntry> appliedRules,
                            List<Long> pendingConflictChunkIds) {
}
