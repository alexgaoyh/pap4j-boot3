package cn.net.pap.common.core.search;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.FileVisitOption;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.PathMatcher;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Queue;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * 对标 ripgrep 的进程内文件检索工具：过滤遍历（Glob） + 内容检索（Grep） + 片段读取（Read）。
 * <p>
 * 设计要点：
 * <ul>
 *   <li><b>零初始化</b>：不建索引，每次调用实时读取当前文件系统状态，文件增删改立刻反映；</li>
 *   <li><b>进程内</b>：不 spawn 外部进程、不依赖原生库，多关键词基于纯 JDK 轻量 Aho-Corasick 自动机做匹配；</li>
 *   <li><b>零逐行分配</b>：整文件一次解码后按行区间匹配，只为命中的行构建结果；</li>
 *   <li><b>跨文件并行</b>：默认通过 {@code parallelStream}（ForkJoin 公共池）处理候选文件；</li>
 *   <li><b>匹配策略自动选择</b>：单字面量走 {@link String#indexOf(String)}，多关键词走 Aho-Corasick，正则走 {@link Pattern}（完整语义，无限制）。</li>
 * </ul>
 * <p>
 * 整体流程：{@code collectCandidates} 先做路径过滤遍历（包含/排除 glob、扩展名、大小、可选 gitignore），
 * {@code buildMatcher} 按选项构造匹配器，随后逐文件扫描（大文件自动降级为流式行匹配），
 * 最终对结果按候选顺序重排，并按总行数预算截断。
 * <p>
 * 所有过滤项均为可选：默认无深度/大小/类型限制，{@code .gitignore} 默认关闭（全量搜索）。
 */
public final class FileSearch {

    private static final Logger log = LoggerFactory.getLogger(FileSearch.class);

    private static final int BINARY_PROBE_BYTES = 8192;

    private static final int SHORT_ASCII_WORD_MAX_LEN = 4;

    private static final int ASCII_MAX = 127;

    private static final int ASCII_TABLE_SIZE = 128;

    private FileSearch() {
    }

    /**
     * 检索选项（不可变 record，用 {@code withXxx} 链式派生新实例）。
     * <p>
     * 内容检索条件：{@link #keywords()} 与 {@link #regex()} 二选一（regex 优先），提供内容检索时至少需设置其一；
     * 仅做路径过滤（findFiles / stream / forEach）时两者均可为空。
     * <p>
     * 默认值：{@code skipBinary} / {@code caseSensitive} / {@code parallel} 开启，
     * {@code honorGitignore} / {@code detectCharset} 关闭，
     * {@code contextLines} / {@code maxDepth} / {@code maxFileSize} / {@code maxLines} 为 0（不限制），
     * {@code inlineReadLimit} 为 16MB（超出则改用流式行匹配）。
     *
     * @param keywords        关键词集合：单关键词走 indexOf 快路径，多关键词走 Aho-Corasick
     * @param regex           正则，优先于 keywords；两者都为空时构造匹配器会抛异常
     * @param includeGlobs    仅包含「匹配这些通配符模式之一」的文件（空=不限）。
     *                        不含 / 的模式按文件名匹配任意层级，如 "*.java"；
     *                        含 / 的模式按相对路径匹配，如 "src/**&#47;*.kt"
     * @param excludeGlobs    排除「匹配这些通配符模式之一」的文件/目录（空=不限），
     *                        语法同 includeGlobs，如 "**&#47;target/**"、"*.log"
     * @param extensions      仅包含的扩展名：不含点、忽略大小写，如 "java"、"md"（空=不限）
     * @param honorGitignore  遵循 .gitignore（默认 false=全量搜索）
     * @param detectCharset   检测非 UTF-8 编码（开启后大文件不流式、需整读）
     * @param skipBinary      跳过二进制文件（带 UTF-8/UTF-16 BOM 视为文本；否则以是否含 NUL 字节判定）
     * @param caseSensitive   匹配是否区分大小写
     * @param contextLines    命中行前后各带几行上下文（0=不带）
     * @param maxDepth        目录最大下潜深度（0=不限）
     * @param maxFileSize     仅处理不超过该字节数的文件（0=不限）
     * @param inlineReadLimit 超过该字节数改走流式行匹配（0=始终整读）
     * @param maxLines        grep 返回总行数上限，超出截断（0=不限）
     * @param parallel        跨文件并行扫描（自持有界线程池）
     */
    public record SearchOptions(
            Set<String> keywords,
            Pattern regex,
            Set<String> includeGlobs,
            Set<String> excludeGlobs,
            Set<String> extensions,
            boolean honorGitignore,
            boolean detectCharset,
            boolean skipBinary,
            boolean caseSensitive,
            int contextLines,
            int maxDepth,
            long maxFileSize,
            long inlineReadLimit,
            long maxLines,
            boolean parallel) {

        /**
         * 文件超过该字节数时，grep 改用流式行匹配以控制堆占用；0 表示始终整读（不流式）。
         */
        public static final long DEFAULT_INLINE_READ_LIMIT = 16L * 1024 * 1024;

        /**
         * grep 返回的总行数上限（避免命中过多塞爆下游上下文）；0 表示不限。
         */
        public static final long DEFAULT_MAX_LINES = 1000;

        /**
         * 仅按关键词检索（多关键词走 Aho-Corasick，单关键词走 indexOf）。
         *
         * @param keywords 检索关键词（多个可组合；null/空元素会被忽略）
         * @return 携带默认配置的关键词检索选项
         */
        public static SearchOptions ofKeywords(String... keywords) {
            return new SearchOptions(toSet(keywords), null, null, null, null,
                    false, false, true, true, 0, 0, 0, DEFAULT_INLINE_READ_LIMIT, DEFAULT_MAX_LINES, true);
        }

        /**
         * 按正则检索（完整 {@code java.util.regex} 语义）。
         *
         * @param regex 正则表达式字符串
         * @return 携带默认配置的正则检索选项
         */
        public static SearchOptions ofRegex(String regex) {
            return ofRegex(Pattern.compile(regex));
        }

        /**
         * 按预编译正则检索。
         *
         * @param pattern 预编译的 {@link Pattern}
         * @return 携带默认配置的正则检索选项
         */
        public static SearchOptions ofRegex(Pattern pattern) {
            return new SearchOptions(null, pattern, null, null, null,
                    false, false, true, true, 0, 0, 0, DEFAULT_INLINE_READ_LIMIT, DEFAULT_MAX_LINES, true);
        }

        /**
         * 构造仅包含默认路径/读取策略的检索选项（不预设 keywords 或 regex，供 {@code findFiles}/{@code searchTerms} 使用）。
         *
         * @return 默认检索选项
         */
        public static SearchOptions defaults() {
            return new SearchOptions(null, null, null, null, null,
                    false, false, true, true, 0, 0, 0, DEFAULT_INLINE_READ_LIMIT, DEFAULT_MAX_LINES, true);
        }

        private static Set<String> toSet(String... values) {
            if (values == null || values.length == 0) {
                return null;
            }
            Set<String> set = new HashSet<>();
            for (String v : values) {
                if (v != null && !v.isEmpty()) {
                    set.add(v);
                }
            }
            return set.isEmpty() ? null : Collections.unmodifiableSet(set);
        }

        /**
         * 设置仅包含的 glob 过滤（其余字段保持不变）。
         *
         * @param globs 包含的 glob 模式集合，命中其一即包含，如 "*.java"、"src/**&#47;*.kt"（空=不限）
         * @return 派生出的新 SearchOptions 实例
         */
        public SearchOptions withIncludeGlobs(Set<String> globs) {
            return new SearchOptions(keywords, regex, globs, excludeGlobs, extensions,
                    honorGitignore, detectCharset, skipBinary, caseSensitive, contextLines, maxDepth, maxFileSize, inlineReadLimit, maxLines, parallel);
        }

        /**
         * 设置排除的 glob 过滤（其余字段保持不变）。
         *
         * @param globs 排除的 glob 模式集合，命中其一即排除，如 "**&#47;target/**"、"*.log"（空=不限）
         * @return 派生出的新 SearchOptions 实例
         */
        public SearchOptions withExcludeGlobs(Set<String> globs) {
            return new SearchOptions(keywords, regex, includeGlobs, globs, extensions,
                    honorGitignore, detectCharset, skipBinary, caseSensitive, contextLines, maxDepth, maxFileSize, inlineReadLimit, maxLines, parallel);
        }

        /**
         * 设置仅包含的扩展名过滤（其余字段保持不变）。
         *
         * @param exts 扩展名集合（不含点、忽略大小写，如 "java"、"md"；空=不限）
         * @return 派生出的新 SearchOptions 实例
         */
        public SearchOptions withExtensions(Set<String> exts) {
            return new SearchOptions(keywords, regex, includeGlobs, excludeGlobs, exts,
                    honorGitignore, detectCharset, skipBinary, caseSensitive, contextLines, maxDepth, maxFileSize, inlineReadLimit, maxLines, parallel);
        }

        /**
         * 设置是否遵循 {@code .gitignore}（其余字段保持不变）。
         *
         * @param honor true=遵循，false=全量搜索
         * @return 派生出的新 SearchOptions 实例
         */
        public SearchOptions withHonorGitignore(boolean honor) {
            return new SearchOptions(keywords, regex, includeGlobs, excludeGlobs, extensions,
                    honor, detectCharset, skipBinary, caseSensitive, contextLines, maxDepth, maxFileSize, inlineReadLimit, maxLines, parallel);
        }

        /**
         * 设置是否检测非 UTF-8 编码（其余字段保持不变）。
         *
         * @param detect true=开启编码检测（开启后大文件不流式、需整读）
         * @return 派生出的新 SearchOptions 实例
         */
        public SearchOptions withDetectCharset(boolean detect) {
            return new SearchOptions(keywords, regex, includeGlobs, excludeGlobs, extensions,
                    honorGitignore, detect, skipBinary, caseSensitive, contextLines, maxDepth, maxFileSize, inlineReadLimit, maxLines, parallel);
        }

        /**
         * 设置是否跳过二进制文件（其余字段保持不变）。
         *
         * @param skip true=跳过（带 UTF-8/UTF-16 BOM 视为文本；否则按是否含 NUL 字节判定）
         * @return 派生出的新 SearchOptions 实例
         */
        public SearchOptions withSkipBinary(boolean skip) {
            return new SearchOptions(keywords, regex, includeGlobs, excludeGlobs, extensions,
                    honorGitignore, detectCharset, skip, caseSensitive, contextLines, maxDepth, maxFileSize, inlineReadLimit, maxLines, parallel);
        }

        /**
         * 设置匹配是否区分大小写（其余字段保持不变）。
         *
         * @param cs true=区分大小写
         * @return 派生出的新 SearchOptions 实例
         */
        public SearchOptions withCaseSensitive(boolean cs) {
            return new SearchOptions(keywords, regex, includeGlobs, excludeGlobs, extensions,
                    honorGitignore, detectCharset, skipBinary, cs, contextLines, maxDepth, maxFileSize, inlineReadLimit, maxLines, parallel);
        }

        /**
         * 设置命中行前后各带几行上下文（其余字段保持不变）。
         *
         * @param n 上下文行数（0=不带上下文）
         * @return 派生出的新 SearchOptions 实例
         */
        public SearchOptions withContextLines(int n) {
            return new SearchOptions(keywords, regex, includeGlobs, excludeGlobs, extensions,
                    honorGitignore, detectCharset, skipBinary, caseSensitive, n, maxDepth, maxFileSize, inlineReadLimit, maxLines, parallel);
        }

        /**
         * 设置目录最大下潜深度（其余字段保持不变）。
         *
         * @param depth 最大深度（0=不限）
         * @return 派生出的新 SearchOptions 实例
         */
        public SearchOptions withMaxDepth(int depth) {
            return new SearchOptions(keywords, regex, includeGlobs, excludeGlobs, extensions,
                    honorGitignore, detectCharset, skipBinary, caseSensitive, contextLines, depth, maxFileSize, inlineReadLimit, maxLines, parallel);
        }

        /**
         * 设置文件大小上限（其余字段保持不变）。
         *
         * @param size 最大字节数，仅处理不超过该值的文件（0=不限）
         * @return 派生出的新 SearchOptions 实例
         */
        public SearchOptions withMaxFileSize(long size) {
            return new SearchOptions(keywords, regex, includeGlobs, excludeGlobs, extensions,
                    honorGitignore, detectCharset, skipBinary, caseSensitive, contextLines, maxDepth, size, inlineReadLimit, maxLines, parallel);
        }

        /**
         * 设置流式行匹配的阈值（其余字段保持不变）。
         *
         * @param limit 超过该字节数改走流式行匹配（0=始终整读）
         * @return 派生出的新 SearchOptions 实例
         */
        public SearchOptions withInlineReadLimit(long limit) {
            return new SearchOptions(keywords, regex, includeGlobs, excludeGlobs, extensions,
                    honorGitignore, detectCharset, skipBinary, caseSensitive, contextLines, maxDepth, maxFileSize, limit, maxLines, parallel);
        }

        /**
         * 设置 grep 返回总行数上限（其余字段保持不变）。
         *
         * @param max 总行数上限，超出截断（0=不限）
         * @return 派生出的新 SearchOptions 实例
         */
        public SearchOptions withMaxLines(long max) {
            return new SearchOptions(keywords, regex, includeGlobs, excludeGlobs, extensions,
                    honorGitignore, detectCharset, skipBinary, caseSensitive, contextLines, maxDepth, maxFileSize, inlineReadLimit, max, parallel);
        }

        /**
         * 设置是否跨文件并行扫描（其余字段保持不变）。
         *
         * @param parallel true=并行（自持有界线程池）
         * @return 派生出的新 SearchOptions 实例
         */
        public SearchOptions withParallel(boolean parallel) {
            return new SearchOptions(keywords, regex, includeGlobs, excludeGlobs, extensions,
                    honorGitignore, detectCharset, skipBinary, caseSensitive, contextLines, maxDepth, maxFileSize, inlineReadLimit, maxLines, parallel);
        }
    }

    /**
     * 单行命中：1-based 行号 + 该行文本（不含行尾换行符）。
     *
     * @param lineNumber
     * @param text
     */
    public record LineMatch(long lineNumber, String text) {
    }

    /**
     * 单文件命中：文件路径、相对路径、字节大小、命中的行（含上下文行）。
     *
     * @param file
     * @param relativePath
     * @param size
     * @param lines
     */
    public record FileMatch(Path file, String relativePath, long size, List<LineMatch> lines) {
    }

    /**
     * 行区间切片读取结果。
     *
     * @param startLine        实际起始行号（1-based）
     * @param endLine          实际结束行号（包含）
     * @param totalLines       文件总行数
     * @param lines            读取到的每行文本列表（不含行尾换行符）
     * @param truncatedByChars 是否因为超过字符上限而提前截断
     */
    public record LineSlice(
            int startLine,
            int endLine,
            int totalLines,
            List<String> lines,
            boolean truncatedByChars) {
    }

    /**
     * 目录树探索条目（对标 fdir 扁平树节点结构）。
     *
     * @param path         条目绝对路径
     * @param relativePath 相对根目录路径（统一以 '/' 分隔）
     * @param name         文件或目录名称
     * @param isDirectory  是否为目录
     * @param depth        相对根目录的深度（1-based）
     */
    public record DirEntry(
            Path path,
            String relativePath,
            String name,
            boolean isDirectory,
            int depth) {
    }

    /**
     * Markdown 大纲标题条目（对标 LSP documentSymbol）。
     *
     * @param lineNumber 标题所在的行号（1-based）
     * @param level      标题层级（1 为 H1，2 为 H2，最高至 6）
     * @param title      去除 '#' 前缀和首尾空白后的标题文本
     */
    public record MarkdownHeading(
            int lineNumber,
            int level,
            String title) {
    }

    /**
     * 多词检索输出模式。
     */
    public enum MatchMode {
        /**
         * 仅返回命中的文件路径（首个命中或集齐必含词即短路停止扫描，不统计次数也不收集行文本）。
         */
        FILES_ONLY,
        /**
         * 仅返回各文件及各词组的完整命中行数/总次数统计（不收集行文本，不受 {@code maxLines} 早停截断）。
         */
        COUNT_ONLY,
        /**
         * 返回完整统计信息与预算范围内的命中行（含每行命中的词组索引）。
         */
        CONTENT
    }

    /**
     * 词边界校验策略。
     */
    public enum WordBoundary {
        /**
         * 纯子串匹配，不做词边界校验。
         */
        NONE,
        /**
         * 字母数字边界：要求命中前后字符均不为 {@code [A-Za-z0-9]}（下划线 {@code _} 视为分隔符）。
         * 适合拦截 {@code void}/{@code format} 里的短词误伤，同时允许 {@code LIST} 命中 {@code LIST_JOIN}。
         */
        ALNUM,
        /**
         * 传统标识符边界：要求命中前后字符均不为 {@code [A-Za-z0-9_]}（对齐正则 {@code \b}）。
         */
        IDENTIFIER
    }

    /**
     * 逻辑检索词项（支持同义词/别名归组、按词大小写、词边界与必含共现约束）。
     *
     * @param label         逻辑词名（用于统计结果归属展示）
     * @param patterns      实际参与匹配的模式串集合（同组任一命中即归属到该 {@code label}，同行只计 1 行）
     * @param caseSensitive 是否区分大小写
     * @param boundary      词边界策略
     * @param required      是否为必含词（{@code true} 表示文件必须命中该词才会被收录，即 {@code AND} 约束）
     */
    public record TermQuery(
            String label,
            List<String> patterns,
            boolean caseSensitive,
            WordBoundary boundary,
            boolean required) {

        /**
         * 校验并规范化词项参数。
         */
        public TermQuery {
            if (label == null || label.isEmpty()) {
                throw new IllegalArgumentException("TermQuery label 不能为空");
            }
            if (patterns == null || patterns.isEmpty()) {
                throw new IllegalArgumentException("TermQuery patterns 不能为空");
            }
            Set<String> cleaned = new LinkedHashSet<>(patterns.size());
            for (String p : patterns) {
                if (p != null && !p.isEmpty()) {
                    cleaned.add(p);
                }
            }
            if (cleaned.isEmpty()) {
                throw new IllegalArgumentException("TermQuery patterns 至少需包含一个非空模式串");
            }
            patterns = List.copyOf(cleaned);
            boundary = (boundary != null) ? boundary : WordBoundary.NONE;
        }

        /**
         * 构造区分大小写、无词边界、非必含的普通检索词。
         *
         * @param term 检索词
         * @return 逻辑检索词项
         */
        public static TermQuery of(String term) {
            return of(term, true, WordBoundary.NONE, false);
        }

        /**
         * 构造单模式检索词。
         *
         * @param term          检索词
         * @param caseSensitive 是否区分大小写
         * @param boundary      词边界策略
         * @param required      是否必含
         * @return 逻辑检索词项
         */
        public static TermQuery of(String term, boolean caseSensitive, WordBoundary boundary, boolean required) {
            return new TermQuery(term, Collections.singletonList(term), caseSensitive, boundary, required);
        }

        /**
         * 构造带同义词/别名的检索词组（同组任意变体命中均计入同一 {@code label}）。
         *
         * @param label         逻辑词名
         * @param patterns      同义词/变体列表
         * @param caseSensitive 是否区分大小写
         * @param boundary      词边界策略
         * @param required      是否必含
         * @return 逻辑检索词项
         */
        public static TermQuery ofAliases(String label, List<String> patterns,
                                          boolean caseSensitive, WordBoundary boundary, boolean required) {
            return new TermQuery(label, patterns, caseSensitive, boundary, required);
        }

        /**
         * 智能构造单模式检索词：对纯 ASCII 且长度不超过 4 的短词自动启用 {@link WordBoundary#ALNUM}，其余关闭词边界。
         *
         * @param term          检索词
         * @param caseSensitive 是否区分大小写
         * @param required      是否必含
         * @return 逻辑检索词项
         */
        public static TermQuery smart(String term, boolean caseSensitive, boolean required) {
            WordBoundary wb = isShortAscii(term) ? WordBoundary.ALNUM : WordBoundary.NONE;
            return of(term, caseSensitive, wb, required);
        }

        private static boolean isShortAscii(String term) {
            if (term == null || term.isEmpty() || term.length() > SHORT_ASCII_WORD_MAX_LEN) {
                return false;
            }
            for (int i = 0; i < term.length(); i++) {
                if (term.charAt(i) > ASCII_MAX) {
                    return false;
                }
            }
            return true;
        }
    }

    /**
     * 单个逻辑词项在单文件内的命中统计。
     *
     * @param label      逻辑词名
     * @param lineCount  命中行数（同组变体命中同一行仅计 1 行）
     * @param matchCount 总命中次数（按出现位置计数、允许重叠匹配，如 {@code "aa"} 在 {@code "aaa"} 中计 2 次）
     */
    public record TermCount(String label, long lineCount, long matchCount) {
    }

    /**
     * 带词组归属的命中行。
     *
     * @param lineNumber          行号（1-based）
     * @param text                该行文本（不含行尾换行符）
     * @param matchedGroupIndices 命中本行的词项索引列表（对应入参 {@code List&lt;TermQuery&gt;} 下标）
     */
    public record TermLineMatch(long lineNumber, String text, List<Integer> matchedGroupIndices) {
    }

    /**
     * 多词/统计检索的单文件命中结果。
     *
     * @param file              命中的文件路径
     * @param relativePath      相对路径（统一以 '/' 分隔；单文件检索时为文件名）
     * @param size              文件字节大小
     * @param totalMatchedLines 该文件去重后的命中总行数（不受行样本截断影响）
     * @param termCounts        各逻辑词项的完整命中统计列表（{@link MatchMode#FILES_ONLY} 时为空）
     * @param lines             预算范围内保留的命中行列表（仅 {@link MatchMode#CONTENT} 填充）
     */
    public record TermFileMatch(
            Path file,
            String relativePath,
            long size,
            long totalMatchedLines,
            List<TermCount> termCounts,
            List<TermLineMatch> lines) {
    }

    /**
     * 只发现符合条件的文件路径，不做关键词/正则内容匹配（仅按路径与属性过滤，
     * skipBinary 开启时会探测文件头以判定二进制）。
     * 对标 {@code rg --files}；默认行为差异：本方法默认不遵循 .gitignore、默认跳过二进制文件。
     *
     * @param root 检索根目录
     * @param opts 检索选项
     * @return 符合条件的文件路径列表，按遍历顺序排列（受 {@code skipBinary} 过滤）
     * @throws IOException 目录遍历失败时抛出
     */
    public static List<Path> findFiles(Path root, SearchOptions opts) throws IOException {
        Objects.requireNonNull(root, "root");
        Objects.requireNonNull(opts, "opts");
        // 只收集路径时无需解码文件内容，唯一可能淘汰的是 skipBinary 命中的二进制文件
        List<Path> candidates = collectCandidates(root, opts);
        if (!opts.parallel()) {
            return candidates.stream()
                    .filter(p -> !(opts.skipBinary() && isBinaryFile(p)))
                    .collect(Collectors.toList());
        }
        return parallelProcess(candidates, p -> (opts.skipBinary() && isBinaryFile(p)) ? null : p);
    }

    /**
     * 内容检索（对标 {@code rg}），返回所有命中文件及其行号/文本/上下文。
     * <p>
     * 结果按候选文件遍历顺序排列，并按 {@link SearchOptions#maxLines()} 截断总行数
     * （parallel 与 sequential 输出一致）。
     *
     * @param root 检索根目录
     * @param opts 检索选项（内容检索必须提供 {@link SearchOptions#keywords()} 或 {@link SearchOptions#regex()}）
     * @return 命中文件及其行信息列表，按遍历顺序排列、按 maxLines 截断
     * @throws IOException 目录遍历失败时抛出
     */
    public static List<FileMatch> grep(Path root, SearchOptions opts) throws IOException {
        Objects.requireNonNull(root, "root");
        Objects.requireNonNull(opts, "opts");
        ContentMatcher matcher = buildMatcher(opts);
        List<Path> candidates = collectCandidates(root, opts);
        List<FileMatch> matches;
        if (!opts.parallel()) {
            // 顺序路径：按候选顺序边扫边累计行数预算，预算耗尽即停止扫描剩余候选
            //（记账与 truncateToBudget 一致，后续候选在截断阶段贡献为 0）
            long maxLines = opts.maxLines();
            matches = new ArrayList<>();
            long used = 0;
            for (Path p : candidates) {
                if (maxLines > 0 && used >= maxLines) {
                    break;
                }
                FileMatch m = scanFile(p, root, opts, matcher);
                if (m == null) {
                    continue;
                }
                matches.add(m);
                long contribution = maxLines > 0 ? Math.min(m.lines().size(), maxLines - used) : m.lines().size();
                used += contribution;
            }
        } else {
            matches = parallelProcess(candidates, p -> scanFile(p, root, opts, matcher));
        }
        return truncateToBudget(sortByCandidateOrder(matches, candidates), opts.maxLines());
    }

    /**
     * 统计命中次数（对标 {@code rg -c}，其中 {@code matchCount} 按出现位置计数、允许重叠匹配），返回每个命中文件及各词的命中行数与总次数。
     * <p>
     * 仅统计不构造行文本，且不受 {@link SearchOptions#maxLines()} 早停截断，确保全库统计准确；
     * 复用 {@link SearchOptions} 的关键词/正则、路径过滤、编码/二进制判定与并发设置。
     * <p>
     * 语义说明：多关键词时 {@code termCounts} 按关键词字典序排列；正则模式下统一按行匹配（不支持跨行正则）。
     *
     * @param root 检索根目录或单文件路径
     * @param opts 检索选项（必须提供 {@link SearchOptions#keywords()} 或 {@link SearchOptions#regex()}）
     * @return 命中文件统计列表，按候选遍历顺序排列
     * @throws IOException           目录或文件读取失败时抛出
     * @throws IllegalStateException 文件检索被中断时抛出
     */
    public static List<TermFileMatch> count(Path root, SearchOptions opts) throws IOException {
        Objects.requireNonNull(root, "root");
        Objects.requireNonNull(opts, "opts");
        if (opts.regex() != null) {
            return countByRegex(root, opts, opts.regex());
        }
        Set<String> keywords = opts.keywords();
        if (keywords != null && !keywords.isEmpty()) {
            List<String> sorted = new ArrayList<>(keywords);
            Collections.sort(sorted);
            List<TermQuery> queries = new ArrayList<>(sorted.size());
            for (String kw : sorted) {
                queries.add(TermQuery.of(kw, opts.caseSensitive(), WordBoundary.NONE, false));
            }
            return searchTerms(root, opts, queries, MatchMode.COUNT_ONLY, 0);
        }
        throw new IllegalArgumentException("SearchOptions 必须提供 keywords 或 regex 之一");
    }

    /**
     * 单遍多词归属检索：一次遍历同时完成多逻辑词项（含别名归组）的词边界匹配、必含共现过滤、
     * 全文件命中统计与预算内带归属行收集。
     * <p>
     * 在 {@link MatchMode#COUNT_ONLY} 与 {@link MatchMode#CONTENT} 下均完整扫描每个文件以保证
     * {@link TermFileMatch#totalMatchedLines()} 与 {@link TermFileMatch#termCounts()} 精确（{@code matchCount} 按出现位置计数、允许重叠）；
     * {@link SearchOptions#maxLines()} 与 {@code maxLinesPerFile} 仅限制 {@link TermFileMatch#lines()} 的保留行数。
     * <p>
     * 注意：{@code fileFilterOpts} 仅使用路径过滤、编码/二进制判定、并发、流式阈值与全局 {@code maxLines}，
     * 显式忽略其中的 {@link SearchOptions#keywords()} 与 {@link SearchOptions#regex()}。
     *
     * @param root            检索根目录或单文件路径
     * @param fileFilterOpts  文件过滤与扫描选项（为 null 时使用 {@link SearchOptions#defaults()}）
     * @param queries         有序逻辑词项列表（至少包含一个词项）
     * @param mode            检索输出模式（{@link MatchMode#FILES_ONLY} / {@link MatchMode#COUNT_ONLY} / {@link MatchMode#CONTENT}）
     * @param maxLinesPerFile 单文件最多保留的命中行数（仅 {@link MatchMode#CONTENT} 生效；{@code <= 0} 表示不限单文件行数）
     * @return 命中文件列表，按候选遍历顺序排列
     * @throws IOException           目录或文件读取失败时抛出
     * @throws IllegalStateException 文件检索被中断时抛出
     */
    public static List<TermFileMatch> searchTerms(
            Path root,
            SearchOptions fileFilterOpts,
            List<TermQuery> queries,
            MatchMode mode,
            int maxLinesPerFile) throws IOException {
        Objects.requireNonNull(root, "root");
        Objects.requireNonNull(mode, "mode");
        List<TermQuery> validated = validateTermQueries(queries);
        SearchOptions opts = (fileFilterOpts != null) ? fileFilterOpts : SearchOptions.defaults();
        TermAcMatcher matcher = TermAcMatcher.compile(validated);
        List<Path> candidates = collectCandidates(root, opts);
        if (!opts.parallel()) {
            int perFileCap = resolvePerFileLineCap(mode, maxLinesPerFile, opts.maxLines());
            List<TermFileMatch> matches = scanCandidatesSequential(candidates, root, opts, matcher, mode, perFileCap);
            return sortTermMatchesByCandidateOrder(matches, candidates);
        }
        if (mode == MatchMode.CONTENT && opts.maxLines() > 0) {
            List<TermFileMatch> counted = parallelProcess(candidates,
                    p -> scanFileTerms(p, root, opts, matcher, MatchMode.COUNT_ONLY, 0));
            List<TermFileMatch> sorted = sortTermMatchesByCandidateOrder(counted, candidates);
            return hydrateParallelContentLines(sorted, root, opts, matcher, maxLinesPerFile);
        }
        int perFileCap = resolvePerFileLineCap(mode, maxLinesPerFile, opts.maxLines());
        List<TermFileMatch> matches = parallelProcess(candidates,
                p -> scanFileTerms(p, root, opts, matcher, mode, perFileCap));
        return sortTermMatchesByCandidateOrder(matches, candidates);
    }

    /**
     * 高性能行区间切片读取（对标 ripgrep 字节流扫描）。
     * <p>
     * 核心优化：
     * <ul>
     *   <li><b>零全量解码</b>：流式扫描换行符（0x0A），非目标区间仅做纯字节级换行计数，完全不产生 String 对象；</li>
     *   <li><b>按需切片</b>：仅对 {@code [startLine, endLine]} 目标区间内的字节执行字符集解码；</li>
     *   <li><b>双重预算防护</b>：支持行数截断与最大字符数 {@code maxChars} 熔断截断。</li>
     * </ul>
     *
     * @param file      目标文件路径
     * @param startLine 起始行号（从 1 开始，<=0 自动纠正为 1）
     * @param endLine   结束行号（包含）
     * @param maxChars  最大返回字符数（0 表示不限制）
     * @param charset   字符集（为 null 时默认 UTF-8）
     * @return 行区间切片结果
     * @throws IOException 文件读取异常
     */
    public static LineSlice readLines(Path file, int startLine, int endLine, long maxChars, Charset charset) throws IOException {
        Objects.requireNonNull(file, "file");
        if (!Files.isRegularFile(file)) {
            throw new IllegalArgumentException("指定路径不是常规文件: " + file);
        }
        Charset cs = (charset != null) ? charset : StandardCharsets.UTF_8;
        int reqStart = Math.max(1, startLine);
        int reqEnd = Math.max(reqStart, endLine);

        if (Files.size(file) == 0) {
            return new LineSlice(reqStart, reqStart - 1, 0, Collections.emptyList(), false);
        }

        List<String> resultLines = new ArrayList<>();
        int currentLine = 1;
        int totalLines;
        int actualStart = reqStart;
        int actualEnd = reqStart - 1;
        boolean truncatedByChars = false;
        long totalChars = 0;

        try (InputStream in = Files.newInputStream(file)) {
            byte[] buf = new byte[32768];
            int n;
            ByteArrayOutputStream lineBuf = new ByteArrayOutputStream(256);

            while ((n = in.read(buf)) != -1) {
                for (int i = 0; i < n; i++) {
                    byte b = buf[i];
                    if (b == '\n') {
                        if (currentLine >= reqStart && currentLine <= reqEnd && !truncatedByChars) {
                            byte[] lineBytes = lineBuf.toByteArray();
                            int len = lineBytes.length;
                            if (len > 0 && lineBytes[len - 1] == '\r') {
                                len--;
                            }
                            String lineStr = new String(lineBytes, 0, len, cs);
                            if (maxChars > 0 && totalChars + lineStr.length() > maxChars) {
                                truncatedByChars = true;
                            } else {
                                resultLines.add(lineStr);
                                totalChars += lineStr.length();
                                actualEnd = currentLine;
                            }
                        }
                        lineBuf.reset();
                        currentLine++;
                    } else {
                        if (currentLine >= reqStart && currentLine <= reqEnd && !truncatedByChars) {
                            lineBuf.write(b);
                        }
                    }
                }
            }

            if (lineBuf.size() > 0) {
                totalLines = currentLine;
                if (currentLine >= reqStart && currentLine <= reqEnd && !truncatedByChars) {
                    byte[] lineBytes = lineBuf.toByteArray();
                    int len = lineBytes.length;
                    if (len > 0 && lineBytes[len - 1] == '\r') {
                        len--;
                    }
                    String lineStr = new String(lineBytes, 0, len, cs);
                    if (maxChars > 0 && totalChars + lineStr.length() > maxChars) {
                        truncatedByChars = true;
                    } else {
                        resultLines.add(lineStr);
                        totalChars += lineStr.length();
                        actualEnd = currentLine;
                    }
                }
            } else {
                totalLines = currentLine - 1;
            }
        }

        if (resultLines.isEmpty() && reqStart > totalLines) {
            actualStart = reqStart;
            actualEnd = reqStart - 1;
        }

        return new LineSlice(actualStart, actualEnd, totalLines, Collections.unmodifiableList(resultLines), truncatedByChars);
    }

    /**
     * 高性能行区间切片读取（默认 UTF-8 编码）。
     *
     * @param file      目标文件路径
     * @param startLine 起始行号（从 1 开始，<=0 自动纠正为 1）
     * @param endLine   结束行号（包含）
     * @param maxChars  最大返回字符数（0 表示不限制）
     * @return 行区间切片结果
     * @throws IOException 文件读取异常
     */
    public static LineSlice readLines(Path file, int startLine, int endLine, long maxChars) throws IOException {
        return readLines(file, startLine, endLine, maxChars, StandardCharsets.UTF_8);
    }

    /**
     * 默认在目录树探索时剪枝排除的高频无用大型目录。
     */
    public static final Set<String> DEFAULT_TREE_EXCLUDED_DIRS = Set.of(
            ".git", ".idea", ".vscode", "target", "build", "node_modules", ".gradle", ".svn"
    );

    /**
     * 高性能目录树遍历（对标 fdir 剪枝队列遍历）。
     * <p>
     * 核心优化：
     * <ul>
     *   <li><b>父级即时剪枝</b>：进入子目录前在父级立即比对排除项（.git, node_modules 等），完全不进入无用子树；</li>
     *   <li><b>非递归显式栈</b>：消除 JVM 方法栈调用与 Stream 管道开销；</li>
     *   <li><b>直接 OS 句柄</b>：基于 {@link DirectoryStream} 逐项处理，无 {@link Files#walk} 缓存风暴；</li>
     *   <li><b>条目预算提前熔断</b>：达到 {@code maxEntries} 立即终止遍历返回。</li>
     * </ul>
     *
     * @param root             检索根目录
     * @param maxDepth         最大探索深度（1 表示仅直属子级，<=0 表示不限深度）
     * @param maxEntries       最大收集条目数（<=0 表示不限）
     * @param excludedDirNames 需剪枝排除的目录名称集合（为 null 时使用默认排除集合）
     * @return 探索到的目录与文件条目列表（先目录后文件，按前序层级自然排列）
     * @throws IOException 目录读取异常
     */
    public static List<DirEntry> listDirTree(Path root, int maxDepth, int maxEntries, Set<String> excludedDirNames) throws IOException {
        Objects.requireNonNull(root, "root");
        if (!Files.exists(root) || !Files.isDirectory(root)) {
            throw new IllegalArgumentException("指定路径不存在或不是目录: " + root);
        }

        int depthLimit = (maxDepth <= 0) ? Integer.MAX_VALUE : maxDepth;
        int budget = (maxEntries <= 0) ? Integer.MAX_VALUE : maxEntries;
        Set<String> exclusions = (excludedDirNames != null) ? excludedDirNames : DEFAULT_TREE_EXCLUDED_DIRS;

        List<DirEntry> result = new ArrayList<>();
        record ScanTask(Path dir, int depth) {
        }
        ArrayDeque<ScanTask> stack = new ArrayDeque<>();
        stack.push(new ScanTask(root, 1));

        while (!stack.isEmpty() && result.size() < budget) {
            ScanTask task = stack.pop();
            Path currentDir = task.dir();
            int currentDepth = task.depth();

            List<Path> children = new ArrayList<>();
            try (DirectoryStream<Path> ds = Files.newDirectoryStream(currentDir)) {
                for (Path p : ds) {
                    String name = p.getFileName().toString();
                    if (name.startsWith(".")) {
                        continue;
                    }
                    if (Files.isDirectory(p) && exclusions.contains(name)) {
                        continue;
                    }
                    children.add(p);
                }
            } catch (IOException e) {
                log.error("读取目录失败，跳过: {}", currentDir, e);
                continue;
            }

            children.sort(Comparator.comparing((Path p) -> !Files.isDirectory(p))
                    .thenComparing(p -> p.getFileName().toString().toLowerCase(Locale.ROOT)));

            List<Path> subDirs = new ArrayList<>();
            for (Path child : children) {
                if (result.size() >= budget) {
                    break;
                }
                boolean isDir = Files.isDirectory(child);
                String name = child.getFileName().toString();
                String rel = root.relativize(child).toString().replace('\\', '/');
                result.add(new DirEntry(child, rel, name, isDir, currentDepth));

                if (isDir && currentDepth < depthLimit) {
                    subDirs.add(child);
                }
            }

            for (int i = subDirs.size() - 1; i >= 0; i--) {
                stack.push(new ScanTask(subDirs.get(i), currentDepth + 1));
            }
        }

        return Collections.unmodifiableList(result);
    }

    /**
     * 高性能目录树遍历（使用默认排除项）。
     *
     * @param root       检索根目录
     * @param maxDepth   最大探索深度（1 表示仅直属子级，<=0 表示不限深度）
     * @param maxEntries 最大收集条目数（<=0 表示不限）
     * @return 探索到的目录与文件条目列表（先目录后文件，按前序层级自然排列）
     * @throws IOException 目录读取异常
     */
    public static List<DirEntry> listDirTree(Path root, int maxDepth, int maxEntries) throws IOException {
        return listDirTree(root, maxDepth, maxEntries, DEFAULT_TREE_EXCLUDED_DIRS);
    }

    /**
     * 高性能 Markdown 大纲提取（对标 LSP documentSymbol 状态机扫描）。
     * <p>
     * 核心优化：
     * <ul>
     *   <li><b>零 AST 树分配</b>：不引入 Flexmark / CommonMark 等重量级 AST 库，不构建庞大的节点树与词法流；</li>
     *   <li><b>双状态有限状态机（DFA）</b>：精确跟踪围栏代码块状态（``` 与 ~~~），严防代码/注释中的 '#' 误判为标题；</li>
     *   <li><b>行首字节秒级短路</b>：对 95%+ 的普通段落行，仅判定首字符是否为 '#' 即瞬间跳过；</li>
     *   <li><b>CommonMark ATX 规范</b>：严格检验 1~6 级 '#' 后紧跟空白符，规避 '#hashtag' 误报。</li>
     * </ul>
     *
     * @param file        Markdown 文件路径
     * @param maxHeadings 最大提取标题数量（<=0 表示不限制）
     * @param charset     字符集（为 null 时默认 UTF-8）
     * @return 提取到的 Markdown 标题列表
     * @throws IOException 文件读取异常
     */
    public static List<MarkdownHeading> extractMarkdownOutline(Path file, int maxHeadings, Charset charset) throws IOException {
        Objects.requireNonNull(file, "file");
        if (!Files.isRegularFile(file)) {
            throw new IllegalArgumentException("指定路径不是常规文件: " + file);
        }
        Charset cs = (charset != null) ? charset : StandardCharsets.UTF_8;
        int budget = (maxHeadings <= 0) ? Integer.MAX_VALUE : maxHeadings;

        List<MarkdownHeading> headings = new ArrayList<>();
        boolean inCodeFence = false;
        int lineNum = 0;

        try (BufferedReader reader = Files.newBufferedReader(file, cs)) {
            String line;
            while ((line = reader.readLine()) != null) {
                lineNum++;
                String trimmed = line.stripLeading();
                if (trimmed.isEmpty()) {
                    continue;
                }

                if (trimmed.startsWith("```") || trimmed.startsWith("~~~")) {
                    inCodeFence = !inCodeFence;
                    continue;
                }
                if (inCodeFence) {
                    continue;
                }

                if (trimmed.charAt(0) != '#') {
                    continue;
                }

                int level = 0;
                int len = trimmed.length();
                while (level < len && trimmed.charAt(level) == '#') {
                    level++;
                }

                if (level >= 1 && level <= 6 && level < len && Character.isWhitespace(trimmed.charAt(level))) {
                    String title = trimmed.substring(level).trim();
                    headings.add(new MarkdownHeading(lineNum, level, title));
                    if (headings.size() >= budget) {
                        break;
                    }
                }
            }
        }

        return Collections.unmodifiableList(headings);
    }

    /**
     * 高性能 Markdown 大纲提取（默认 UTF-8 编码）。
     *
     * @param file        Markdown 文件路径
     * @param maxHeadings 最大提取标题数量（<=0 表示不限制）
     * @return 提取到的 Markdown 标题列表
     * @throws IOException 文件读取异常
     */
    public static List<MarkdownHeading> extractMarkdownOutline(Path file, int maxHeadings) throws IOException {
        return extractMarkdownOutline(file, maxHeadings, StandardCharsets.UTF_8);
    }

    /**
     * 在自有的有界线程池上并行处理候选文件（不占用公共 ForkJoin 池）。
     * <p>
     * 并发模型：
     * <ul>
     *   <li><b>任务分发</b>：每个候选文件提交一个任务；线程池队列有界，配合 {@code CallerRunsPolicy}
     *       在队列满时由提交线程直接兜底执行，既不无限堆积任务、也不丢弃任务，形成天然背压；</li>
     *   <li><b>结果收集</b>：写入 {@code synchronizedList}（线程安全），仅收纳非 null 结果
     *       （null 表示该文件被过滤/跳过）；</li>
     *   <li><b>同步等待</b>：{@link CountDownLatch} 以候选数初始化、每任务完成递减，方法阻塞至全部结束，
     *       保证返回时结果完备；被中断时恢复中断位并上抛。</li>
     * </ul>
     * 返回集合顺序与任务完成顺序无关（并发完成顺序不确定），调用方如需确定性顺序需自行排序。
     */
    private static <T> List<T> parallelProcess(List<Path> candidates, FileProcessor<T> processor) {
        ThreadPoolExecutor pool = searchExecutor();
        List<T> results = Collections.synchronizedList(new ArrayList<>());
        AtomicReference<RuntimeException> errorRef = new AtomicReference<>();
        CountDownLatch latch = new CountDownLatch(candidates.size());
        for (Path p : candidates) {
            pool.execute(() -> {
                try {
                    if (Thread.currentThread().isInterrupted()) {
                        errorRef.compareAndSet(null, new IllegalStateException("文件检索被中断"));
                        return;
                    }
                    T r = processor.apply(p);
                    if (r != null) {
                        results.add(r);
                    }
                } catch (IOException e) {
                    log.error("处理文件失败: {}", p, e);
                } catch (RuntimeException e) {
                    log.error("[FileSearch-Parallel] 处理文件异常（将在主线程重抛）: {}", p, e);
                    errorRef.compareAndSet(null, e);
                } finally {
                    latch.countDown();
                }
            });
        }
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.error("文件检索被中断", e);
            throw new IllegalStateException("文件检索被中断", e);
        }
        RuntimeException firstError = errorRef.get();
        if (firstError != null) {
            throw firstError;
        }
        return results;
    }

    /**
     * 文件处理回调：{@link #apply(Path)} 返回 null 表示该文件被跳过（过滤语义）。
     */
    @FunctionalInterface
    private interface FileProcessor<T> {
        T apply(Path path) throws IOException;
    }

    /**
     * 把并发结果按候选文件的遍历顺序重排，保证 parallel 与 sequential 输出一致。
     * 预建 Path → 序号 映射后按序号排序；候选列表之外的文件（正常不会出现）排到最后。
     */
    private static List<FileMatch> sortByCandidateOrder(List<FileMatch> matches, List<Path> candidates) {
        if (matches.size() <= 1) {
            return matches;
        }
        Map<Path, Integer> order = new HashMap<>(candidates.size() * 2);
        for (int i = 0; i < candidates.size(); i++) {
            order.put(candidates.get(i), i);
        }
        List<FileMatch> sorted = new ArrayList<>(matches);
        sorted.sort(Comparator.comparingInt(m -> order.getOrDefault(m.file(), Integer.MAX_VALUE)));
        return sorted;
    }

    /**
     * 按总行数预算截断：按候选顺序逐文件累加行数，达到 maxLines 即停止；
     * 单个文件超出剩余额度时只保留前几行，保证输出顺序仍是候选顺序。
     */
    private static List<FileMatch> truncateToBudget(List<FileMatch> matches, long maxLines) {
        if (maxLines <= 0 || matches.isEmpty()) {
            return matches;
        }
        List<FileMatch> out = new ArrayList<>(matches.size());
        long used = 0;
        for (FileMatch m : matches) {
            if (used >= maxLines) {
                break;
            }
            long remaining = maxLines - used;
            List<LineMatch> lines = m.lines();
            if (lines.size() > remaining) {
                lines = new ArrayList<>(lines.subList(0, (int) remaining));
            }
            used += lines.size();
            out.add(new FileMatch(m.file(), m.relativePath(), m.size(), lines));
        }
        return out;
    }

    private static final int SEARCH_PARALLELISM =
            Math.max(2, Math.min(Runtime.getRuntime().availableProcessors(), 8));

    private static final ThreadFactory SEARCH_THREAD_FACTORY = runnable -> {
        Thread thread = new Thread(runnable, "pap-file-search");
        thread.setDaemon(true);
        return thread;
    };

    private static volatile ThreadPoolExecutor searchExecutorInstance;

    /**
     * 懒加载有界线程池：core=max=SEARCH_PARALLELISM、有界队列、CallerRuns 回压、daemon 线程。
     */
    private static ThreadPoolExecutor searchExecutor() {
        ThreadPoolExecutor executor = searchExecutorInstance;
        if (executor == null) {
            synchronized (FileSearch.class) {
                if (searchExecutorInstance == null) {
                    searchExecutorInstance = new ThreadPoolExecutor(
                            SEARCH_PARALLELISM, SEARCH_PARALLELISM, 60L, TimeUnit.SECONDS,
                            new ArrayBlockingQueue<>(SEARCH_PARALLELISM * 4),
                            SEARCH_THREAD_FACTORY, new ThreadPoolExecutor.CallerRunsPolicy());
                }
                executor = searchExecutorInstance;
            }
        }
        return executor;
    }

    /**
     * 优雅关闭检索线程池（幂等，可重复调用）。
     * <p>
     * <b>⚠️ 必须由外部生命周期显式调用</b>：本类持有静态单例线程池，若从不调用，
     * 线程将常驻至 JVM 退出——在 Web 容器 redeploy 场景会持续钉住 webapp 类加载器，造成内存泄露。
     * <p>
     * 挂载示例（Spring 应用，在任意单例 Bean 上，由容器销毁时自动触发）：
     * <pre>
     * &#64;PreDestroy
     * public void shutdown() {
     *     FileSearch.shutdownSearchExecutor();
     * }
     * </pre>
     * 非 Spring 场景则交由主程序在结束前直接调用。
     * <p>
     * 行为：先 {@code shutdown()} 停止接收新任务，等待存量任务 60 秒内完成；
     * 超时或被中断则 {@code shutdownNow()} 强制关闭并恢复中断状态；关闭后如需再次检索，
     * {@code searchExecutor()} 会按需重新懒创建。
     */
    public static void shutdownSearchExecutor() {
        ThreadPoolExecutor executor = searchExecutorInstance;
        if (executor == null) {
            return;
        }
        log.info("[FileSearch-Shutdown] 准备关闭文件检索线程池");
        cn.net.pap.common.core.util.ThreadPoolUtil.shutdownAndAwaitTermination(executor, 60, TimeUnit.SECONDS);
        searchExecutorInstance = null;   // 置空，允许后续按需重新懒创建
    }

    /**
     * 返回候选文件路径流（对标 {@code rg --files}）。
     * <p>
     * 基于 {@code collectCandidates} 物化候选列表后转为流：返回的流不持有任何底层资源，
     * 调用方无需（也不必）用 try-with-resources 关闭；skipBinary 过滤在消费时惰性执行。
     *
     * @param root 检索根目录
     * @param opts 检索选项
     * @return 候选文件路径的流（无资源句柄，无需关闭）
     * @throws IOException 目录遍历失败时抛出
     */
    public static Stream<Path> stream(Path root, SearchOptions opts) throws IOException {
        Objects.requireNonNull(root, "root");
        Objects.requireNonNull(opts, "opts");
        Stream<Path> base = collectCandidates(root, opts).stream();
        return opts.skipBinary() ? base.filter(p -> !isBinaryFile(p)) : base;
    }

    /**
     * 遍历符合条件的所有文件；回调抛出的 {@link IOException} 原样上抛。
     *
     * @param root     检索根目录
     * @param opts     检索选项
     * @param consumer 每个候选文件的消费回调
     * @throws IOException 目录遍历或回调抛出的 {@link IOException} 原样上抛
     */
    public static void forEach(Path root, SearchOptions opts, FileConsumer consumer) throws IOException {
        Objects.requireNonNull(root, "root");
        Objects.requireNonNull(opts, "opts");
        Objects.requireNonNull(consumer, "consumer");
        try (Stream<Path> walk = stream(root, opts)) {
            Iterator<Path> iterator = walk.iterator();
            while (iterator.hasNext()) {
                consumer.accept(iterator.next());
            }
        }
    }

    /**
     * 可抛出 {@link IOException} 的文件消费回调。
     */
    @FunctionalInterface
    public interface FileConsumer {
        /**
         * 消费单个候选文件。
         *
         * @param file 候选文件路径
         * @throws IOException 处理该文件失败时抛出
         */
        void accept(Path file) throws IOException;
    }

    private interface ContentMatcher {
        List<Integer> findOffsets(String content);

        /**
         * 仅判断是否存在命中（流式匹配逐行使用，避免逐行构建 offset 列表）。
         */
        default boolean matches(String content) {
            return !findOffsets(content).isEmpty();
        }
    }

    /**
     * 构造内容匹配器，优先级：正则 &gt; 关键词。
     * <p>
     * 关键词路径再细分（核心性能策略）：
     * <ul>
     *   <li><b>单个关键词</b>：直接走 {@link String#indexOf(String)}，匹配最快、零额外内存；</li>
     *   <li><b>多个关键词</b>：构建 Aho-Corasick 自动机，对文本单次扫描即可找出所有关键词的全部出现位置，
     *       避免逐关键词 {@code indexOf} 的 O(关键词数 × 文本长) 退化；</li>
     *   <li><b>不区分大小写</b>：单关键词降级为 {@code Pattern.quote + CASE_INSENSITIVE} 正则，
     *       多关键词降级为 {@code ignoreCase} 的 Trie。</li>
     * </ul>
     * {@link ContentMatcher} 提供两套入口：{@code findOffsets} 供整读路径使用（需要命中偏移以定位行号），
     * {@code matches} 只做存在性判断，供流式逐行路径使用（省去逐行构建偏移列表的开销）。
     */
    private static ContentMatcher buildMatcher(SearchOptions opts) {
        Pattern regex = opts.regex();
        if (regex != null) {
            return new ContentMatcher() {
                @Override
                public List<Integer> findOffsets(String content) {
                    return regexFindAll(content, regex);
                }

                @Override
                public boolean matches(String content) {
                    return regex.matcher(content).find();
                }
            };
        }
        Set<String> keywords = opts.keywords();
        if (keywords != null && !keywords.isEmpty()) {
            if (keywords.size() == 1) {
                String kw = keywords.iterator().next();
                if (opts.caseSensitive()) {
                    return new ContentMatcher() {
                        @Override
                        public List<Integer> findOffsets(String content) {
                            return indexOfAll(content, kw);
                        }

                        @Override
                        public boolean matches(String content) {
                            return content.indexOf(kw) >= 0;
                        }
                    };
                }
                Pattern p = Pattern.compile(Pattern.quote(kw), Pattern.CASE_INSENSITIVE);
                return new ContentMatcher() {
                    @Override
                    public List<Integer> findOffsets(String content) {
                        return regexFindAll(content, p);
                    }

                    @Override
                    public boolean matches(String content) {
                        return p.matcher(content).find();
                    }
                };
            }
            return new CompactAcMatcher(keywords, !opts.caseSensitive());
        }
        throw new IllegalArgumentException("SearchOptions 必须提供 keywords 或 regex 之一");
    }

    private static List<Integer> indexOfAll(String content, String keyword) {
        List<Integer> offsets = new ArrayList<>();
        int idx = content.indexOf(keyword);
        while (idx >= 0) {
            offsets.add(idx);
            idx = content.indexOf(keyword, idx + keyword.length());
        }
        return offsets;
    }

    private static List<Integer> regexFindAll(String content, Pattern pattern) {
        Matcher m = pattern.matcher(content);
        List<Integer> offsets = new ArrayList<>();
        while (m.find()) {
            offsets.add(m.start());
        }
        return offsets;
    }

    /**
     * 纯 JDK 轻量紧凑 Aho-Corasick 多模式串匹配器：
     * <ul>
     *   <li><b>构建阶段</b>：通过 Trie + BFS 队列构建失败指针（Fail Link）及继承匹配词长度列表；</li>
     *   <li><b>运行阶段</b>：扁平原生数组紧凑存储，根节点前 128 个 ASCII 字符 O(1) 直接映射加速，非根状态极短数组遍历；</li>
     *   <li><b>零包装对象</b>：{@code findOffsets} 直接收集原生 int 偏移量，{@code matches} 命中即刻短路、零堆对象分配；</li>
     *   <li><b>大小写折叠</b>：通过 {@code Character.toLowerCase} 实现与 {@code String.equalsIgnoreCase} 对齐。</li>
     * </ul>
     */
    private static final class CompactAcMatcher implements ContentMatcher {
        private final char[][] keys;
        private final int[][] nextStates;
        private final int[] fail;
        private final int[][] matchLengths;
        private final boolean[] isMatch;
        private final int[] rootAscii = new int[128];
        private final boolean ignoreCase;

        CompactAcMatcher(Set<String> keywords, boolean ignoreCase) {
            this.ignoreCase = ignoreCase;
            Arrays.fill(rootAscii, -1);

            class TempNode {
                final Map<Character, TempNode> children = new HashMap<>();
                final List<Integer> matchLens = new ArrayList<>();
                TempNode fail;
                int id;
            }

            TempNode root = new TempNode();
            for (String kw : keywords) {
                if (kw == null || kw.isEmpty()) {
                    continue;
                }
                TempNode cur = root;
                int len = kw.length();
                for (int i = 0; i < len; i++) {
                    char c = kw.charAt(i);
                    if (ignoreCase) {
                        c = Character.toLowerCase(c);
                    }
                    cur = cur.children.computeIfAbsent(c, k -> new TempNode());
                }
                if (!cur.matchLens.contains(len)) {
                    cur.matchLens.add(len);
                }
            }

            List<TempNode> allNodes = new ArrayList<>();
            Queue<TempNode> queue = new ArrayDeque<>();
            root.id = 0;
            allNodes.add(root);

            for (Map.Entry<Character, TempNode> entry : root.children.entrySet()) {
                TempNode child = entry.getValue();
                child.fail = root;
                child.id = allNodes.size();
                allNodes.add(child);
                queue.add(child);
            }

            while (!queue.isEmpty()) {
                TempNode u = queue.poll();
                for (Map.Entry<Character, TempNode> entry : u.children.entrySet()) {
                    char ch = entry.getKey();
                    TempNode v = entry.getValue();
                    v.id = allNodes.size();
                    allNodes.add(v);

                    TempNode f = u.fail;
                    while (f != null && !f.children.containsKey(ch)) {
                        f = f.fail;
                    }
                    v.fail = (f != null) ? f.children.get(ch) : root;
                    if (v.fail != null && !v.fail.matchLens.isEmpty()) {
                        for (int ml : v.fail.matchLens) {
                            if (!v.matchLens.contains(ml)) {
                                v.matchLens.add(ml);
                            }
                        }
                    }
                    queue.add(v);
                }
            }

            int numStates = allNodes.size();
            this.keys = new char[numStates][];
            this.nextStates = new int[numStates][];
            this.fail = new int[numStates];
            this.matchLengths = new int[numStates][];
            this.isMatch = new boolean[numStates];

            for (int i = 0; i < numStates; i++) {
                TempNode node = allNodes.get(i);
                this.fail[i] = (node.fail != null) ? node.fail.id : 0;
                if (!node.matchLens.isEmpty()) {
                    this.isMatch[i] = true;
                    int[] lens = new int[node.matchLens.size()];
                    for (int j = 0; j < lens.length; j++) {
                        lens[j] = node.matchLens.get(j);
                    }
                    this.matchLengths[i] = lens;
                }

                int childCount = node.children.size();
                if (childCount > 0) {
                    char[] kArr = new char[childCount];
                    int[] nArr = new int[childCount];
                    int idx = 0;
                    for (Map.Entry<Character, TempNode> e : node.children.entrySet()) {
                        char c = e.getKey();
                        int nextId = e.getValue().id;
                        kArr[idx] = c;
                        nArr[idx] = nextId;
                        if (i == 0 && c < 128) {
                            rootAscii[c] = nextId;
                        }
                        idx++;
                    }
                    this.keys[i] = kArr;
                    this.nextStates[i] = nArr;
                }
            }
        }

        private int transition(int state, char c) {
            if (state == 0 && c < 128) {
                return rootAscii[c];
            }
            char[] k = keys[state];
            if (k != null) {
                for (int i = 0; i < k.length; i++) {
                    if (k[i] == c) {
                        return nextStates[state][i];
                    }
                }
            }
            return -1;
        }

        @Override
        public List<Integer> findOffsets(String content) {
            List<Integer> offsets = new ArrayList<>();
            int state = 0;
            int len = content.length();
            for (int i = 0; i < len; i++) {
                char raw = content.charAt(i);
                char c = ignoreCase ? Character.toLowerCase(raw) : raw;

                while (state > 0 && transition(state, c) == -1) {
                    state = fail[state];
                }
                int nxt = transition(state, c);
                state = (nxt != -1) ? nxt : 0;

                if (isMatch[state]) {
                    int[] lens = matchLengths[state];
                    for (int matchLen : lens) {
                        offsets.add(i - matchLen + 1);
                    }
                }
            }
            return offsets;
        }

        @Override
        public boolean matches(String content) {
            int state = 0;
            int len = content.length();
            for (int i = 0; i < len; i++) {
                char raw = content.charAt(i);
                char c = ignoreCase ? Character.toLowerCase(raw) : raw;

                while (state > 0 && transition(state, c) == -1) {
                    state = fail[state];
                }
                int nxt = transition(state, c);
                state = (nxt != -1) ? nxt : 0;

                if (isMatch[state]) {
                    return true;
                }
            }
            return false;
        }
    }

    private static FileMatch scanFile(Path file, Path root, SearchOptions opts, ContentMatcher matcher) {
        try {
            long size = Files.size(file);
            // 大文件走流式行匹配，避免整文件读入堆（detectCharset 路径本身要整读，不流式）
            if (!opts.detectCharset() && opts.inlineReadLimit() > 0 && size > opts.inlineReadLimit()) {
                return scanFileStreaming(file, root, opts, matcher);
            }
            byte[] bytes = Files.readAllBytes(file);
            if (opts.skipBinary() && isBinary(bytes)) {
                return null;
            }
            String content = decode(bytes, file, opts.detectCharset());
            List<Integer> offsets = matcher.findOffsets(content);
            if (offsets.isEmpty()) {
                return null;
            }
            List<LineMatch> lines = toLineMatches(content, offsets, opts.contextLines());
            String rel = formatRelativePath(root, file);
            return new FileMatch(file, rel, bytes.length, lines);
        } catch (IOException e) {
            log.error("跳过无法读取的文件: {}", file, e);
            return null;
        }
    }

    /**
     * 大文件流式行匹配：逐行读取、逐行匹配，堆占用 O(最长行)，避免大文件整读进堆。
     * <p>
     * 分两趟流式读取（每趟堆占用仍为 O(最长行)）：
     * <ul>
     *   <li>第一趟：逐行判断是否存在命中，仅收集命中行号（1-based）；</li>
     *   <li>第二趟：只抽取「命中行 ± 上下文」所需行号的文本。</li>
     * </ul>
     * 零上下文（{@code contextLines == 0}，默认）时降级为<b>单趟</b>：第一趟直接产出命中行文本，
     * 省去第二趟重读，大文件 IO 减半。
     * <p>
     * 行语义与 rg 一致（按行匹配）；与整读路径的唯一语义差异：跨行的多行正则（如包含 {@code \n}）
     * 无法在流式模式下命中。每趟均按 BOM 探测到的编码（UTF-8 / UTF-16LE / UTF-16BE）解码，
     * 并会剥掉首行行首的 BOM 字符（U+FEFF）。
     * <p>
     * 前置条件：{@code detectCharset=false}（编码检测路径必须整读，走 {@code scanFile}）。
     */
    private static FileMatch scanFileStreaming(Path file, Path root, SearchOptions opts, ContentMatcher matcher) {
        try {
            if (opts.skipBinary() && isBinaryFile(file)) {
                return null;
            }
            boolean singlePass = opts.contextLines() == 0;
            List<LineMatch> lines = new ArrayList<>();
            IntArrayList matchedLines = singlePass ? null : new IntArrayList(32);
            // 单趟：零上下文时第一趟直接产出命中行，省去第二趟重读（大文件 IO 减半）
            try (BufferedReader reader = openReader(file)) {
                String line;
                int no = 0;
                while ((line = reader.readLine()) != null) {
                    no++;
                    // 首行若以 BOM 字符（U+FEFF）开头则先剥掉再匹配/抽取（Reader 不会自动去除 BOM）
                    if (no == 1 && !line.isEmpty() && line.charAt(0) == '﻿') {
                        line = line.substring(1);
                    }
                    // skipBinary 开启时：行内出现 NUL 字符即判为二进制并放弃该文件
                    //（逐行检查覆盖全文，不限于文件头 8KB）
                    if (opts.skipBinary() && line.indexOf('\u0000') >= 0) {
                        return null;
                    }
                    if (matcher.matches(line)) {
                        if (singlePass) {
                            lines.add(new LineMatch((long) no, line));
                        } else {
                            matchedLines.add(no);
                        }
                        // 预算提前熔断：命中行数达到 maxLines 时立即停止扫描
                        int hitCount = singlePass ? lines.size() : matchedLines.size();
                        if (opts.maxLines() > 0 && hitCount >= opts.maxLines()) {
                            break;
                        }
                    }
                }
            }
            if (singlePass) {
                if (lines.isEmpty()) {
                    return null;
                }
            } else {
                if (matchedLines.isEmpty()) {
                    return null;
                }
                // 扩展上下文行：命中行前后各 contextLines 行也纳入结果（越界行号由下方范围判断剔除）
                TreeSet<Integer> wanted = new TreeSet<>();
                int context = opts.contextLines();
                int matchedCount = matchedLines.size();
                for (int i = 0; i < matchedCount; i++) {
                    int ln = matchedLines.get(i);
                    for (int k = ln - context; k <= ln + context; k++) {
                        if (k >= 1) {
                            wanted.add(k);
                        }
                    }
                }
                // 第二趟：流式抽取所需行
                Integer[] wantedArr = wanted.toArray(new Integer[0]);
                int next = 0;
                try (BufferedReader reader = openReader(file)) {
                    String line;
                    int no = 0;
                    while (next < wantedArr.length && (line = reader.readLine()) != null) {
                        no++;
                        // 首行若以 BOM 字符（U+FEFF）开头则先剥掉再匹配/抽取（Reader 不会自动去除 BOM）
                        if (no == 1 && !line.isEmpty() && line.charAt(0) == '﻿') {
                            line = line.substring(1);
                        }
                        if (no == wantedArr[next]) {
                            lines.add(new LineMatch((long) no, line));
                            next++;
                        }
                    }
                }
            }
            String rel = formatRelativePath(root, file);
            return new FileMatch(file, rel, Files.size(file), lines);
        } catch (IOException e) {
            log.error("跳过无法读取的文件: {}", file, e);
            return null;
        }
    }

    private static List<LineMatch> toLineMatches(String content, List<Integer> offsets, int contextLines) {
        if (offsets.isEmpty()) {
            return Collections.emptyList();
        }
        Collections.sort(offsets); // 后续算法依赖偏移升序
        // 第一趟：把每个命中偏移归入其所在行号（0-based），去重。
        // 算法：维护「当前行」的起点 lineStart 与行号 lineNo，沿行边界线性推进——
        //   - 偏移落在当前行区间 [lineStart, lineEnd) 内：该行命中，同行内的后续偏移一并跳过；
        //   - 否则当前行不含命中，推进到下一行（lineStart 越过换行符、lineNo+1）后重复判断。
        // 整体只线性扫描一遍行边界，复杂度 O(行数 + 命中数)，不随偏移数嵌套增长。
        TreeSet<Integer> matchedLines = new TreeSet<>();
        int p = 0;
        int lineStart = 0;
        int lineNo = 0;
        int len = content.length();
        while (p < offsets.size()) {
            int off = offsets.get(p);
            // 当前行的行尾：换行符位置（无换行则为文末）
            int nl = content.indexOf('\n', lineStart);
            int lineEnd = nl < 0 ? len : nl;
            if (off < lineEnd) {
                // 命中落在当前行内 → 记该行命中，并跳过本行内剩余偏移（重复命中只记一行）
                matchedLines.add(lineNo);
                while (p < offsets.size() && offsets.get(p) < lineEnd) {
                    p++;
                }
            } else {
                // 当前行不含命中（偏移在行尾之后）→ 推进到下一行
                if (nl < 0) {
                    break;
                }
                lineStart = nl + 1;
                lineNo++;
            }
        }
        if (matchedLines.isEmpty()) {
            return Collections.emptyList();
        }
        // 扩展上下文行
        TreeSet<Integer> resultLines = new TreeSet<>();
        for (int l : matchedLines) {
            for (int k = l - contextLines; k <= l + contextLines; k++) {
                if (k >= 0) {
                    resultLines.add(k);
                }
            }
        }
        // 第二趟：按需抽取结果行的文本。与第一趟同构：沿行边界线性推进，每行只比较一次
        // 即知是否落在 wanted 中，O(行数) 完成。
        List<LineMatch> out = new ArrayList<>(resultLines.size());
        Integer[] wanted = resultLines.toArray(new Integer[0]);
        int emitted = 0; // wanted 中下一个待输出行的下标
        int start = 0;   // 当前行起点（0-based 字符偏移）
        int no = 0;      // 当前行号（0-based）
        while (emitted < wanted.length) {
            int nl = content.indexOf('\n', start);
            boolean hasNl = nl >= 0;
            int end = hasNl ? nl : len; // 行尾：换行符位置或文末
            if (!hasNl && start >= len && len > 0 && content.charAt(len - 1) == '\n') {
                // 文本以换行符结尾时，start 越过文末会多出一个空"行"（如 "a\n" 的第二个空行）；
                // 该虚拟行不被 rg / readLine 视为一行，直接终止，避免误输出空行。
                break;
            }
            if (no == wanted[emitted]) {
                // 本行是被需要的行：去掉行尾 \n 与 \r 后输出，行号转为 1-based
                int e = end;
                if (e > start && content.charAt(e - 1) == '\n') {
                    e--;
                }
                if (e > start && content.charAt(e - 1) == '\r') {
                    e--;
                }
                out.add(new LineMatch((long) no + 1, content.substring(start, e)));
                emitted++;
            }
            if (!hasNl) {
                break;
            }
            start = nl + 1;
            no++;
        }
        return out;
    }

    private static List<Path> collectCandidates(Path root, SearchOptions opts) throws IOException {
        List<GlobFilter> includes = compileGlobs(opts.includeGlobs());
        List<GlobFilter> excludes = compileGlobs(opts.excludeGlobs());
        Set<String> exts = lowerExtensions(opts.extensions());
        int depth = opts.maxDepth() > 0 ? opts.maxDepth() : Integer.MAX_VALUE;
        GitIgnoreMatcher ignore = opts.honorGitignore() ? GitIgnoreMatcher.load(root) : null;
        CandidateVisitor visitor = new CandidateVisitor(root, ignore, includes, excludes, exts, opts.maxFileSize());
        Files.walkFileTree(root, Collections.<FileVisitOption>emptySet(), depth, visitor);
        return visitor.out();
    }

    /**
     * 遍历候选文件的有状态 visitor：维护嵌套 {@code .gitignore} 的 push/pop 栈，
     * 使各目录的 {@code .gitignore} 只作用于其子树。
     */
    private static final class CandidateVisitor extends SimpleFileVisitor<Path> {

        private final Path root;
        private final List<GlobFilter> includes;
        private final List<GlobFilter> excludes;
        private final Set<String> exts;
        private final long maxFileSize;
        private final List<Path> out = new ArrayList<>();
        private final ArrayDeque<GitIgnoreMatcher> ignoreStack = new ArrayDeque<>();
        private GitIgnoreMatcher ignore;

        CandidateVisitor(Path root, GitIgnoreMatcher ignore, List<GlobFilter> includes,
                         List<GlobFilter> excludes, Set<String> exts, long maxFileSize) {
            this.root = root;
            this.ignore = ignore;
            this.includes = includes;
            this.excludes = excludes;
            this.exts = exts;
            this.maxFileSize = maxFileSize;
        }

        List<Path> out() {
            return out;
        }

        @Override
        public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
            if (!dir.equals(root)) {
                // 目录自身被 gitignore 忽略或命中排除 glob：整棵子树不再进入
                if (ignore != null && ignore.ignores(root.relativize(dir), true)) {
                    return FileVisitResult.SKIP_SUBTREE;
                }
                if (matchesAny(excludes, dir, root)) {
                    return FileVisitResult.SKIP_SUBTREE;
                }
                if (ignore != null) {
                    // 下潜前把当前 gitignore 上下文入栈，再追加本目录的 .gitignore，
                    // 使嵌套规则只作用于本子树；离开目录时由 postVisitDirectory 弹栈还原
                    ignoreStack.push(ignore);
                    ignore = ignore.extend(dir);
                }
            }
            return FileVisitResult.CONTINUE;
        }

        @Override
        public FileVisitResult postVisitDirectory(Path dir, IOException exc) {
            // 离开目录：恢复下潜前的 gitignore 上下文（与 preVisitDirectory 的入栈成对）
            if (!dir.equals(root) && ignore != null) {
                ignore = ignoreStack.pop();
            }
            return FileVisitResult.CONTINUE;
        }

        @Override
        public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
            // 依次套用 排除 glob / 包含 glob / 大小上限 / 扩展名 / gitignore，全部通过才收录
            if (matchesAny(excludes, file, root)) {
                return FileVisitResult.CONTINUE;
            }
            if (!includes.isEmpty() && !matchesAny(includes, file, root)) {
                return FileVisitResult.CONTINUE;
            }
            if (maxFileSize > 0 && attrs.size() > maxFileSize) {
                return FileVisitResult.CONTINUE;
            }
            if (!exts.isEmpty() && !exts.contains(extensionOf(file))) {
                return FileVisitResult.CONTINUE;
            }
            if (ignore != null && ignore.ignores(root.relativize(file), false)) {
                return FileVisitResult.CONTINUE;
            }
            out.add(file);
            return FileVisitResult.CONTINUE;
        }

        @Override
        public FileVisitResult visitFileFailed(Path file, IOException exc) {
            // 最后一个参数传异常对象，SLF4J 会输出完整堆栈，便于生产排查
            log.warn("访问文件失败: {}", file, exc);
            return FileVisitResult.CONTINUE;
        }
    }

    private static String decode(byte[] bytes, Path file, boolean detectCharset) throws IOException {
        if (detectCharset) {
            String s = Files.readString(file);
            return s != null ? s : new String(bytes, StandardCharsets.UTF_8);
        }
        // 按文件头 BOM 选择编码（UTF-8 / UTF-16LE / UTF-16BE），无 BOM 一律按 UTF-8
        String s = new String(bytes, sniffCharset(bytes));
        // 剥离解码后残留的 BOM 字符（U+FEFF）——UTF-8 的 EF BB BF 与 UTF-16 的 BOM 都解码成它
        if (!s.isEmpty() && s.charAt(0) == 0xFEFF) {
            s = s.substring(1);
        }
        return s;
    }

    private static boolean isBinary(byte[] bytes) {
        // 以 UTF-8 / UTF-16 BOM 开头的文件带编码标记，视为文本，不做 NUL 判定
        if (hasTextBom(bytes)) {
            return false;
        }
        // 整文件扫描 NUL：整读路径下字节已全部在内存，直接全量判定（不限于文件头）
        for (byte b : bytes) {
            if (b == 0) {
                return true;
            }
        }
        return false;
    }

    /**
     * 文件头是否为 UTF-8（EF BB BF）或 UTF-16（FF FE / FE FF）BOM。
     */
    private static boolean hasTextBom(byte[] bytes) {
        if (bytes.length >= 3
            && (bytes[0] & 0xFF) == 0xEF && (bytes[1] & 0xFF) == 0xBB && (bytes[2] & 0xFF) == 0xBF) {
            return true;
        }
        if (bytes.length >= 2) {
            if ((bytes[0] & 0xFF) == 0xFF && (bytes[1] & 0xFF) == 0xFE) {
                return true;
            }
            if ((bytes[0] & 0xFF) == 0xFE && (bytes[1] & 0xFF) == 0xFF) {
                return true;
            }
        }
        return false;
    }

    /**
     * 依据文件头 BOM 判定编码：UTF-8 / UTF-16LE / UTF-16BE；无 BOM 回退 UTF-8。
     */
    private static Charset sniffCharset(byte[] head) {
        if (hasTextBom(head)) {
            if (head.length >= 3 && (head[0] & 0xFF) == 0xEF) {
                return StandardCharsets.UTF_8;
            }
            return (head[0] & 0xFF) == 0xFF ? StandardCharsets.UTF_16LE : StandardCharsets.UTF_16BE;
        }
        return StandardCharsets.UTF_8;
    }

    /**
     * 打开按 BOM 探测到编码的逐行 reader（供大文件流式路径使用，避免 UTF-16 文件被当二进制跳过）。
     */
    private static BufferedReader openReader(Path file) throws IOException {
        Charset cs;
        try (InputStream in = Files.newInputStream(file)) {
            cs = sniffCharset(in.readNBytes(4)); // 4 字节足以覆盖 UTF-8（3 字节）与 UTF-16（2 字节）BOM
        }
        return Files.newBufferedReader(file, cs);
    }

    private static boolean isBinaryFile(Path file) {
        try (InputStream in = Files.newInputStream(file)) {
            // 路径级预检只读文件头，保持"不整读"的取舍；BOM 开头的文件视为文本
            byte[] head = in.readNBytes(BINARY_PROBE_BYTES);
            return isBinary(head);
        } catch (IOException e) {
            // 读失败不再静默当二进制：记日志后视为文本，交由下游读取路径统一报错/跳过
            log.error("探测二进制失败，视为文本交由后续处理: {}", file, e);
            return false;
        }
    }

    private record GlobFilter(PathMatcher matcher, boolean nameOnly) {
    }

    private static List<GlobFilter> compileGlobs(Set<String> globs) {
        if (globs == null || globs.isEmpty()) {
            return Collections.emptyList();
        }
        FileSystem fs = FileSystems.getDefault();
        List<GlobFilter> list = new ArrayList<>(globs.size() * 2);
        for (String g : globs) {
            list.add(new GlobFilter(fs.getPathMatcher("glob:" + g), isNameOnlyGlob(g)));
            // Java 的 glob 中 '**/' 前缀不匹配根级元素（例如 **/target/** 不匹配根目录下的 target/built.txt），
            // 这里补一个去掉 '**/' 的变体，使其与 rg 语义一致：'**/target/**' 同时匹配根级与任意层级。
            if (g.startsWith("**/")) {
                String alt = g.substring(3);
                list.add(new GlobFilter(fs.getPathMatcher("glob:" + alt), isNameOnlyGlob(alt)));
            }
        }
        return list;
    }

    private static boolean isNameOnlyGlob(String glob) {
        return !glob.contains("/") && !glob.contains("\\");
    }

    private static boolean matchesAny(List<GlobFilter> filters, Path p, Path root) {
        if (filters.isEmpty()) {
            return false;
        }
        Path rel = root.equals(p) ? p.getFileName() : root.relativize(p);
        Path name = (rel != null) ? rel.getFileName() : null;
        for (GlobFilter f : filters) {
            if (f.nameOnly()) {
                if (name != null && f.matcher().matches(name)) {
                    return true;
                }
            } else if (rel != null && f.matcher().matches(rel)) {
                return true;
            }
        }
        return false;
    }

    private static Set<String> lowerExtensions(Set<String> extensions) {
        if (extensions == null || extensions.isEmpty()) {
            return Collections.emptySet();
        }
        Set<String> s = new HashSet<>(extensions.size());
        for (String e : extensions) {
            s.add(e.toLowerCase(Locale.ROOT));
        }
        return s;
    }

    private static String extensionOf(Path file) {
        String name = file.getFileName().toString();
        int dot = name.lastIndexOf('.');
        return dot < 0 ? "" : name.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    private static List<TermQuery> validateTermQueries(List<TermQuery> queries) {
        if (queries == null || queries.isEmpty()) {
            throw new IllegalArgumentException("queries 不能为空");
        }
        List<TermQuery> out = new ArrayList<>(queries.size());
        for (TermQuery q : queries) {
            if (q == null) {
                throw new IllegalArgumentException("queries 不能包含 null 元素");
            }
            out.add(q);
        }
        return out;
    }

    private static List<TermFileMatch> countByRegex(Path root, SearchOptions opts, Pattern regex) throws IOException {
        List<Path> candidates = collectCandidates(root, opts);
        List<TermFileMatch> matches;
        if (!opts.parallel()) {
            matches = new ArrayList<>(candidates.size());
            for (Path p : candidates) {
                if (Thread.currentThread().isInterrupted()) {
                    throw new IllegalStateException("文件检索被中断");
                }
                TermFileMatch m = scanFileRegexCount(p, root, opts, regex);
                if (m != null) {
                    matches.add(m);
                }
            }
        } else {
            matches = parallelProcess(candidates, p -> scanFileRegexCount(p, root, opts, regex));
        }
        return sortTermMatchesByCandidateOrder(matches, candidates);
    }

    private static int resolvePerFileLineCap(MatchMode mode, int maxLinesPerFile, long globalBudget) {
        if (mode != MatchMode.CONTENT) {
            return 0;
        }
        int perFile = (maxLinesPerFile <= 0) ? Integer.MAX_VALUE : maxLinesPerFile;
        if (globalBudget > 0 && globalBudget < perFile) {
            return (int) globalBudget;
        }
        return perFile;
    }

    private static List<TermFileMatch> scanCandidatesSequential(
            List<Path> candidates,
            Path root,
            SearchOptions opts,
            TermAcMatcher matcher,
            MatchMode mode,
            int perFileCap) {
        List<TermFileMatch> matches = new ArrayList<>(candidates.size());
        long remainingGlobal = (mode == MatchMode.CONTENT && opts.maxLines() > 0) ? opts.maxLines() : Long.MAX_VALUE;
        for (Path p : candidates) {
            if (Thread.currentThread().isInterrupted()) {
                throw new IllegalStateException("文件检索被中断");
            }
            int fileCap = (remainingGlobal < perFileCap) ? (int) Math.max(0L, remainingGlobal) : perFileCap;
            TermFileMatch m = scanFileTerms(p, root, opts, matcher, mode, fileCap);
            if (m != null) {
                matches.add(m);
                if (mode == MatchMode.CONTENT && opts.maxLines() > 0) {
                    remainingGlobal = Math.max(0L, remainingGlobal - m.lines().size());
                }
            }
        }
        return matches;
    }

    private static TermFileMatch scanFileRegexCount(Path file, Path root, SearchOptions opts, Pattern regex) {
        try {
            long size = Files.size(file);
            if (!opts.detectCharset() && opts.inlineReadLimit() > 0 && size > opts.inlineReadLimit()) {
                return countRegexStreaming(file, root, opts, regex, size);
            }
            byte[] bytes = Files.readAllBytes(file);
            if (opts.skipBinary() && isBinary(bytes)) {
                return null;
            }
            String content = decode(bytes, file, opts.detectCharset());
            return countRegexWholeFile(file, root, bytes.length, content, regex);
        } catch (IOException e) {
            log.error("[FileSearch-RegexCount] 跳过无法读取的文件: {}", file, e);
            return null;
        }
    }

    private static TermFileMatch countRegexWholeFile(Path file, Path root, long size, String content, Pattern regex) {
        long lineCount = 0;
        long matchCount = 0;
        Matcher m = regex.matcher(content).useAnchoringBounds(true).useTransparentBounds(false);
        int start = 0;
        int len = content.length();
        while (start < len) {
            int lineEnd = findLineEnd(content, start, len);
            m.region(start, lineEnd);
            long lineHits = 0;
            while (m.find()) {
                lineHits++;
            }
            if (lineHits > 0) {
                lineCount++;
                matchCount += lineHits;
            }
            start = advancePastLineBreak(content, lineEnd, len);
        }
        if (lineCount == 0) {
            return null;
        }
        List<TermCount> counts = List.of(new TermCount(regex.pattern(), lineCount, matchCount));
        return new TermFileMatch(file, formatRelativePath(root, file), size, lineCount, counts, Collections.emptyList());
    }

    private static TermFileMatch countRegexStreaming(Path file, Path root, SearchOptions opts, Pattern regex, long size) throws IOException {
        if (opts.skipBinary() && isBinaryFile(file)) {
            return null;
        }
        long lineCount = 0;
        long matchCount = 0;
        try (BufferedReader reader = openReader(file)) {
            String line;
            int no = 0;
            while ((line = reader.readLine()) != null) {
                no++;
                line = stripLeadingBom(line, no);
                if (opts.skipBinary() && line.indexOf('\u0000') >= 0) {
                    return null;
                }
                Matcher m = regex.matcher(line);
                long lineHits = 0;
                while (m.find()) {
                    lineHits++;
                }
                if (lineHits > 0) {
                    lineCount++;
                    matchCount += lineHits;
                }
            }
        }
        if (lineCount == 0) {
            return null;
        }
        List<TermCount> counts = List.of(new TermCount(regex.pattern(), lineCount, matchCount));
        return new TermFileMatch(file, formatRelativePath(root, file), size, lineCount, counts, Collections.emptyList());
    }

    private static TermFileMatch scanFileTerms(
            Path file,
            Path root,
            SearchOptions opts,
            TermAcMatcher matcher,
            MatchMode mode,
            int maxLinesPerFile) {
        try {
            long size = Files.size(file);
            if (!opts.detectCharset() && opts.inlineReadLimit() > 0 && size > opts.inlineReadLimit()) {
                return scanTermsStreaming(file, root, opts, matcher, mode, maxLinesPerFile, size);
            }
            return scanTermsWholeFile(file, root, opts, matcher, mode, maxLinesPerFile);
        } catch (IOException e) {
            log.error("[FileSearch-Terms] 跳过无法读取的文件: {}", file, e);
            return null;
        }
    }

    private static TermFileMatch scanTermsWholeFile(
            Path file,
            Path root,
            SearchOptions opts,
            TermAcMatcher matcher,
            MatchMode mode,
            int maxLinesPerFile) throws IOException {
        byte[] bytes = Files.readAllBytes(file);
        if (opts.skipBinary() && isBinary(bytes)) {
            return null;
        }
        String content = decode(bytes, file, opts.detectCharset());
        TermScanAccumulator acc = new TermScanAccumulator(matcher, mode, maxLinesPerFile);
        int start = 0;
        int len = content.length();
        long lineNo = 0;
        while (start < len) {
            int lineEnd = findLineEnd(content, start, len);
            lineNo++;
            matcher.scanSlice(content, start, lineEnd, acc);
            acc.finishLine(lineNo, content, start, lineEnd);
            if (acc.canShortCircuitFilesOnly()) {
                break;
            }
            start = advancePastLineBreak(content, lineEnd, len);
        }
        return buildTermFileMatch(file, root, bytes.length, matcher, acc, mode);
    }

    private static int findLineEnd(String content, int start, int len) {
        for (int i = start; i < len; i++) {
            char c = content.charAt(i);
            if (c == '\n' || c == '\r') {
                return i;
            }
        }
        return len;
    }

    private static int advancePastLineBreak(String content, int lineEnd, int len) {
        if (lineEnd >= len) {
            return len;
        }
        if (content.charAt(lineEnd) == '\r' && lineEnd + 1 < len && content.charAt(lineEnd + 1) == '\n') {
            return lineEnd + 2;
        }
        return lineEnd + 1;
    }

    private static TermFileMatch scanTermsStreaming(
            Path file,
            Path root,
            SearchOptions opts,
            TermAcMatcher matcher,
            MatchMode mode,
            int maxLinesPerFile,
            long size) throws IOException {
        if (opts.skipBinary() && isBinaryFile(file)) {
            return null;
        }
        TermScanAccumulator acc = new TermScanAccumulator(matcher, mode, maxLinesPerFile);
        try (BufferedReader reader = openReader(file)) {
            String line;
            int no = 0;
            while ((line = reader.readLine()) != null) {
                no++;
                line = stripLeadingBom(line, no);
                if (opts.skipBinary() && line.indexOf('\u0000') >= 0) {
                    return null;
                }
                matcher.scanSlice(line, 0, line.length(), acc);
                acc.finishLine(no, line, 0, line.length());
                if (acc.canShortCircuitFilesOnly()) {
                    break;
                }
            }
        }
        return buildTermFileMatch(file, root, size, matcher, acc, mode);
    }

    private static String stripLeadingBom(String line, int lineNo) {
        if (lineNo == 1 && !line.isEmpty() && line.charAt(0) == '\uFEFF') {
            return line.substring(1);
        }
        return line;
    }

    private static TermFileMatch buildTermFileMatch(
            Path file,
            Path root,
            long size,
            TermAcMatcher matcher,
            TermScanAccumulator acc,
            MatchMode mode) {
        if (acc.totalMatchedLines == 0 || !acc.allRequiredMatched()) {
            return null;
        }
        String rel = formatRelativePath(root, file);
        if (mode == MatchMode.FILES_ONLY) {
            return new TermFileMatch(file, rel, size, acc.totalMatchedLines, Collections.emptyList(), Collections.emptyList());
        }
        List<TermCount> counts = acc.buildTermCounts(matcher.groupLabels);
        List<TermLineMatch> lines = (mode == MatchMode.CONTENT) ? acc.buildLines() : Collections.emptyList();
        return new TermFileMatch(file, rel, size, acc.totalMatchedLines, counts, lines);
    }

    private static String formatRelativePath(Path root, Path file) {
        if (root.equals(file)) {
            return file.getFileName().toString();
        }
        return root.relativize(file).toString().replace('\\', '/');
    }

    private static List<TermFileMatch> sortTermMatchesByCandidateOrder(List<TermFileMatch> matches, List<Path> candidates) {
        if (matches.size() <= 1) {
            return matches;
        }
        Map<Path, Integer> order = new HashMap<>(candidates.size() * 2);
        for (int i = 0; i < candidates.size(); i++) {
            order.put(candidates.get(i), i);
        }
        List<TermFileMatch> sorted = new ArrayList<>(matches);
        sorted.sort(Comparator.comparingInt(m -> order.getOrDefault(m.file(), Integer.MAX_VALUE)));
        return sorted;
    }

    private static List<TermFileMatch> hydrateParallelContentLines(
            List<TermFileMatch> sorted,
            Path root,
            SearchOptions opts,
            TermAcMatcher matcher,
            int maxLinesPerFile) {
        if (sorted.isEmpty()) {
            return sorted;
        }
        List<TermFileMatch> out = new ArrayList<>(sorted.size());
        long remaining = opts.maxLines();
        int perFile = (maxLinesPerFile <= 0) ? Integer.MAX_VALUE : maxLinesPerFile;
        for (TermFileMatch m : sorted) {
            if (remaining <= 0) {
                out.add(m);
                continue;
            }
            if (Thread.currentThread().isInterrupted()) {
                throw new IllegalStateException("文件检索被中断");
            }
            int fileCap = (int) Math.min(perFile, remaining);
            TermFileMatch hydrated = scanFileTerms(m.file(), root, opts, matcher, MatchMode.CONTENT, fileCap);
            List<TermLineMatch> lines = (hydrated != null) ? hydrated.lines() : Collections.emptyList();
            if (lines.size() > fileCap) {
                lines = Collections.unmodifiableList(new ArrayList<>(lines.subList(0, fileCap)));
            }
            remaining = Math.max(0L, remaining - lines.size());
            out.add(new TermFileMatch(m.file(), m.relativePath(), m.size(), m.totalMatchedLines(), m.termCounts(), lines));
        }
        return out;
    }

    private record PatternEntry(
            String rawPattern,
            int groupIndex,
            boolean caseSensitive,
            WordBoundary boundary) {
    }

    /**
     * 支持逻辑词组归属、按词大小写与词边界复核的多模式 Aho-Corasick 自动机。
     */
    private static final class TermAcMatcher {
        private final PatternEntry[] entries;
        private final List<String> groupLabels;
        private final int[] requiredGroups;
        private final boolean foldCase;
        private final char[][] keys;
        private final int[][] nextStates;
        private final int[] fail;
        private final int[][] matchPatternIds;
        private final boolean[] isMatch;
        private final int[] rootAscii = new int[ASCII_TABLE_SIZE];

        private static final class TempTermNode {
            final Map<Character, TempTermNode> children = new HashMap<>();
            final List<Integer> patternIds = new ArrayList<>();
            TempTermNode fail;
            int id;
        }

        private TermAcMatcher(
                PatternEntry[] entries,
                List<String> groupLabels,
                int[] requiredGroups,
                boolean foldCase,
                List<TempTermNode> allNodes) {
            this.entries = entries;
            this.groupLabels = groupLabels;
            this.requiredGroups = requiredGroups;
            this.foldCase = foldCase;
            Arrays.fill(rootAscii, -1);
            int numStates = allNodes.size();
            this.keys = new char[numStates][];
            this.nextStates = new int[numStates][];
            this.fail = new int[numStates];
            this.matchPatternIds = new int[numStates][];
            this.isMatch = new boolean[numStates];
            flattenStates(allNodes);
        }

        static TermAcMatcher compile(List<TermQuery> queries) {
            List<PatternEntry> entryList = new ArrayList<>(queries.size() * 2);
            List<String> labels = new ArrayList<>(queries.size());
            IntArrayList requiredList = new IntArrayList(queries.size());
            boolean foldCase = false;
            for (int g = 0; g < queries.size(); g++) {
                TermQuery q = queries.get(g);
                labels.add(q.label());
                if (q.required()) {
                    requiredList.add(g);
                }
                if (!q.caseSensitive()) {
                    foldCase = true;
                }
                Set<String> seenInGroup = q.caseSensitive() ? null : new HashSet<>(q.patterns().size() * 2);
                for (String p : q.patterns()) {
                    if (seenInGroup != null && !seenInGroup.add(foldLower(p))) {
                        continue;
                    }
                    entryList.add(new PatternEntry(p, g, q.caseSensitive(), q.boundary()));
                }
            }
            PatternEntry[] entries = entryList.toArray(new PatternEntry[0]);
            TempTermNode root = buildTrie(entries, foldCase);
            List<TempTermNode> allNodes = buildFailLinks(root);
            return new TermAcMatcher(entries, Collections.unmodifiableList(labels), toIntArray(requiredList), foldCase, allNodes);
        }

        private static String foldLower(String s) {
            StringBuilder sb = new StringBuilder(s.length());
            for (int i = 0; i < s.length(); i++) {
                sb.append(Character.toLowerCase(s.charAt(i)));
            }
            return sb.toString();
        }

        private static int[] toIntArray(IntArrayList list) {
            int[] arr = new int[list.size()];
            for (int i = 0; i < arr.length; i++) {
                arr[i] = list.get(i);
            }
            return arr;
        }

        private static TempTermNode buildTrie(PatternEntry[] entries, boolean foldCase) {
            TempTermNode root = new TempTermNode();
            for (int pid = 0; pid < entries.length; pid++) {
                String kw = entries[pid].rawPattern();
                TempTermNode cur = root;
                for (int i = 0; i < kw.length(); i++) {
                    char c = foldCase ? Character.toLowerCase(kw.charAt(i)) : kw.charAt(i);
                    cur = cur.children.computeIfAbsent(c, k -> new TempTermNode());
                }
                cur.patternIds.add(pid);
            }
            return root;
        }

        private static List<TempTermNode> buildFailLinks(TempTermNode root) {
            List<TempTermNode> allNodes = new ArrayList<>();
            Queue<TempTermNode> queue = new ArrayDeque<>();
            root.id = 0;
            allNodes.add(root);
            for (TempTermNode child : root.children.values()) {
                child.fail = root;
                child.id = allNodes.size();
                allNodes.add(child);
                queue.add(child);
            }
            while (!queue.isEmpty()) {
                TempTermNode u = queue.poll();
                for (Map.Entry<Character, TempTermNode> entry : u.children.entrySet()) {
                    char ch = entry.getKey();
                    TempTermNode v = entry.getValue();
                    v.id = allNodes.size();
                    allNodes.add(v);
                    linkFailNode(u, v, ch, root);
                    queue.add(v);
                }
            }
            return allNodes;
        }

        private static void linkFailNode(TempTermNode u, TempTermNode v, char ch, TempTermNode root) {
            TempTermNode f = u.fail;
            while (f != null && !f.children.containsKey(ch)) {
                f = f.fail;
            }
            v.fail = (f != null) ? f.children.get(ch) : root;
            if (v.fail != null && !v.fail.patternIds.isEmpty()) {
                for (int pid : v.fail.patternIds) {
                    if (!v.patternIds.contains(pid)) {
                        v.patternIds.add(pid);
                    }
                }
            }
        }

        private void flattenStates(List<TempTermNode> allNodes) {
            for (int i = 0; i < allNodes.size(); i++) {
                TempTermNode node = allNodes.get(i);
                this.fail[i] = (node.fail != null) ? node.fail.id : 0;
                if (!node.patternIds.isEmpty()) {
                    this.isMatch[i] = true;
                    int[] ids = new int[node.patternIds.size()];
                    for (int j = 0; j < ids.length; j++) {
                        ids[j] = node.patternIds.get(j);
                    }
                    this.matchPatternIds[i] = ids;
                }
                flattenTransitions(i, node);
            }
        }

        private void flattenTransitions(int stateId, TempTermNode node) {
            int childCount = node.children.size();
            if (childCount == 0) {
                return;
            }
            char[] kArr = new char[childCount];
            int[] nArr = new int[childCount];
            int idx = 0;
            for (Map.Entry<Character, TempTermNode> e : node.children.entrySet()) {
                char c = e.getKey();
                int nextId = e.getValue().id;
                kArr[idx] = c;
                nArr[idx] = nextId;
                if (stateId == 0 && c < ASCII_TABLE_SIZE) {
                    rootAscii[c] = nextId;
                }
                idx++;
            }
            this.keys[stateId] = kArr;
            this.nextStates[stateId] = nArr;
        }

        private int transition(int state, char c) {
            if (state == 0 && c < ASCII_TABLE_SIZE) {
                return rootAscii[c];
            }
            char[] k = keys[state];
            if (k != null) {
                for (int i = 0; i < k.length; i++) {
                    if (k[i] == c) {
                        return nextStates[state][i];
                    }
                }
            }
            return -1;
        }

        void scanSlice(CharSequence seq, int start, int end, TermScanAccumulator acc) {
            acc.resetLine();
            int state = 0;
            for (int i = start; i < end; i++) {
                char raw = seq.charAt(i);
                char c = foldCase ? Character.toLowerCase(raw) : raw;
                while (state > 0 && transition(state, c) == -1) {
                    state = fail[state];
                }
                int nxt = transition(state, c);
                state = (nxt != -1) ? nxt : 0;
                if (isMatch[state]) {
                    verifyAndRecordHits(seq, start, end, i, matchPatternIds[state], acc);
                }
            }
        }

        private void verifyAndRecordHits(
                CharSequence seq,
                int lineStart,
                int lineEnd,
                int matchEnd,
                int[] patternIds,
                TermScanAccumulator acc) {
            for (int pid : patternIds) {
                PatternEntry entry = entries[pid];
                int matchStart = matchEnd - entry.rawPattern().length() + 1;
                if (matchStart < lineStart) {
                    continue;
                }
                if (foldCase && entry.caseSensitive() && !matchesExactCase(seq, matchStart, entry.rawPattern())) {
                    continue;
                }
                if (entry.boundary() != WordBoundary.NONE
                    && !matchesBoundary(seq, lineStart, lineEnd, matchStart, matchEnd, entry.boundary())) {
                    continue;
                }
                acc.recordHit(entry.groupIndex());
            }
        }

        private static boolean matchesExactCase(CharSequence seq, int start, String pattern) {
            for (int i = 0; i < pattern.length(); i++) {
                if (seq.charAt(start + i) != pattern.charAt(i)) {
                    return false;
                }
            }
            return true;
        }

        private static boolean matchesBoundary(
                CharSequence seq,
                int lineStart,
                int lineEnd,
                int matchStart,
                int matchEnd,
                WordBoundary boundary) {
            if (matchStart > lineStart && isBoundaryWordChar(seq.charAt(matchStart - 1), boundary)) {
                return false;
            }
            if (matchEnd + 1 < lineEnd && isBoundaryWordChar(seq.charAt(matchEnd + 1), boundary)) {
                return false;
            }
            return true;
        }

        private static boolean isBoundaryWordChar(char c, WordBoundary boundary) {
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')) {
                return true;
            }
            return boundary == WordBoundary.IDENTIFIER && c == '_';
        }
    }

    /**
     * 单文件多词扫描状态累加器（维护词组级次数、行去重计数、必含词完备性与预算行收集）。
     */
    private static final class TermScanAccumulator {
        private final int groupCount;
        private final int[] requiredGroups;
        private final MatchMode mode;
        private final int maxLinesPerFile;
        private final long[] matchCounts;
        private final long[] lineCounts;
        private final boolean[] lineSeen;
        private final int[] lineGroups;
        private final List<TermLineMatch> lines;
        private int lineGroupCount;
        private long totalMatchedLines;

        TermScanAccumulator(TermAcMatcher matcher, MatchMode mode, int maxLinesPerFile) {
            this.groupCount = matcher.groupLabels.size();
            this.requiredGroups = matcher.requiredGroups;
            this.mode = mode;
            this.maxLinesPerFile = maxLinesPerFile;
            this.matchCounts = new long[groupCount];
            this.lineCounts = new long[groupCount];
            this.lineSeen = new boolean[groupCount];
            this.lineGroups = new int[groupCount];
            this.lines = (mode == MatchMode.CONTENT) ? new ArrayList<>() : null;
        }

        void resetLine() {
            for (int i = 0; i < lineGroupCount; i++) {
                lineSeen[lineGroups[i]] = false;
            }
            lineGroupCount = 0;
        }

        void recordHit(int groupIndex) {
            matchCounts[groupIndex]++;
            if (!lineSeen[groupIndex]) {
                lineSeen[groupIndex] = true;
                lineCounts[groupIndex]++;
                lineGroups[lineGroupCount++] = groupIndex;
            }
        }

        void finishLine(long lineNumber, CharSequence seq, int start, int end) {
            if (lineGroupCount == 0) {
                return;
            }
            totalMatchedLines++;
            if (mode == MatchMode.CONTENT && lines.size() < maxLinesPerFile) {
                List<Integer> matchedIndices = new ArrayList<>(lineGroupCount);
                for (int i = 0; i < lineGroupCount; i++) {
                    matchedIndices.add(lineGroups[i]);
                }
                Collections.sort(matchedIndices);
                String text = seq.subSequence(start, end).toString();
                lines.add(new TermLineMatch(lineNumber, text, Collections.unmodifiableList(matchedIndices)));
            }
        }

        boolean canShortCircuitFilesOnly() {
            if (mode != MatchMode.FILES_ONLY || totalMatchedLines == 0) {
                return false;
            }
            return allRequiredMatched();
        }

        boolean allRequiredMatched() {
            for (int req : requiredGroups) {
                if (matchCounts[req] == 0) {
                    return false;
                }
            }
            return true;
        }

        List<TermCount> buildTermCounts(List<String> labels) {
            List<TermCount> out = new ArrayList<>(groupCount);
            for (int i = 0; i < groupCount; i++) {
                out.add(new TermCount(labels.get(i), lineCounts[i], matchCounts[i]));
            }
            return Collections.unmodifiableList(out);
        }

        List<TermLineMatch> buildLines() {
            return (lines == null || lines.isEmpty()) ? Collections.emptyList() : Collections.unmodifiableList(lines);
        }
    }

    /**
     * 专用于行号收集的原生 int[] 动态数组，规避 List<Integer> 的装箱与对象开销。
     */
    private static final class IntArrayList {
        private int[] data;
        private int size;

        IntArrayList(int initialCapacity) {
            this.data = new int[initialCapacity];
        }

        void add(int val) {
            if (size == data.length) {
                int[] next = new int[data.length << 1];   // 始终翻倍扩容，摊还 O(1)
                System.arraycopy(data, 0, next, 0, size);
                this.data = next;
            }
            data[size++] = val;
        }

        boolean isEmpty() {
            return size == 0;
        }

        int size() {
            return size;
        }

        int get(int index) {
            return data[index];
        }
    }
}
