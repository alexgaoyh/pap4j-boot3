package cn.net.pap.knowledge.memory.dto;

/**
 * 检索选项。
 *
 * @param scope           检索作用域（项目/身份隔离标识），null 表示跨全部作用域
 * @param includeHistory  是否包含非 active 的历史知识点
 * @param includeConflict 是否包含已标记疑似冲突的知识点
 * @param minAuthority    最低权威度阈值（0~1），低于该值的知识点不返回
 * @param minConfidence   最低置信度阈值（0~1），低于该值的知识点不返回
 * @param expandGraph     是否启用知识图谱一跳扩展，将关联知识点的活跃块并入候选池
 */
public record SearchOptions(String scope, boolean includeHistory, boolean includeConflict,
                            double minAuthority, double minConfidence, boolean expandGraph) {

    /**
     * 兼容构造：默认最低权威度与最低置信度均为 0，不启用图谱扩展。
     *
     * @param scope           检索作用域
     * @param includeHistory  是否包含历史知识点
     * @param includeConflict 是否包含疑似冲突知识点
     */
    public SearchOptions(String scope, boolean includeHistory, boolean includeConflict) {
        this(scope, includeHistory, includeConflict, 0.0d, 0.0d, false);
    }

    /**
     * 兼容构造：不启用图谱扩展。
     *
     * @param scope           检索作用域
     * @param includeHistory  是否包含历史知识点
     * @param includeConflict 是否包含疑似冲突知识点
     * @param minAuthority    最低权威度阈值（0~1）
     * @param minConfidence   最低置信度阈值（0~1）
     */
    public SearchOptions(String scope, boolean includeHistory, boolean includeConflict,
                         double minAuthority, double minConfidence) {
        this(scope, includeHistory, includeConflict, minAuthority, minConfidence, false);
    }

    /**
     * 创建检索选项并校验阈值范围。
     *
     * @param scope           检索作用域
     * @param includeHistory  是否包含历史知识点
     * @param includeConflict 是否包含疑似冲突知识点
     * @param minAuthority    最低权威度阈值（0~1）
     * @param minConfidence   最低置信度阈值（0~1）
     * @param expandGraph     是否启用图谱扩展
     */
    public SearchOptions {
        if (minAuthority < 0.0d || minAuthority > 1.0d) {
            throw new IllegalArgumentException("minAuthority 必须在 [0,1] 范围内");
        }
        if (minConfidence < 0.0d || minConfidence > 1.0d) {
            throw new IllegalArgumentException("minConfidence 必须在 [0,1] 范围内");
        }
    }

    /**
     * 默认检索选项：默认作用域、不含历史、包含冲突标记、不限制权威度与置信度、不启用图谱扩展。
     *
     * @return 默认检索选项
     */
    public static SearchOptions defaults() {
        return new SearchOptions("default", false, true, 0.0d, 0.0d, false);
    }

    /**
     * 跨全部作用域的检索选项：不含历史、包含冲突标记、不限制权威度与置信度、不启用图谱扩展。
     *
     * @return 跨作用域检索选项
     */
    public static SearchOptions allScopes() {
        return new SearchOptions(null, false, true, 0.0d, 0.0d, false);
    }

    /**
     * 指定作用域的检索选项：不含历史、包含冲突标记、不限制权威度与置信度、不启用图谱扩展。
     *
     * @param scope 作用域（项目/身份隔离标识）
     * @return 指定作用域的检索选项
     */
    public static SearchOptions of(String scope) {
        return new SearchOptions(scope, false, true, 0.0d, 0.0d, false);
    }

}
