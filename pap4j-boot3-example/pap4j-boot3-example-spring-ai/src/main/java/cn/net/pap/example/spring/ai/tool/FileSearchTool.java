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
import java.util.Comparator;
import java.util.LinkedHashSet;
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
 * <p>
 * <strong>已知边界与后续待演进问题（Phase 2+）：</strong>
 * <ol>
 *   <li><strong>Token 与工具往返开销尚未收敛</strong>：当前仍需经历
 *       {@code grepContent} 查片段 -&gt; {@code readDoc} 读正文两段式调用，且暂未接入·
 *       {@code getCurrentLedger()} 做会话内已读去重，多轮对话下上下文与调用轮次未明显下降。</li>
 *   <li><strong>解除 1~5 词上限后的泛词扩散隐忧</strong>：模型单次可能拼入过多宽泛 OR 词
 *       （如单次 8~12 词），使命中文件面扩大并诱发额外的 {@code readDoc} / {@code getOutline} 试探。</li>
 *   <li><strong>大库深水区瓶颈与外部索引红线</strong>：当前仅在工具出口加了 30 行 / 3,600 字 /
 *       400 字单行截断 / 5 篇溢出清单的防爆护栏，{@link FileSearch#searchTerms} 底层仍有明显局限：
 *     <ul>
 *       <li><em>内存 GC / OOM 与全盘 I/O 弊端</em>：全量命中的 {@code TermFileMatch} 仍先装入 {@code List} 再全局排序，存在堆内存膨胀与 OOM 风险；
 *           且无索引实时扫盘的时间复杂度为 {@code O(总字节数)}，百万级文件下磁盘 I/O 延迟不可消除，不适合在 {@code pap4j-common-core} 内继续堆砌外部排序/磁盘 KV 轮子。
 *           当语料跨入十万～百万级或需要全量有序深分页时，应直接在工具层切换为外部倒排索引支持（单机嵌入式首选 <strong>Apache Lucene</strong>，分布式复用 {@code pap4j-boot3-starters-elasticsearch}）；</li>
 *       <li><em>超长文件前 N 行采样盲区</em>：受限于单文件前 {@code MAX_SCAN_LINES_PER_FILE}（12）行采样，前序被高频词占满时靠后章节的高共现行无法进入样本；</li>
 *       <li><em>溢出文件续查低效</em>：第 6 篇之后的溢出文档仅提示路径清单，仍需模型换更细关键词重新全盘扫描。</li>
 *     </ul>
 *   </li>
 * </ol>
 */
@Component
public class FileSearchTool implements AgentTool {

    private static final Logger log = LoggerFactory.getLogger(FileSearchTool.class);

    /**
     * 单次内容检索最大放行匹配行数（多关键词共享的总预算）
     */
    private static final long MAX_GREP_LINES = 30;

    /** 单次内容检索总字符上限 / 单行截断上限 */
    private static final int MAX_GREP_CHARS = 3_600;
    private static final int MAX_GREP_LINE_CHARS = 400;

    /** 单文件收集行数上限 / 保底放行行数 / 溢出清单展示篇数上限 */
    private static final int MAX_SCAN_LINES_PER_FILE = 12;
    private static final int MIN_LINES_PER_FILE = 4;
    private static final int MAX_OVERFLOW_FILES = 5;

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
     * 工具：一次检索多个关键词/专有名词，返回「未命中清单」与「按相关度排序的命中片段」。
     * <p>
     * 内部单遍调用 {@link FileSearch#searchTerms}：一次遍历即可准确归属「哪个词命中 / 哪个词未命中」，
     * 短 ASCII 词默认启用词边界保护，并对共现多词的文档优先排序；出口通过自适应单文件行预算、
     * 单行 {@value #MAX_GREP_LINE_CHARS} 字符截断以及 {@value #MAX_GREP_LINES} 行 /
     * {@value #MAX_GREP_CHARS} 字符双上限防爆。
     *
     * @param keywords 检索关键词，多个词用 {@code |} 分隔，例如 {@code LIST_MAP|lambda|LENGTH}
     * @return 「未命中清单」+「按相关度排序的命中片段」
     */
    @Tool(name = "FileSearchTool-grepContent", description = "在知识库中精确检索关键词/专有名词，一次性返回【未命中清单】和【命中文件、行号、内容】。多个同类词（如 LIST_MAP|lambda|LENGTH）请合并成一次调用，不要逐个试探。")
    public String grepContent(
            @ToolParam(description = "检索关键词，多个词用 | 分隔，例如 TREE_FLATTEN|LIST_JOIN") String keywords) {
        List<String> words = new ArrayList<>();
        for (String raw : keywords == null ? new String[0] : keywords.split("[|,;，；、\\s]+")) {
            String word = raw.trim();
            // 仅过滤空串并忽略大小写去重，底层单遍扫描不限制关键词数量
            if (!word.isEmpty() && words.stream().noneMatch(word::equalsIgnoreCase)) {
                words.add(word);
            }
        }
        if (words.isEmpty()) {
            emitActivity("> ❌ **[检索失败]** 关键词为空\n\n");
            return "错误：检索关键词不能为空（多个词请用 | 分隔）";
        }
        emitActivity("\n> 🔎 **[智能体内容精确检索]** 检索关键词: "
                     + words.stream().map(w -> "`" + w + "`").collect(Collectors.joining(" / ")) + "\n");

        List<FileSearch.TermQuery> queries = new ArrayList<>(words.size());
        for (String word : words) {
            String mapped = glossaryService.expand(word);
            FileSearch.TermQuery primary = FileSearch.TermQuery.smart(word, false, false);
            FileSearch.WordBoundary wb = primary.boundary() == FileSearch.WordBoundary.ALNUM
                    && FileSearch.TermQuery.smart(mapped, false, false).boundary() == FileSearch.WordBoundary.ALNUM
                    ? FileSearch.WordBoundary.ALNUM : FileSearch.WordBoundary.NONE;
            queries.add(mapped.equalsIgnoreCase(word) ? primary
                    : FileSearch.TermQuery.ofAliases(word + "（含关联词 " + mapped + "）",
                            List.of(word, mapped), false, wb, false));
        }
        try {
            List<FileSearch.TermFileMatch> matches = FileSearch.searchTerms(
                    sandboxRoot, FileSearch.SearchOptions.defaults().withMaxLines(0),
                    queries, FileSearch.MatchMode.CONTENT, MAX_SCAN_LINES_PER_FILE);
            Set<String> hitLabels = matches.stream().flatMap(m -> m.termCounts().stream())
                    .filter(tc -> tc.matchCount() > 0).map(FileSearch.TermCount::label).collect(Collectors.toSet());
            List<String> misses = queries.stream().map(FileSearch.TermQuery::label)
                    .filter(l -> !hitLabels.contains(l)).toList();
            emitActivity("> 📄 **[检索反馈]** 命中 " + (queries.size() - misses.size()) + "/" + queries.size()
                         + " 个关键词，命中文件 " + matches.size() + " 篇，未命中 " + misses.size() + " 个\n\n");
            return renderGrepResults(misses, matches);
        } catch (IOException e) {
            log.error("[FileSearchTool] 内容检索失败, keywords: {}", words, e);
            emitActivity("> ❌ **[检索异常]** " + e.getMessage() + "\n\n");
            return "检索异常: " + e.getMessage();
        }
    }

    /** 渲染多词检索结果（预留 Phase 2 会话内去重钩子：后续可经 {@link #getCurrentLedger()} 过滤已返回文档/行号）。 */
    private static String renderGrepResults(List<String> misses, List<FileSearch.TermFileMatch> matches) {
        StringBuilder out = new StringBuilder(1024);
        out.append("### 未命中（").append(misses.size()).append(" 个）\n")
           .append(misses.isEmpty() ? "（无，本次检索的关键词均有命中）"
                   : misses.stream().map(m -> "- " + m).collect(Collectors.joining("\n")))
           .append("\n\n");
        if (matches.isEmpty()) {
            return out.toString();
        }
        List<FileSearch.TermFileMatch> sorted = matches.stream()
                .sorted(Comparator.<FileSearch.TermFileMatch>comparingInt(
                                m -> (int) m.termCounts().stream().filter(tc -> tc.matchCount() > 0).count()).reversed()
                        .thenComparing(Comparator.comparingLong(FileSearch.TermFileMatch::totalMatchedLines).reversed())
                        .thenComparingLong(FileSearch.TermFileMatch::size)
                        .thenComparing(FileSearch.TermFileMatch::relativePath))
                .toList();
        int perFileCap = Math.max(MIN_LINES_PER_FILE,
                Math.min(MAX_SCAN_LINES_PER_FILE, (int) (MAX_GREP_LINES / sorted.size())));
        long usedLines = 0;
        int overflowIndex = sorted.size();
        for (int i = 0; i < sorted.size(); i++) {
            if (usedLines >= MAX_GREP_LINES || out.length() >= MAX_GREP_CHARS) {
                overflowIndex = i;
                break;
            }
            usedLines += appendSnippetBlock(out, sorted.get(i), Math.min(perFileCap, MAX_GREP_LINES - usedLines));
        }
        if (overflowIndex < sorted.size()) {
            int totalOverflow = sorted.size() - overflowIndex;
            int shown = Math.min(totalOverflow, MAX_OVERFLOW_FILES);
            out.append("### 其余命中文件（共 ").append(totalOverflow).append(" 篇）\n");
            for (int i = overflowIndex; i < overflowIndex + shown; i++) {
                out.append("- `").append(sorted.get(i).relativePath()).append("`\n");
            }
            if (totalOverflow > shown) {
                out.append("- ...其余 ").append(totalOverflow - shown).append(" 篇已省略，请补充关键词重新检索\n");
            }
        }
        return out.toString();
    }

    /** 输出单篇文档的高相关命中行片段（优先多词共现行，按原始行号升序）。 */
    private static long appendSnippetBlock(StringBuilder out, FileSearch.TermFileMatch m, long lineLimit) {
        List<FileSearch.TermLineMatch> picked = m.lines().stream()
                .sorted(Comparator.<FileSearch.TermLineMatch>comparingInt(l -> l.matchedGroupIndices().size()).reversed()
                        .thenComparingLong(FileSearch.TermLineMatch::lineNumber))
                .limit(Math.max(1, lineLimit))
                .sorted(Comparator.comparingLong(FileSearch.TermLineMatch::lineNumber))
                .toList();
        out.append("### 文件: ").append(m.relativePath()).append("\n");
        for (FileSearch.TermLineMatch line : picked) {
            String text = line.text().length() > MAX_GREP_LINE_CHARS
                    ? line.text().substring(0, MAX_GREP_LINE_CHARS) + "... [truncated]"
                    : line.text();
            out.append("L").append(line.lineNumber()).append(": ").append(text).append("\n");
        }
        out.append("\n");
        return picked.size();
    }

    /**
     * 工具：读取知识库文档正文，支持单篇 / 多篇 / 行号切片。
     * <p>
     * {@code path} 可用 {@code |} 分隔多篇，用于「函数对比」这类必须同时看多篇的题目，把 N 轮串行读取压成 1 轮。
     * 整批共享与单篇读取相同的 {@link #MAX_READ_CHARS} 字符预算（按正文实际字符数记账），
     * 预算耗尽的文档在末尾列出名字，交由模型下一轮单独读取。
     * </p>
     * <p>
     * 任何一段内容被截断时都会给出可直接照抄的续读参数（Pi / Claude Code 式分页协议），模型无需自己推算行号。
     * </p>
     *
     * @param path      相对知识库根目录的文档路径，可用 {@code |} 分隔多篇
     * @param startLine 起始行号（从 1 开始，包含）；为空则从首行开始
     * @param endLine   结束行号（包含）；为空则读取到末尾
     * @return 单篇正文，或多篇正文按传入顺序拼接；越界 / 不存在 / 超预算时给出可操作的提示
     */
    @Tool(name = "FileSearchTool-readDoc", description = "读取知识库文档正文。只传 path 读全文；传 startLine/endLine 读指定行号区间（推荐先用 grepContent 拿到行号再切片）。path 可用 | 分隔多篇：需要对比 2~3 篇时请一次传完（如 a.md|b.md|c.md），不要一篇一篇读。")
    public String readDoc(
            @ToolParam(description = "文档相对路径，可用 | 分隔多篇一次读完，如 function_tree_flatten.md|function_tree_leaf_flatten.md") String path,
            @ToolParam(description = "起始行号（从 1 开始，包含）；省略则读全文") Integer startLine,
            @ToolParam(description = "结束行号（包含）；省略则读到末尾") Integer endLine) {
        List<String> paths = splitPaths(path);
        if (paths.isEmpty()) {
            emitActivity("> ❌ **[读取失败]** 路径为空\n\n");
            return "错误：文档路径不能为空";
        }
        boolean sliced = startLine != null || endLine != null;
        emitActivity("\n> 📖 **[智能体文档阅读]** 阅读文档: "
                     + paths.stream().map(p -> "`" + p + "`").collect(Collectors.joining(" / "))
                     + (sliced ? " (L" + startLine + "-" + endLine + ")" : " (全文)") + "\n");

        List<String> blocks = new ArrayList<>(paths.size() + 1);
        List<String> overBudget = new ArrayList<>();
        int remaining = MAX_READ_CHARS;
        for (String relativePath : paths) {
            if (remaining <= 0) {
                overBudget.add(relativePath);
                continue;
            }
            DocRead read = loadDoc(relativePath, startLine, endLine, sliced, remaining);
            if (read.error() != null) {
                blocks.add(read.error());
                continue;
            }
            blocks.add(render(read));
            remaining -= read.contentChars();
        }
        if (!overBudget.isEmpty()) {
            blocks.add("...(本次批量已达 " + MAX_READ_CHARS + " 字符预算，以下 " + overBudget.size()
                       + " 篇未读取：" + String.join("、", overBudget) + "；请单独调用 readDoc 读取)");
        }
        return String.join("\n", blocks);
    }

    /**
     * 把 {@code path} 参数拆成去重、保序的文档路径列表（{@code | , ;} 与中文标点都视为分隔符）。
     *
     * @param path 原始路径参数
     * @return 路径列表；参数为空时返回空列表
     */
    private static List<String> splitPaths(String path) {
        if (path == null || path.isBlank()) {
            return List.of();
        }
        Set<String> unique = new LinkedHashSet<>(4);
        for (String one : path.split("[|,;，；]+")) {
            String trimmed = one.trim();
            if (!trimmed.isEmpty()) {
                unique.add(trimmed);
            }
        }
        return new ArrayList<>(unique);
    }

    /**
     * 读取单篇文档并归一切片结果：全文读取等价于 {@code [1, MAX]} 的切片，两条路径共用同一套校验与预算。
     *
     * @param path       文档相对路径
     * @param startLine  起始行号（可为空）
     * @param endLine    结束行号（可为空）
     * @param sliced     是否显式指定了行号区间
     * @param charBudget 本篇可用的字符预算
     * @return 读取结果；失败时 {@code error} 为面向模型的提示文本
     */
    private DocRead loadDoc(String path, Integer startLine, Integer endLine, boolean sliced, int charBudget) {
        Path target = resolveInSandbox(path);
        // 防止 ../../ 目录穿越读取沙箱外的文件
        if (target == null) {
            emitActivity("> ❌ **[安全拦截]** 路径越界沙箱\n\n");
            return DocRead.error("错误：路径越界，仅允许访问知识库目录内的文档");
        }
        if (!Files.isRegularFile(target)) {
            emitActivity("> ⚠️ **[读取反馈]** 文档不存在: `" + path + "`\n\n");
            return DocRead.error("未找到文档: " + path + "，请先调用 FileSearchTool-grepContent 检索确认路径");
        }
        int start = sliced ? Math.max(1, startLine != null ? startLine : 1) : 1;
        int end = sliced ? Math.max(start, endLine != null ? endLine : Integer.MAX_VALUE) : Integer.MAX_VALUE;
        if (end - start + 1 > MAX_READ_LINES) {
            end = start + MAX_READ_LINES - 1;
        }
        String relative = sandboxRoot.relativize(target).toString().replace('\\', '/');
        try {
            FileSearch.LineSlice slice = FileSearch.readLines(target, start, end, charBudget);
            if (slice.totalLines() == 0) {
                emitActivity("> ⚠️ **[读取反馈]** 内容为空: `" + path + "`\n\n");
                return DocRead.error("文档内容为空: " + path);
            }
            if (start > slice.totalLines()) {
                emitActivity("> ❌ **[读取反馈]** 起始行超限\n\n");
                return DocRead.error("错误：起始行号 " + start + " 超过文档总行数 (" + slice.totalLines() + " 行)");
            }
            int contentChars = 0;
            for (String line : slice.lines()) {
                contentChars += line.length();
            }
            emitActivity("> 📄 **[读取反馈]** 成功读取 " + slice.lines().size() + " 行 / " + contentChars + " 字符\n\n");
            return new DocRead(relative, slice, sliced, contentChars, null);
        } catch (IOException e) {
            log.error("[FileSearchTool] 文档读取失败, path: {}, range: [{}, {}]", path, startLine, endLine, e);
            emitActivity("> ❌ **[读取异常]** " + e.getMessage() + "\n\n");
            return DocRead.error("读取异常: " + e.getMessage());
        }
    }

    /**
     * 渲染单篇读取结果；内容未读完时在尾部追加可直接照抄的续读参数。
     *
     * @param doc 读取结果
     * @return 形如 {@code ### 文件: x.md (L1-L29 / 共 29 行)} 的文本块
     */
    private String render(DocRead doc) {
        FileSearch.LineSlice slice = doc.slice();
        StringBuilder sb = new StringBuilder(1024);
        sb.append("### 文件: ").append(doc.relativePath());
        if (doc.sliced()) {
            sb.append(" (L").append(slice.startLine()).append("-L").append(slice.endLine())
              .append(" / 共 ").append(slice.totalLines()).append(" 行)");
        }
        sb.append("\n");
        for (int i = 0; i < slice.lines().size(); i++) {
            if (doc.sliced()) {
                sb.append("L").append(slice.startLine() + i).append(": ");
            }
            sb.append(slice.lines().get(i)).append("\n");
        }
        int nextStart = slice.endLine() + 1;
        if (nextStart <= slice.totalLines()) {
            int nextEnd = Math.min(slice.totalLines(), nextStart + MAX_READ_LINES - 1);
            sb.append("...(已显示 L").append(slice.startLine()).append("-L").append(slice.endLine())
              .append(" / 共 ").append(slice.totalLines()).append(" 行；继续请调用 readDoc(\"")
              .append(doc.relativePath()).append("\", ").append(nextStart).append(", ").append(nextEnd).append("))\n");
        }
        return sb.toString();
    }

    /**
     * 单篇读取结果（成功时携带切片，失败时仅携带面向模型的提示）。
     *
     * @param relativePath 相对知识库根目录的路径
     * @param slice        行区间切片（失败时为 {@code null}）
     * @param sliced       是否按行号区间读取（决定是否输出行号前缀）
     * @param contentChars 正文实际字符数（与 {@link #MAX_READ_CHARS} 同量纲，用于批量预算记账）
     * @param error        面向模型的失败提示；成功时为 {@code null}
     */
    private record DocRead(String relativePath, FileSearch.LineSlice slice, boolean sliced,
                           int contentChars, String error) {

        /**
         * 构造失败结果。
         *
         * @param message 面向模型的提示文本
         * @return 失败结果
         */
        static DocRead error(String message) {
            return new DocRead(null, null, false, 0, message);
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
            Path target = resolveInSandbox(path);
            if (target == null) {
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

        Path target = resolveInSandbox(item.path().trim());
        if (target == null) {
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

    /**
     * 将文档相对路径解析到沙箱根目录下并做越界校验。
     * <p>仅做词法层面的越界判断（{@code normalize + startsWith}），符号链接/junction 场景暂不考虑。</p>
     *
     * @param path 相对知识库根目录的文档路径
     * @return 归一化后的路径；越界时返回 {@code null}
     */
    private Path resolveInSandbox(String path) {
        Path target = sandboxRoot.resolve(path).normalize();
        return target.startsWith(sandboxRoot) ? target : null;
    }

    private static Path resolveSandboxRoot(String configuredRoot) {
        if (configuredRoot != null && !configuredRoot.isBlank()) {
            return requireDirectory(Paths.get(configuredRoot).toAbsolutePath().normalize());
        }

        // 自适应探测：多模块根目录模式或子模块目录模式
        Path p1 = Paths.get("pap4j-boot3-example/pap4j-boot3-example-spring-ai/src/main/resources/knowledge/docs");
        if (Files.isDirectory(p1)) {
            return requireDirectory(p1.toAbsolutePath().normalize());
        }

        Path p2 = Paths.get("src/main/resources/knowledge/docs");
        if (Files.isDirectory(p2)) {
            return requireDirectory(p2.toAbsolutePath().normalize());
        }

        // 禁止回退到当前工作目录，避免打包后把整个工作目录暴露为知识库沙箱
        throw new IllegalStateException("知识库检索沙箱目录不存在，请配置 ai.search.sandbox-root");
    }

    private static Path requireDirectory(Path path) {
        if (!Files.isDirectory(path)) {
            throw new IllegalStateException("知识库检索沙箱目录无效: " + path);
        }
        return path;
    }
}
