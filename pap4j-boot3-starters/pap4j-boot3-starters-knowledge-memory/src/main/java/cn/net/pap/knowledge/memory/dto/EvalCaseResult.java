package cn.net.pap.knowledge.memory.dto;

import java.util.List;

/**
 * 单个检索评估样例的结果。
 *
 * @param query        查询文本
 * @param recall       期望文档召回率（expectedDocKeys 为空时记 1.0）
 * @param staleMixRate 旧知识混入率（命中条目中文档标识属于 staleDocKeys 的比例，命中为空时记 0.0）
 * @param hitDocKeys   实际命中的文档标识列表
 */
public record EvalCaseResult(String query, double recall, double staleMixRate, List<String> hitDocKeys) {
}
