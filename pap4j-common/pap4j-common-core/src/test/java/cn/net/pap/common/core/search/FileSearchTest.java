package cn.net.pap.common.core.search;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class FileSearchTest {

    @TempDir
    Path tempDir;

    private Path root;

    @BeforeEach
    void setUp() throws IOException {
        root = tempDir;
        buildFixture(root);
    }

    private static void write(Path file, String content) throws IOException {
        Files.createDirectories(file.getParent());
        Files.writeString(file, content, StandardCharsets.UTF_8);
    }

    private static void buildFixture(Path root) throws IOException {
        write(root.resolve("src/main/Hello.java"),
                "package a;\npublic class Hello { public void run() { System.out.println(\"hello world\"); } }\n");
        write(root.resolve("src/main/Utils.java"),
                "package a;\npublic class Utils { }\n");
        write(root.resolve("src/test/LoginTest.java"),
                "// test login flow\nassert login(user, pass);\n");
        write(root.resolve("docs/guide.md"),
                "# login guide\nhow to login quickly\nhello world\nend\n");
        write(root.resolve("docs/notes.md"),
                "nothing relevant\n");
        write(root.resolve("docs/context.txt"),
                "alpha\nbeta login only here\ngamma\ndelta\n");
        write(root.resolve("gen/output.txt"),
                "hello generated\n");
        write(root.resolve("target/built.txt"),
                "compiled artifact\n");
        write(root.resolve("app.log"),
                "hello log\n");
        write(root.resolve(".gitignore"),
                "*.log\ntarget/\n");
        // 二进制文件（含 NUL 字节），应被 skipBinary 默认跳过
        Files.createDirectories(root);
        Files.write(root.resolve("data.bin"), "hello\0world\n".getBytes(StandardCharsets.UTF_8));
    }

    private static Set<String> fileNames(List<Path> paths) {
        return paths.stream().map(p -> p.getFileName().toString()).collect(Collectors.toSet());
    }

    private static Set<String> relativeNames(List<FileSearch.FileMatch> matches) {
        return matches.stream().map(FileSearch.FileMatch::relativePath).collect(Collectors.toSet());
    }

    @Test
    void findFiles_allDefaults_skipsBinaryAndFindsAllTextFiles() throws IOException {
        List<Path> files = FileSearch.findFiles(root, FileSearch.SearchOptions.ofKeywords("hello"));
        Set<String> names = fileNames(files);
        assertEquals(10, names.size());
        assertFalse(names.contains("data.bin"));
        assertTrue(names.contains("Hello.java"));
        assertTrue(names.contains(".gitignore"));
    }

    @Test
    void findFiles_includeGlobs_filtersByPath() throws IOException {
        List<Path> files = FileSearch.findFiles(root,
                FileSearch.SearchOptions.ofKeywords("hello").withIncludeGlobs(Set.of("**/*.java")));
        assertEquals(Set.of("Hello.java", "Utils.java", "LoginTest.java"), fileNames(files));
    }

    @Test
    void findFiles_extensions_filtersByExtension() throws IOException {
        List<Path> files = FileSearch.findFiles(root,
                FileSearch.SearchOptions.ofKeywords("hello").withExtensions(Set.of("md")));
        assertEquals(Set.of("guide.md", "notes.md"), fileNames(files));
    }

    @Test
    void findFiles_excludeGlobs_excludesTargetSubtree() throws IOException {
        List<Path> files = FileSearch.findFiles(root,
                FileSearch.SearchOptions.ofKeywords("hello").withExcludeGlobs(Set.of("**/target/**")));
        Set<String> names = fileNames(files);
        assertFalse(names.contains("built.txt"));
        assertTrue(names.contains("Hello.java"));
    }

    @Test
    void findFiles_honorGitignore_excludesIgnoredEntries() throws IOException {
        List<Path> files = FileSearch.findFiles(root,
                FileSearch.SearchOptions.ofKeywords("hello").withHonorGitignore(true));
        Set<String> names = fileNames(files);
        assertFalse(names.contains("log.txt"));
        assertFalse(names.contains("built.txt"));
        assertTrue(names.contains("guide.md"));
        assertTrue(names.contains("Hello.java"));
    }

    @Test
    void grep_singleKeyword_findsContainingFilesAndSkipsBinary() throws IOException {
        List<FileSearch.FileMatch> matches = FileSearch.grep(root, FileSearch.SearchOptions.ofKeywords("hello"));
        assertEquals(Set.of("src/main/Hello.java", "docs/guide.md", "gen/output.txt", "app.log"),
                relativeNames(matches));
    }

    @Test
    void grep_multiKeyword_matchesMultipleKeywords() throws IOException {
        List<FileSearch.FileMatch> matches = FileSearch.grep(root, FileSearch.SearchOptions.ofKeywords("hello", "login"));
        assertEquals(Set.of("src/main/Hello.java", "docs/guide.md", "docs/context.txt",
                        "src/test/LoginTest.java", "gen/output.txt", "app.log"),
                relativeNames(matches));
    }

    @Test
    void grep_regex_usesJavaUtilRegex() throws IOException {
        List<FileSearch.FileMatch> matches = FileSearch.grep(root, FileSearch.SearchOptions.ofRegex("login|world"));
        assertEquals(Set.of("src/main/Hello.java", "docs/guide.md", "docs/context.txt", "src/test/LoginTest.java"),
                relativeNames(matches));
    }

    @Test
    void grep_contextLines_returnsSurroundingLines() throws IOException {
        List<FileSearch.FileMatch> matches = FileSearch.grep(root,
                FileSearch.SearchOptions.ofKeywords("login").withContextLines(1));
        FileSearch.FileMatch context = matches.stream()
                .filter(m -> m.relativePath().equals("docs/context.txt"))
                .findFirst().orElseThrow();
        assertEquals(3, context.lines().size());
        assertEquals(1L, context.lines().get(0).lineNumber());
        assertEquals("alpha", context.lines().get(0).text());
        assertEquals("beta login only here", context.lines().get(1).text());
        assertEquals(3L, context.lines().get(2).lineNumber());
        assertEquals("gamma", context.lines().get(2).text());
    }

    @Test
    void grep_caseInsensitive_lowercasesKeyword() throws IOException {
        List<FileSearch.FileMatch> matches = FileSearch.grep(root,
                FileSearch.SearchOptions.ofKeywords("HELLO").withCaseSensitive(false));
        assertEquals(Set.of("src/main/Hello.java", "docs/guide.md", "gen/output.txt", "app.log"),
                relativeNames(matches));
    }

    @Test
    void grep_parallelMatchesSequential() throws IOException {
        FileSearch.SearchOptions opts = FileSearch.SearchOptions.ofKeywords("hello");
        List<FileSearch.FileMatch> parallel = FileSearch.grep(root, opts.withParallel(true));
        List<FileSearch.FileMatch> sequential = FileSearch.grep(root, opts.withParallel(false));
        assertEquals(relativeNames(sequential), relativeNames(parallel));
        // 行号与文本也一致
        assertEquals(sequential.stream().map(FileSearch.FileMatch::lines).collect(Collectors.toList()),
                parallel.stream().map(FileSearch.FileMatch::lines).collect(Collectors.toList()));
    }

    @Test
    void stream_returnsSameFilesAsFindFiles() throws IOException {
        try (Stream<Path> s = FileSearch.stream(root, FileSearch.SearchOptions.ofKeywords("hello"))) {
            List<Path> files = s.collect(Collectors.toList());
            assertEquals(10, files.size());
            assertFalse(fileNames(files).contains("data.bin"));
        }
    }

    @Test
    void grep_streamingLargeFile_matchesInlineResult(@TempDir Path dir) throws IOException {
        Path big = dir.resolve("big.txt");
        try (BufferedWriter w = Files.newBufferedWriter(big, StandardCharsets.UTF_8)) {
            for (int i = 0; i < 200_000; i++) {
                w.write("line " + i + (i % 1000 == 0 ? " target" : " plain") + "\n");
            }
        }
        // 强制走流式（inlineReadLimit=1KB），与整读路径（Long.MAX_VALUE）结果一致
        FileSearch.SearchOptions opts = FileSearch.SearchOptions.ofKeywords("target").withInlineReadLimit(1024);
        List<FileSearch.FileMatch> streaming = FileSearch.grep(dir, opts);
        List<FileSearch.FileMatch> inline = FileSearch.grep(dir, opts.withInlineReadLimit(Long.MAX_VALUE));
        assertEquals(1, streaming.size());
        assertEquals(200, streaming.get(0).lines().size());
        assertEquals(inline, streaming);
    }

    @Test
    void grep_streaming_contextLines_works(@TempDir Path dir) throws IOException {
        Path f = dir.resolve("f.txt");
        Files.writeString(f, "alpha\nbeta target here\ngamma\ndelta\n", StandardCharsets.UTF_8);
        FileSearch.SearchOptions opts = FileSearch.SearchOptions.ofKeywords("target")
                .withInlineReadLimit(1).withContextLines(1);
        List<FileSearch.FileMatch> res = FileSearch.grep(dir, opts);
        assertEquals(1, res.size());
        assertEquals(List.of("alpha", "beta target here", "gamma"),
                res.get(0).lines().stream().map(FileSearch.LineMatch::text).collect(Collectors.toList()));
    }

    @Test
    void findFiles_nestedGitignore_appliesOnlyToSubtree(@TempDir Path dir) throws IOException {
        // 根 .gitignore 忽略 *.tmp；sub/.gitignore 只忽略 sub 下的 secret.log
        Files.writeString(dir.resolve(".gitignore"), "*.tmp\n", StandardCharsets.UTF_8);
        Files.createDirectories(dir.resolve("sub"));
        Files.writeString(dir.resolve("sub/.gitignore"), "secret.log\n", StandardCharsets.UTF_8);
        Files.writeString(dir.resolve("sub/secret.log"), "x\n");
        Files.writeString(dir.resolve("sub/keep.log"), "x\n");
        Files.writeString(dir.resolve("root.log"), "x\n");
        Files.writeString(dir.resolve("a.tmp"), "x\n");
        Files.writeString(dir.resolve("sub/b.tmp"), "x\n");

        List<Path> files = FileSearch.findFiles(dir, FileSearch.SearchOptions.ofKeywords("x").withHonorGitignore(true));
        Set<String> names = fileNames(files);
        assertFalse(names.contains("a.tmp"));
        assertFalse(names.contains("b.tmp"));
        assertFalse(names.contains("secret.log"));
        assertTrue(names.contains("root.log"));
        assertTrue(names.contains("keep.log"));
    }

    @Test
    void grep_maxLines_truncatesTotalLinesAndIsOrderIndependent(@TempDir Path dir) throws IOException {
        Path f1 = dir.resolve("f1.txt");
        Path f2 = dir.resolve("f2.txt");
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 10; i++) {
            sb.append("hit line ").append(i).append('\n');
        }
        Files.writeString(f1, sb.toString(), StandardCharsets.UTF_8);
        Files.writeString(f2, sb.toString(), StandardCharsets.UTF_8);

        FileSearch.SearchOptions opts = FileSearch.SearchOptions.ofKeywords("hit").withMaxLines(5);
        List<FileSearch.FileMatch> par = FileSearch.grep(dir, opts);
        List<FileSearch.FileMatch> seq = FileSearch.grep(dir, opts.withParallel(false));
        // 总行数 ≤ 5，且 parallel / sequential 截断结果一致（与处理顺序无关）
        long totalLines = par.stream().mapToLong(m -> m.lines().size()).sum();
        assertEquals(5, totalLines);
        assertEquals(par, seq);
        // 只可能返回 1 个文件（每个文件 10 行，第 1 个文件即耗尽 5 行预算）
        assertEquals(1, par.size());
        assertEquals(5, par.get(0).lines().size());
    }

    private static void writeUtf16LeWithBom(Path file, String content) throws IOException {
        byte[] bom = {(byte) 0xFF, (byte) 0xFE};
        byte[] body = content.getBytes(StandardCharsets.UTF_16LE);
        byte[] all = new byte[bom.length + body.length];
        System.arraycopy(bom, 0, all, 0, bom.length);
        System.arraycopy(body, 0, all, bom.length, body.length);
        Files.write(file, all);
    }

    @Test
    void findFiles_utf16WithBom_notFilteredAsBinary(@TempDir Path dir) throws IOException {
        writeUtf16LeWithBom(dir.resolve("utf16.txt"), "hello utf16\n");
        List<Path> files = FileSearch.findFiles(dir, FileSearch.SearchOptions.ofKeywords("hello"));
        assertTrue(fileNames(files).contains("utf16.txt"));
    }

    @Test
    void grep_utf16LeWithBom_searchedAsText(@TempDir Path dir) throws IOException {
        writeUtf16LeWithBom(dir.resolve("utf16.txt"), "hello utf16 world\nsecond line\n");
        List<FileSearch.FileMatch> res = FileSearch.grep(dir, FileSearch.SearchOptions.ofKeywords("utf16"));
        assertEquals(1, res.size());
        assertEquals(1L, res.get(0).lines().get(0).lineNumber());
        assertEquals("hello utf16 world", res.get(0).lines().get(0).text());
    }

    @Test
    void grep_utf16LeWithBom_streamingMatchesInline(@TempDir Path dir) throws IOException {
        writeUtf16LeWithBom(dir.resolve("utf16.txt"), "alpha\nbeta utf16 here\ngamma\n");
        FileSearch.SearchOptions opts = FileSearch.SearchOptions.ofKeywords("utf16").withInlineReadLimit(1);
        List<FileSearch.FileMatch> res = FileSearch.grep(dir, opts);
        assertEquals(1, res.size());
        assertEquals(2L, res.get(0).lines().get(0).lineNumber());
        assertEquals("beta utf16 here", res.get(0).lines().get(0).text());
    }

    @Test
    void grep_binaryNulBeyondProbe_skippedInInlineAndStreaming(@TempDir Path dir) throws IOException {
        // NUL 出现在第 9000 字节（超出旧实现的 8KB 探测范围）；新实现应全文判定为二进制并跳过
        StringBuilder sb = new StringBuilder();
        while (sb.length() < 9000) {
            sb.append("hello plain text line\n");
        }
        sb.setLength(9000);
        byte[] body = sb.toString().getBytes(StandardCharsets.UTF_8);
        byte[] tail = "end".getBytes(StandardCharsets.UTF_8);
        byte[] out = new byte[body.length + 1 + tail.length];
        System.arraycopy(body, 0, out, 0, body.length);
        System.arraycopy(tail, 0, out, body.length + 1, tail.length); // body.length 处留默认 0 → NUL
        Files.write(dir.resolve("late.bin"), out);

        assertTrue(FileSearch.grep(dir, FileSearch.SearchOptions.ofKeywords("hello")).isEmpty());
        assertTrue(FileSearch.grep(dir, FileSearch.SearchOptions.ofKeywords("hello").withInlineReadLimit(1)).isEmpty());
    }

    @Test
    void grep_skipBinaryOff_searchesBinaryContent(@TempDir Path dir) throws IOException {
        Path f = dir.resolve("data.bin");
        Files.writeString(f, "hello binary" + (char) 0 + "world\n", StandardCharsets.UTF_8);
        List<FileSearch.FileMatch> res = FileSearch.grep(dir,
                FileSearch.SearchOptions.ofKeywords("hello").withSkipBinary(false));
        assertEquals(1, res.size());
        assertTrue(res.get(0).lines().get(0).text().startsWith("hello binary"));
    }

    @Test
    void shutdownSearchExecutor_idempotentAndRecreatable() throws IOException {
        // 触发线程池懒创建
        FileSearch.grep(root, FileSearch.SearchOptions.ofKeywords("hello"));
        // 显式关闭（幂等：重复调用不抛异常、不报错）
        FileSearch.shutdownSearchExecutor();
        FileSearch.shutdownSearchExecutor();
        // 关闭后再次检索应仍可用（searchExecutor 按需懒重建）
        List<FileSearch.FileMatch> res = FileSearch.grep(root, FileSearch.SearchOptions.ofKeywords("hello"));
        assertEquals(4, res.size());
    }

    @Test
    void grep_streaming_maxLinesBreak_matchesInline(@TempDir Path dir) throws IOException {
        // 单文件命中数远超 maxLines，强制流式（inlineReadLimit=1）触发第一趟提前熔断；
        // 断言熔断后输出与整读路径逐字节一致、且恰好填满行数预算
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 500; i++) {
            sb.append("hit line ").append(i).append('\n');
        }
        Files.writeString(dir.resolve("big.txt"), sb.toString(), StandardCharsets.UTF_8);

        FileSearch.SearchOptions streaming = FileSearch.SearchOptions.ofKeywords("hit")
                .withInlineReadLimit(1).withMaxLines(50).withContextLines(3);
        FileSearch.SearchOptions inline = streaming.withInlineReadLimit(Long.MAX_VALUE);

        List<FileSearch.FileMatch> s = FileSearch.grep(dir, streaming);
        List<FileSearch.FileMatch> i = FileSearch.grep(dir, inline);
        assertEquals(1, s.size());
        assertEquals(i, s);
        assertEquals(50, s.get(0).lines().size());
    }

    @Test
    void grep_sequential_budgetEarlyStop_matchesFullScanBaseline(@TempDir Path dir) throws IOException {
        // 5 个文件、每个 10 行命中，maxLines=3：顺序路径首个文件即填满预算，后续文件不再扫描
        for (int f = 0; f < 5; f++) {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 10; i++) {
                sb.append("hit ").append(i).append('\n');
            }
            Files.writeString(dir.resolve("f" + f + ".txt"), sb.toString(), StandardCharsets.UTF_8);
        }
        FileSearch.SearchOptions opts = FileSearch.SearchOptions.ofKeywords("hit")
                .withMaxLines(3).withParallel(false);
        List<FileSearch.FileMatch> res = FileSearch.grep(dir, opts);
        assertEquals(1, res.size());
        assertEquals(3, res.get(0).lines().size());
        // 与全量扫描（并行）的截断结果一致：顺序早停不改变输出
        List<FileSearch.FileMatch> baseline = FileSearch.grep(dir, opts.withParallel(true));
        assertEquals(baseline, res);
    }

    private static final Logger log = LoggerFactory.getLogger(FileSearchTest.class);

    @Test
    void grep_multiKeyword_overlappingAndNested(@TempDir Path dir) throws IOException {
        Path f = dir.resolve("nested.txt");
        Files.writeString(f, "line 1: she cat scatter\nline 2: none\nline 3: he catch\n", StandardCharsets.UTF_8);

        List<FileSearch.FileMatch> matches = FileSearch.grep(dir,
                FileSearch.SearchOptions.ofKeywords("he", "she", "cat", "scatter"));
        assertEquals(1, matches.size());
        FileSearch.FileMatch match = matches.get(0);
        assertEquals(2, match.lines().size());
        assertEquals(1L, match.lines().get(0).lineNumber());
        assertEquals("line 1: she cat scatter", match.lines().get(0).text());
        assertEquals(3L, match.lines().get(1).lineNumber());
        assertEquals("line 3: he catch", match.lines().get(1).text());
    }

    @Test
    void grep_multiKeyword_caseInsensitiveMixed(@TempDir Path dir) throws IOException {
        Path f = dir.resolve("mixed.txt");
        Files.writeString(f, "Line with HELLO and world\nSecond line with LOGIN\n", StandardCharsets.UTF_8);

        List<FileSearch.FileMatch> matches = FileSearch.grep(dir,
                FileSearch.SearchOptions.ofKeywords("hello", "login").withCaseSensitive(false));
        assertEquals(1, matches.size());
        assertEquals(2, matches.get(0).lines().size());
    }

    @Test
    void grep_multiKeyword_chineseAndUnicode(@TempDir Path dir) throws IOException {
        Path f = dir.resolve("chinese.txt");
        Files.writeString(f, "这是第一行：文件检索工具\n这是第二行：轻量状态机实现\n这是第三行：性能提升验证\n", StandardCharsets.UTF_8);

        List<FileSearch.FileMatch> matches = FileSearch.grep(dir,
                FileSearch.SearchOptions.ofKeywords("文件检索", "状态机"));
        assertEquals(1, matches.size());
        assertEquals(2, matches.get(0).lines().size());
        assertEquals("这是第一行：文件检索工具", matches.get(0).lines().get(0).text());
        assertEquals("这是第二行：轻量状态机实现", matches.get(0).lines().get(1).text());
    }

    @Test
    void benchmark_compactAcPerformance(@TempDir Path dir) throws IOException {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 10000; i++) {
            if (i % 100 == 0) {
                sb.append("This is an error line with critical warning in log ").append(i).append('\n');
            } else if (i % 50 == 0) {
                sb.append("This is a failure notice with exception debug info ").append(i).append('\n');
            } else {
                sb.append("Regular normal log line info payload timestamp processing item ").append(i).append('\n');
            }
        }
        String text = sb.toString();
        Path bigFile = dir.resolve("bench.log");
        Files.writeString(bigFile, text, StandardCharsets.UTF_8);

        FileSearch.SearchOptions opts = FileSearch.SearchOptions.ofKeywords("error", "warning", "failure", "exception", "critical");

        // 预热
        for (int w = 0; w < 30; w++) {
            FileSearch.grep(dir, opts);
        }

        int iterations = 100;
        com.sun.management.ThreadMXBean mxBean = (com.sun.management.ThreadMXBean) java.lang.management.ManagementFactory.getThreadMXBean();
        long memStart = mxBean.getThreadAllocatedBytes(Thread.currentThread().getId());
        long start = System.nanoTime();
        int count = 0;
        for (int i = 0; i < iterations; i++) {
            List<FileSearch.FileMatch> matches = FileSearch.grep(dir, opts);
            count += matches.get(0).lines().size();
        }
        long timeNew = (System.nanoTime() - start) / 1_000_000;
        long memNew = (mxBean.getThreadAllocatedBytes(Thread.currentThread().getId()) - memStart) / 1024;

        log.info("================== 性能与内存压测（{} 次全量 1MB 文本扫描） ==================", iterations);
        log.info("【纯 JDK FileSearch 端到端】含磁盘IO/解码/行切分总耗时: {} ms, 堆内存分配: {} KB", timeNew, memNew);
        log.info("=========================================================================");

        assertTrue(count > 0);
    }

    @Test
    void testReadLines_sliceAndEdgeCases(@TempDir Path dir) throws IOException {
        Path f = dir.resolve("sample.txt");
        Files.writeString(f, "Line 1\nLine 2\nLine 3\nLine 4\nLine 5\n", StandardCharsets.UTF_8);

        // 基础切片
        FileSearch.LineSlice slice = FileSearch.readLines(f, 2, 4, 1000);
        assertEquals(2, slice.startLine());
        assertEquals(4, slice.endLine());
        assertEquals(5, slice.totalLines());
        assertEquals(List.of("Line 2", "Line 3", "Line 4"), slice.lines());
        assertFalse(slice.truncatedByChars());

        // 行号越界
        FileSearch.LineSlice oob = FileSearch.readLines(f, 10, 20, 1000);
        assertEquals(10, oob.startLine());
        assertEquals(9, oob.endLine());
        assertEquals(5, oob.totalLines());
        assertTrue(oob.lines().isEmpty());

        // 字符上限截断
        FileSearch.LineSlice trunc = FileSearch.readLines(f, 1, 5, 15);
        assertTrue(trunc.truncatedByChars());
        assertTrue(trunc.lines().size() < 5);

        // 空文件
        Path empty = dir.resolve("empty.txt");
        Files.createFile(empty);
        FileSearch.LineSlice emptySlice = FileSearch.readLines(empty, 1, 10, 1000);
        assertEquals(0, emptySlice.totalLines());
        assertTrue(emptySlice.lines().isEmpty());

        // 无结尾换行符单行文件
        Path single = dir.resolve("single.txt");
        Files.writeString(single, "hello no newline", StandardCharsets.UTF_8);
        FileSearch.LineSlice singleSlice = FileSearch.readLines(single, 1, 1, 1000);
        assertEquals(1, singleSlice.totalLines());
        assertEquals(List.of("hello no newline"), singleSlice.lines());
    }

    @Test
    void testListDirTree_pruningAndDepth(@TempDir Path dir) throws IOException {
        Path docs = dir.resolve("docs");
        Path git = dir.resolve(".git");
        Path target = dir.resolve("target");
        Files.createDirectories(docs.resolve("sub"));
        Files.createDirectories(git);
        Files.createDirectories(target);

        Files.writeString(docs.resolve("a.md"), "content");
        Files.writeString(docs.resolve("sub/b.md"), "content");
        Files.writeString(git.resolve("config"), "secret");
        Files.writeString(target.resolve("app.jar"), "binary");
        Files.writeString(dir.resolve("root.txt"), "content");

        // 默认剪枝排除 .git 与 target
        List<FileSearch.DirEntry> entries = FileSearch.listDirTree(dir, 3, 100);
        Set<String> relPaths = entries.stream().map(FileSearch.DirEntry::relativePath).collect(Collectors.toSet());

        assertTrue(relPaths.contains("docs"));
        assertTrue(relPaths.contains("docs/a.md"));
        assertTrue(relPaths.contains("docs/sub"));
        assertTrue(relPaths.contains("docs/sub/b.md"));
        assertTrue(relPaths.contains("root.txt"));
        // 剪枝验证：不应包含 .git 和 target
        assertFalse(relPaths.contains(".git"));
        assertFalse(relPaths.contains("target"));
        assertFalse(relPaths.contains("target/app.jar"));

        // 深度限制验证（深度为 1 仅列出直接子项）
        List<FileSearch.DirEntry> depth1 = FileSearch.listDirTree(dir, 1, 100);
        Set<String> depth1Paths = depth1.stream().map(FileSearch.DirEntry::relativePath).collect(Collectors.toSet());
        assertTrue(depth1Paths.contains("docs"));
        assertTrue(depth1Paths.contains("root.txt"));
        assertFalse(depth1Paths.contains("docs/a.md"));
        assertFalse(depth1Paths.contains("docs/sub"));
    }

    @Test
    void testExtractMarkdownOutline_fsmAndSpec(@TempDir Path dir) throws IOException {
        Path md = dir.resolve("test.md");
        String content = """
                # Title 1
                Intro paragraph.
                ## Subtitle 1.1
                Some details.
                ```java
                # This is a comment in code, not a heading
                System.out.println("# not heading");
                ```
                ~~~python
                # Also code comment
                ~~~
                #hashtag is not heading
                ### 1.1.1 Valid Heading
                Regular text.
                """;
        Files.writeString(md, content, StandardCharsets.UTF_8);

        List<FileSearch.MarkdownHeading> headings = FileSearch.extractMarkdownOutline(md, 10);
        assertEquals(3, headings.size());

        assertEquals(1, headings.get(0).lineNumber());
        assertEquals(1, headings.get(0).level());
        assertEquals("Title 1", headings.get(0).title());

        assertEquals(3, headings.get(1).lineNumber());
        assertEquals(2, headings.get(1).level());
        assertEquals("Subtitle 1.1", headings.get(1).title());

        assertEquals(13, headings.get(2).lineNumber());
        assertEquals(3, headings.get(2).level());
        assertEquals("1.1.1 Valid Heading", headings.get(2).title());
    }

    @Test
    void count_singleAndMultiOccurrencesAndRegex_returnsExactLineAndMatchCounts(@TempDir Path dir) throws IOException {
        Path docA = dir.resolve("a.md");
        Path docB = dir.resolve("b.md");
        Files.writeString(docA, "LIST foo LIST bar LIST\nsecond LIST line\nno hit\n", StandardCharsets.UTF_8);
        Files.writeString(docB, "only one LIST here\n", StandardCharsets.UTF_8);

        // 全库按词统计：lineCount 与 matchCount 区分，且不受 maxLines=1 截断
        List<FileSearch.TermFileMatch> stats = FileSearch.count(dir,
                FileSearch.SearchOptions.ofKeywords("LIST").withMaxLines(1));
        assertEquals(2, stats.size());
        FileSearch.TermFileMatch a = stats.stream().filter(m -> m.relativePath().equals("a.md")).findFirst().orElseThrow();
        assertEquals(2L, a.totalMatchedLines());
        assertEquals(2L, a.termCounts().get(0).lineCount());
        assertEquals(4L, a.termCounts().get(0).matchCount());
        assertTrue(a.lines().isEmpty());

        // 单文件作为 root 也可直接统计
        List<FileSearch.TermFileMatch> singleDoc = FileSearch.count(docA, FileSearch.SearchOptions.ofKeywords("LIST"));
        assertEquals(1, singleDoc.size());
        assertEquals("a.md", singleDoc.get(0).relativePath());
        assertEquals(4L, singleDoc.get(0).termCounts().get(0).matchCount());

        // 正则计数模式
        List<FileSearch.TermFileMatch> regexStats = FileSearch.count(dir, FileSearch.SearchOptions.ofRegex("LIST|bar"));
        FileSearch.TermFileMatch regexA = regexStats.stream().filter(m -> m.relativePath().equals("a.md")).findFirst().orElseThrow();
        assertEquals(2L, regexA.totalMatchedLines());
        assertEquals(5L, regexA.termCounts().get(0).matchCount());
    }

    @Test
    void searchTerms_aliasesAndBudget_preservesFullCountsAndAttribution(@TempDir Path dir) throws IOException {
        Path joinDoc = dir.resolve("join.md");
        Path sizeDoc = dir.resolve("size.md");
        Files.writeString(joinDoc, """
                ## LIST_JOIN 列表元素拼接
                LIST_JOIN(list, sep) 用于拼接列表元素，LIST 出现多次 LIST
                注意 list 为空时返回空串
                """, StandardCharsets.UTF_8);
        Files.writeString(sizeDoc, """
                ## LIST_SIZE
                LIST_SIZE(list) 统计 list 长度
                """, StandardCharsets.UTF_8);

        List<FileSearch.TermQuery> queries = List.of(
                FileSearch.TermQuery.ofAliases("拼接", List.of("拼接", "LIST_JOIN"), false, FileSearch.WordBoundary.NONE, false),
                FileSearch.TermQuery.smart("LIST", false, false),
                FileSearch.TermQuery.of("TREE_MAP")
        );

        // 全局限制保留 2 行文本，但 totalMatchedLines 与 termCounts 必须完整不丢失
        FileSearch.SearchOptions opts = FileSearch.SearchOptions.defaults().withMaxLines(2);
        List<FileSearch.TermFileMatch> results = FileSearch.searchTerms(dir, opts, queries, FileSearch.MatchMode.CONTENT, 2);

        assertEquals(2, results.size());
        FileSearch.TermFileMatch joinMatch = results.stream().filter(m -> m.relativePath().equals("join.md")).findFirst().orElseThrow();
        assertEquals(3L, joinMatch.totalMatchedLines());
        // "拼接" 组在第 1 行和第 2 行均有出现（每行各 2 次：LIST_JOIN 与 拼接，行计数只记 2 行、总命中 4 次）
        assertEquals("拼接", joinMatch.termCounts().get(0).label());
        assertEquals(2L, joinMatch.termCounts().get(0).lineCount());
        assertEquals(4L, joinMatch.termCounts().get(0).matchCount());
        // "LIST"（ALNUM 边界）命中 LIST_JOIN、list、LIST（共 3 行、6 次）
        assertEquals(3L, joinMatch.termCounts().get(1).lineCount());
        assertEquals(6L, joinMatch.termCounts().get(1).matchCount());
        // 未命中词统计为 0
        assertEquals(0L, joinMatch.termCounts().get(2).matchCount());

        // 行文本总预算被裁至 2 行，且携带准确词组索引
        long totalEmittedLines = results.stream().mapToLong(m -> m.lines().size()).sum();
        assertEquals(2L, totalEmittedLines);
        assertEquals(List.of(0, 1), joinMatch.lines().get(0).matchedGroupIndices());
    }

    @Test
    void searchTerms_wordBoundaryAndMixedCase_preventsFalseSubstrings(@TempDir Path dir) throws IOException {
        Path doc = dir.resolve("code.txt");
        Files.writeString(doc, """
                void format(String main) {
                    MAP(id, LIST_MAP);
                    map(in, or);
                }
                """, StandardCharsets.UTF_8);

        List<FileSearch.TermQuery> queries = List.of(
                FileSearch.TermQuery.smart("ID", false, false),
                FileSearch.TermQuery.smart("IN", false, false),
                FileSearch.TermQuery.smart("OR", false, false),
                // 混合词表里同形词不同规则：小写忽略大小写（ALNUM） vs 全大写严格区分（IDENTIFIER）
                FileSearch.TermQuery.of("map", false, FileSearch.WordBoundary.ALNUM, false),
                FileSearch.TermQuery.of("MAP", true, FileSearch.WordBoundary.IDENTIFIER, false)
        );

        List<FileSearch.TermFileMatch> results = FileSearch.searchTerms(dir, FileSearch.SearchOptions.defaults(), queries, FileSearch.MatchMode.COUNT_ONLY, 0);
        assertEquals(1, results.size());
        List<FileSearch.TermCount> counts = results.get(0).termCounts();

        // void / main / format 中的子串全被拦截，仅独立参数 id / in / or 命中
        assertEquals(1L, counts.get(0).matchCount());
        assertEquals(1L, counts.get(1).matchCount());
        assertEquals(1L, counts.get(2).matchCount());
        // map (ALNUM, ignoreCase) 命中 MAP(...)、LIST_MAP、map(...) 共 3 次
        assertEquals(3L, counts.get(3).matchCount());
        // MAP (IDENTIFIER, caseSensitive) 不命中 LIST_MAP（前缀下划线）也不命中 lowercase map，仅命中 MAP(...)
        assertEquals(1L, counts.get(4).matchCount());
    }

    @Test
    void searchTerms_requiredAndFilesOnly_returnsMatchingFiles(@TempDir Path dir) throws IOException {
        Path onlyA = dir.resolve("onlyA.md");
        Path both = dir.resolve("both.md");
        StringBuilder bigBoth = new StringBuilder();
        for (int i = 0; i < 40; i++) {
            bigBoth.append("padding alpha line ").append(i).append('\n');
        }
        bigBoth.append("target beta line\nanother alpha line\n");
        Files.writeString(onlyA, "alpha without second term\n", StandardCharsets.UTF_8);
        Files.writeString(both, bigBoth.toString(), StandardCharsets.UTF_8);

        List<FileSearch.TermQuery> queries = List.of(
                FileSearch.TermQuery.of("alpha", true, FileSearch.WordBoundary.NONE, true),
                FileSearch.TermQuery.of("beta", true, FileSearch.WordBoundary.NONE, true)
        );
        List<FileSearch.TermFileMatch> filesOnly = FileSearch.searchTerms(
                dir, FileSearch.SearchOptions.defaults(), queries, FileSearch.MatchMode.FILES_ONLY, 0);
        assertEquals(1, filesOnly.size());
        assertEquals("both.md", filesOnly.get(0).relativePath());
        assertTrue(filesOnly.get(0).termCounts().isEmpty());

        List<FileSearch.TermFileMatch> streamingFilesOnly = FileSearch.searchTerms(
                dir, FileSearch.SearchOptions.defaults().withInlineReadLimit(32),
                queries, FileSearch.MatchMode.FILES_ONLY, 0);
        assertEquals(1, streamingFilesOnly.size());
        assertEquals("both.md", streamingFilesOnly.get(0).relativePath());

        List<FileSearch.TermFileMatch> orFilesOnly = FileSearch.searchTerms(
                dir, FileSearch.SearchOptions.defaults(),
                List.of(FileSearch.TermQuery.of("alpha")), FileSearch.MatchMode.FILES_ONLY, 0);
        assertEquals(2, orFilesOnly.size());
    }

    @Test
    void searchTerms_streamingAndInvalidArgs_matchesWholeFile(@TempDir Path dir) throws IOException {
        Path both = dir.resolve("both.md");
        StringBuilder bigBoth = new StringBuilder();
        for (int i = 0; i < 40; i++) {
            bigBoth.append("padding alpha line ").append(i).append('\n');
        }
        bigBoth.append("target beta line\nanother alpha line\n");
        Files.writeString(both, bigBoth.toString(), StandardCharsets.UTF_8);

        List<FileSearch.TermQuery> queries = List.of(
                FileSearch.TermQuery.of("alpha", true, FileSearch.WordBoundary.NONE, true),
                FileSearch.TermQuery.of("beta", true, FileSearch.WordBoundary.NONE, true)
        );
        List<FileSearch.TermFileMatch> whole = FileSearch.searchTerms(
                dir, FileSearch.SearchOptions.defaults().withInlineReadLimit(0).withParallel(false),
                queries, FileSearch.MatchMode.CONTENT, 5);
        List<FileSearch.TermFileMatch> streaming = FileSearch.searchTerms(
                dir, FileSearch.SearchOptions.defaults().withInlineReadLimit(64).withParallel(true),
                queries, FileSearch.MatchMode.CONTENT, 5);

        assertEquals(1, whole.size());
        assertEquals(1, streaming.size());
        assertEquals(whole.get(0).totalMatchedLines(), streaming.get(0).totalMatchedLines());
        assertEquals(whole.get(0).termCounts(), streaming.get(0).termCounts());
        assertEquals(whole.get(0).lines(), streaming.get(0).lines());

        assertThrows(IllegalArgumentException.class, () -> FileSearch.TermQuery.of(""));
        assertThrows(IllegalArgumentException.class, () -> FileSearch.TermQuery.ofAliases("x", List.of(), true, null, false));
        assertThrows(IllegalArgumentException.class, () -> FileSearch.searchTerms(dir, null, List.of(), FileSearch.MatchMode.COUNT_ONLY, 0));
        assertThrows(IllegalArgumentException.class, () -> FileSearch.count(dir, FileSearch.SearchOptions.defaults()));
    }

    @Test
    void countAndSearchTerms_aliasesAndRegexStreaming_handlesOverlapsAndGlobs(@TempDir Path dir) throws IOException {
        Path aliasDoc = dir.resolve("alias.md");
        Files.writeString(aliasDoc, "LIST list\naaa\n", StandardCharsets.UTF_8);
        List<FileSearch.TermFileMatch> aliasRes = FileSearch.searchTerms(
                aliasDoc,
                FileSearch.SearchOptions.defaults().withIncludeGlobs(Set.of("*.md")),
                List.of(
                        FileSearch.TermQuery.ofAliases("list", List.of("LIST", "list"), false, null, false),
                        FileSearch.TermQuery.of("aa")
                ),
                FileSearch.MatchMode.CONTENT,
                0);
        assertEquals(1, aliasRes.size());
        assertEquals("alias.md", aliasRes.get(0).relativePath());
        assertEquals(1L, aliasRes.get(0).termCounts().get(0).lineCount());
        assertEquals(2L, aliasRes.get(0).termCounts().get(0).matchCount());
        assertEquals(2L, aliasRes.get(0).termCounts().get(1).matchCount());

        List<FileSearch.TermFileMatch> multiCount = FileSearch.count(aliasDoc, FileSearch.SearchOptions.ofKeywords("LIST", "aaa"));
        assertEquals(2, multiCount.get(0).termCounts().size());
        assertEquals(1, FileSearch.count(aliasDoc, FileSearch.SearchOptions.ofKeywords(" ")).size());

        Path regexDoc = dir.resolve("regex_big.txt");
        Files.writeString(regexDoc, "line one target\nline two\nend_without_nl", StandardCharsets.UTF_8);
        FileSearch.SearchOptions regexOpts = FileSearch.SearchOptions.ofRegex("target|$").withInlineReadLimit(10);
        List<FileSearch.TermFileMatch> regexWhole = FileSearch.count(regexDoc, regexOpts.withInlineReadLimit(0));
        List<FileSearch.TermFileMatch> regexStream = FileSearch.count(regexDoc, regexOpts);
        assertEquals(regexWhole.get(0).totalMatchedLines(), regexStream.get(0).totalMatchedLines());
        assertEquals(regexWhole.get(0).termCounts(), regexStream.get(0).termCounts());
    }

    @Test
    void countAndSearchTerms_utf16BinaryAndGlobalBudget_behavesConsistently(@TempDir Path dir) throws IOException {
        Path utf16 = dir.resolve("utf16.txt");
        byte[] bom = new byte[]{(byte) 0xFF, (byte) 0xFE};
        byte[] body = "hello MAP\n".getBytes(StandardCharsets.UTF_16LE);
        byte[] utf16Bytes = new byte[bom.length + body.length];
        System.arraycopy(bom, 0, utf16Bytes, 0, bom.length);
        System.arraycopy(body, 0, utf16Bytes, bom.length, body.length);
        Files.write(utf16, utf16Bytes);

        Path bin = dir.resolve("late_nul.bin");
        byte[] binBytes = new byte[9000];
        Arrays.fill(binBytes, (byte) 'a');
        System.arraycopy("MAP".getBytes(StandardCharsets.US_ASCII), 0, binBytes, 0, 3);
        binBytes[8500] = 0;
        Files.write(bin, binBytes);

        List<FileSearch.TermFileMatch> specialRes = FileSearch.count(dir, FileSearch.SearchOptions.ofKeywords("MAP"));
        Set<String> matchedNames = specialRes.stream().map(FileSearch.TermFileMatch::relativePath).collect(Collectors.toSet());
        assertTrue(matchedNames.contains("utf16.txt"));
        assertFalse(matchedNames.contains("late_nul.bin"));

        Files.writeString(dir.resolve("1_first.txt"), "hit\nhit\nhit\n", StandardCharsets.UTF_8);
        Files.writeString(dir.resolve("2_second.txt"), "hit\nhit\n", StandardCharsets.UTF_8);
        List<FileSearch.TermFileMatch> budgetSeq = FileSearch.searchTerms(
                dir,
                FileSearch.SearchOptions.defaults().withExtensions(Set.of("txt")).withMaxLines(2).withParallel(false),
                List.of(FileSearch.TermQuery.of("hit")),
                FileSearch.MatchMode.CONTENT,
                5);
        List<FileSearch.TermFileMatch> budgetPar = FileSearch.searchTerms(
                dir,
                FileSearch.SearchOptions.defaults().withExtensions(Set.of("txt")).withMaxLines(2).withParallel(true),
                List.of(FileSearch.TermQuery.of("hit")),
                FileSearch.MatchMode.CONTENT,
                5);
        assertEquals(2, budgetSeq.size());
        assertEquals(budgetSeq, budgetPar);
        assertEquals(2, budgetSeq.get(0).lines().size());
        assertEquals(3L, budgetSeq.get(0).totalMatchedLines());
        assertEquals(0, budgetSeq.get(1).lines().size());
        assertEquals(2L, budgetSeq.get(1).totalMatchedLines());
        assertEquals(2L, budgetSeq.get(1).termCounts().get(0).matchCount());
    }

    @Test
    void countAndSearchTerms_loneCrAndStreamingNulAndSingleFileGrep_consistent(@TempDir Path dir) throws IOException {
        Path loneCr = dir.resolve("lone_cr.txt");
        Files.writeString(loneCr, "alpha\rbeta alpha\rgamma\r", StandardCharsets.UTF_8);
        List<FileSearch.TermQuery> queries = List.of(FileSearch.TermQuery.of("alpha"));
        List<FileSearch.TermFileMatch> crWhole = FileSearch.searchTerms(
                loneCr, FileSearch.SearchOptions.defaults().withInlineReadLimit(0), queries, FileSearch.MatchMode.CONTENT, 0);
        List<FileSearch.TermFileMatch> crStream = FileSearch.searchTerms(
                loneCr, FileSearch.SearchOptions.defaults().withInlineReadLimit(5), queries, FileSearch.MatchMode.CONTENT, 0);
        assertEquals(crWhole.get(0).totalMatchedLines(), crStream.get(0).totalMatchedLines());
        assertEquals(crWhole.get(0).lines(), crStream.get(0).lines());

        List<FileSearch.TermFileMatch> crRegexWhole = FileSearch.count(loneCr, FileSearch.SearchOptions.ofRegex("^beta").withInlineReadLimit(0));
        List<FileSearch.TermFileMatch> crRegexStream = FileSearch.count(loneCr, FileSearch.SearchOptions.ofRegex("^beta").withInlineReadLimit(5));
        assertEquals(1L, crRegexWhole.get(0).totalMatchedLines());
        assertEquals(crRegexWhole.get(0).totalMatchedLines(), crRegexStream.get(0).totalMatchedLines());

        Path bin = dir.resolve("stream_late_nul.bin");
        byte[] binBytes = new byte[9000];
        Arrays.fill(binBytes, (byte) 'a');
        System.arraycopy("MAP".getBytes(StandardCharsets.US_ASCII), 0, binBytes, 0, 3);
        binBytes[8500] = 0;
        Files.write(bin, binBytes);
        assertTrue(FileSearch.count(bin, FileSearch.SearchOptions.ofKeywords("MAP").withInlineReadLimit(1024)).isEmpty());

        List<FileSearch.FileMatch> singleGrep = FileSearch.grep(loneCr, FileSearch.SearchOptions.ofKeywords("beta").withIncludeGlobs(Set.of("*.txt")));
        assertEquals(1, singleGrep.size());
        assertEquals("lone_cr.txt", singleGrep.get(0).relativePath());
    }

    @Test
    void searchTerms_interruptedThread_throwsIllegalStateException(@TempDir Path dir) throws IOException {
        Path f = dir.resolve("a.txt");
        Files.writeString(f, "hello\n", StandardCharsets.UTF_8);
        Thread.currentThread().interrupt();
        try {
            assertThrows(IllegalStateException.class, () -> FileSearch.searchTerms(
                    dir, FileSearch.SearchOptions.defaults().withParallel(false),
                    List.of(FileSearch.TermQuery.of("hello")), FileSearch.MatchMode.COUNT_ONLY, 0));
        } finally {
            Thread.interrupted();
        }
        Thread.currentThread().interrupt();
        try {
            assertThrows(IllegalStateException.class, () -> FileSearch.searchTerms(
                    dir, FileSearch.SearchOptions.defaults().withParallel(true),
                    List.of(FileSearch.TermQuery.of("hello")), FileSearch.MatchMode.COUNT_ONLY, 0));
        } finally {
            Thread.interrupted();
        }
    }
}
