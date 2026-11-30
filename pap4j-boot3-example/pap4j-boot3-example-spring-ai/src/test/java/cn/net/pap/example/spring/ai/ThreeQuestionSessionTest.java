package cn.net.pap.example.spring.ai;

import cn.net.pap.common.core.util.NetworkUtil;
import cn.net.pap.example.spring.ai.config.AiProperties;
import cn.net.pap.example.spring.ai.monitor.TokenMonitorOpenAiApi;
import cn.net.pap.example.spring.ai.tool.AgentTool;
import cn.net.pap.example.spring.ai.tool.FileSearchTool;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import reactor.core.publisher.Sinks;

import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 文档（四）（五）那三道成本题的<b>连续会话</b>复现：同一 chatId 一口气问完，共享会话记忆。
 * <p>
 * 与 {@link AgentEvaluationTest} 的区别：不逐题独立 chatId，复刻文档跑法；同时订阅活动轨迹，
 * 记录每题实际调用了哪些工具，便于对照 token 账单解释"这一轮花在哪"。
 * </p>
 * <pre>
 * mvn -Pagent -pl pap4j-boot3-example/pap4j-boot3-example-spring-ai test -Dtest=ThreeQuestionSessionTest
 * </pre>
 */
@SpringBootTest
public class ThreeQuestionSessionTest {

    private static final Logger log = LoggerFactory.getLogger(ThreeQuestionSessionTest.class);

    /**
     * 单题超时秒数
     */
    private static final int TIMEOUT_SECONDS = 300;

    /**
     * 端点探活超时毫秒
     */
    private static final int PROBE_TIMEOUT_MS = 1500;

    /**
     * 与 AgentEvaluationTest 对齐的 Agent 系统提示词
     */
    private static final String AGENT_SYSTEM_PROMPT = """
            你是一个资深的 Java 开发架构师。回答前必须先通过工具检索知识库，并调用 FileSearchTool-quoteEvidence 提交你依据的原文逐字摘录；核验未通过时请重新调用 FileSearchTool-readDoc 核对后再提交。
            若多次核验不通过，请如实回答“知识库中未找到依据”，绝不可脱离文档臆造。
            """;

    /**
     * 文档里连续追问的三道题
     */
    private static final List<String> QUESTIONS = List.of(
            "TREE_FLATTEN 省略 sep 时默认分隔符？",
            "TREE_FLATTEN 与 TREE_LEAF_FLATTEN 区别？",
            "树形分类路径脱敏（保前 3 位）再统一转大写，怎么组合？");

    private final ChatClient agentChatClient;
    private final AiProperties aiProperties;

    /**
     * 构造测试，注入生产环境同一个 Agent 对话客户端。
     *
     * @param agentChatClient 生产 Agent 客户端（已挂载 FileSearchTool 工具集）
     * @param aiProperties    AI 配置（用于端点探活）
     */
    @Autowired
    public ThreeQuestionSessionTest(@Qualifier("agentChatClient") ChatClient agentChatClient, AiProperties aiProperties) {
        this.agentChatClient = agentChatClient;
        this.aiProperties = aiProperties;
    }

    /**
     * 一个 chatId 连续追问三题，打印每题工具调用次数、耗时、引用文档、回答长度与工具轨迹。
     */
    @Test
    @DisplayName("三道成本题：同一会话连续追问，记录工具轨迹与逐题成本")
    public void runContinuousSession() {
        Assumptions.assumeTrue(isEndpointReachable(aiProperties.mainLlm()), "大模型端点不可达或未配置有效 api-key，跳过连续会话评测。");

        String chatId = "session-cost-3q";
        Sinks.Many<String> activitySink = Sinks.many().unicast().onBackpressureBuffer();
        List<String> activities = new CopyOnWriteArrayList<>();
        activitySink.asFlux().subscribe(activities::add);
        AtomicInteger toolCounter = new AtomicInteger();

        for (int i = 0; i < QUESTIONS.size(); i++) {
            int no = i + 1;
            String question = QUESTIONS.get(i);
            FileSearchTool.EvidenceLedger ledger = new FileSearchTool.EvidenceLedger();
            activities.clear();
            int counterBefore = toolCounter.get();
            StringBuilder answer = new StringBuilder();
            long start = System.currentTimeMillis();
            log.info("[Session] ===== Q{} 开始: {} =====", no, question);
            try {
                agentChatClient.prompt()
                        .system(AGENT_SYSTEM_PROMPT)
                        .user(question)
                        .advisors(a -> a.param(ChatMemory.CONVERSATION_ID, chatId))
                        .stream()
                        .content()
                        .doOnNext(answer::append)
                        .contextWrite(ctx -> ctx.put(AgentTool.ACTIVITY_SINK_KEY, activitySink)
                                .put(AgentTool.EVIDENCE_LEDGER_KEY, ledger)
                                .put(AgentTool.TOOL_CALL_COUNTER_KEY, toolCounter)
                                .put(TokenMonitorOpenAiApi.CHAT_ID_KEY, chatId))
                        .blockLast(Duration.ofSeconds(TIMEOUT_SECONDS));
            } catch (Exception e) {
                log.error("[Session] Q{} 调用失败", no, e);
            }
            long costMs = System.currentTimeMillis() - start;

            int toolCalls = toolCounter.get() - counterBefore;
            Set<String> docs = new TreeSet<>(ledger.getVerifiedCitations().stream()
                    .map(FileSearchTool.VerifiedCitation::relativePath).toList());
            log.info("[Session] Q{} 结束: 工具调用 {} 次 / 耗时 {} ms / 回答 {} 字符 / 引用文档 {}",
                    no, toolCalls, costMs, answer.length(), docs);
            log.info("[Session] Q{} 回答: {}", no, answer);
            for (String a : activities) {
                String oneLine = a.replace('\n', ' ').replaceAll("\\s+", " ").trim();
                if (!oneLine.isEmpty()) {
                    log.info("[Session][Q{}][trace] {}", no, oneLine);
                }
            }
        }
        log.info("[Session] 三题连续会话结束");
    }

    /**
     * 端点探活，不可达时跳过本测试（不影响构建）。
     *
     * @param config 主模型配置
     * @return 是否可达
     */
    private boolean isEndpointReachable(AiProperties.ModelConfig config) {
        if (config == null || config.baseUrl() == null || config.baseUrl().isBlank()
            || config.apiKey() == null || config.apiKey().isBlank()) {
            return false;
        }
        try {
            if (!NetworkUtil.isUrlReachable(config.baseUrl(), PROBE_TIMEOUT_MS)) {
                log.warn("[Session] 大模型端点不可达: {}，跳过连续会话评测。", config.baseUrl());
                return false;
            }
            log.info("[Session] 大模型端点探活成功: {}", config.baseUrl());
            return true;
        } catch (Exception e) {
            log.warn("[Session] 大模型端点探活失败: {}", config.baseUrl(), e);
            return false;
        }
    }
}
