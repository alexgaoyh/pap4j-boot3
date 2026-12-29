package cn.net.pap.knowledge.memory.dto;

import java.util.List;

/**
 * 出处校验报告。
 *
 * @param checkedDocs   校验的文档版本数
 * @param checkedChunks 校验的知识点数
 * @param problems      发现的问题明细，空列表表示校验通过
 */
public record ProvenanceReport(int checkedDocs, int checkedChunks, List<String> problems) {

    /**
     * 校验是否全部通过。
     *
     * @return true 表示没有发现问题
     */
    public boolean ok() {
        return problems == null || problems.isEmpty();
    }

}
