package cn.net.pap.example.spring.ai.controller;

import cn.net.pap.example.spring.ai.config.AiProperties;
import cn.net.pap.example.spring.ai.monitor.TokenMonitorOpenAiApi;
import cn.net.pap.example.spring.ai.tool.AgentTool;
import cn.net.pap.example.spring.ai.tool.FileSearchTool;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.PromptTemplate;
import org.springframework.ai.chat.prompt.SystemPromptTemplate;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.core.scheduler.Schedulers;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

@RestController
@RequestMapping("/api/ai")
@Tag(name = "AI 助手测试接口", description = "提供基于 Spring AI 的响应式 RAG 对话检索和 Emoji 语义检索功能接口")
public class AiController {

    private static final Logger log = LoggerFactory.getLogger(AiController.class);

    /** 参与 Query 改写的历史消息条数上限 */
    private static final int HISTORY_CONTEXT_SIZE = 4;

    /** 知识库首轮语义召回条数 */
    private static final int KNOWLEDGE_TOP_K = 3;

    /** Emoji 检索结果默认上限 */
    private static final int DEFAULT_EMOJI_TOP_K = 10;

    /** 跨文件 markdown 链接提取正则 */
    private static final Pattern LINK_PATTERN = Pattern.compile("\\[([^\\]]+)\\]\\(([^)]+\\.md)\\)");

    /** 合法知识文档文件名白名单（防御 filterExpression 注入） */
    private static final Pattern SAFE_MD_FILE_PATTERN = Pattern.compile("^[A-Za-z0-9_.\\-/]+\\.md$");

    private final ChatClient chatClient;
    private final ChatClient agentChatClient;
    private final ChatClient queryRewriteChatClient;
    private final ChatMemory chatMemory;
    private final VectorStore knowledgeVectorStore;
    private final VectorStore emojiVectorStore;
    private final ObjectMapper objectMapper;
    private final String defaultPersona;
    private final AiProperties aiProperties;

    /**
     * 构造 AI 控制器，注入对话客户端、聊天记忆与向量库等依赖。
     *
     * @param customChatClient 自定义对话客户端
     * @param agentChatClient 智能体对话客户端
     * @param queryRewriteChatClient 查询改写对话客户端
     * @param chatMemory 聊天记忆
     * @param knowledgeVectorStore 知识库向量存储
     * @param emojiVectorStore Emoji 向量存储
     * @param objectMapper JSON 序列化器
     * @param aiProperties AI 模块配置（用于判定主模型是否认 thinking 私有字段）
     * @param defaultPersona 默认人设
     */
    public AiController(@Qualifier("customChatClient") ChatClient customChatClient,
                        @Qualifier("agentChatClient") ChatClient agentChatClient,
                        @Qualifier("queryRewriteChatClient") ChatClient queryRewriteChatClient,
                        ChatMemory chatMemory,
                        @Qualifier("knowledgeVectorStore") VectorStore knowledgeVectorStore,
                        @Qualifier("emojiVectorStore") VectorStore emojiVectorStore,
                        ObjectMapper objectMapper,
                        AiProperties aiProperties,
                        @Value("${ai.assistant.persona:Java 开发架构师}") String defaultPersona) {
        this.chatClient = customChatClient;
        this.agentChatClient = agentChatClient;
        this.queryRewriteChatClient = queryRewriteChatClient;
        this.chatMemory = chatMemory;
        this.knowledgeVectorStore = knowledgeVectorStore;
        this.emojiVectorStore = emojiVectorStore;
        this.objectMapper = objectMapper;
        this.defaultPersona = defaultPersona;
        this.aiProperties = aiProperties;
    }

    /**
     * 响应式流式对话接口 (POST 方式)
     * @param request
     * @return 处理结果对象
     */
    @Operation(summary = "响应式流式对话接口 (RAG)")
    @PostMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<String> chatStream(@RequestBody ChatRequest request) {
        return Flux.defer(() -> {
            String chatId = request.chatId() != null ? request.chatId() : "default-chat-id";

            // 0. 从 ChatMemory 获取多轮历史上下文 (取最近 4 条消息用于 Query 改写)
            List<org.springframework.ai.chat.messages.Message> fullHistory = chatMemory.get(chatId);
            List<org.springframework.ai.chat.messages.Message> history = (fullHistory != null && fullHistory.size() > HISTORY_CONTEXT_SIZE)
                    ? fullHistory.subList(fullHistory.size() - HISTORY_CONTEXT_SIZE, fullHistory.size())
                    : (fullHistory != null ? fullHistory : java.util.Collections.emptyList());

            // 1. Query 改写与 BM25 关键词提炼 (有历史会话时)
            RewriteResult rewrite = rewriteQuery(chatId, history, request.prompt());

            // 2. 多轮 RAG 文档检索 (语义召回 + 元数据精确过滤 + 去重合并)
            RetrievalResult retrieval = retrieveAndBuildContext(rewrite.searchQuery(), request.prompt());

            // 3. 记录 RAG 检索细节结构化日志
            logRagTrace(chatId, request.prompt(), rewrite.searchQuery(), rewrite.bm25Keywords(),
                    retrieval.firstDocs(), retrieval.linkedFiles(), retrieval.extraDocs(), retrieval.finalDocCount());

            // 4. 构造 System 提示词
            String systemTemplateText = """
                    你是一个资深的{persona}。请参考提供的上下文回答用户的开发问题。
                    如果没有找到确切答案，请基于你的知识合理推断并说明。
                    """;
            SystemPromptTemplate systemPromptTemplate = new SystemPromptTemplate(systemTemplateText);
            String renderedSystemPrompt = systemPromptTemplate.render(Map.of("persona", defaultPersona));

            // 5. 调用 ChatClient 流式接口
            return chatClient.prompt()
                    .system(renderedSystemPrompt)
                    .user(request.prompt())
                    .advisors(a -> a.param(ChatMemory.CONVERSATION_ID, chatId)
                                    .param(cn.net.pap.example.spring.ai.advisor.RagContextAdvisor.RAG_CONTEXT_KEY, retrieval.context()))
                    .stream()
                    .content()
                    // 【设计决策】：为了防止 W3C SSE (Server-Sent Events) 协议在流式传输时吞噬首尾空格或换行符
                    // （例如："### " 后的空格被吞噬导致前端 marked 无法正确解析为 h3 标题标签），
                    // 采用配置精简字段的 JSON 包装传输方案。将每一个文本块打包为 {"v": "..."}，
                    // 通过 JSON 的自动转义机制确保传输的空白字符在前端能被 100% 还原。
                    .map(chunk -> {
                        try {
                            return this.objectMapper.writeValueAsString(Map.of("v", chunk));
                        } catch (Exception e) {
                            log.error("JSON serialization failed for stream chunk", e);
                            return "{\"v\":\"\"}";
                        }
                    })
                    .contextWrite(ctx -> ctx.put(TokenMonitorOpenAiApi.CHAT_ID_KEY, chatId));
        }).subscribeOn(Schedulers.boundedElastic());
    }

    /**
     * Agent 模式响应式流式对话接口 (自主规划、Tool 检索与 Guardrail 原文引用硬校验)
     *
     * @param request 对话请求对象
     * @return 处理结果流
     */
    @Operation(summary = "Agent 模式响应式流式对话接口 (自主规划、Tool 检索与 Guardrail 原文引用硬校验)")
    @PostMapping(value = "/agent/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<String> agentChatStream(@RequestBody ChatRequest request) {
        return Flux.defer(() -> {
            String chatId = request.chatId() != null ? request.chatId() : "default-agent-chat-id";
            String renderedSystemPrompt = buildAgentSystemPrompt();
            AtomicBoolean isThinking = new AtomicBoolean(false);
            FileSearchTool.EvidenceLedger evidenceLedger = new FileSearchTool.EvidenceLedger();
            // 累计工具调用次数（纯观测，不参与任何限流）
            AtomicInteger toolCallCounter = new AtomicInteger(0);

            // 用于实时收集工具执行轨迹并注入思考区的响应式 Sink
            Sinks.Many<String> activitySink = Sinks.many().multicast().onBackpressureBuffer();
            Flux<String> activityFlux = activitySink.asFlux().map(act -> {
                if (isThinking.compareAndSet(false, true)) {
                    return "<thinking>\n" + act;
                }
                return act;
            });

            String model = aiProperties.mainLlm() != null ? aiProperties.mainLlm().model() : null;
            Flux<String> llmFlux = agentChatClient.prompt()
                    .system(renderedSystemPrompt)
                    .user(request.prompt())
                    .options(org.springframework.ai.openai.OpenAiChatOptions.builder()
                            .extraBody(model != null && model.toLowerCase(java.util.Locale.ROOT).contains("deepseek")
                                    ? Map.of("thinking", Map.of("type", Boolean.FALSE.equals(request.thinking()) ? "disabled" : "enabled"))
                                    : Map.of())
                            .build())
                    .advisors(a -> a.param(ChatMemory.CONVERSATION_ID, chatId))
                    .stream()
                    .chatResponse()
                    .map(chatResponse -> formatAgentResponseChunk(chatResponse, isThinking))
                    .filter(chunk -> !chunk.isEmpty())
                    .doFinally(sig -> activitySink.tryEmitComplete());

            return Flux.merge(activityFlux, llmFlux)
                    .concatWith(Mono.defer(() -> {
                        if (isThinking.compareAndSet(true, false)) {
                            return Mono.just("\n</thinking>\n\n");
                        }
                        return Mono.empty();
                    }))
                    // Guardrail 出口关卡：在流结束时直接拼接已核验的文档相对路径与原文引用摘要字符串返回
                    .concatWith(Mono.fromSupplier(evidenceLedger::formatGuardrailFooter)
                            .filter(footer -> !footer.isEmpty()))
                    .map(this::serializeStreamChunk)
                    .contextWrite(ctx -> ctx.put(AgentTool.ACTIVITY_SINK_KEY, activitySink)
                            .put(AgentTool.EVIDENCE_LEDGER_KEY, evidenceLedger)
                            .put(AgentTool.TOOL_CALL_COUNTER_KEY, toolCallCounter)
                            .put(TokenMonitorOpenAiApi.CHAT_ID_KEY, chatId));
        }).subscribeOn(Schedulers.boundedElastic());
    }

    private String buildAgentSystemPrompt() {
        String systemTemplateText = """
                你是一个资深的{persona}。回答前必须先通过工具检索知识库，并调用 FileSearchTool-quoteEvidence 提交你依据的原文逐字摘录；核验未通过时请重新调用 FileSearchTool-readDoc 核对后再提交。
                若多次核验不通过，请如实回答“知识库中未找到依据”，绝不可脱离文档臆造。
                """;
        SystemPromptTemplate systemPromptTemplate = new SystemPromptTemplate(systemTemplateText);
        return systemPromptTemplate.render(Map.of("persona", defaultPersona));
    }

    private String formatAgentResponseChunk(ChatResponse chatResponse, AtomicBoolean isThinking) {
        if (chatResponse.getResult() == null || chatResponse.getResult().getOutput() == null) {
            return "";
        }
        var output = chatResponse.getResult().getOutput();
        String reasoning = extractReasoning(chatResponse);
        String content = output.getText() != null ? output.getText() : "";

        StringBuilder chunkBuilder = new StringBuilder();
        if (!reasoning.isEmpty()) {
            if (isThinking.compareAndSet(false, true)) {
                chunkBuilder.append("<thinking>\n");
            }
            chunkBuilder.append(reasoning);
        }
        if (!content.isEmpty()) {
            if (isThinking.compareAndSet(true, false)) {
                chunkBuilder.append("\n</thinking>\n\n");
            }
            chunkBuilder.append(content);
        }
        return chunkBuilder.toString();
    }

    private String serializeStreamChunk(String chunk) {
        try {
            return this.objectMapper.writeValueAsString(Map.of("v", chunk));
        } catch (Exception e) {
            log.error("[AiController] 流式文本块 JSON 序列化失败", e);
            return "{\"v\":\"\"}";
        }
    }

    /**
     * 跨 provider 提取思考内容：OpenAI 系在消息级属性 {@code reasoningContent}，
     * Ollama 在 Generation 级元数据 {@code thinking}。取不到返回空串，对非思考模型无副作用。
     *
     * @param chatResponse 流式/非流式响应
     * @return 思考内容；无思考内容时返回空串，永不为 null
     */
    private String extractReasoning(ChatResponse chatResponse) {
        var result = chatResponse.getResult();
        if (result == null || result.getOutput() == null) {
            return "";
        }

        // 1. OpenAI 系：消息级属性，键名由 Spring AI 映射，恒为 reasoningContent
        Object reasoning = result.getOutput().getMetadata().get("reasoningContent");

        // 2. Ollama 系：Generation 级元数据
        if (reasoning == null && result.getMetadata() != null) {
            reasoning = result.getMetadata().get("thinking");
        }

        return reasoning != null ? reasoning.toString() : "";
    }

    private record RewriteResult(String searchQuery, String bm25Keywords) {}

    private RewriteResult rewriteQuery(String chatId,
                                       List<org.springframework.ai.chat.messages.Message> history,
                                       String originalPrompt) {
        if (history.isEmpty()) {
            log.info("无历史会话 - chatId: {}, 原始: '{}'", chatId, originalPrompt);
            return new RewriteResult(originalPrompt, "");
        }

        String modelResult = null;
        try {
            String historyText = history.stream()
                    .map(m -> m.getMessageType() + ": " + m.getText())
                    .collect(Collectors.joining("\n"));

            modelResult = queryRewriteChatClient.prompt()
                    .user(u -> u.text("历史上下文:\n{history}\n\n最新提问: {query}")
                                .param("history", historyText)
                                .param("query", originalPrompt))
                    .call()
                    .content();

            ProcessResult result = parseModelResult(modelResult);
            if (result != null) {
                String searchQuery = result.rewrittenQuery().isEmpty() ? originalPrompt : result.rewrittenQuery();
                String bm25Keywords = result.bm25Keywords();
                log.info("Query 改写与提炼成功 - chatId: {}, 原始: '{}' -> 改写: '{}' | 关键词: '{}'",
                        chatId, originalPrompt, searchQuery, bm25Keywords);
                return new RewriteResult(searchQuery, bm25Keywords);
            } else {
                log.warn("Query 改写与提炼 JSON 解析失败，降级不改写直接回答 - chatId: {}, 原始: '{}', 模型返回: {}",
                        chatId, originalPrompt, modelResult);
                return new RewriteResult(originalPrompt, "");
            }
        } catch (Exception e) {
            log.error("Query 改写提炼异常，降级不改写直接回答 - chatId: {}, 原始: '{}', 模型返回: {}",
                    chatId, originalPrompt, modelResult, e);
            return new RewriteResult(originalPrompt, "");
        }
    }

    private record RetrievalResult(List<Document> firstDocs, List<String> linkedFiles,
                                   List<Document> extraDocs, String context, int finalDocCount) {}

    private RetrievalResult retrieveAndBuildContext(String searchQuery, String originalPrompt) {
        // 1. 第一次检索：使用改写后的 searchQuery 进行语义召回
        List<Document> firstDocs = new ArrayList<>(knowledgeVectorStore.similaritySearch(
                SearchRequest.builder()
                        .query(searchQuery)
                        .topK(KNOWLEDGE_TOP_K)
                        .build()
        ));

        // 2. 第二次检索：从已召回文档中提取跨文件链接，使用元数据（Metadata）进行精确过滤召回，规避语义检索漂移
        List<String> linkedFiles = extractMarkdownLinkFiles(firstDocs);
        List<Document> extraDocs = new ArrayList<>();
        List<Document> docs = new ArrayList<>(firstDocs);

        if (!linkedFiles.isEmpty()) {
            // 构建多文件精准过滤表达式，如：(source == 'file1.md' || source == 'file2.md')
            String fileConditions = linkedFiles.stream()
                    // 防御性过滤：仅放行白名单内的合法文件名，杜绝 filterExpression 注入
                    .filter(file -> SAFE_MD_FILE_PATTERN.matcher(file).matches())
                    .map(file -> "source == '" + file + "'")
                    .collect(Collectors.joining(" || "));

            extraDocs.addAll(knowledgeVectorStore.similaritySearch(
                    SearchRequest.builder()
                            .query(originalPrompt)
                            .topK(linkedFiles.size())
                            .filterExpression("(" + fileConditions + ")")
                            .build()
            ));

            // 按文本内容去重合并
            Set<String> seenTexts = firstDocs.stream().map(Document::getText).collect(Collectors.toSet());
            for (Document extra : extraDocs) {
                if (!seenTexts.contains(extra.getText())) {
                    docs.add(extra);
                    seenTexts.add(extra.getText());
                }
            }
        }

        // 3. 记录 RAG 检索细节结构化日志
        String context = docs.stream()
                .map(Document::getText)
                .collect(Collectors.joining("\n\n---\n\n"));

        return new RetrievalResult(firstDocs, linkedFiles, extraDocs, context, docs.size());
    }

    /**
     * Emoji 语义检索接口 (利用提示词工程将业务词翻译为物理事物词，再通过向量数据库召回)
     *
     * 【优化提示】：
     * 关于提高 Emoji 语义检索召回率与命中率，有以下三种可选架构思路：
     * 1. 方案 A：多词拆分并行语义检索
     *    - 原理：将 LLM 翻译出的多个关键词拆开，并行发起多次向量数据库 similaritySearch，最后在内存中以 Max-Pooling 策略进行排重，并保留最高相似度得分进行排序。
     *    - 优缺点：解决多词堆叠时的 Attention 退化与稀释问题，语义联想范围广；但由于增加了 N 次向量化计算与 N 次向量数据库检索，在大并发或 CPU 受限下有性能开销。
     * 2. 方案 B：双路混合检索 (字面精确匹配优先 + 向量语义匹配兜底)
     *    - 原理：将所有词合并成一句话计算 1 次向量作为语义兜底；同时，在 JVM 内存中缓存倒排索引，并进行字符串精确碰撞算分。最后将向量相关性得分与字面匹配得分进行线性加权混合排序。
     *    - 优缺点：计算开销极低，且对于具有强字面意图的场景（如精确关键词）可确保 100% 精确命中（字面匹配排在最前），弥补了稠密向量匹配对符号或特定词语不敏感的局限。
     * 3. 方案 C：交叉编码器重排 (Cross-Encoder / Reranker)
     *    - 原理：第一阶段使用向量检索（方案A或B）大范围召回候选集（如前 50 个），第二阶段使用重排模型（如 bge-reranker）将用户查询词与候选集中的 Emoji 文本描述拼接后一起输入神经网络，利用多层交叉自注意力机制强行让每个字符进行对比对齐，算出最终的对齐匹配概率并重排。
     *    - 优缺点：精准度与相关性在所有方案中最高，对细微词义差别捕捉极佳；但二阶段的模型推理会显著增加检索的整体响应延迟，适合对准确度有极致要求的场景。
     */
    /** Emoji 检索关键词生成的系统提示词（提取为类常量，避免 searchEmoji 方法体过长） */
    private static final String EMOJI_SYSTEM_PROMPT = """
                你是 Unicode Emoji 语义检索关键词生成器。
                你的任务：
                    根据用户输入的 UI 功能、按钮名称、业务场景或操作意图，
                    生成最适合从 Unicode Emoji 注解（CLDR annotations）中检索的关键词。
                注意：
                    你的输出会直接用于向量数据库检索 Emoji，
                    目标是提高 Emoji 召回率，而不是解释业务。
                生成规则：
                1. 必须保留用户原始输入中的核心含义。
                2. 输出内容只能包含以下类型：
                    - Emoji 官方注解中可能出现的词
                    - 具体物体名称
                    - 动作名称
                    - 状态描述
                    - 符号名称
                    - 人物或自然元素
                    - 常见同义词
                3. 禁止输出：
                    - 页面名称
                    - 菜单名称
                    - 系统模块名称
                    - 管理后台术语
                    - 数据库字段名称
                    - 产品功能树
                    - 业务流程名称
                例如禁止：
                订单管理
                用户管理
                支付管理
                优惠券设置
                广告管理
                会员中心
                4. 不要把一个业务场景扩展成大量业务模块。
                5. 输出数量：
                    - 简单场景：8~15个关键词
                    - 复杂场景：15~25个关键词
                6. 输出格式：
                    - 只输出关键词
                    - 使用空格分隔
                    - 不换行
                    - 不解释
                    - 不输出 Emoji 字符
                示例：
                    输入：
                        设置
                    输出：
                        设置 配置 齿轮 工具 调整 选项 开关 控制 参数
                    输入：
                        支付付款
                    输出：
                        支付 付款 钱 金钱 现金 钞票 钱包 信用卡 银行卡 卡片 交易 货币 财务
                    输入：
                        写邮件
                    输出：
                        邮件 信件 信封 文字 通信 发送 接收 信箱 文件
                    输入：
                        我的账号
                    输出：
                        用户 个人 账号 账户 头像 人物 身份 资料 会员
                    输入：
                        返回上一页
                    输出：
                        返回 回退 后退 箭头 左方向 方向 标记
                    输入：
                        删除内容
                    输出：
                        删除 清除 移除 垃圾桶 废弃 叉号 禁止
                """;

    /**
     * Emoji 语义检索接口，提示词改写后进行向量检索。
     *
     * @param request 检索请求
     * @return Emoji 检索结果列表
     */
    @Operation(summary = "Emoji 语义检索接口")
    @PostMapping("/emoji")
    public Mono<List<EmojiResponse>> searchEmoji(@RequestBody EmojiRequest request) {
        return Mono.fromCallable(() -> {
            String rewrittenQuery = chatClient.prompt()
                    .system(EMOJI_SYSTEM_PROMPT)
                    .user(request.prompt())
                    .call()
                    .content();

            log.info("用户 Emoji 查询: '{}', 提示词工程转换后的物理词汇: '{}'", request.prompt(), rewrittenQuery);

            int limit = request.topK() > 0 ? request.topK() : DEFAULT_EMOJI_TOP_K;

            // 使用转换后的词语去向量库中检索
            List<Document> docs = emojiVectorStore.similaritySearch(
                    SearchRequest.builder()
                            .query(rewrittenQuery)
                            .topK(limit)
                            .build()
            );

            // 拼装返回结果
            return docs.stream()
                    .map(doc -> new EmojiResponse(
                            (String) doc.getMetadata().get("emoji"),
                            doc.getText(),
                            doc.getScore() != null ? doc.getScore().doubleValue() : 0.0
                    ))
                    .collect(Collectors.toList());
        }).subscribeOn(Schedulers.boundedElastic());
    }

    /**
     * Emoji 检索请求 DTO
     * @param prompt UI 功能 / 按钮名称 / 业务场景描述
     * @param topK 返回候选数量上限
     */
    public record EmojiRequest(
            @Schema(description = "UI 功能 / 按钮名称 / 业务场景描述") String prompt,
            @Schema(description = "返回候选数量上限") int topK) {}

    /**
     * Emoji 检索响应 DTO
     * @param emoji Emoji 字符
     * @param description Emoji 语义描述
     * @param score 相似度得分
     */
    public record EmojiResponse(
            @Schema(description = "Emoji 字符") String emoji,
            @Schema(description = "Emoji 语义描述") String description,
            @Schema(description = "相似度得分") double score) {}

    /**
     * 对话请求 DTO
     * @param prompt 用户提问内容
     * @param chatId 会话 ID（用于多轮记忆）
     * @param thinking 是否开启深度思考（不传则沿用模型默认）
     */
    public record ChatRequest(
            @Schema(description = "用户提问内容") String prompt,
            @Schema(description = "会话 ID（用于多轮记忆）") String chatId,
            @Schema(description = "是否开启深度思考（不传则沿用模型默认）") Boolean thinking) {}

    /**
     * 从文档列表中提取所有 markdown 跨文件链接的显示文本。
     * 例如 "详见 [DIV2 — 高精度舍入除法函数](function_div2.md)" 会提取出 "DIV2 — 高精度舍入除法函数"。
     * 这些显示文本描述了被链接文档的核心内容，将作为二次检索的查询词，
     * 从而把关联文档也召回到上下文中。
     */
    private List<String> extractMarkdownLinkFiles(List<Document> docs) {
        return docs.stream()
                .map(Document::getText)
                .flatMap(text -> {
                    Matcher matcher = LINK_PATTERN.matcher(text);
                    List<String> files = new ArrayList<>();
                    while (matcher.find()) {
                        // 提取链接的实际指向文件名，用于元数据精准召回
                        String file = matcher.group(2);
                        // 安全校验：仅放行白名单内的合法文档文件名，防止拼接进 filterExpression 造成注入逃逸
                        if (SAFE_MD_FILE_PATTERN.matcher(file).matches()) {
                            files.add(file);
                        } else {
                            log.warn("跳过不安全的跨文件链接目标: '{}'", file);
                        }
                    }
                    return files.stream();
                })
                .distinct()
                .collect(Collectors.toList());
    }

    private record RagTrace(String chatId, String query, String rewrittenQuery, String bm25Keywords, List<DocTrace> firstPassDocs, List<String> extractedLinks,
                            List<DocTrace> secondPassDocs, int finalDocCount) {
    }

    private record DocTrace(String id, Map<String, Object> metadata, String content, Boolean merged) {
    }

    private void logRagTrace(String chatId, String query, String rewrittenQuery, String bm25Keywords, List<Document> firstDocs, List<String> linkedTexts, List<Document> extraDocs, int finalCount) {
        try {
            List<DocTrace> firstTraces = firstDocs.stream().map(doc -> new DocTrace(doc.getId(), doc.getMetadata(), doc.getText(), null)).toList();

            List<DocTrace> secondTraces = new ArrayList<>();
            if (!extraDocs.isEmpty()) {
                Set<String> firstTexts = firstDocs.stream().map(Document::getText).collect(Collectors.toSet());
                for (Document doc : extraDocs) {
                    boolean isMerged = !firstTexts.contains(doc.getText());
                    secondTraces.add(new DocTrace(doc.getId(), doc.getMetadata(), doc.getText(), isMerged));
                }
            }

            RagTrace trace = new RagTrace(chatId, query, rewrittenQuery, bm25Keywords, firstTraces, linkedTexts, secondTraces, finalCount);
            String json = objectMapper.writeValueAsString(trace);
            log.info("RAG Trace Detail - chatId: {}, trace: {}", chatId, json);
        } catch (Exception e) {
            log.error("Failed to serialize RAG trace detail for chatId: {}", chatId, e);
        }
    }

    private record ProcessResult(String rewrittenQuery, String bm25Keywords) {}

    private ProcessResult parseModelResult(String jsonResponse) {
        if (jsonResponse == null || jsonResponse.isBlank()) {
            return null;
        }
        try {
            String cleanJson = jsonResponse.trim();
            // 去除 ```json 和 ``` 标记
            if (cleanJson.startsWith("```")) {
                cleanJson = cleanJson.replaceAll("^```(json)?", "").replaceAll("```$", "").trim();
            }
            com.fasterxml.jackson.databind.JsonNode node = objectMapper.readTree(cleanJson);
            String rewritten = node.path("rewrittenQuery").asText("").trim();
            String keywords = node.path("bm25Keywords").asText("").trim();
            return new ProcessResult(rewritten, keywords);
        } catch (Exception e) {
            log.error("【Query 解析】解析模型 JSON 失败，返回原文本: {}", jsonResponse, e);
            return null;
        }
    }

}