package cn.net.pap.knowledge.memory.embedding;

/**
 * 文本向量化函数，由调用方注入具体实现（本地 ONNX / Ollama / OpenAI 兼容接口等）。
 */
@FunctionalInterface
public interface EmbeddingFunction {

    /**
     * 将文本转换为向量。
     *
     * @param text 待向量化文本
     * @return 固定维度向量，长度须与配置项 {@code knowledge-memory.dim} 一致
     */
    float[] embed(String text);

}
