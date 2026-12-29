package cn.net.pap.knowledge.memory.service;

import cn.net.pap.knowledge.memory.dto.ContextBundle;
import cn.net.pap.knowledge.memory.dto.ContextCitation;
import cn.net.pap.knowledge.memory.dto.KbHit;
import cn.net.pap.knowledge.memory.dto.RuleEntry;
import cn.net.pap.knowledge.memory.dto.SearchOptions;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * 工作记忆上下文组装：规则置顶、检索候选重排、token 预算裁剪与出处标记。
 */
final class ContextBuilder {

    private static final double RECENCY_HALF_LIFE_DAYS = 365.0d;
    private static final double CONFLICT_DOWNWEIGHT = 0.7d;
    private static final int CONTEXT_CANDIDATE_LIMIT = 50;

    private final RuleStore ruleStore;
    private final SearchInvoker searchInvoker;

    /**
     * 创建工作记忆上下文组装器。
     *
     * @param ruleStore     规则存储
     * @param searchInvoker 检索调用接口
     */
    ContextBuilder(RuleStore ruleStore, SearchInvoker searchInvoker) {
        this.ruleStore = ruleStore;
        this.searchInvoker = searchInvoker;
    }

    /**
     * 组装上下文包。
     *
     * @param scope       作用域
     * @param query       查询文本
     * @param tokenBudget token 预算
     * @param now         当前时间（毫秒时间戳）
     * @return 上下文包
     */
    ContextBundle build(String scope, String query, int tokenBudget, long now) {
        if (query == null || query.isBlank() || tokenBudget <= 0) {
            return new ContextBundle("", List.of(), false, 0, List.of(), List.of());
        }
        List<RuleEntry> matchedRules = ruleStore.matchRules(scope, query);
        List<KbHit> hits = searchInvoker.search(query, CONTEXT_CANDIDATE_LIMIT,
                new SearchOptions(scope, false, true, 0.0d, 0.0d));
        List<ContextCandidate> candidates = new ArrayList<>(hits.size());
        for (KbHit hit : hits) {
            double adjusted = hit.score() * recencyFactor(now, hit.docTime())
                    * (hit.conflict() ? CONFLICT_DOWNWEIGHT : 1.0d);
            candidates.add(new ContextCandidate(adjusted, hit));
        }
        candidates.sort(Comparator.comparingDouble(ContextCandidate::score).reversed());
        StringBuilder text = new StringBuilder();
        List<RuleEntry> appliedRules = new ArrayList<>();
        List<ContextCitation> citations = new ArrayList<>();
        List<Long> pendingConflictChunkIds = new ArrayList<>();
        boolean truncated = false;
        int used = 0;
        for (RuleEntry rule : matchedRules) {
            String line = "规则[" + rule.key() + "]: " + rule.content();
            int tokens = estimateTokens(line);
            if (used + tokens > tokenBudget) {
                truncated = true;
                break;
            }
            appendLine(text, line);
            used += tokens;
            appliedRules.add(rule);
        }
        for (ContextCandidate candidate : candidates) {
            KbHit hit = candidate.hit();
            String block = "[" + (citations.size() + 1) + "] " + hit.docKey() + ":"
                    + hit.lineStart() + "-" + hit.lineEnd()
                    + (hit.conflict() ? " (待确认冲突)" : "") + "\n" + hit.text();
            int tokens = estimateTokens(block);
            if (used + tokens > tokenBudget) {
                truncated = true;
                break;
            }
            appendLine(text, block);
            used += tokens;
            citations.add(new ContextCitation(hit.chunkId(), hit.docKey(), hit.scope(),
                    hit.lineStart(), hit.lineEnd(), hit.docTime(), candidate.score(),
                    hit.authority(), hit.confidence(), hit.conflict(), hit.status()));
            if (hit.conflict()) {
                pendingConflictChunkIds.add(hit.chunkId());
            }
        }
        String finalText = text.toString();
        return new ContextBundle(finalText, citations, truncated, estimateTokens(finalText),
                appliedRules, pendingConflictChunkIds);
    }

    private static void appendLine(StringBuilder sb, String block) {
        if (sb.length() > 0) {
            sb.append('\n');
        }
        sb.append(block);
    }

    private static int estimateTokens(String text) {
        if (text == null || text.isEmpty()) {
            return 0;
        }
        int cjk = 0;
        int other = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (Character.isWhitespace(c)) {
                continue;
            }
            if (c >= '\u4e00' && c <= '\u9fff') {
                cjk++;
            } else {
                other++;
            }
        }
        return cjk + (other + 3) / 4;
    }

    private static double recencyFactor(long now, long docTime) {
        long ageMillis = Math.max(0L, now - docTime);
        double ageDays = ageMillis / 86400000.0d;
        return Math.pow(0.5d, ageDays / RECENCY_HALF_LIFE_DAYS);
    }

    /**
     * 检索调用接口，避免上下文组装器循环依赖服务实现。
     */
    @FunctionalInterface
    interface SearchInvoker {

        /**
         * 执行混合检索。
         *
         * @param query   查询文本
         * @param topK    返回条数上限
         * @param options 检索选项
         * @return 命中列表
         */
        List<KbHit> search(String query, int topK, SearchOptions options);

    }

    /**
     * 工作记忆候选。
     *
     * @param score 调整后的排序得分
     * @param hit   检索命中
     */
    private record ContextCandidate(double score, KbHit hit) {
    }

}
