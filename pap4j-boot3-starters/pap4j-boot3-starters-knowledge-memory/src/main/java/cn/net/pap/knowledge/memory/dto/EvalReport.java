package cn.net.pap.knowledge.memory.dto;

import java.util.List;

/**
 * 检索评估汇总报告。
 *
 * @param totalCases       评估样例总数
 * @param avgRecall        平均召回率（样例为空时记 0.0）
 * @param avgStaleMixRate  平均旧知识混入率（样例为空时记 0.0）
 * @param cases            各样例评估结果
 */
public record EvalReport(int totalCases, double avgRecall, double avgStaleMixRate,
                         List<EvalCaseResult> cases) {
}
