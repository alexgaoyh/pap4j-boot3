package cn.net.pap.knowledge.memory.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 知识记忆库配置属性。
 */
@Data
@ConfigurationProperties(prefix = "knowledge-memory")
public class KnowledgeMemoryProperties {

    /**
     * 是否启用知识记忆库
     */
    private boolean enabled = true;

    /**
     * SQLite 数据库文件路径
     */
    private String dbPath = "data/knowledge-memory.db";

    /**
     * 向量维度
     */
    private int dim = 1024;

    /**
     * 单块最大字符数
     */
    private int chunkSize = 800;

    /**
     * 默认有效期天数，小于等于 0 表示不自动过期
     */
    private int defaultTtlDays = 0;

    /**
     * 按来源类型覆盖有效期天数：key 为 source 精确匹配，value 小于等于 0 表示不过期；
     * 未匹配时回退 defaultTtlDays
     */
    private Map<String, Integer> ttlBySource = new LinkedHashMap<>();

    /**
     * 判定同一结论的高置信度文本相似度阈值（词元 3-gram Jaccard），默认 0.35
     */
    private double matchHighThreshold = 0.35;

    /**
     * 判定疑似冲突的低置信度文本相似度阈值，默认 0.20
     */
    private double matchLowThreshold = 0.20;

    /**
     * 可选：自定义 sqlite-vec 原生扩展文件路径（如 vec0.dll / vec0.so）。
     * 不配置时自动按平台加载 classpath 内嵌扩展（native/sqlite-vec/&lt;platform&gt;/vec0.*），均不可用时使用 JVM 余弦扫描
     */
    private String vecExtension;

}
