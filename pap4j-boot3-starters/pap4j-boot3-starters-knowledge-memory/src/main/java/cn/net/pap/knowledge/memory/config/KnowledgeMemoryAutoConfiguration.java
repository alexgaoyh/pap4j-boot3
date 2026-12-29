package cn.net.pap.knowledge.memory.config;

import cn.net.pap.knowledge.memory.embedding.EmbeddingFunction;
import cn.net.pap.knowledge.memory.service.KnowledgeMemoryService;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;

/**
 * 知识记忆库自动配置。
 */
@AutoConfiguration
@EnableConfigurationProperties(KnowledgeMemoryProperties.class)
@ConditionalOnProperty(prefix = "knowledge-memory", name = "enabled", havingValue = "true", matchIfMissing = true)
public class KnowledgeMemoryAutoConfiguration {

    /**
     * 构建知识记忆库服务，容器内需提供 {@link EmbeddingFunction} Bean。
     *
     * @param properties        配置属性
     * @param embeddingFunction 文本向量化函数
     * @return 知识记忆库服务
     */
    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean
    @ConditionalOnBean(EmbeddingFunction.class)
    public KnowledgeMemoryService knowledgeMemoryService(KnowledgeMemoryProperties properties,
                                                         EmbeddingFunction embeddingFunction) {
        return new KnowledgeMemoryService(properties, embeddingFunction);
    }

}
