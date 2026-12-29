package cn.net.pap.knowledge.memory.service;

import java.util.List;

/**
 * 知识点压缩摘要器：把同一文档的多个 active 知识点合并为摘要文本。
 */
@FunctionalInterface
public interface ChunkSummarizer {

    /**
     * 生成摘要文本。
     *
     * @param texts 按原文顺序排列的知识点文本列表
     * @return 摘要文本，返回值由调用方保证裁剪到预算长度
     */
    String summarize(List<String> texts);

}
