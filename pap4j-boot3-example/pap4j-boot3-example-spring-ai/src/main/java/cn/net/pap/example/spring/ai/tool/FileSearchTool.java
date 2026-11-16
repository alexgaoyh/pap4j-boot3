package cn.net.pap.example.spring.ai.tool;

import cn.net.pap.common.core.search.FileSearch;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.model.tool.internal.ToolCallReactiveContextHolder;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Sinks;
import reactor.util.context.ContextView;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

/**
 * 基于 {@link FileSearch} 的进程内文件检索智能体工具。
 * <p>
 * 工具集按「检索 / 读取 / 结构 / 核验」四类职责收拢，避免语义重叠造成的选择成本：
 * <ul>
 *   <li>{@code grepContent}：内容精确检索，返回文件 + 行号 + 命中行</li>
 *   <li>{@code readDoc}：正文读取（全文或行号切片）</li>
 *   <li>{@code getOutline}：标题大纲，低成本建立长文结构</li>
 *   <li>{@code quoteEvidence}：原文引用硬校验，构成 Guardrail 核验链</li>
 * </ul>
 */
@Component
public class FileSearchTool implements AgentTool {

    private static final Logger log = LoggerFactory.getLogger(FileSearchTool.class);

    /**
     * 单次内容检索最大放行匹配行数（多关键词共享的总预算）
     */
    private static final long MAX_GREP_LINES = 30;

    /**
     * 单次内容检索允许的关键词个数上限
     */
    private static final int MAX_GREP_KEYWORDS = 5;

    /**
     * 单个关键词的最大放行行数，避免泛词吃光全局行预算
     */
    private static final int MAX_LINES_PER_KEYWORD = 6;

    /**
     * 命中行前后上下文行数。
     * <p>取 0：配额按「返回行数」计，命中行 ±1 行会连空行、标题一起占配额
     * （6 行配额只剩 2~3 条真命中），因此只返回命中行本身。
     */
    private static final int CONTEXT_LINES = 0;

    /**
     * 单次整文档读取最大字符数，防止把一篇长文塞爆上下文
     */
    private static final int MAX_READ_CHARS = 12_000;

    /**
     * 单次切片读取最大放行行数，防止大范围读取塞爆提示词上下文
     */
    private static final int MAX_READ_LINES = 200;

    /**
     * 单次大纲最大标题条数
     */
    private static final int MAX_OUTLINE_ITEMS = 60;

    /**
     * 原文引用核验最小归一化有效字符数，防止单字/单词糊弄过关
     */
    private static final int MIN_QUOTE_NORMALIZED_LENGTH = 8;

    /**
     * 原文引用核验最大连续「整批未通过」次数（超限触发熔断降级，防死循环）
     */
    private static final int MAX_QUOTE_FAIL_ATTEMPTS = 2;

    /**
     * 尾帧展示单条原文摘录的最大预览字符数
     */
    private static final int MAX_QUOTE_PREVIEW_CHARS = 80;

    private final Path sandboxRoot;
    private final DomainGlossaryService glossaryService;

    /**
     * 构造文件检索工具，自适应探测沙箱根目录并注入领域术语词典服务。
     *
     * @param configuredRoot  用户自定义配置的根路径，若为空则自适应定位默认知识库路径
     * @param glossaryService 领域术语词典服务，用于同义词膨胀与专有函数映射
     */
    public FileSearchTool(@Value("${ai.search.sandbox-root:}") String configuredRoot,
                          DomainGlossaryService glossaryService) {
        this.sandboxRoot = resolveSandboxRoot(configuredRoot);
        this.glossaryService = glossaryService != null ? glossaryService : new DomainGlossaryService();
        log.info("[FileSearchTool] 知识库检索沙箱已就绪，根目录: {}", this.sandboxRoot);
    }

    /**
     * 获取沙箱根路径。
     *
     * @return 绝对规范化路径
     */
    public Path getSandboxRoot() {
        return sandboxRoot;
    }

    /**
     * 将当前工具的执行动作与结果摘要推送到响应式上下文关联的流式通知通道中，
     * 用于实时同步至前端作为 Agent 思考（Thinking）的一部分展现。
     *
     * @param text 待推送的活动摘要文本
     */
    private void emitActivity(String text) {
        try {
            ContextView ctx = ToolCallReactiveContextHolder.getContext();
            if (ctx == null || !ctx.hasKey(AgentTool.ACTIVITY_SINK_KEY)) {
                return;
            }
            Sinks.Many<String> sink = ctx.get(AgentTool.ACTIVITY_SINK_KEY);
            if (sink == null) {
                return;
            }
            // 累计序号：本节会话第几次工具动作，包裹后插入轨迹行首
            int callNo = ctx.hasKey(AgentTool.TOOL_CALL_COUNTER_KEY)
                         && ctx.get(AgentTool.TOOL_CALL_COUNTER_KEY) instanceof AtomicInteger counter
                    ? counter.incrementAndGet() : 0;
            sink.tryEmitNext(callNo > 0
                    ? text.replaceFirst("^(\\s*>\\s*)", "$1`#" + callNo + "` ")
                    : text);
        } catch (Exception e) {
            log.error("[FileSearchTool] 反应式通知发送异常", e);
        }
    }


    /**
     * 工具：一次检索 1~5 个关键词/专有名词，返回「未命中清单」+「命中文件、行号、内容」。
     * <p>
     * 合并多个词的原因：模型确认「某能力是否存在」时，原先只能串行试探（一次一个词 = 一轮 LLM 往返，
     * 全部空手还要多跑 3~5 轮）。一次调用把未命中以清单形式返回，可当场终止探测链。
     * <p>
     * 内部逐词调用 {@link FileSearch#grep}，而不是多词一次 OR：逐词隔离才能准确归属「哪个词命中 /
     * 哪个词未命中」，且每个词独立配额，避免泛词（如 {@code LIST}）吃光全局行预算。
     * 知识库规模很小，多扫几遍的 I/O 可忽略，真正省下的是 LLM 往返轮次。
     *
     * @param keywords 1~5 个关键词，用 {@code |} 分隔（单个词直接传），例如 {@code LIST_MAP|lambda|LENGTH}
     * @return 「未命中清单」+「按文件归组的命中行」
     */
    @Tool(name = "FileSearchTool-grepContent", description = "在知识库中精确检索 1~5 个关键词/专有名词，一次性返回【未命中清单】和【命中文件、行号、内容】。多个同类词（如 LIST_MAP|lambda|LENGTH）请合并成一次调用，不要逐个试探。")
    public String grepContent(
            @ToolParam(description = "1~5 个关键词，用 | 分隔，例如 TREE_FLATTEN|LIST_JOIN；单个词直接传") String keywords) {
        List<String> words = new ArrayList<>();
        for (String raw : keywords == null ? new String[0] : keywords.split("[|,;，；、\\s]+")) {
            String word = raw.trim();
            // 单字符关键词噪声太大；忽略大小写去重；超过上限直接丢弃
            if (word.length() >= 2 && words.size() < MAX_GREP_KEYWORDS
                && words.stream().noneMatch(word::equalsIgnoreCase)) {
                words.add(word);
            }
        }
        if (words.isEmpty()) {
            emitActivity("> ❌ **[检索失败]** 关键词为空\n\n");
            return "错误：检索关键词不能为空（请传 1~5 个关键词，多个词用 | 分隔）";
        }
        emitActivity("\n> 🔎 **[智能体内容精确检索]** 检索关键词: "
                     + words.stream().map(w -> "`" + w + "`").collect(Collectors.joining(" / ")) + "\n");

        List<String> misses = new ArrayList<>();
        Set<String> seenLines = new HashSet<>();
        StringBuilder hits = new StringBuilder();
        long budget = MAX_GREP_LINES;

        for (String word : words) {
            String mapped = glossaryService.expand(word);
            boolean isMapped = !mapped.equalsIgnoreCase(word);
            long quota = Math.min(MAX_LINES_PER_KEYWORD, budget);
            if (quota <= 0) {
                break;
            }
            try {
                List<FileSearch.FileMatch> matches = FileSearch.grep(sandboxRoot,
                        FileSearch.SearchOptions.ofKeywords(isMapped ? new String[]{word, mapped} : new String[]{word})
                                .withCaseSensitive(false)
                                .withContextLines(CONTEXT_LINES)
                                .withMaxLines(quota));
                StringBuilder block = new StringBuilder();
                int matched = 0;
                int added = 0;
                for (FileSearch.FileMatch fileMatch : matches) {
                    String relative = sandboxRoot.relativize(fileMatch.file()).toString().replace('\\', '/');
                    StringBuilder fileBlock = new StringBuilder();
                    for (FileSearch.LineMatch line : fileMatch.lines()) {
                        matched++;
                        // 同一行可能被多个关键词命中，跨词去重，避免重复输出、重复占预算
                        if (!seenLines.add(relative + "#" + line.lineNumber())) {
                            continue;
                        }
                        fileBlock.append("L").append(line.lineNumber()).append(": ").append(line.text()).append("\n");
                        added++;
                    }
                    if (fileBlock.length() > 0) {
                        block.append("### 文件: ").append(relative).append("\n").append(fileBlock).append("\n");
                    }
                }
                if (matched == 0) {
                    misses.add(word + (isMapped ? "（含关联词 " + mapped + "）" : ""));
                } else {
                    hits.append(block);
                    budget -= added;
                }
            } catch (IOException e) {
                log.error("[FileSearchTool] 内容检索失败, keyword: {}", word, e);
                misses.add(word + "（检索异常）");
            }
        }

        emitActivity("> 📄 **[检索反馈]** 命中 " + (words.size() - misses.size()) + "/" + words.size()
                     + " 个关键词，未命中 " + misses.size() + " 个\n\n");
        return "### 未命中（" + misses.size() + " 个）\n"
               + (misses.isEmpty() ? "（无，本次检索的关键词均有命中）"
                : misses.stream().map(m -> "- " + m).collect(Collectors.joining("\n")))
               + "\n\n" + hits;
    }

    /**
     * 工具：读取单篇文档正文，支持全文与行号切片两种模式。
     * <p>
     * 合并了原有「全文读取」与「行区间读取」两种能力，模型无需在两者间做选择：
     * 只传 path 读全文；传 startLine/endLine 则切片读取。
     *
     * @param path      相对于知识库根目录的文档路径，例如 {@code function_tree_flatten.md}
     * @param startLine 起始行号（从 1 开始，包含）；为空则从首行开始
     * @param endLine   结束行号（包含）；为空则读取到末尾
     * @return 文档正文或指定行区间的片段；越界、不存在或过大时返回可预期的错误文本
     */
    @Tool(name = "FileSearchTool-readDoc", description = "读取知识库文档正文。只传 path 读全文；传 startLine/endLine 读指定行号区间（推荐先用 grepContent 拿到行号再切片，避免长文塞爆上下文）。")
    public String readDoc(
            @ToolParam(description = "文档相对路径，如 function_tree_flatten.md、function_isblank.md") String path,
            @ToolParam(description = "起始行号（从 1 开始，包含）；省略则读全文") Integer startLine,
            @ToolParam(description = "结束行号（包含）；省略则读到末尾") Integer endLine) {
        boolean sliced = startLine != null || endLine != null;
        emitActivity("\n> 📖 **[智能体文档阅读]** 阅读文档: `" + path + "`"
                     + (sliced ? " (L" + startLine + "-" + endLine + ")" : " (全文)") + "\n");
        if (path == null || path.isBlank()) {
            emitActivity("> ❌ **[读取失败]** 路径为空\n\n");
            return "错误：文档路径不能为空";
        }
        try {
            Path target = sandboxRoot.resolve(path).normalize();
            // 防止 ../../ 目录穿越读取沙箱外的文件
            if (!target.startsWith(sandboxRoot)) {
                emitActivity("> ❌ **[安全拦截]** 路径越界沙箱\n\n");
                return "错误：路径越界，仅允许访问知识库目录内的文档";
            }
            if (!Files.isRegularFile(target)) {
                emitActivity("> ⚠️ **[读取反馈]** 文档不存在: `" + path + "`\n\n");
                return "未找到文档: " + path + "，请先调用 FileSearchTool-grepContent 检索确认路径";
            }

            String relative = sandboxRoot.relativize(target).toString().replace('\\', '/');
            if (!sliced) {
                FileSearch.LineSlice slice = FileSearch.readLines(target, 1, Integer.MAX_VALUE, MAX_READ_CHARS);
                String text = String.join("\n", slice.lines());
                emitActivity("> 📄 **[读取反馈]** 成功载入正文 (" + text.length() + " 字符)\n\n");
                if (slice.truncatedByChars()) {
                    text = text
                           + "\n...(文档过长已截断，剩余内容请指定 startLine/endLine 切片读取，或使用 FileSearchTool-grepContent 按需检索)";
                }
                return "### 文件: " + relative + "\n" + text;
            }

            int start = Math.max(1, startLine != null ? startLine : 1);
            int end = Math.max(start, endLine != null ? endLine : Integer.MAX_VALUE);
            if (end - start + 1 > MAX_READ_LINES) {
                end = start + MAX_READ_LINES - 1;
            }

            FileSearch.LineSlice slice = FileSearch.readLines(target, start, end, MAX_READ_CHARS);
            if (slice.totalLines() == 0) {
                emitActivity("> ⚠️ **[切片反馈]** 内容为空: `" + path + "`\n\n");
                return "文档内容为空: " + path;
            }
            if (start > slice.totalLines()) {
                emitActivity("> ❌ **[切片反馈]** 起始行超限\n\n");
                return "错误：起始行号 " + start + " 超过文档总行数 (" + slice.totalLines() + " 行)";
            }

            emitActivity("> 📄 **[切片反馈]** 成功切片读取 " + slice.lines().size() + " 行内容\n\n");
            StringBuilder sb = new StringBuilder();
            sb.append("### 文件: ").append(relative).append(" (L").append(slice.startLine()).append("-L")
                    .append(slice.endLine()).append(" / 共 ").append(slice.totalLines()).append(" 行)\n");
            for (int i = 0; i < slice.lines().size(); i++) {
                sb.append("L").append(slice.startLine() + i).append(": ").append(slice.lines().get(i)).append("\n");
            }
            if (slice.truncatedByChars()) {
                sb.append("...(内容已达单次最大字符上限，后续行已截断)\n");
            }
            return sb.toString();
        } catch (IOException e) {
            log.error("[FileSearchTool] 文档读取失败, path: {}, range: [{}, {}]", path, startLine, endLine, e);
            emitActivity("> ❌ **[读取异常]** " + e.getMessage() + "\n\n");
            return "读取异常: " + e.getMessage();
        }
    }

    /**
     * 工具：提取指定 Markdown 文档的大纲标题层级（H1~H4）及其对应起始行号。
     * <p>极低 Token 代价提取 TOC 目录，定位需要阅读的章节行号范围。
     *
     * @param path 文档相对路径
     * @return 包含行号的标题大纲清单
     */
    @Tool(name = "FileSearchTool-getOutline", description = "提取指定 Markdown 文档的标题大纲（H1~H4）及其对应起始行号。用于快速了解长文档结构、定位目标章节行号范围，避免全篇盲读。")
    public String getOutline(
            @ToolParam(description = "文档相对路径，如 docs/functions/tree_flatten.md") String path) {
        emitActivity("\n> 📑 **[智能体提取文档大纲]** 大纲提取: `" + path + "`\n");
        if (path == null || path.isBlank()) {
            emitActivity("> ❌ **[提取失败]** 路径为空\n\n");
            return "错误：文档路径不能为空";
        }
        try {
            Path target = sandboxRoot.resolve(path).normalize();
            if (!target.startsWith(sandboxRoot)) {
                emitActivity("> ❌ **[安全拦截]** 路径越界沙箱\n\n");
                return "错误：路径越界，仅允许访问知识库沙箱目录内的文档";
            }
            if (!Files.isRegularFile(target)) {
                emitActivity("> ⚠️ **[提取反馈]** 文档不存在: `" + path + "`\n\n");
                return "未找到文档: " + path + "，请先调用 FileSearchTool-grepContent 检索确认路径";
            }

            List<FileSearch.MarkdownHeading> headings = FileSearch.extractMarkdownOutline(target, MAX_OUTLINE_ITEMS);
            emitActivity("> 📄 **[提取反馈]** 成功提取 " + headings.size() + " 个层级标题\n\n");
            String relative = sandboxRoot.relativize(target).toString().replace('\\', '/');
            if (headings.isEmpty()) {
                return "文档未包含标准 Markdown 标题大纲: " + relative + " (建议直接使用 FileSearchTool-readDoc 查看内容)";
            }

            StringBuilder sb = new StringBuilder();
            sb.append("### 文档大纲: ").append(relative).append("\n");

            for (FileSearch.MarkdownHeading h : headings) {
                if (h.level() <= 4) {
                    String indent = "  ".repeat(Math.max(0, h.level() - 1));
                    sb.append("L").append(h.lineNumber()).append(": ")
                            .append(indent).append("#".repeat(h.level())).append(" ")
                            .append(h.title()).append("\n");
                }
            }
            return sb.toString();
        } catch (IOException e) {
            log.error("[FileSearchTool] 文档大纲提取失败, path: {}", path, e);
            return "大纲提取异常: " + e.getMessage();
        }
    }

    /**
     * 工具：原文引用硬校验（Citation Verification），支持一次提交多条。
     * <p>
     * 模型在读取文档后、输出最终回答前调用本工具，批量提交所依据的文档相对路径及逐字摘录的原文关键句。
     * 工具内部逐条执行归一化子串硬匹配并逐条返回结果，避免「一条不过就整批重提」的往返浪费。
     *
     * @param items 待核验的引用数组，每条包含文档相对路径与逐字原文片段
     * @return 逐条核验结果与后续动作指令
     */
    @Tool(name = "FileSearchTool-quoteEvidence", description = "【原文引用硬校验】输出答案前，一次性提交你所依据的全部原文片段（数组，逐字复制，不要改写）。系统将逐条硬校验并返回每条结果。")
    public String quoteEvidence(
            @ToolParam(description = "原文引用数组，每条含 path（文档相对路径）与 quote（逐字原文）") List<EvidenceItem> items) {
        int total = items == null ? 0 : items.size();
        emitActivity("\n> 🛡️ **[智能体原文引用核验]** 本批提交 " + total + " 条\n");
        if (total == 0) {
            emitActivity("> ❌ **[核验失败]** 未提交任何引用\n\n");
            return "【校验失败】未提交任何引用，请传入至少一条 {path, quote}。";
        }

        EvidenceLedger ledger = getCurrentLedger();
        List<String> results = new ArrayList<>(total);
        int passed = 0;
        for (int i = 0; i < total; i++) {
            VerifyOutcome outcome = verifySingle(items.get(i), i + 1, ledger);
            if (outcome.passed()) {
                passed++;
            }
            results.add(outcome.message());
        }
        int failed = total - passed;

        // 批次级熔断：整批通过才重置计数；任一条失败即记一次失败，连续失败超限则要求拒答
        if (ledger != null) {
            if (failed == 0) {
                ledger.resetFailCount();
            } else if (ledger.incrementAndGetFailCount() > MAX_QUOTE_FAIL_ATTEMPTS) {
                emitActivity("> ⚠️ **[原文校验熔断]** 连续整批核验未通过达上限，终止重试并要求如实拒答\n\n");
                return "【核验终止】原文连续核验未通过，请停止调用工具并直接回复用户："
                       + "【知识库中未找到可核验的原文依据】，绝不可凭空作答。";
            }
        }

        StringBuilder sb = new StringBuilder();
        sb.append("【本批核验结果】通过 ").append(passed).append(" 条，失败 ").append(failed).append(" 条\n");
        for (String line : results) {
            sb.append(line).append("\n");
        }
        if (failed == 0) {
            sb.append("\n全部通过，现在可以基于核验通过的原文回答用户问题。");
        } else {
            sb.append("\n请仅针对失败项重新调用 FileSearchTool-readDoc 核对原文，修正后再次提交失败项。");
        }
        return sb.toString();
    }

    /**
     * 核验单条引用。此处不做熔断计数，熔断由批次级统一处理。
     *
     * @param item   待核验引用
     * @param index  该条在本批中的序号（从 1 开始），用于结果展示
     * @param ledger 当前请求的证据账本
     * @return 单条核验结果
     */
    private VerifyOutcome verifySingle(EvidenceItem item, int index, EvidenceLedger ledger) {
        if (item == null || item.path() == null || item.path().isBlank()
            || item.quote() == null || item.quote().isBlank()) {
            emitActivity("> ❌ **[核验失败]** 第 " + index + " 条 path 或 quote 为空\n\n");
            return new VerifyOutcome(false, "第 " + index + " 条：path 与 quote 均不能为空。");
        }

        Path target = sandboxRoot.resolve(item.path().trim()).normalize();
        if (!target.startsWith(sandboxRoot)) {
            emitActivity("> ❌ **[安全拦截]** 第 " + index + " 条引用路径越界沙箱\n\n");
            return new VerifyOutcome(false, "第 " + index + " 条：路径越界，仅允许引用知识库目录内的文档。");
        }

        String relativePath = sandboxRoot.relativize(target).toString().replace('\\', '/');
        if (!Files.isRegularFile(target)) {
            emitActivity("> ❌ **[核验失败]** 第 " + index + " 条文档不存在: `" + relativePath + "`\n\n");
            return new VerifyOutcome(false, "第 " + index + " 条：未找到文档 " + relativePath
                                            + "，请先调用 FileSearchTool-grepContent 检索确认真实路径。");
        }

        String normalizedQuote = normalizeForMatch(item.quote());
        if (normalizedQuote.length() < MIN_QUOTE_NORMALIZED_LENGTH) {
            emitActivity("> ❌ **[核验失败]** 第 " + index + " 条有效字符过少\n\n");
            return new VerifyOutcome(false, "第 " + index + " 条：原文片段有效字符不足 "
                                            + MIN_QUOTE_NORMALIZED_LENGTH + " 个，请摘录包含完整业务结论或语法定义的原文整句。");
        }

        return verifyQuoteInFile(target, relativePath, item.quote().trim(), normalizedQuote, index, ledger);
    }

    /**
     * 在目标文件中执行归一化子串硬匹配。
     *
     * @param target          目标文档路径
     * @param relativePath    相对知识库根目录的路径
     * @param rawQuote        原始引用文本
     * @param normalizedQuote 归一化后的引用文本
     * @param index           本批序号
     * @param ledger          证据账本
     * @return 单条核验结果
     */
    private VerifyOutcome verifyQuoteInFile(Path target, String relativePath, String rawQuote,
                                            String normalizedQuote, int index, EvidenceLedger ledger) {
        try {
            List<String> lines = Files.readAllLines(target, StandardCharsets.UTF_8);
            VerifiedCitation citation = matchCitationInLines(ledger, relativePath, lines, rawQuote, normalizedQuote);
            if (citation == null) {
                emitActivity("> ❌ **[原文校验打回]** 第 " + index + " 条片段在 `" + relativePath + "` 中不存在\n\n");
                return new VerifyOutcome(false, "第 " + index + " 条：你提交的原文片段在 " + relativePath
                                                + " 中不存在（可能被改写或跨段拼接），请重新调用 FileSearchTool-readDoc 核对后逐字复制，严禁编造！");
            }
            if (ledger != null) {
                ledger.add(citation);
            }
            emitActivity("> ✅ **[原文硬校验通过]** `[" + citation.refId() + "]` `" + relativePath
                         + "` (L" + citation.startLine() + "-L" + citation.endLine() + ")\n\n");
            return new VerifyOutcome(true, "第 " + index + " 条：通过 [" + citation.refId() + "] " + relativePath
                                           + " (L" + citation.startLine() + "-L" + citation.endLine() + ")");
        } catch (IOException e) {
            log.error("[FileSearchTool] 原文引用核验读盘异常, path: {}", relativePath, e);
            return new VerifyOutcome(false, "第 " + index + " 条：读取文档失败 - " + e.getMessage());
        }
    }

    /**
     * 单条引用的核验结果。
     *
     * @param passed  是否通过
     * @param message 面向模型的结论文本
     */
    private record VerifyOutcome(boolean passed, String message) {
    }

    /**
     * 待核验的单条原文引用。
     *
     * @param path  文档相对路径，例如 {@code function_tree_flatten.md}
     * @param quote 从文档中逐字原样复制的原文关键句或代码片段
     */
    public record EvidenceItem(
            @com.fasterxml.jackson.annotation.JsonPropertyDescription("文档相对路径，如 function_tree_flatten.md")
            String path,
            @com.fasterxml.jackson.annotation.JsonPropertyDescription("从文档中逐字原样复制的原文关键句或代码片段，不少于 8 个有效字符，严禁改写或用省略号跨段拼接")
            String quote) {
    }

    private VerifiedCitation matchCitationInLines(EvidenceLedger ledger, String relativePath, List<String> lines,
                                                  String rawQuote, String normalizedQuote) {
        if (lines == null || lines.isEmpty() || normalizedQuote.isEmpty()) {
            return null;
        }
        StringBuilder fullNormalized = new StringBuilder();
        int[] lineEndOffsets = new int[lines.size()];
        for (int i = 0; i < lines.size(); i++) {
            fullNormalized.append(normalizeForMatch(lines.get(i)));
            lineEndOffsets[i] = fullNormalized.length();
        }

        int matchStart = fullNormalized.indexOf(normalizedQuote);
        if (matchStart < 0) {
            return null;
        }
        int matchEnd = matchStart + normalizedQuote.length() - 1;

        int startLine = 1;
        int endLine = lines.size();
        for (int i = 0; i < lines.size(); i++) {
            if (lineEndOffsets[i] > matchStart) {
                startLine = i + 1;
                break;
            }
        }
        for (int i = startLine - 1; i < lines.size(); i++) {
            if (lineEndOffsets[i] > matchEnd) {
                endLine = i + 1;
                break;
            }
        }
        String refId = ledger != null ? ledger.nextRefId() : "Ref-1";
        return new VerifiedCitation(refId, relativePath, startLine, endLine, rawQuote);
    }

    private EvidenceLedger getCurrentLedger() {
        try {
            ContextView ctx = ToolCallReactiveContextHolder.getContext();
            if (ctx != null && ctx.hasKey(AgentTool.EVIDENCE_LEDGER_KEY)) {
                return ctx.get(AgentTool.EVIDENCE_LEDGER_KEY);
            }
        } catch (Exception e) {
            log.error("[FileSearchTool] 获取证据账本异常", e);
        }
        return null;
    }


    /**
     * 对文本进行去噪归一化：剥离空白符、换行符与 Markdown 排版修饰符，统一中英文标点与大小写，
     * 使得子串比对既能 100% 拦截字词篡改，又不会因换行或空格排版差异误杀真实引用。
     *
     * @param input 原始文本
     * @return 归一化后的紧凑文本
     */
    public static String normalizeForMatch(String input) {
        if (input == null || input.isEmpty()) {
            return "";
        }
        return input.replaceAll("[\\s*#`>\\-|~]+", "")
                .replace('（', '(')
                .replace('）', ')')
                .replace('：', ':')
                .replace('，', ',')
                .replace('；', ';')
                .replace('“', '"')
                .replace('”', '"')
                .replace('‘', '\'')
                .replace('’', '\'')
                .toLowerCase(Locale.ROOT);
    }

    /**
     * 核验通过的单条原文引用凭证。
     *
     * @param refId         引用编号（如 {@code Ref-1}）
     * @param relativePath  文档相对路径（如 {@code function_div2.md}）
     * @param startLine     命中的起始行号（从 1 开始）
     * @param endLine       命中的结束行号（包含）
     * @param verbatimQuote 模型提交并核验通过的原文摘录
     */
    public record VerifiedCitation(String refId, String relativePath, int startLine, int endLine,
                                   String verbatimQuote) {
    }

    /**
     * 请求级已核验引用收集器（维护单次对话中通过逐字子串硬校验的引用明细与连续失败计数）。
     */
    public static final class EvidenceLedger {

        private final List<VerifiedCitation> verifiedCitations = new CopyOnWriteArrayList<>();
        private final AtomicInteger refSeq = new AtomicInteger(0);
        private final AtomicInteger quoteFailCount = new AtomicInteger(0);

        void add(VerifiedCitation citation) {
            if (citation != null) {
                verifiedCitations.add(citation);
            }
        }

        String nextRefId() {
            return "Ref-" + refSeq.incrementAndGet();
        }

        /**
         * 获取所有通过原文子串硬校验的引用列表。
         *
         * @return 核验通过的引用列表
         */
        public List<VerifiedCitation> getVerifiedCitations() {
            return Collections.unmodifiableList(verifiedCitations);
        }

        /**
         * 递增并获取当前连续引用核验失败次数。
         *
         * @return 递增后的连续失败次数
         */
        public int incrementAndGetFailCount() {
            return quoteFailCount.incrementAndGet();
        }

        /**
         * 核验通过时清零连续失败计数器。
         */
        public void resetFailCount() {
            quoteFailCount.set(0);
        }

        /**
         * 生成直接拼接在流式输出末尾的 Guardrail 出口核验与文档相对路径溯源 Markdown 字符串。
         * <p>若无核验通过的引用（例如日常问候或拒答场景），返回空串 {@code ""}。
         *
         * @return 格式化后的 Markdown 尾部区块字符串；无引用时返回 {@code ""}
         */
        public String formatGuardrailFooter() {
            if (verifiedCitations.isEmpty()) {
                return "";
            }
            String pathList = verifiedCitations.stream()
                    .map(VerifiedCitation::relativePath)
                    .distinct()
                    .map(p -> "`" + p + "`")
                    .collect(Collectors.joining(", "));
            StringBuilder sb = new StringBuilder();
            sb.append("\n\n---\n> 🛡️ **[Guardrail 原文依赖硬校验通过]**\n");
            sb.append("> - 📂 **使用文档相对路径**: ").append(pathList).append("\n");
            sb.append("> - 📌 **原文引用核验明细**:\n");
            for (VerifiedCitation c : verifiedCitations) {
                String preview = c.verbatimQuote().replaceAll("\\s+", " ").trim();
                if (preview.length() > MAX_QUOTE_PREVIEW_CHARS) {
                    preview = preview.substring(0, MAX_QUOTE_PREVIEW_CHARS) + "...";
                }
                sb.append(">   - `[").append(c.refId()).append("]` `").append(c.relativePath())
                        .append("` (L").append(c.startLine()).append("-L").append(c.endLine())
                        .append("): *\"").append(preview).append("\"*\n");
            }
            return sb.toString();
        }
    }

    private static Path resolveSandboxRoot(String configuredRoot) {
        if (configuredRoot != null && !configuredRoot.isBlank()) {
            return Paths.get(configuredRoot).toAbsolutePath().normalize();
        }

        // 自适应探测：多模块根目录模式或子模块目录模式
        Path p1 = Paths.get("pap4j-boot3-example/pap4j-boot3-example-spring-ai/src/main/resources/knowledge/docs");
        if (Files.exists(p1)) {
            return p1.toAbsolutePath().normalize();
        }

        Path p2 = Paths.get("src/main/resources/knowledge/docs");
        if (Files.exists(p2)) {
            return p2.toAbsolutePath().normalize();
        }

        // 默认保底当前目录
        return Paths.get(".").toAbsolutePath().normalize();
    }
}
