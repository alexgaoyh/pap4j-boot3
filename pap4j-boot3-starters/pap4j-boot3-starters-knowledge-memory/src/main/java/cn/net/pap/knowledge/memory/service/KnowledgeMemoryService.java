package cn.net.pap.knowledge.memory.service;

import cn.net.pap.knowledge.memory.config.KnowledgeMemoryProperties;
import cn.net.pap.knowledge.memory.dto.ConflictEntry;
import cn.net.pap.knowledge.memory.dto.ContextBundle;
import cn.net.pap.knowledge.memory.dto.ContextCitation;
import cn.net.pap.knowledge.memory.dto.EntityEntry;
import cn.net.pap.knowledge.memory.dto.EvalCase;
import cn.net.pap.knowledge.memory.dto.EvalCaseResult;
import cn.net.pap.knowledge.memory.dto.EvalReport;
import cn.net.pap.knowledge.memory.dto.KbHit;
import cn.net.pap.knowledge.memory.dto.MergeSource;
import cn.net.pap.knowledge.memory.dto.ProvenanceReport;
import cn.net.pap.knowledge.memory.dto.RetrievalLogEntry;
import cn.net.pap.knowledge.memory.dto.RuleEntry;
import cn.net.pap.knowledge.memory.dto.SearchOptions;
import cn.net.pap.knowledge.memory.dto.SearchResponse;
import cn.net.pap.knowledge.memory.dto.SessionValue;
import cn.net.pap.knowledge.memory.dto.SyncResult;
import cn.net.pap.knowledge.memory.dto.TimelineEvent;
import cn.net.pap.knowledge.memory.embedding.EmbeddingFunction;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.sqlite.SQLiteConfig;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * 知识记忆库服务：面向软件工程文档的知识入库、时间覆盖、冲突治理、过期归档与混合检索。
 *
 * <p>库内对象：{@code doc}（文档版本快照：原文、时间、作用域与生命周期）、
 * {@code chunk}（知识点，记录原文偏移、行号、权威度与置信度）、
 * {@code chunk_vec}（持久化向量 BLOB）、{@code chunk_fts}（FTS5 trigram 关键词索引）、
 * {@code chunk_vec0}（sqlite-vec vec0 虚拟表，仅在原生扩展加载成功时启用）；
 * 治理辅助表：{@code event_log}（情景事件时间线）、{@code conflict}（冲突待确认与裁决）、
 * {@code chunk_merge}（压缩摘要到原始块的来源关系）、{@code rule}（过程规则）、
 * {@code session_kv}（会话 KV）、{@code retrieval_log}（检索日志与反馈）、
 * {@code entity}/{@code chunk_entity}/{@code entity_relation}（轻量知识图谱）。
 * 向量与全文索引中只保留 active 的知识点。</p>
 *
 * <p>覆盖与治理语义：新文档按知识点粒度做混合检索候选 + 文本/向量相似度判定；
 * 高置信度且旧知识点 doc_time &lt;= 新文档 doc_time 时旧知识点置 superseded；
 * 低置信度写入 pending 冲突（支持 new_wins / old_wins / keep_both 裁决）；
 * 旧时间文档后到不能反向覆盖；frontmatter supersedes 与显式 API 优先；
 * 支持按来源 TTL、confirm/renew、archiveExpired 与 compact 压缩归档；
 * 支持规则精确匹配置顶、工作记忆 buildContext(tokenBudget) 与图谱 expandGraph 检索。</p>
 *
 * <p>职责拆分：表结构与迁移由 {@code SchemaManager} 统一管理；事件、规则、会话、检索日志、图谱、
 * 知识点状态迁移、冲突裁决、出处校验与上下文组装分别由 package-private 协作类承担。
 * 所有公开方法串行执行（synchronized），适合单实例 / 单机场景。</p>
 */
public class KnowledgeMemoryService implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(KnowledgeMemoryService.class);

    private static final int RRF_K = 60;
    private static final String DEFAULT_SCOPE = "default";
    private static final String STATUS_ACTIVE = "active";
    private static final String ACTOR_SYSTEM = "system";
    private static final String ACTOR_API = "api";
    private static final String ACTION_DOC_ADDED = "doc.added";
    private static final String ACTION_DOC_UPDATED = "doc.updated";
    private static final String ACTION_DOC_STALE = "doc.stale";
    private static final String ACTION_DOC_SUPERSEDED = "doc.superseded";
    private static final String ACTION_DOC_DELETED = "doc.deleted";
    private static final String ACTION_DOC_EXPIRED = "doc.expired";
    private static final String ACTION_CHUNK_SUPERSEDED = "chunk.superseded";
    private static final String ACTION_CHUNK_EXPIRED = "chunk.expired";
    private static final String ACTION_CONFLICT_SUSPECT = "conflict.suspect";
    private static final String ACTION_CHUNK_CONFIRMED = "chunk.confirmed";
    private static final String ACTION_CHUNK_RESTORED = "chunk.restored";
    private static final String ACTION_DOC_RENEWED = "doc.renewed";
    private static final String ACTION_AUTHORITY_UPDATED = "doc.authority_updated";
    private static final String ACTION_DOC_ARCHIVED = "doc.archived";
    private static final String ACTION_CHUNK_ARCHIVED = "chunk.archived";
    private static final String ACTION_DOC_COMPACTED = "doc.compacted";
    private static final double CONFIDENCE_STEP = 0.05d;
    private static final double MIN_CONFIDENCE = 0.05d;
    private static final double GRAPH_EXPANSION_DECAY = 0.5d;
    private static final int GRAPH_SEED_LIMIT = 8;
    private static final double GRAPH_RANK_DECAY = 0.98d;
    private static final String ACTION_CONFIDENCE_DECAYED = "chunk.confidence_decayed";
    private static final String STATUS_SUPERSEDED = "superseded";
    private static final String STATUS_EXPIRED = "expired";
    private static final String STATUS_ARCHIVED = "archived";
    private static final String SOURCE_DIR = "dir";
    private static final String SOURCE_COMPACT = "compact";
    private static final String COMPACT_DOC_SUFFIX = "#compact";
    private static final long MAX_FILE_SIZE = 2L * 1024 * 1024;
    private static final Set<String> SUPPORTED_EXTENSIONS = Set.of(".md", ".markdown", ".txt", ".rst", ".adoc");
    private static final Set<String> IGNORED_DIRS = Set.of("node_modules", "target", "build", "dist", "out",
            ".gradle", "bin", "obj");
    private static final int CANDIDATE_LIMIT = 8;
    private static final double VECTOR_LOW_THRESHOLD = 0.85;
    private static final long MILLIS_PER_DAY = 86_400_000L;

    private static final Pattern FILENAME_DATE = Pattern.compile("^(\\d{4})-(\\d{2})-(\\d{2})");
    private static final Pattern HEADER_DATE = Pattern.compile(
            "(\\d{4})[-/年](\\d{1,2})[-/月](\\d{1,2})日?(?:[ T](\\d{1,2}):(\\d{2})(?::(\\d{2}))?)?");

    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate transactionTemplate;
    private final EventLogStore eventLogStore;
    private final RuleStore ruleStore;
    private final SessionStore sessionStore;
    private final RetrievalLogStore retrievalLogStore;
    private final GraphStore graphStore;
    private final ChunkLifecycle chunkLifecycle;
    private final ConflictStore conflictStore;
    private final ProvenanceVerifier provenanceVerifier;
    private final ContextBuilder contextBuilder;
    private final HikariDataSource dataSource;
    private final EmbeddingFunction embeddingFunction;
    private final int dim;
    private final int chunkSize;
    private final int defaultTtlDays;
    private final Map<String, Integer> ttlBySource;
    private final double matchHighThreshold;
    private final double matchLowThreshold;
    private final double defaultConfidence;
    private final Map<String, Double> confidenceBySource;
    private final int confidenceHalfLifeDays;
    private final boolean vec0;

    /**
     * 创建知识记忆库服务并初始化表结构。
     *
     * @param properties        配置属性
     * @param embeddingFunction 文本向量化函数
     */
    public KnowledgeMemoryService(KnowledgeMemoryProperties properties, EmbeddingFunction embeddingFunction) {
        Objects.requireNonNull(properties, "properties");
        this.embeddingFunction = Objects.requireNonNull(embeddingFunction, "embeddingFunction");
        this.dim = properties.getDim();
        this.chunkSize = properties.getChunkSize();
        this.defaultTtlDays = properties.getDefaultTtlDays();
        this.ttlBySource = properties.getTtlBySource() == null
                ? Map.of() : new LinkedHashMap<>(properties.getTtlBySource());
        this.matchHighThreshold = properties.getMatchHighThreshold();
        this.matchLowThreshold = properties.getMatchLowThreshold();
        this.defaultConfidence = requireProbability(properties.getDefaultConfidence(), "knowledge-memory.default-confidence");
        this.confidenceBySource = properties.getConfidenceBySource() == null
                ? Map.of() : new LinkedHashMap<>(properties.getConfidenceBySource());
        this.confidenceHalfLifeDays = properties.getConfidenceHalfLifeDays();
        if (this.dim <= 0) {
            throw new IllegalArgumentException("knowledge-memory.dim 必须大于 0");
        }
        if (this.chunkSize <= 0) {
            throw new IllegalArgumentException("knowledge-memory.chunk-size 必须大于 0");
        }
        if (this.matchLowThreshold <= 0 || this.matchHighThreshold <= this.matchLowThreshold
                || this.matchHighThreshold > 1) {
            throw new IllegalArgumentException("knowledge-memory.match-low/high-threshold 必须满足 0 < low < high <= 1");
        }
        Path dbPath = Path.of(properties.getDbPath()).toAbsolutePath();
        Path parent = dbPath.getParent();
        if (parent != null) {
            try {
                Files.createDirectories(parent);
            } catch (IOException e) {
                log.error("创建数据库目录失败: {}", parent, e);
                throw new UncheckedIOException("创建数据库目录失败: " + parent, e);
            }
        }
        String jdbcUrl = "jdbc:sqlite:" + dbPath;
        Path extension = VecExtensionLoader.resolve(properties.getVecExtension());
        this.vec0 = probeVecExtension(jdbcUrl, extension);
        this.dataSource = createDataSource(jdbcUrl, extension, vec0);
        this.jdbcTemplate = new JdbcTemplate(dataSource);
        this.transactionTemplate = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        this.eventLogStore = new EventLogStore(jdbcTemplate);
        this.ruleStore = new RuleStore(jdbcTemplate, transactionTemplate, eventLogStore);
        this.sessionStore = new SessionStore(jdbcTemplate);
        this.retrievalLogStore = new RetrievalLogStore(jdbcTemplate);
        this.graphStore = new GraphStore(jdbcTemplate, transactionTemplate, eventLogStore);
        this.chunkLifecycle = new ChunkLifecycle(jdbcTemplate, eventLogStore, graphStore, vec0);
        this.conflictStore = new ConflictStore(jdbcTemplate, transactionTemplate, eventLogStore,
                chunkLifecycle);
        this.provenanceVerifier = new ProvenanceVerifier(jdbcTemplate, vec0);
        this.contextBuilder = new ContextBuilder(ruleStore, this::search);
        new SchemaManager(jdbcTemplate, dim).initSchema(vec0);
    }

    /**
     * 单文档入库（默认作用域）：文档时间按 frontmatter、文件名前缀、正文开头日期逐级解析，均无则使用当前时间。
     *
     * @param docKey 文档逻辑标识（如文件夹相对路径）
     * @param text   文档全文
     * @param source 来源说明，可为 null
     * @return 文档逻辑标识
     */
    public synchronized String ingest(String docKey, String text, String source) {
        return ingest(DEFAULT_SCOPE, docKey, text, source);
    }

    /**
     * 单文档入库（指定作用域）：文档时间按 frontmatter、文件名前缀、正文开头日期逐级解析，均无则使用当前时间。
     *
     * @param scope  作用域（项目/身份隔离标识）
     * @param docKey 文档逻辑标识（如文件夹相对路径）
     * @param text   文档全文
     * @param source 来源说明，可为 null
     * @return 文档逻辑标识
     */
    public synchronized String ingest(String scope, String docKey, String text, String source) {
        String effectiveScope = requireScope(scope);
        Objects.requireNonNull(docKey, "docKey");
        String content = MemorySupport.normalizeContent(text);
        Long parsed = parseDocTime(docKey, content);
        long docTime = parsed != null ? parsed : System.currentTimeMillis();
        return ingestInternal(effectiveScope, docKey, content, source, docTime);
    }

    /**
     * 单文档入库（默认作用域），并显式指定文档时间（毫秒时间戳）。
     *
     * @param docKey  文档逻辑标识
     * @param text    文档全文
     * @param source  来源说明，可为 null
     * @param docTime 文档时间（毫秒时间戳）
     * @return 文档逻辑标识
     */
    public synchronized String ingest(String docKey, String text, String source, long docTime) {
        return ingest(DEFAULT_SCOPE, docKey, text, source, docTime);
    }

    /**
     * 单文档入库（指定作用域），并显式指定文档时间（毫秒时间戳）。
     *
     * @param scope   作用域（项目/身份隔离标识）
     * @param docKey  文档逻辑标识
     * @param text    文档全文
     * @param source  来源说明，可为 null
     * @param docTime 文档时间（毫秒时间戳）
     * @return 文档逻辑标识
     */
    public synchronized String ingest(String scope, String docKey, String text, String source, long docTime) {
        String effectiveScope = requireScope(scope);
        Objects.requireNonNull(docKey, "docKey");
        return ingestInternal(effectiveScope, docKey, MemorySupport.normalizeContent(text), source, docTime);
    }

    /**
     * 混合检索（默认作用域）：默认只返回 active 且未过期的知识点，向量近邻 + FTS5 BM25 经 RRF 融合后按文本指纹去重。
     *
     * @param query 查询文本
     * @param topK  返回条数上限
     * @return 按融合得分降序排列的命中列表
     */
    public synchronized List<KbHit> search(String query, int topK) {
        return search(query, topK, SearchOptions.defaults());
    }

    /**
     * 混合检索（可指定选项）：默认只返回 active 且未过期的知识点，向量近邻 + FTS5 BM25 经 RRF 融合后按文本指纹去重。
     *
     * @param query   查询文本
     * @param topK    返回条数上限
     * @param options 检索选项，不可为 null
     * @return 按融合得分降序排列的命中列表
     */
    public synchronized List<KbHit> search(String query, int topK, SearchOptions options) {
        Objects.requireNonNull(options, "options");
        if (query == null || query.isBlank() || topK <= 0) {
            return List.of();
        }
        String scope = options.scope();
        float[] queryVector = embeddingFunction.embed(query);
        checkDim(queryVector);
        long now = System.currentTimeMillis();
        int limit = Math.max(topK * 4, 20);
        List<Long> vectorIds = searchVector(scope, queryVector, limit, now);
        List<Long> ftsIds = searchFts(scope, query, limit);

        Map<Long, Double> scores = new LinkedHashMap<>();
        accumulateRrf(scores, vectorIds);
        accumulateRrf(scores, ftsIds);
        if (options.includeHistory()) {
            accumulateRrf(scores, searchHistoryIds(scope, query, limit));
        }
        if (options.expandGraph()) {
            // 种子只取「真正的头部命中」：若把整个候选池当种子，种子实体几乎覆盖整个知识库，扩展必然零增量
            List<Long> graphSeeds = scores.entrySet().stream()
                    .sorted(Map.Entry.<Long, Double>comparingByValue().reversed())
                    .limit(GRAPH_SEED_LIMIT)
                    .map(Map.Entry::getKey)
                    .toList();
            List<Long> graphIds = graphStore.expandGraphCandidateIds(scope, graphSeeds, limit, now);
            List<Long> extraIds = graphIds.stream().filter(id -> !scores.containsKey(id)).toList();
            accumulateGraphScores(scores, extraIds, limit);
        }

        List<RankedRow> ranked = new ArrayList<>();
        for (Map.Entry<Long, Double> entry : scores.entrySet().stream()
                .sorted(Map.Entry.<Long, Double>comparingByValue().reversed())
                .toList()) {
            ChunkRow row = options.includeHistory()
                    ? selectChunkRow(scope, entry.getKey(), now, true)
                    : selectChunkRow(scope, entry.getKey(), now, false);
            if (row == null || (!options.includeConflict() && row.conflict())) {
                continue;
            }
            if (row.authority() < options.minAuthority() || row.confidence() < options.minConfidence()) {
                continue;
            }
            ranked.add(new RankedRow(rankingScore(entry.getValue(), row.authority(), row.confidence()), row));
        }
        ranked.sort(Comparator.comparingDouble(RankedRow::score).reversed());
        Set<String> seenTextHashes = new HashSet<>();
        List<KbHit> hits = new ArrayList<>();
        for (RankedRow candidate : ranked) {
            if (hits.size() >= topK) {
                break;
            }
            ChunkRow row = candidate.row();
            if (!seenTextHashes.add(row.textHash())) {
                continue;
            }
            hits.add(new KbHit(row.id(), row.docKey(), row.text(), row.startOffset(), row.endOffset(),
                    row.lineStart(), row.lineEnd(), row.docTime(), row.status(), candidate.score(), row.conflict(),
                    row.scope(), row.authority(), row.confidence(), row.lastVerifiedAt()));
        }
        return hits;
    }

    /**
     * 确认知识点：置信度加 0.05（上限 1.0）并更新最近校验时间，仅对 active 知识点生效。
     *
     * @param chunkId 知识点主键
     * @return true 表示确认成功，false 表示知识点不存在或非 active
     */
    public synchronized boolean confirm(long chunkId) {
        Boolean result = transactionTemplate.execute(status -> {
            List<ChunkConfirmRow> rows = jdbcTemplate.query(
                    "SELECT id, scope, confidence FROM chunk WHERE id = ? AND status = 'active'",
                    (rs, rowNum) -> new ChunkConfirmRow(rs.getLong(1), rs.getString(2), rs.getDouble(3)),
                    chunkId);
            if (rows.isEmpty()) {
                return false;
            }
            ChunkConfirmRow row = rows.get(0);
            double confidence = Math.min(1.0d, row.confidence() + CONFIDENCE_STEP);
            long now = System.currentTimeMillis();
            jdbcTemplate.update("UPDATE chunk SET confidence = ?, last_verified_at = ? WHERE id = ?",
                    confidence, now, chunkId);
            recordEvent(row.scope(), ACTOR_API, ACTION_CHUNK_CONFIRMED, "chunk", String.valueOf(chunkId),
                    payload("confidence", confidence, "lastVerifiedAt", now));
            return true;
        });
        return Boolean.TRUE.equals(result);
    }

    /**
     * 按文档确认知识点：对该作用域该文档全部 active 知识点执行确认（置信度 +0.05，上限 1.0，更新最近校验时间）。
     *
     * @param scope  作用域
     * @param docKey 文档逻辑标识
     * @return 确认的知识点数量
     */
    public synchronized int confirmDoc(String scope, String docKey) {
        String effectiveScope = requireScope(scope);
        Objects.requireNonNull(docKey, "docKey");
        Integer count = transactionTemplate.execute(status -> {
            List<ChunkConfirmRow> rows = jdbcTemplate.query(
                    "SELECT id, scope, confidence FROM chunk WHERE scope = ? AND doc_key = ? "
                            + "AND status = 'active' ORDER BY id",
                    (rs, rowNum) -> new ChunkConfirmRow(rs.getLong(1), rs.getString(2), rs.getDouble(3)),
                    effectiveScope, docKey);
            long now = System.currentTimeMillis();
            for (ChunkConfirmRow row : rows) {
                double confidence = Math.min(1.0d, row.confidence() + CONFIDENCE_STEP);
                jdbcTemplate.update("UPDATE chunk SET confidence = ?, last_verified_at = ? WHERE id = ?",
                        confidence, now, row.id());
                recordEvent(effectiveScope, ACTOR_API, ACTION_CHUNK_CONFIRMED, "chunk", String.valueOf(row.id()),
                        payload("docKey", docKey, "confidence", confidence, "lastVerifiedAt", now));
            }
            return rows.size();
        });
        return count == null ? 0 : count;
    }

    /**
     * 设置文档权威度：更新该作用域该文档全部 active 知识点的 authority。
     *
     * @param scope     作用域
     * @param docKey    文档逻辑标识
     * @param authority 权威度（0~1）
     * @return 更新的活跃知识点数量
     */
    public synchronized int setAuthority(String scope, String docKey, double authority) {
        String effectiveScope = requireScope(scope);
        Objects.requireNonNull(docKey, "docKey");
        if (Double.isNaN(authority) || Double.isInfinite(authority) || authority < 0.0d || authority > 1.0d) {
            throw new IllegalArgumentException("authority 必须在 [0,1] 范围内");
        }
        Integer count = transactionTemplate.execute(status -> {
            int updated = jdbcTemplate.update(
                    "UPDATE chunk SET authority = ? WHERE scope = ? AND doc_key = ? AND status = 'active'",
                    authority, effectiveScope, docKey);
            if (updated > 0) {
                recordEvent(effectiveScope, ACTOR_API, ACTION_AUTHORITY_UPDATED, "doc", docKey,
                        payload("docKey", docKey, "authority", authority, "chunks", updated));
            }
            return updated;
        });
        return count == null ? 0 : count;
    }

    /**
     * 续期与恢复：重设文档及 active/expired 知识点的有效期（实际天数按文档当前平均置信度缩放，
     * 置信度 1.0 时与原语义一致）；ttlDays&lt;=0 清除有效期（永不过期）；
     * 已过期（expired）的文档与知识点恢复为 active 并重建向量/全文索引。
     *
     * @param scope   作用域
     * @param docKey  文档逻辑标识
     * @param ttlDays 有效期天数，小于等于 0 表示清除有效期
     * @return true 表示找到 active/expired 文档并完成续期，false 表示文档不存在或已不可续期
     */
    public synchronized boolean renew(String scope, String docKey, int ttlDays) {
        String effectiveScope = requireScope(scope);
        Objects.requireNonNull(docKey, "docKey");
        Boolean result = transactionTemplate.execute(status -> {
            List<RenewDocRow> docs = jdbcTemplate.query(
                    "SELECT id, status FROM doc WHERE scope = ? AND doc_key = ? "
                            + "AND status IN ('active', 'expired') ORDER BY id DESC LIMIT 1",
                    (rs, rowNum) -> new RenewDocRow(rs.getLong(1), rs.getString(2)), effectiveScope, docKey);
            if (docs.isEmpty()) {
                return false;
            }
            long docId = docs.get(0).id();
            long now = System.currentTimeMillis();
            Long validTo = ttlDays > 0
                    ? now + effectiveTtlDays(ttlDays, documentConfidence(docId)) * MILLIS_PER_DAY : null;
            if (validTo == null) {
                jdbcTemplate.update("UPDATE doc SET status = 'active', valid_to = NULL WHERE id = ?", docId);
            } else {
                jdbcTemplate.update("UPDATE doc SET status = 'active', valid_to = ? WHERE id = ?", validTo, docId);
            }
            List<RenewChunkRow> chunks = jdbcTemplate.query(
                    "SELECT id, status, text FROM chunk WHERE doc_id = ? AND status IN ('active', 'expired') ORDER BY id",
                    (rs, rowNum) -> new RenewChunkRow(rs.getLong(1), rs.getString(2), rs.getString(3)), docId);
            int restored = 0;
            for (RenewChunkRow chunk : chunks) {
                if (validTo == null) {
                    jdbcTemplate.update("UPDATE chunk SET status = 'active', valid_to = NULL WHERE id = ?", chunk.id());
                } else {
                    jdbcTemplate.update("UPDATE chunk SET status = 'active', valid_to = ? WHERE id = ?",
                            validTo, chunk.id());
                }
                if (!STATUS_ACTIVE.equals(chunk.status())) {
                    chunkLifecycle.removeIndexRows(List.of(chunk.id()));
                    float[] vector = embeddingFunction.embed(chunk.text());
                    checkDim(vector);
                    putVector(chunk.id(), vector);
                    jdbcTemplate.update("INSERT INTO chunk_fts(rowid, text) VALUES (?, ?)",
                            chunk.id(), chunk.text());
                    restored++;
                    recordEvent(effectiveScope, ACTOR_API, ACTION_CHUNK_RESTORED, "chunk", String.valueOf(chunk.id()),
                            payload("docKey", docKey, "validTo", validTo));
                }
            }
            recordEvent(effectiveScope, ACTOR_API, ACTION_DOC_RENEWED, "doc", String.valueOf(docId),
                    payload("docKey", docKey, "ttlDays", ttlDays, "validTo", validTo, "restoredChunks", restored));
            return true;
        });
        return Boolean.TRUE.equals(result);
    }

    /**
     * 置信度衰减：对空闲超过 1 天的 active 知识点按置信度半衰期衰减（下限 0.05），并推进衰减锚点。
     * 空闲锚点取 last_verified_at / decayed_at / created_at 的最大值，因此重复调用不会叠加衰减；
     * confidenceHalfLifeDays&lt;=0 时关闭。
     *
     * @param now 当前时间（毫秒时间戳）
     * @return 置信度实际发生变化的知识点数量
     */
    public synchronized int decayConfidence(long now) {
        if (confidenceHalfLifeDays <= 0) {
            return 0;
        }
        Integer changed = transactionTemplate.execute(status -> {
            List<DecayRow> rows = jdbcTemplate.query(
                    "SELECT id, scope, confidence, created_at, last_verified_at, decayed_at FROM chunk "
                            + "WHERE status = 'active' ORDER BY id",
                    (rs, rowNum) -> new DecayRow(rs.getLong(1), rs.getString(2), rs.getDouble(3), rs.getLong(4),
                            nullableLong(rs, 5), nullableLong(rs, 6)));
            long halfLifeMillis = confidenceHalfLifeDays * MILLIS_PER_DAY;
            int affected = 0;
            for (DecayRow row : rows) {
                long anchor = row.createdAt();
                if (row.lastVerifiedAt() != null) {
                    anchor = Math.max(anchor, row.lastVerifiedAt());
                }
                if (row.decayedAt() != null) {
                    anchor = Math.max(anchor, row.decayedAt());
                }
                long idleMillis = now - anchor;
                if (idleMillis < MILLIS_PER_DAY) {
                    continue;
                }
                double factor = Math.pow(0.5d, (double) idleMillis / halfLifeMillis);
                double next = Math.max(MIN_CONFIDENCE, Math.round(row.confidence() * factor * 10000d) / 10000d);
                jdbcTemplate.update("UPDATE chunk SET confidence = ?, decayed_at = ? WHERE id = ?",
                        next, now, row.id());
                if (next < row.confidence()) {
                    affected++;
                    recordEvent(row.scope(), ACTOR_SYSTEM, ACTION_CONFIDENCE_DECAYED, "chunk",
                            String.valueOf(row.id()), payload("confidence", next, "decayedAt", now,
                                    "idleDays", idleMillis / MILLIS_PER_DAY));
                }
            }
            return affected;
        });
        return changed == null ? 0 : changed;
    }

    /**
     * 文档当前平均置信度：取该文档 active/expired 知识点的置信度均值，无知识点时回退 defaultConfidence。
     *
     * @param docId 文档主键
     * @return 平均置信度（0~1）
     */
    private double documentConfidence(long docId) {
        Double avg = jdbcTemplate.query(
                "SELECT AVG(confidence) FROM chunk WHERE doc_id = ? AND status IN ('active', 'expired')",
                (rs, rowNum) -> {
                    double value = rs.getDouble(1);
                    return rs.wasNull() ? null : value;
                }, docId).stream().findFirst().orElse(null);
        return avg == null ? clampProbability(defaultConfidence) : clampProbability(avg);
    }

    /**
     * 显式覆盖（默认作用域）：把旧文档的全部 active 知识点置 superseded 并移出检索索引（软覆盖，可查历史）。
     *
     * @param oldDocKey 被覆盖的旧文档逻辑标识
     * @param newDocKey 覆盖方的新文档逻辑标识，可为 null
     * @return 旧文档是否存在 active 版本
     */
    public synchronized boolean supersede(String oldDocKey, String newDocKey) {
        return supersede(DEFAULT_SCOPE, oldDocKey, newDocKey);
    }

    /**
     * 显式覆盖（指定作用域）：把旧文档的全部 active 知识点置 superseded 并移出检索索引（软覆盖，可查历史）。
     *
     * @param scope     作用域（项目/身份隔离标识）
     * @param oldDocKey 被覆盖的旧文档逻辑标识
     * @param newDocKey 覆盖方的新文档逻辑标识，可为 null
     * @return 旧文档是否存在 active 版本
     */
    public synchronized boolean supersede(String scope, String oldDocKey, String newDocKey) {
        requireScope(scope);
        Objects.requireNonNull(oldDocKey, "oldDocKey");
        String effectiveScope = requireScope(scope);
        DocRef oldDoc = selectActiveDoc(effectiveScope, oldDocKey);
        if (oldDoc == null) {
            return false;
        }
        Long linkChunk = null;
        if (newDocKey != null) {
            DocRef newDoc = selectActiveDoc(effectiveScope, newDocKey);
            if (newDoc != null) {
                linkChunk = selectFirstActiveChunkId(newDoc.id());
            }
        }
        Long finalLinkChunk = linkChunk;
        transactionTemplate.executeWithoutResult(status -> {
            List<Long> oldChunkIds = selectActiveChunkIdsByDocId(oldDoc.id());
            chunkLifecycle.markSuperseded(oldChunkIds, finalLinkChunk);
            updateDocStatus(oldDoc.id(), STATUS_SUPERSEDED);
            for (Long chunkId : oldChunkIds) {
                recordEvent(effectiveScope, ACTOR_API, ACTION_CHUNK_SUPERSEDED, "chunk", String.valueOf(chunkId),
                        payload("docKey", oldDocKey, "newDocKey", newDocKey));
            }
            recordEvent(effectiveScope, ACTOR_API, ACTION_DOC_SUPERSEDED, "doc", String.valueOf(oldDoc.id()),
                    payload("docKey", oldDocKey, "newDocKey", newDocKey, "chunks", oldChunkIds.size()));
        });
        return true;
    }

    /**
     * 文件夹增量同步（默认作用域）：以相对路径作为 doc_key，相同内容指纹跳过，新文件/变更文件入库，
     * 磁盘上已消失的目录同步文档删除。文档时间解析优先使用 frontmatter / 文件名日期 / 正文日期，
     * 均无时回退到文件 mtime，再回退到入库时间。扫描时按文档时间升序处理，保证新结论覆盖旧结论。
     *
     * @param root 文档根目录
     * @return 同步结果统计
     */
    public synchronized SyncResult syncDirectory(Path root) {
        return syncDirectory(DEFAULT_SCOPE, root);
    }

    /**
     * 文件夹增量同步（指定作用域）：以相对路径作为 doc_key，相同内容指纹跳过，新文件/变更文件入库，
     * 磁盘上已消失的目录同步文档删除。文档时间解析优先使用 frontmatter / 文件名日期 / 正文日期，
     * 均无时回退到文件 mtime，再回退到入库时间。扫描时按文档时间升序处理，保证新结论覆盖旧结论。
     *
     * @param scope 作用域（项目/身份隔离标识）
     * @param root  文档根目录
     * @return 同步结果统计
     */
    public synchronized SyncResult syncDirectory(String scope, Path root) {
        requireScope(scope);
        Objects.requireNonNull(root, "root");
        String effectiveScope = requireScope(scope);
        Path base = root.toAbsolutePath().normalize();
        if (!Files.isDirectory(base)) {
            throw new IllegalArgumentException("目录不存在: " + base);
        }
        List<Path> files = new ArrayList<>();
        try (Stream<Path> stream = Files.walk(base)) {
            stream.filter(Files::isRegularFile)
                    .filter(path -> !isIgnored(base, path))
                    .forEach(files::add);
        } catch (IOException e) {
            log.error("扫描目录失败: {}", base, e);
            throw new UncheckedIOException("扫描目录失败: " + base, e);
        }
        List<FileTask> tasks = new ArrayList<>();
        Set<String> seenKeys = new HashSet<>();
        int skipped = 0;
        for (Path file : files) {
            String docKey = base.relativize(file).toString().replace('\\', '/');
            seenKeys.add(docKey);
            String content;
            try {
                content = MemorySupport.normalizeContent(Files.readString(file, StandardCharsets.UTF_8));
            } catch (IOException e) {
                log.error("读取文件失败，跳过: {}", file, e);
                continue;
            }
            String contentHash = MemorySupport.sha256(content);
            DocRef existing = selectActiveDoc(effectiveScope, docKey);
            if (existing != null && contentHash.equals(existing.contentHash())) {
                skipped++;
                continue;
            }
            Long parsed = parseDocTime(docKey, content);
            long docTime;
            if (parsed != null) {
                docTime = parsed;
            } else {
                try {
                    docTime = Files.getLastModifiedTime(file).toMillis();
                } catch (IOException e) {
                    log.error("读取文件修改时间失败: {}", file, e);
                    docTime = System.currentTimeMillis();
                }
            }
            tasks.add(new FileTask(docKey, content, docTime, existing != null));
        }
        tasks.sort(Comparator.comparingLong(FileTask::docTime));
        int added = 0;
        int updated = 0;
        for (FileTask task : tasks) {
            ingestInternal(effectiveScope, task.docKey(), task.content(), SOURCE_DIR, task.docTime());
            if (task.updated()) {
                updated++;
            } else {
                added++;
            }
        }
        int removed = 0;
        for (String key : selectSyncedDocKeys(effectiveScope)) {
            if (!seenKeys.contains(key) && delete(effectiveScope, key)) {
                removed++;
            }
        }
        return new SyncResult(added, updated, skipped, removed);
    }

    /**
     * 过期清理：把 valid_to 到期的文档与知识点置 expired 并移出检索索引（软状态，行保留）。
     *
     * @param now 当前时间（毫秒时间戳）
     * @return 本次置为 expired 的知识点数量
     */
    public synchronized int sweepExpired(long now) {
        Integer result = transactionTemplate.execute(status -> {
            int expired = 0;
            List<ScopedId> docs = jdbcTemplate.query(
                    "SELECT id, scope FROM doc WHERE status = 'active' AND valid_to IS NOT NULL AND valid_to <= ?",
                    (rs, rowNum) -> new ScopedId(rs.getLong(1), rs.getString(2)), now);
            for (ScopedId doc : docs) {
                List<Long> ids = selectActiveChunkIdsByDocId(doc.id());
                if (!ids.isEmpty()) {
                    chunkLifecycle.markExpired(ids);
                    expired += ids.size();
                    for (Long chunkId : ids) {
                        recordEvent(doc.scope(), ACTOR_SYSTEM, ACTION_CHUNK_EXPIRED, "chunk", String.valueOf(chunkId),
                                payload("docId", doc.id(), "reason", "ttl"));
                    }
                }
                updateDocStatus(doc.id(), STATUS_EXPIRED);
                recordEvent(doc.scope(), ACTOR_SYSTEM, ACTION_DOC_EXPIRED, "doc", String.valueOf(doc.id()),
                        payload("chunks", ids.size()));
            }
            List<ScopedId> chunks = jdbcTemplate.query(
                    "SELECT id, scope FROM chunk WHERE status = 'active' AND valid_to IS NOT NULL AND valid_to <= ?",
                    (rs, rowNum) -> new ScopedId(rs.getLong(1), rs.getString(2)), now);
            if (!chunks.isEmpty()) {
                chunkLifecycle.markExpired(chunks.stream().map(ScopedId::id).toList());
                expired += chunks.size();
                for (ScopedId chunk : chunks) {
                    recordEvent(chunk.scope(), ACTOR_SYSTEM, ACTION_CHUNK_EXPIRED, "chunk", String.valueOf(chunk.id()),
                            payload("reason", "ttl"));
                }
            }
            return expired;
        });
        return result == null ? 0 : result;
    }

    /**
     * 出处校验：校验文档/知识点快照指纹、知识点按偏移回链原文、索引一致性与磁盘源文件对账。
     *
     * @param root 可选的源文档根目录；传入时对账磁盘文件 hash（源已改未重新入库 / 源不存在）
     * @return 校验报告
     */
    public synchronized ProvenanceReport verifyProvenance(Path root) {
        return provenanceVerifier.verify(root);
    }

    /**
     * 时间线查询：按事件时间倒序（最近优先）返回指定作用域在时间区间内的事件。
     *
     * @param scope  作用域
     * @param fromTs 起始时间（含，毫秒时间戳）
     * @param toTs   结束时间（含，毫秒时间戳）
     * @param limit  返回条数上限
     * @return 事件列表，按时间倒序
     */
    public synchronized List<TimelineEvent> timeline(String scope, long fromTs, long toTs, int limit) {
        return eventLogStore.timeline(requireScope(scope), fromTs, toTs, limit);
    }

    /**
     * 最近事件：按事件时间倒序（最近优先）返回指定作用域的最新事件。
     *
     * @param scope 作用域
     * @param limit 返回条数上限
     * @return 事件列表，按时间倒序
     */
    public synchronized List<TimelineEvent> recentEvents(String scope, int limit) {
        return eventLogStore.recentEvents(requireScope(scope), limit);
    }

    /**
     * 待确认冲突列表（全部作用域）。
     *
     * @return 待确认冲突列表，按主键倒序
     */
    public synchronized List<ConflictEntry> listPendingConflicts() {
        return conflictStore.listPending();
    }

    /**
     * 待确认冲突列表（指定作用域）。
     *
     * @param scope 作用域
     * @return 待确认冲突列表，按主键倒序
     */
    public synchronized List<ConflictEntry> listPendingConflicts(String scope) {
        return conflictStore.listPending(requireScope(scope));
    }

    /**
     * 冲突记录列表（指定作用域）。
     *
     * @param scope           作用域
     * @param includeResolved 是否包含已裁决记录
     * @return 冲突记录列表，按主键倒序
     */
    public synchronized List<ConflictEntry> listConflicts(String scope, boolean includeResolved) {
        return conflictStore.listConflicts(requireScope(scope), includeResolved);
    }

    /**
     * 裁决冲突：支持 new_wins（旧知识点被覆盖）、old_wins（新知识点被覆盖）、keep_both（共存）。
     * 幂等：记录不存在或已裁决返回 false；非法策略抛 IllegalArgumentException。
     *
     * @param conflictId 冲突主键
     * @param policy     裁决策略（new_wins / old_wins / keep_both）
     * @param resolvedBy 裁决人
     * @return true 表示本次完成裁决，false 表示记录不存在或已裁决
     */
    public synchronized boolean resolveConflict(long conflictId, String policy, String resolvedBy) {
        return conflictStore.resolve(conflictId, policy, resolvedBy);
    }

    /**
     * 归档已过期知识点（使用当前时间）：把已过期超过 beforeDays 天的文档与知识点置 archived（软状态，行保留）。
     *
     * @param beforeDays 过期后需等待的天数，不能小于 0
     * @return 本次归档的知识点数量
     */
    public synchronized int archiveExpired(int beforeDays) {
        return archiveExpired(System.currentTimeMillis(), beforeDays);
    }

    /**
     * 归档已过期知识点（指定当前时间）：把已过期超过 beforeDays 天的文档与知识点置 archived（软状态，行保留）。
     *
     * @param now        当前时间（毫秒时间戳）
     * @param beforeDays 过期后需等待的天数，不能小于 0
     * @return 本次归档的知识点数量
     */
    public synchronized int archiveExpired(long now, int beforeDays) {
        if (beforeDays < 0) {
            throw new IllegalArgumentException("beforeDays 不能小于 0");
        }
        long threshold = now - beforeDays * MILLIS_PER_DAY;
        Integer archived = transactionTemplate.execute(status -> {
            int archivedChunks = 0;
            List<ScopedId> docs = jdbcTemplate.query(
                    "SELECT id, scope FROM doc WHERE status = 'expired' "
                            + "AND valid_to IS NOT NULL AND valid_to <= ?",
                    (rs, rowNum) -> new ScopedId(rs.getLong(1), rs.getString(2)), threshold);
            for (ScopedId doc : docs) {
                jdbcTemplate.update("UPDATE doc SET status = ? WHERE id = ?", STATUS_ARCHIVED, doc.id());
                recordEvent(doc.scope(), ACTOR_SYSTEM, ACTION_DOC_ARCHIVED, "doc", String.valueOf(doc.id()),
                        payload("beforeDays", beforeDays, "threshold", threshold));
            }
            List<ScopedId> chunks = jdbcTemplate.query(
                    "SELECT id, scope FROM chunk WHERE status = 'expired' "
                            + "AND valid_to IS NOT NULL AND valid_to <= ?",
                    (rs, rowNum) -> new ScopedId(rs.getLong(1), rs.getString(2)), threshold);
            if (!chunks.isEmpty()) {
                List<Long> chunkIds = chunks.stream().map(ScopedId::id).toList();
                chunkLifecycle.markArchived(chunkIds);
                for (ScopedId chunk : chunks) {
                    recordEvent(chunk.scope(), ACTOR_SYSTEM, ACTION_CHUNK_ARCHIVED, "chunk",
                            String.valueOf(chunk.id()), payload("beforeDays", beforeDays));
                }
                archivedChunks = chunks.size();
            }
            return archivedChunks;
        });
        return archived == null ? 0 : archived;
    }

    /**
     * 压缩归档（使用默认确定性抽取式摘要器）：把文档全部 active 知识点聚合为摘要，写成新文档
     * （doc_key = 原 docKey + '#compact'，source = 'compact'，doc_time 继承源文档，状态 active），
     * 原始知识点与源文档置 archived，并用 chunk_merge 记录摘要块到原始块的来源关系。
     *
     * @param scope    作用域
     * @param docKey   源文档逻辑标识
     * @param maxChars 摘要最大字符数，必须大于 0
     * @return 摘要文档逻辑标识；源文档不存在或无 active 知识点时返回 null
     */
    public synchronized String compact(String scope, String docKey, int maxChars) {
        return compact(scope, docKey, maxChars, null);
    }

    /**
     * 压缩归档（可注入摘要器）：把文档全部 active 知识点聚合为摘要，写成新文档
     * （doc_key = 原 docKey + '#compact'，source = 'compact'，doc_time 继承源文档，状态 active），
     * 原始知识点与源文档置 archived，并用 chunk_merge 记录摘要块到原始块的来源关系。
     * 摘要器返回空时回退默认确定性摘要器，结果超长会裁剪到 maxChars。
     *
     * @param scope      作用域
     * @param docKey     源文档逻辑标识
     * @param maxChars   摘要最大字符数，必须大于 0
     * @param summarizer 自定义摘要器，为 null 时使用默认确定性摘要器
     * @return 摘要文档逻辑标识；源文档不存在或无 active 知识点时返回 null
     */
    public synchronized String compact(String scope, String docKey, int maxChars, ChunkSummarizer summarizer) {
        String effectiveScope = requireScope(scope);
        Objects.requireNonNull(docKey, "docKey");
        if (maxChars <= 0) {
            throw new IllegalArgumentException("maxChars 必须大于 0");
        }
        return transactionTemplate.execute(status -> {
            DocRef sourceDoc = selectActiveDoc(effectiveScope, docKey);
            if (sourceDoc == null) {
                return null;
            }
            List<MergeChunkRow> sourceChunks = jdbcTemplate.query(
                    "SELECT id, text FROM chunk WHERE doc_id = ? AND status = 'active' ORDER BY ordinal, id",
                    (rs, rowNum) -> new MergeChunkRow(rs.getLong(1), rs.getString(2)), sourceDoc.id());
            if (sourceChunks.isEmpty()) {
                return null;
            }
            List<Long> sourceIds = sourceChunks.stream().map(MergeChunkRow::id).toList();
            List<String> sourceTexts = sourceChunks.stream().map(MergeChunkRow::text).toList();
            String summary = summarizer == null ? null : summarizer.summarize(sourceTexts);
            if (summary == null || summary.trim().isEmpty()) {
                summary = TextSupport.defaultSummarize(sourceTexts, maxChars);
            }
            summary = summary.trim();
            if (summary.isEmpty()) {
                return null;
            }
            if (summary.length() > maxChars) {
                summary = summary.substring(0, maxChars);
            }
            long now = System.currentTimeMillis();
            String summaryDocKey = docKey + COMPACT_DOC_SUFFIX;
            DocRef existingSummary = selectActiveDoc(effectiveScope, summaryDocKey);
            if (existingSummary != null) {
                List<Long> oldSummaryChunks = selectActiveChunkIdsByDocId(existingSummary.id());
                chunkLifecycle.markSuperseded(oldSummaryChunks, null);
                updateDocStatus(existingSummary.id(), STATUS_SUPERSEDED);
                recordEvent(effectiveScope, ACTOR_SYSTEM, ACTION_DOC_SUPERSEDED, "doc",
                        String.valueOf(existingSummary.id()),
                        payload("docKey", summaryDocKey, "reason", "recompacted"));
            }
            double summaryConfidence = resolveInitialConfidence(SOURCE_COMPACT, summary);
            Long validTo = resolveValidTo(SOURCE_COMPACT, summaryConfidence, now);
            long summaryDocId = insertDoc(effectiveScope, summaryDocKey, summary, MemorySupport.sha256(summary), SOURCE_COMPACT,
                    sourceDoc.docTime(), now, validTo, STATUS_ACTIVE);
            List<ChunkPiece> pieces = splitIntoChunks(summary);
            List<float[]> vectors = embedPieces(pieces);
            double summaryAuthority = parseAuthority(summary);
            List<Long> summaryChunkIds = new ArrayList<>(pieces.size());
            for (int i = 0; i < pieces.size(); i++) {
                long chunkId = insertChunk(effectiveScope, summaryDocId, summaryDocKey, i, pieces.get(i), STATUS_ACTIVE,
                        null, false, summaryAuthority, summaryConfidence, validTo, now);
                summaryChunkIds.add(chunkId);
                putVector(chunkId, vectors.get(i));
                jdbcTemplate.update("INSERT INTO chunk_fts(rowid, text) VALUES (?, ?)",
                        chunkId, pieces.get(i).text());
            }
            for (Long summaryChunkId : summaryChunkIds) {
                List<Object[]> mergeArgs = sourceIds.stream()
                        .map(sourceId -> new Object[]{summaryChunkId, sourceId}).toList();
                jdbcTemplate.batchUpdate(
                        "INSERT OR IGNORE INTO chunk_merge(summary_chunk_id, source_chunk_id) VALUES (?, ?)",
                        mergeArgs);
            }
            chunkLifecycle.markArchived(sourceIds);
            updateDocStatus(sourceDoc.id(), STATUS_ARCHIVED);
            for (Long sourceId : sourceIds) {
                recordEvent(effectiveScope, ACTOR_SYSTEM, ACTION_CHUNK_ARCHIVED, "chunk", String.valueOf(sourceId),
                        payload("docKey", docKey, "reason", "compacted"));
            }
            recordEvent(effectiveScope, ACTOR_SYSTEM, ACTION_DOC_ARCHIVED, "doc", String.valueOf(sourceDoc.id()),
                    payload("docKey", docKey, "reason", "compacted"));
            recordEvent(effectiveScope, ACTOR_SYSTEM, ACTION_DOC_COMPACTED, "doc", String.valueOf(summaryDocId),
                    payload("sourceDocKey", docKey, "sourceDocId", sourceDoc.id(),
                            "sourceChunks", sourceIds.size(), "summaryChunks", summaryChunkIds.size(),
                            "maxChars", maxChars));
            return summaryDocKey;
        });
    }

    /**
     * 查询压缩摘要知识点的原始来源块信息。
     *
     * @param summaryChunkId 摘要知识点主键
     * @return 原始来源块列表，按原始块主键升序；非摘要块返回空列表
     */
    public synchronized List<MergeSource> listMergeSources(long summaryChunkId) {
        return jdbcTemplate.query(
                "SELECT c.id, c.doc_key, c.status, c.start_offset, c.end_offset, c.line_start, c.line_end, c.text "
                        + "FROM chunk_merge m JOIN chunk c ON c.id = m.source_chunk_id "
                        + "WHERE m.summary_chunk_id = ? ORDER BY c.id",
                (rs, rowNum) -> new MergeSource(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getInt(4),
                        rs.getInt(5), rs.getInt(6), rs.getInt(7), rs.getString(8)),
                summaryChunkId);
    }

    /**
     * 新增或更新规则（同 scope 同 key 幂等 upsert，若已 archived 则重新置为 active）。
     *
     * @param scope    作用域
     * @param key      规则键，不能为空白
     * @param content  规则内容，不能为 null
     * @param category 规则类别，可为 null
     * @return 保存后的规则条目
     */
    public synchronized RuleEntry putRule(String scope, String key, String content, String category) {
        return ruleStore.putRule(requireScope(scope), key, content, category);
    }

    /**
     * 查询规则（同 scope 同 key，包含 archived 历史条目）。
     *
     * @param scope 作用域
     * @param key   规则键
     * @return 规则条目，不存在时返回 null
     */
    public synchronized RuleEntry getRule(String scope, String key) {
        return ruleStore.getRule(requireScope(scope), key);
    }

    /**
     * 列出作用域内的 active 规则。
     *
     * @param scope    作用域
     * @param category 规则类别，为 null 时返回该作用域全部 active 规则
     * @return 规则列表，按主键升序
     */
    public synchronized List<RuleEntry> listRules(String scope, String category) {
        return ruleStore.listRules(requireScope(scope), category);
    }

    /**
     * 软删除规则：将 active 规则置为 archived（行保留可追溯），并记录事件。
     *
     * @param scope 作用域
     * @param key   规则键
     * @return true 表示存在 active 规则并已归档，false 表示不存在或已归档
     */
    public synchronized boolean deleteRule(String scope, String key) {
        return ruleStore.deleteRule(requireScope(scope), key);
    }

    /**
     * 规则精确匹配：按空白/CJK/标点边界对文本做整词匹配（ASCII 大小写不敏感；纯 ASCII 键不命中更长词内的子串，
     * 含 CJK 的键按文本子串命中），命中结果按规则键长度降序、主键升序返回；不走向量、不入 chunk 索引。
     *
     * @param scope 作用域
     * @param text  待匹配文本
     * @return 命中的 active 规则列表
     */
    public synchronized List<RuleEntry> matchRules(String scope, String text) {
        return ruleStore.matchRules(requireScope(scope), text);
    }

    /**
     * 组装工作记忆上下文（默认作用域，使用当前时间）。
     *
     * @param query       查询文本
     * @param tokenBudget token 预算
     * @return 上下文包
     */
    public synchronized ContextBundle buildContext(String query, int tokenBudget) {
        return buildContext(DEFAULT_SCOPE, query, tokenBudget);
    }

    /**
     * 组装工作记忆上下文（指定作用域，使用当前时间）。
     *
     * @param scope       作用域
     * @param query       查询文本
     * @param tokenBudget token 预算
     * @return 上下文包
     */
    public synchronized ContextBundle buildContext(String scope, String query, int tokenBudget) {
        return buildContext(scope, query, tokenBudget, System.currentTimeMillis());
    }

    /**
     * 组装工作记忆上下文（指定作用域与当前时间）：
     * token 估算规则为 CJK 统一汉字区每字 1 token，其余非空白字符每 4 个 1 token（向上取整）；
     * 先精确匹配规则置顶，再用检索候选按“得分 * 新近度半衰期衰减(0.5^(ageDays/365)) * 冲突惩罚(冲突块 0.7)”排序，
     * 按预算顺序装入并带出处标记，超出预算时截断并置 truncated=true；
     * tokenBudget&lt;=0 或查询为空时返回空上下文（truncated=false）。
     *
     * @param scope       作用域
     * @param query       查询文本
     * @param tokenBudget token 预算
     * @param now         当前时间（毫秒时间戳），用于新近度衰减
     * @return 上下文包
     */
    public synchronized ContextBundle buildContext(String scope, String query, int tokenBudget, long now) {
        return contextBuilder.build(requireScope(scope), query, tokenBudget, now);
    }

    /**
     * 写入会话记忆 KV（同 scope/sessionKey/key 幂等 upsert）：精确匹配，不做向量化、不写 chunk 索引。
     * ttlSeconds 为 null 或小于等于 0 表示永不过期，否则 expires_at = 当前时间 + ttlSeconds*1000。
     * sessionKey 与 key 去除首尾空白后存储。
     *
     * @param scope      作用域
     * @param sessionKey 会话标识，不能为空白
     * @param key        KV 键，不能为空白
     * @param value      KV 值，不能为 null
     * @param ttlSeconds 有效期秒数，可为 null 或 &lt;=0（永不过期）
     * @return 写入后的会话值
     */
    public synchronized SessionValue putSessionValue(String scope, String sessionKey, String key,
                                                     String value, Long ttlSeconds) {
        return sessionStore.putSessionValue(requireScope(scope), sessionKey, key, value, ttlSeconds);
    }

    /**
     * 读取会话记忆 KV：已过期条目返回 null 并惰性删除该行。
     *
     * @param scope      作用域
     * @param sessionKey 会话标识
     * @param key        KV 键
     * @return 会话值；不存在或已过期时返回 null
     */
    public synchronized SessionValue getSessionValue(String scope, String sessionKey, String key) {
        return sessionStore.getSessionValue(requireScope(scope), sessionKey, key);
    }

    /**
     * 列出会话记忆 KV：按 kv_key 升序返回，过滤已过期条目。
     *
     * @param scope      作用域
     * @param sessionKey 会话标识
     * @return 未过期的会话值列表
     */
    public synchronized List<SessionValue> listSessionValues(String scope, String sessionKey) {
        return sessionStore.listSessionValues(requireScope(scope), sessionKey);
    }

    /**
     * 删除会话记忆 KV。
     *
     * @param scope      作用域
     * @param sessionKey 会话标识
     * @param key        KV 键
     * @return true 表示原本存在并已删除
     */
    public synchronized boolean deleteSessionValue(String scope, String sessionKey, String key) {
        return sessionStore.deleteSessionValue(requireScope(scope), sessionKey, key);
    }

    /**
     * 清理已过期的会话记忆 KV。
     *
     * @param now 当前时间（毫秒时间戳）
     * @return 本次清理的条目数量
     */
    public synchronized int sweepExpiredSessionValues(long now) {
        return sessionStore.sweepExpiredSessionValues(now);
    }

    /**
     * 带日志的混合检索：执行检索并将本次查询与命中的知识点主键列表写入 retrieval_log。
     * 检索选项为 null 时使用 SearchOptions.of(scope)；日志作用域固定使用参数 scope。
     *
     * @param scope   日志归属作用域
     * @param query   查询文本
     * @param topK    返回条数上限
     * @param options 检索选项，可为 null
     * @return 日志主键与命中列表
     */
    public synchronized SearchResponse searchWithLog(String scope, String query, int topK, SearchOptions options) {
        String effectiveScope = requireScope(scope);
        SearchOptions effectiveOptions = options == null ? SearchOptions.of(effectiveScope) : options;
        List<KbHit> hits = search(query, topK, effectiveOptions);
        List<Long> hitIds = hits.stream().map(KbHit::chunkId).toList();
        long logId = retrievalLogStore.insertLog(effectiveScope, query == null ? "" : query, hitIds,
                System.currentTimeMillis());
        return new SearchResponse(logId, hits);
    }

    /**
     * 记录检索反馈：更新使用的知识点主键列表与评分；为 null 的字段保持原值。
     *
     * @param logId        检索日志主键
     * @param usedChunkIds 实际使用的知识点主键列表，可为 null
     * @param rating       评分，可为 null
     * @return true 表示日志存在并已更新，false 表示日志不存在
     */
    public synchronized boolean recordFeedback(long logId, List<Long> usedChunkIds, Integer rating) {
        return retrievalLogStore.recordFeedback(logId, usedChunkIds, rating);
    }

    /**
     * 查询检索日志：按创建时间倒序、主键倒序返回指定作用域的日志。
     *
     * @param scope 作用域
     * @param limit 返回条数上限
     * @return 检索日志列表
     */
    public synchronized List<RetrievalLogEntry> listRetrievalLogs(String scope, int limit) {
        return retrievalLogStore.listLogs(requireScope(scope), limit);
    }

    /**
     * 检索效果评估：对每个样例执行检索，计算期望文档召回率与旧知识混入率并汇总平均。
     * expectedDocKeys 为空时单样例 recall 记 1.0；命中条目为空时 staleMixRate 记 0.0；
     * 样例列表为空时汇总平均值记 0.0。评估使用当前作用域的默认检索选项。
     *
     * @param scope 作用域
     * @param cases 评估样例列表，不可为 null
     * @param topK  每个样例的返回条数上限
     * @return 评估汇总报告
     */
    public synchronized EvalReport evaluate(String scope, List<EvalCase> cases, int topK) {
        String effectiveScope = requireScope(scope);
        Objects.requireNonNull(cases, "cases");
        List<EvalCaseResult> results = new ArrayList<>(cases.size());
        double recallSum = 0.0d;
        double staleSum = 0.0d;
        for (EvalCase evalCase : cases) {
            List<KbHit> hits = search(evalCase.query(), topK, SearchOptions.of(effectiveScope));
            Set<String> expected = evalCase.expectedDocKeys() == null
                    ? Set.of() : evalCase.expectedDocKeys();
            Set<String> stale = evalCase.staleDocKeys() == null
                    ? Set.of() : evalCase.staleDocKeys();
            Set<String> hitDocs = new LinkedHashSet<>();
            int staleCount = 0;
            for (KbHit hit : hits) {
                hitDocs.add(hit.docKey());
                if (stale.contains(hit.docKey())) {
                    staleCount++;
                }
            }
            double recall;
            if (expected.isEmpty()) {
                recall = 1.0d;
            } else {
                int matched = 0;
                for (String docKey : expected) {
                    if (hitDocs.contains(docKey)) {
                        matched++;
                    }
                }
                recall = (double) matched / expected.size();
            }
            double staleRate = hits.isEmpty() ? 0.0d : (double) staleCount / hits.size();
            recallSum += recall;
            staleSum += staleRate;
            results.add(new EvalCaseResult(evalCase.query(), recall, staleRate, new ArrayList<>(hitDocs)));
        }
        double avgRecall = cases.isEmpty() ? 0.0d : recallSum / cases.size();
        double avgStale = cases.isEmpty() ? 0.0d : staleSum / cases.size();
        return new EvalReport(cases.size(), avgRecall, avgStale, results);
    }

    /**
     * 显式将实体关联到知识点：实体不存在时自动创建；entityType 为 null 或空白时默认 concept。
     *
     * @param scope      作用域
     * @param chunkId    知识点主键
     * @param entityName 实体名称，不能为空白
     * @param entityType 实体类型，可为 null/空白（默认 concept）
     * @return true 表示关联成功，false 表示知识点不存在或作用域不匹配
     */
    public synchronized boolean addEntityToChunk(String scope, long chunkId, String entityName, String entityType) {
        return graphStore.addEntityToChunk(requireScope(scope), chunkId, entityName, entityType);
    }

    /**
     * 建立实体关系：实体不存在时自动创建 type='concept'；sourceChunkId 非空时必须存在且属于同作用域。
     *
     * @param scope         作用域
     * @param fromName      起点实体名称，不能为空白
     * @param relation      关系名，不能为空白
     * @param toName        终点实体名称，不能为空白
     * @param sourceChunkId 关系来源知识点主键，可为 null
     * @return 新建关系主键
     */
    public synchronized long relateEntities(String scope, String fromName, String relation, String toName,
                                            Long sourceChunkId) {
        return graphStore.relateEntities(requireScope(scope), fromName, relation, toName, sourceChunkId);
    }

    /**
     * 查询实体关联的活跃知识点主键列表：只返回 active 且未过期文档下的 active 知识点，按知识点主键升序。
     *
     * @param scope      作用域
     * @param entityName 实体名称，不能为空白
     * @param limit      返回条数上限
     * @return 关联的活跃知识点主键列表
     */
    public synchronized List<Long> relatedChunks(String scope, String entityName, int limit) {
        return graphStore.relatedChunks(requireScope(scope), entityName, limit);
    }

    /**
     * 查询实体的一跳关系邻居实体（双向关系，排除同名实体自身），按实体主键升序。
     *
     * @param scope      作用域
     * @param entityName 实体名称，不能为空白
     * @return 一跳关系邻居实体列表
     */
    public synchronized List<EntityEntry> relatedEntities(String scope, String entityName) {
        return graphStore.relatedEntities(requireScope(scope), entityName);
    }

    /**
     * 删除文档（默认作用域，含其全部历史版本）及其全部知识点与索引。
     *
     * @param docKey 文档逻辑标识
     * @return 文档原本是否存在
     */
    public synchronized boolean delete(String docKey) {
        return delete(DEFAULT_SCOPE, docKey);
    }

    /**
     * 删除文档（指定作用域，含其全部历史版本）及其全部知识点与索引。
     *
     * @param scope  作用域（项目/身份隔离标识）
     * @param docKey 文档逻辑标识
     * @return 文档原本是否存在
     */
    public synchronized boolean delete(String scope, String docKey) {
        requireScope(scope);
        Objects.requireNonNull(docKey, "docKey");
        String effectiveScope = requireScope(scope);
        List<Long> chunkIds = jdbcTemplate.queryForList(
                "SELECT id FROM chunk WHERE scope = ? AND doc_key = ?", Long.class, effectiveScope, docKey);
        Long docCount = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM doc WHERE scope = ? AND doc_key = ?", Long.class, effectiveScope, docKey);
        boolean existed = (docCount != null && docCount > 0) || !chunkIds.isEmpty();
        transactionTemplate.executeWithoutResult(status -> {
            chunkLifecycle.removeIndexRows(chunkIds);
            chunkLifecycle.obsoleteConflictsForChunks(chunkIds);
            graphStore.cleanupForChunks(chunkIds);
            deleteMergeRowsForChunks(chunkIds);
            jdbcTemplate.update("DELETE FROM chunk WHERE scope = ? AND doc_key = ?", effectiveScope, docKey);
            jdbcTemplate.update("DELETE FROM doc WHERE scope = ? AND doc_key = ?", effectiveScope, docKey);
            if (existed) {
                recordEvent(effectiveScope, ACTOR_API, ACTION_DOC_DELETED, "doc", docKey,
                        payload("docKey", docKey, "chunks", chunkIds.size()));
            }
        });
        return existed;
    }

    /**
     * 校验并规范化作用域参数。
     *
     * @param scope 作用域
     * @return 去除首尾空白后的作用域
     */
    private static String requireScope(String scope) {
        Objects.requireNonNull(scope, "scope");
        String trimmed = scope.trim();
        if (trimmed.isEmpty()) {
            throw new IllegalArgumentException("scope 不能为空");
        }
        return trimmed;
    }

    /**
     * 是否启用了 sqlite-vec vec0 加速索引。
     *
     * @return true 表示使用 vec0，false 表示使用 JVM 内余弦扫描
     */
    public boolean isVec0Enabled() {
        return vec0;
    }

    @Override
    public synchronized void close() {
        dataSource.close();
    }

    private String ingestInternal(String scope, String docKey, String content, String source, long docTime) {
        String contentHash = MemorySupport.sha256(content);
        double authority = parseAuthority(content);
        DocRef existing = selectActiveDoc(scope, docKey);
        if (existing != null && contentHash.equals(existing.contentHash())) {
            return docKey;
        }
        List<ChunkPiece> pieces = splitIntoChunks(content);
        List<float[]> vectors = embedPieces(pieces);
        List<String> declaredSupersedes = parseSupersedes(content);
        long now = System.currentTimeMillis();
        double docConfidence = resolveInitialConfidence(source, content);
        Long validTo = resolveValidTo(source, docConfidence, now);
        transactionTemplate.executeWithoutResult(status -> {
            if (existing != null && existing.docTime() > docTime) {
                // 同 scope 同 docKey 的旧时间文档后到：只保存为历史，不影响现有有效知识
                long staleDocId = insertDoc(scope, docKey, content, contentHash, source, docTime, now, validTo,
                        STATUS_SUPERSEDED);
                List<Long> staleChunkIds = new ArrayList<>(pieces.size());
                for (int i = 0; i < pieces.size(); i++) {
                    long staleChunkId = insertChunk(scope, staleDocId, docKey, i, pieces.get(i), STATUS_SUPERSEDED,
                            null, false, authority, docConfidence, validTo, now);
                    staleChunkIds.add(staleChunkId);
                }
                graphStore.linkEntitiesFromContent(scope, content, staleChunkIds, docKey);
                recordEvent(scope, ACTOR_SYSTEM, ACTION_DOC_STALE, "doc", String.valueOf(staleDocId),
                        payload("docKey", docKey, "source", source, "chunks", pieces.size(), "docTime", docTime));
                return;
            }
            int replacedChunks = 0;
            if (existing != null) {
                List<Long> previousChunkIds = selectActiveChunkIdsByDocId(existing.id());
                replacedChunks = previousChunkIds.size();
                chunkLifecycle.markSuperseded(previousChunkIds, null);
                updateDocStatus(existing.id(), STATUS_SUPERSEDED);
                for (Long oldId : previousChunkIds) {
                    recordEvent(scope, ACTOR_SYSTEM, ACTION_CHUNK_SUPERSEDED, "chunk", String.valueOf(oldId),
                            payload("docKey", docKey, "reason", "doc_replaced"));
                }
            }
            long docId = insertDoc(scope, docKey, content, contentHash, source, docTime, now, validTo, STATUS_ACTIVE);
            recordEvent(scope, ACTOR_SYSTEM, existing != null ? ACTION_DOC_UPDATED : ACTION_DOC_ADDED,
                    "doc", String.valueOf(docId),
                    payload("docKey", docKey, "source", source, "chunks", pieces.size(), "docTime", docTime,
                            "replacedChunks", replacedChunks));

            // 逐块匹配同作用域旧知识点：此时新文档的块尚未进入索引，只在旧 active 知识点之间判定
            List<MatchDecision> decisions = new ArrayList<>(pieces.size());
            for (int i = 0; i < pieces.size(); i++) {
                decisions.add(evaluate(scope, pieces.get(i), vectors.get(i), docTime));
            }

            List<Long> newChunkIds = new ArrayList<>(pieces.size());
            for (int i = 0; i < pieces.size(); i++) {
                MatchDecision decision = decisions.get(i);
                String chunkStatus = decision.newStale() ? STATUS_SUPERSEDED : STATUS_ACTIVE;
                boolean conflict = !decision.suspects().isEmpty();
                long chunkId = insertChunk(scope, docId, docKey, i, pieces.get(i), chunkStatus,
                        decision.supersededBy(), conflict, authority, docConfidence, validTo, now);
                newChunkIds.add(chunkId);
            }
            Set<Long> conflictFlagChunks = new HashSet<>();
            for (int i = 0; i < pieces.size(); i++) {
                MatchDecision decision = decisions.get(i);
                long newChunkId = newChunkIds.get(i);
                if (!decision.newStale()) {
                    putVector(newChunkId, vectors.get(i));
                    jdbcTemplate.update("INSERT INTO chunk_fts(rowid, text) VALUES (?, ?)",
                            newChunkId, pieces.get(i).text());
                }
                for (Long oldId : decision.supersedeIds()) {
                    chunkLifecycle.markSuperseded(List.of(oldId), newChunkId);
                    recordEvent(scope, ACTOR_SYSTEM, ACTION_CHUNK_SUPERSEDED, "chunk", String.valueOf(oldId),
                            payload("docKey", docKey, "newChunkId", newChunkId, "reason", "time_coverage"));
                }
                if (!decision.suspects().isEmpty()) {
                    List<Long> suspectIds = decision.suspects().stream().map(SuspectMatch::chunkId).toList();
                    markConflict(suspectIds);
                    for (SuspectMatch suspect : decision.suspects()) {
                        long conflictId = conflictStore.insertConflictIfAbsent(scope, newChunkId, suspect.chunkId(),
                                suspect.reason(), now);
                        if (conflictId > 0) {
                            conflictFlagChunks.add(newChunkId);
                            conflictFlagChunks.add(suspect.chunkId());
                            recordEvent(scope, ACTOR_SYSTEM, ACTION_CONFLICT_SUSPECT, "conflict",
                                    String.valueOf(conflictId),
                                    payload("docKey", docKey, "conflictId", conflictId, "newChunkId", newChunkId,
                                            "oldChunkId", suspect.chunkId()));
                        }
                    }
                }
            }
            for (Long newChunkId : newChunkIds) {
                chunkLifecycle.refreshConflictFlag(newChunkId);
            }
            for (Long chunkId : conflictFlagChunks) {
                chunkLifecycle.refreshConflictFlag(chunkId);
            }

            graphStore.linkEntitiesFromContent(scope, content, newChunkIds, docKey);

            // frontmatter 显式 supersedes 声明优先：直接覆盖同作用域点名的旧文档
            for (String oldDocKey : declaredSupersedes) {
                DocRef oldRef = selectActiveDoc(scope, oldDocKey);
                if (oldRef == null) {
                    continue;
                }
                Long linkChunk = newChunkIds.isEmpty() ? null : newChunkIds.get(0);
                List<Long> oldDocChunkIds = selectActiveChunkIdsByDocId(oldRef.id());
                chunkLifecycle.markSuperseded(oldDocChunkIds, linkChunk);
                updateDocStatus(oldRef.id(), STATUS_SUPERSEDED);
                for (Long oldId : oldDocChunkIds) {
                    recordEvent(scope, ACTOR_SYSTEM, ACTION_CHUNK_SUPERSEDED, "chunk", String.valueOf(oldId),
                            payload("docKey", oldDocKey, "newDocKey", docKey, "reason", "frontmatter_supersedes"));
                }
                recordEvent(scope, ACTOR_SYSTEM, ACTION_DOC_SUPERSEDED, "doc", String.valueOf(oldRef.id()),
                        payload("docKey", oldDocKey, "newDocKey", docKey, "chunks", oldDocChunkIds.size()));
            }
        });
        return docKey;
    }

    private long insertDoc(String scope, String docKey, String content, String contentHash, String source,
                           long docTime, long now, Long validTo, String status) {
        List<Long> ids = jdbcTemplate.query(
                "INSERT INTO doc(scope, doc_key, content, content_hash, source, doc_time, recorded_at, status, "
                        + "valid_to) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?) RETURNING id",
                ps -> {
                    ps.setString(1, scope);
                    ps.setString(2, docKey);
                    ps.setString(3, content);
                    ps.setString(4, contentHash);
                    ps.setString(5, source);
                    ps.setLong(6, docTime);
                    ps.setLong(7, now);
                    ps.setString(8, status);
                    if (validTo == null) {
                        ps.setNull(9, java.sql.Types.INTEGER);
                    } else {
                        ps.setLong(9, validTo);
                    }
                },
                (rs, rowNum) -> rs.getLong(1));
        if (ids.isEmpty()) {
            throw new IllegalStateException("插入 doc 未返回自增主键");
        }
        return ids.get(0);
    }

    private long insertChunk(String scope, long docId, String docKey, int ordinal, ChunkPiece piece, String status,
                             Long supersededBy, boolean conflict, double authority, double confidence,
                             Long validTo, long now) {
        List<Long> ids = jdbcTemplate.query(
                "INSERT INTO chunk(doc_id, scope, doc_key, ordinal, start_offset, end_offset, line_start, line_end, "
                        + "text, text_hash, status, superseded_by, suspect_conflict, authority, confidence, valid_to, "
                        + "created_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) RETURNING id",
                ps -> {
                    ps.setLong(1, docId);
                    ps.setString(2, scope);
                    ps.setString(3, docKey);
                    ps.setInt(4, ordinal);
                    ps.setInt(5, piece.start());
                    ps.setInt(6, piece.end());
                    ps.setInt(7, piece.lineStart());
                    ps.setInt(8, piece.lineEnd());
                    ps.setString(9, piece.text());
                    ps.setString(10, MemorySupport.sha256(piece.text()));
                    ps.setString(11, status);
                    if (supersededBy == null) {
                        ps.setNull(12, java.sql.Types.INTEGER);
                    } else {
                        ps.setLong(12, supersededBy);
                    }
                    ps.setInt(13, conflict ? 1 : 0);
                    ps.setDouble(14, authority);
                    ps.setDouble(15, confidence);
                    if (validTo == null) {
                        ps.setNull(16, java.sql.Types.INTEGER);
                    } else {
                        ps.setLong(16, validTo);
                    }
                    ps.setLong(17, now);
                },
                (rs, rowNum) -> rs.getLong(1));
        if (ids.isEmpty()) {
            throw new IllegalStateException("插入 chunk 未返回自增主键");
        }
        return ids.get(0);
    }

    private void updateDocStatus(long docId, String status) {
        jdbcTemplate.update("UPDATE doc SET status = ? WHERE id = ?", status, docId);
    }

    private void putVector(long chunkId, float[] vector) {
        byte[] bytes = encode(vector);
        jdbcTemplate.update("INSERT OR REPLACE INTO chunk_vec(chunk_id, embedding) VALUES (?, ?)", ps -> {
            ps.setLong(1, chunkId);
            ps.setBytes(2, bytes);
        });
        if (vec0) {
            jdbcTemplate.update("INSERT OR REPLACE INTO chunk_vec0(chunk_id, embedding) VALUES (?, ?)", ps -> {
                ps.setLong(1, chunkId);
                ps.setBytes(2, bytes);
            });
        }
    }

    private void markConflict(List<Long> chunkIds) {
        if (chunkIds.isEmpty()) {
            return;
        }
        jdbcTemplate.batchUpdate("UPDATE chunk SET suspect_conflict = 1 WHERE id = ? AND status = 'active'",
                chunkIds.stream().map(id -> new Object[]{id}).toList());
    }

    private List<float[]> embedPieces(List<ChunkPiece> pieces) {
        Map<String, float[]> embedded = new LinkedHashMap<>();
        List<float[]> vectors = new ArrayList<>(pieces.size());
        for (ChunkPiece piece : pieces) {
            String textHash = MemorySupport.sha256(piece.text());
            float[] vector = embedded.get(textHash);
            if (vector == null) {
                vector = embedWithReuse(piece.text(), textHash);
                embedded.put(textHash, vector);
            }
            vectors.add(vector);
        }
        return vectors;
    }

    private float[] embedWithReuse(String text, String textHash) {
        byte[] cached = selectVectorByTextHash(textHash);
        if (cached != null) {
            return decode(cached);
        }
        float[] vector = embeddingFunction.embed(text);
        checkDim(vector);
        return vector;
    }

    private void checkDim(float[] vector) {
        if (vector == null || vector.length != dim) {
            throw new IllegalArgumentException("embedding 维度不匹配, 期望=" + dim
                    + ", 实际=" + (vector == null ? "null" : vector.length));
        }
    }

    /**
     * 对单个新知识点做覆盖判定：混合检索找同作用域候选旧知识点，计算文本/向量相似度并分档。
     */
    private MatchDecision evaluate(String scope, ChunkPiece piece, float[] vector, long newDocTime) {
        long now = System.currentTimeMillis();
        List<Long> candidateIds = findCandidateIds(scope, piece.text(), vector, now);
        List<Long> supersedeIds = new ArrayList<>();
        SuspectMatch bestSuspect = null;
        double bestSuspectTextSim = -1.0d;
        double bestSuspectVecSim = -1.0d;
        OldChunk bestNewer = null;
        Set<String> pieceShingles = TextSupport.textShingles(piece.text());
        for (Long candidateId : candidateIds) {
            OldChunk old = selectOldChunk(scope, candidateId, now);
            if (old == null) {
                continue;
            }
            double textSim = TextSupport.jaccard(pieceShingles, TextSupport.textShingles(old.text()));
            double vecSim = cosine(vector, old.vector());
            boolean high = textSim >= matchHighThreshold;
            if (high) {
                if (old.docTime() > newDocTime) {
                    if (bestNewer == null || old.docTime() > bestNewer.docTime()) {
                        bestNewer = old;
                    }
                } else if (!supersedeIds.contains(old.id())) {
                    supersedeIds.add(old.id());
                }
            } else if (textSim >= matchLowThreshold || vecSim >= VECTOR_LOW_THRESHOLD) {
                // 一条新知识点只能是对一个旧结论的改写，其余兄弟候选只是「邻居」：只保留最相似的一条，避免一对多噪声
                if (bestSuspect == null || textSim > bestSuspectTextSim
                        || (textSim == bestSuspectTextSim && vecSim > bestSuspectVecSim)) {
                    bestSuspect = new SuspectMatch(old.id(),
                            String.format(Locale.ROOT, "textSim=%.3f;vecSim=%.3f", textSim, vecSim));
                    bestSuspectTextSim = textSim;
                    bestSuspectVecSim = vecSim;
                }
            }
        }
        if (bestNewer != null) {
            return new MatchDecision(true, bestNewer.id(), List.of(), List.of());
        }
        List<SuspectMatch> suspects = bestSuspect == null ? List.of() : List.of(bestSuspect);
        return new MatchDecision(false, null, supersedeIds, suspects);
    }

    private List<Long> findCandidateIds(String scope, String text, float[] vector, long now) {
        Set<Long> ids = new LinkedHashSet<>();
        if (vec0) {
            ids.addAll(queryVec0Scoped(scope, vector, CANDIDATE_LIMIT, now));
        } else {
            List<Long> vectorIds = searchRawVector(scope, vector, CANDIDATE_LIMIT, now);
            ids.addAll(vectorIds);
        }
        ids.addAll(searchFts(scope, text, CANDIDATE_LIMIT));
        return new ArrayList<>(ids);
    }

    private OldChunk selectOldChunk(String scope, long chunkId, long now) {
        String sql = "SELECT c.id, c.text, d.doc_time FROM chunk c JOIN doc d ON d.id = c.doc_id "
                + "WHERE c.id = ? AND c.status = 'active' "
                + "AND (c.valid_to IS NULL OR c.valid_to > ?) "
                + "AND (d.valid_to IS NULL OR d.valid_to > ?)"
                + (scope == null ? "" : " AND c.scope = ?");
        List<OldChunk> rows = scope == null
                ? jdbcTemplate.query(sql,
                (rs, rowNum) -> new OldChunk(rs.getLong(1), rs.getString(2), rs.getLong(3), new float[0]),
                chunkId, now, now)
                : jdbcTemplate.query(sql,
                (rs, rowNum) -> new OldChunk(rs.getLong(1), rs.getString(2), rs.getLong(3), new float[0]),
                chunkId, now, now, scope);
        if (rows.isEmpty()) {
            return null;
        }
        OldChunk row = rows.get(0);
        byte[] bytes = selectVectorByChunkId(chunkId);
        if (bytes == null) {
            return null;
        }
        return new OldChunk(row.id(), row.text(), row.docTime(), decode(bytes));
    }

    private byte[] selectVectorByChunkId(long chunkId) {
        List<byte[]> list = jdbcTemplate.query("SELECT embedding FROM chunk_vec WHERE chunk_id = ?",
                (rs, rowNum) -> rs.getBytes(1), chunkId);
        return list.isEmpty() ? null : list.get(0);
    }

    private List<Long> searchVector(String scope, float[] query, int limit, long now) {
        if (vec0) {
            return queryVec0Scoped(scope, query, limit, now);
        }
        return searchRawVector(scope, query, limit, now);
    }

    private List<Long> queryVec0Scoped(String scope, float[] query, int limit, long now) {
        int fetch = scope == null ? limit : Math.min(Math.max(limit * 8, 64), 2000);
        List<Long> ids = jdbcTemplate.query(
                "SELECT chunk_id FROM chunk_vec0 WHERE embedding MATCH ? AND k = ?",
                ps -> {
                    ps.setBytes(1, encode(query));
                    ps.setInt(2, fetch);
                },
                (rs, rowNum) -> rs.getLong(1));
        if (scope == null || ids.isEmpty() || !hasOtherScopes(scope)) {
            return ids.stream().limit(limit).toList();
        }
        StringBuilder placeholders = new StringBuilder();
        List<Object> args = new ArrayList<>();
        args.add(scope);
        args.add(now);
        args.add(now);
        for (int i = 0; i < ids.size(); i++) {
            if (i > 0) {
                placeholders.append(',');
            }
            placeholders.append('?');
            args.add(ids.get(i));
        }
        Set<Long> allowed = new HashSet<>(jdbcTemplate.query(
                "SELECT c.id FROM chunk c JOIN doc d ON d.id = c.doc_id WHERE c.scope = ? "
                        + "AND c.status = 'active' AND (c.valid_to IS NULL OR c.valid_to > ?) "
                        + "AND d.status = 'active' AND (d.valid_to IS NULL OR d.valid_to > ?) "
                        + "AND c.id IN (" + placeholders + ")",
                (rs, rowNum) -> rs.getLong(1), args.toArray()));
        return ids.stream().filter(allowed::contains).limit(limit).toList();
    }

    private boolean hasOtherScopes(String scope) {
        if (scope == null) {
            return false;
        }
        Long other = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM (SELECT 1 FROM chunk WHERE scope <> ? LIMIT 1) AS t", Long.class, scope);
        return other != null && other > 0;
    }

    private List<Long> searchRawVector(String scope, float[] query, int limit, long now) {
        String sql = "SELECT v.chunk_id, v.embedding FROM chunk_vec v JOIN chunk c ON c.id = v.chunk_id "
                + "WHERE c.status = 'active' AND (c.valid_to IS NULL OR c.valid_to > ?)"
                + (scope == null ? "" : " AND c.scope = ?");
        List<Scored> scored = scope == null
                ? jdbcTemplate.query(sql,
                (rs, rowNum) -> new Scored(rs.getLong(1), cosine(query, decode(rs.getBytes(2)))), now)
                : jdbcTemplate.query(sql,
                (rs, rowNum) -> new Scored(rs.getLong(1), cosine(query, decode(rs.getBytes(2)))), now, scope);
        return scored.stream()
                .sorted(Comparator.comparingDouble(Scored::similarity).reversed())
                .limit(limit)
                .map(Scored::chunkId)
                .toList();
    }

    private List<Long> searchFts(String scope, String query, int limit) {
        String match = toMatchExpression(query);
        if (match.isEmpty()) {
            return List.of();
        }
        try {
            if (scope == null || !hasOtherScopes(scope)) {
                return jdbcTemplate.query(
                        "SELECT rowid FROM chunk_fts WHERE chunk_fts MATCH ? ORDER BY bm25(chunk_fts) LIMIT ?",
                        (rs, rowNum) -> rs.getLong(1), match, limit);
            }
            return jdbcTemplate.query(
                    "SELECT rowid FROM chunk_fts WHERE chunk_fts MATCH ? "
                            + "AND rowid IN (SELECT id FROM chunk WHERE scope = ?) "
                            + "ORDER BY bm25(chunk_fts) LIMIT ?",
                    (rs, rowNum) -> rs.getLong(1), match, scope, limit);
        } catch (DataAccessException e) {
            log.error("FTS 关键词检索失败，本次退化为纯向量检索, query={}", query, e);
            return List.of();
        }
    }

    private List<Long> searchHistoryIds(String scope, String query, int limit) {
        String trimmed = query == null ? "" : query.trim();
        if (trimmed.isEmpty()) {
            return List.of();
        }
        StringBuilder sql = new StringBuilder("SELECT c.id FROM chunk c JOIN doc d ON d.id = c.doc_id "
                + "WHERE (c.status <> 'active' OR d.status <> 'active') ");
        List<Object> args = new ArrayList<>();
        if (scope != null) {
            sql.append("AND c.scope = ? ");
            args.add(scope);
        }
        sql.append("AND (");
        String[] terms = trimmed.split("\\s+");
        for (int i = 0; i < terms.length; i++) {
            if (i > 0) {
                sql.append(" OR ");
            }
            sql.append("c.text LIKE ?");
            args.add("%" + terms[i] + "%");
        }
        sql.append(") ORDER BY c.id DESC LIMIT ?");
        args.add(limit);
        return jdbcTemplate.query(sql.toString(), (rs, rowNum) -> rs.getLong(1), args.toArray());
    }

    private static String toMatchExpression(String query) {
        StringBuilder sb = new StringBuilder();
        for (String term : query.trim().split("\\s+")) {
            if (term.isEmpty()) {
                continue;
            }
            if (sb.length() > 0) {
                sb.append(" OR ");
            }
            sb.append('"').append(term.replace("\"", "\"\"")).append('"');
        }
        return sb.toString();
    }

    /**
     * 图谱扩展候选打分：以当前最佳种子分按 {@code GRAPH_EXPANSION_DECAY} 打折，并按相关度顺序轻微递减。
     * 单路 RRF 分与「直接命中（向量+FTS 双路）」不同量纲，直接累加 RRF 会被永远压在后面（图谱扩展形同失效）；
     * 用「最佳种子分 × 衰减」可保证图谱命中弱于直接命中，但强于弱直接命中。
     *
     * @param scores   得分表（就地更新）
     * @param extraIds 图谱扩展出来的新候选主键（已按相关度排序）
     * @param limit    候选上限（用于按序衰减）
     */
    private void accumulateGraphScores(Map<Long, Double> scores, List<Long> extraIds, int limit) {
        if (extraIds.isEmpty()) {
            return;
        }
        double bestSeed = 0.0d;
        for (double value : scores.values()) {
            bestSeed = Math.max(bestSeed, value);
        }
        double base = bestSeed * GRAPH_EXPANSION_DECAY;
        if (base <= 0.0d) {
            return;
        }
        for (int i = 0; i < extraIds.size(); i++) {
            double decay = Math.pow(GRAPH_RANK_DECAY, Math.min(i, limit));
            scores.put(extraIds.get(i), base * decay);
        }
    }

    private static void accumulateRrf(Map<Long, Double> scores, List<Long> ids) {
        for (int i = 0; i < ids.size(); i++) {
            scores.merge(ids.get(i), 1.0 / (RRF_K + i + 1), Double::sum);
        }
    }

    /**
     * 在 RRF 融合分上叠加权威度与置信度的小权重因子（(0.9+0.1*authority)*(0.9+0.1*confidence)），
     * 保证相关性仍主导排序。
     */
    private static double rankingScore(double baseScore, double authority, double confidence) {
        return baseScore * (0.9d + 0.1d * authority) * (0.9d + 0.1d * confidence);
    }

    /**
     * 计算入库有效期：source 精确匹配 ttlBySource 优先，否则回退 defaultTtlDays；<=0 表示不过期。
     */
    private Long resolveValidTo(String source, double confidence, long now) {
        int ttlDays = defaultTtlDays;
        if (source != null && ttlBySource.containsKey(source)) {
            Integer configured = ttlBySource.get(source);
            if (configured != null) {
                ttlDays = configured;
            }
        }
        if (ttlDays <= 0) {
            return null;
        }
        return now + effectiveTtlDays(ttlDays, confidence) * MILLIS_PER_DAY;
    }

    /**
     * 有效期天数按置信度缩放：高置信度拿满额 TTL，低置信度更早过期（confidence=1.0 时与原值一致，最小 1 天）。
     *
     * @param baseTtlDays 基础有效期天数（大于 0）
     * @param confidence  置信度（0~1，超出范围裁剪）
     * @return 生效的有效期天数
     */
    private static long effectiveTtlDays(int baseTtlDays, double confidence) {
        double clamped = clampProbability(confidence);
        return Math.max(1L, Math.round(baseTtlDays * clamped));
    }

    /**
     * 解析入库初始置信度：frontmatter {@code confidence} 优先，其次按 source 精确匹配 confidenceBySource，
     * 最后回退 defaultConfidence（默认 1.0）。
     *
     * @param source  来源说明，可为 null
     * @param content 归一化后的文档全文
     * @return 置信度（0~1）
     */
    private double resolveInitialConfidence(String source, String content) {
        Double declared = parseFrontmatterConfidence(content);
        if (declared != null) {
            return declared;
        }
        if (source != null && confidenceBySource.containsKey(source)) {
            Double configured = confidenceBySource.get(source);
            if (configured != null && !Double.isNaN(configured) && !Double.isInfinite(configured)) {
                return clampProbability(configured);
            }
        }
        return clampProbability(defaultConfidence);
    }

    /**
     * 解析 frontmatter 中的 confidence：缺失或无法解析返回 null，越界裁剪到 [0,1]。
     *
     * @param content 归一化后的文档全文
     * @return 置信度，未声明时返回 null
     */
    private static Double parseFrontmatterConfidence(String content) {
        String block = extractFrontmatterBlock(content);
        if (block == null) {
            return null;
        }
        for (String line : block.split("\n")) {
            int colon = line.indexOf(':');
            if (colon <= 0) {
                continue;
            }
            if (!"confidence".equalsIgnoreCase(line.substring(0, colon).trim())) {
                continue;
            }
            String value = line.substring(colon + 1).trim();
            if (value.length() >= 2) {
                char first = value.charAt(0);
                char last = value.charAt(value.length() - 1);
                if ((first == '"' && last == '"') || (first == '\'' && last == '\'')) {
                    value = value.substring(1, value.length() - 1).trim();
                }
            }
            try {
                double parsed = Double.parseDouble(value);
                if (Double.isNaN(parsed) || Double.isInfinite(parsed)) {
                    return null;
                }
                return clampProbability(parsed);
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    private static Long nullableLong(java.sql.ResultSet rs, int index) throws SQLException {
        long value = rs.getLong(index);
        return rs.wasNull() ? null : value;
    }

    private static double clampProbability(double value) {
        if (Double.isNaN(value) || Double.isInfinite(value)) {
            return 1.0d;
        }
        return Math.max(0.0d, Math.min(1.0d, value));
    }

    private static double requireProbability(double value, String name) {
        if (Double.isNaN(value) || Double.isInfinite(value) || value < 0.0d || value > 1.0d) {
            throw new IllegalArgumentException(name + " 必须在 [0,1] 范围内");
        }
        return value;
    }

    /**
     * 默认确定性抽取式摘要器：按句子切分后以词元 3-gram 频率评分，高分优先选入并返回原文顺序拼接，
     * 保证输出非空且不超过 maxChars。
     */
    /**
     * 解析 frontmatter 中的 authority（0~1）：超出范围裁剪到 [0,1]，无法解析或缺失时默认为 1.0。
     */
    private static double parseAuthority(String content) {
        String block = extractFrontmatterBlock(content);
        if (block == null) {
            return 1.0d;
        }
        for (String line : block.split("\n")) {
            int colon = line.indexOf(':');
            if (colon <= 0) {
                continue;
            }
            if (!"authority".equalsIgnoreCase(line.substring(0, colon).trim())) {
                continue;
            }
            String value = line.substring(colon + 1).trim();
            if (value.length() >= 2) {
                char first = value.charAt(0);
                char last = value.charAt(value.length() - 1);
                if ((first == '"' && last == '"') || (first == '\'' && last == '\'')) {
                    value = value.substring(1, value.length() - 1).trim();
                }
            }
            try {
                double parsed = Double.parseDouble(value);
                if (Double.isNaN(parsed) || Double.isInfinite(parsed)) {
                    return 1.0d;
                }
                return Math.max(0.0d, Math.min(1.0d, parsed));
            } catch (NumberFormatException ignored) {
                return 1.0d;
            }
        }
        return 1.0d;
    }

    private DocRef selectActiveDoc(String scope, String docKey) {
        List<DocRef> list = jdbcTemplate.query(
                "SELECT id, content_hash, doc_time FROM doc WHERE scope = ? AND doc_key = ? "
                        + "AND status = 'active' ORDER BY id DESC LIMIT 1",
                (rs, rowNum) -> new DocRef(rs.getLong(1), rs.getString(2), rs.getLong(3)), scope, docKey);
        return list.isEmpty() ? null : list.get(0);
    }

    private List<Long> selectActiveChunkIdsByDocId(long docId) {
        return jdbcTemplate.queryForList(
                "SELECT id FROM chunk WHERE doc_id = ? AND status = 'active' ORDER BY id", Long.class, docId);
    }

    private Long selectFirstActiveChunkId(long docId) {
        List<Long> ids = jdbcTemplate.queryForList(
                "SELECT id FROM chunk WHERE doc_id = ? AND status = 'active' ORDER BY ordinal, id LIMIT 1",
                Long.class, docId);
        return ids.isEmpty() ? null : ids.get(0);
    }

    private byte[] selectVectorByTextHash(String textHash) {
        List<byte[]> list = jdbcTemplate.query(
                "SELECT v.embedding FROM chunk c JOIN chunk_vec v ON v.chunk_id = c.id "
                        + "WHERE c.text_hash = ? AND c.status = 'active' LIMIT 1",
                (rs, rowNum) -> rs.getBytes(1), textHash);
        return list.isEmpty() ? null : list.get(0);
    }

    private ChunkRow selectChunkRow(String scope, long chunkId, long now, boolean includeHistory) {
        String columns = "SELECT c.id, c.doc_key, c.scope, c.text, c.text_hash, c.start_offset, c.end_offset, "
                + "c.line_start, c.line_end, c.status, c.suspect_conflict, d.doc_time, c.authority, c.confidence, "
                + "c.last_verified_at FROM chunk c JOIN doc d ON d.id = c.doc_id WHERE c.id = ? ";
        String scopeCondition = scope == null ? "" : " AND c.scope = ?";
        List<ChunkRow> list;
        if (includeHistory) {
            String sql = columns + "AND (c.status <> 'active' OR d.status <> 'active')" + scopeCondition;
            list = scope == null
                    ? jdbcTemplate.query(sql, (rs, rowNum) -> mapChunkRow(rs), chunkId)
                    : jdbcTemplate.query(sql, (rs, rowNum) -> mapChunkRow(rs), chunkId, scope);
        } else {
            String sql = columns
                    + "AND c.status = 'active' AND (c.valid_to IS NULL OR c.valid_to > ?) "
                    + "AND d.status = 'active' AND (d.valid_to IS NULL OR d.valid_to > ?)" + scopeCondition;
            list = scope == null
                    ? jdbcTemplate.query(sql, (rs, rowNum) -> mapChunkRow(rs), chunkId, now, now)
                    : jdbcTemplate.query(sql, (rs, rowNum) -> mapChunkRow(rs), chunkId, now, now, scope);
        }
        return list.isEmpty() ? null : list.get(0);
    }

    private static ChunkRow mapChunkRow(ResultSet rs) throws SQLException {
        long verifiedAt = rs.getLong(15);
        Long lastVerifiedAt = rs.wasNull() ? null : verifiedAt;
        return new ChunkRow(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5),
                rs.getInt(6), rs.getInt(7), rs.getInt(8), rs.getInt(9), rs.getString(10),
                rs.getInt(11) == 1, rs.getLong(12), rs.getDouble(13), rs.getDouble(14), lastVerifiedAt);
    }

    /**
     * 词元 3-gram Jaccard 相似度，用于判定两个知识点是否表达同一结论。
     * 词元为小写英文单词/数字/下划线串或单个汉字。
     */
    /**
     * 解析 frontmatter 中的 supersedes 声明：逗号/分号分隔或 YAML 列表。
     */
    private static List<String> parseSupersedes(String content) {
        String block = extractFrontmatterBlock(content);
        if (block == null) {
            return List.of();
        }
        List<String> result = new ArrayList<>();
        boolean inList = false;
        for (String line : block.split("\n")) {
            String trimmed = line.trim();
            if (inList) {
                if (trimmed.startsWith("-")) {
                    addSupersedeKey(result, trimmed.substring(1));
                    continue;
                }
                inList = false;
            }
            int colon = trimmed.indexOf(':');
            if (colon <= 0) {
                continue;
            }
            if (!"supersedes".equalsIgnoreCase(trimmed.substring(0, colon).trim())) {
                continue;
            }
            String value = trimmed.substring(colon + 1).trim();
            if (value.isEmpty()) {
                inList = true;
            } else {
                for (String part : value.replace("[", "").replace("]", "").split("[,;]")) {
                    addSupersedeKey(result, part);
                }
            }
        }
        return result;
    }

    private static void addSupersedeKey(List<String> result, String raw) {
        String value = raw.trim();
        if (value.length() >= 2) {
            char first = value.charAt(0);
            char last = value.charAt(value.length() - 1);
            if ((first == '"' && last == '"') || (first == '\'' && last == '\'')) {
                value = value.substring(1, value.length() - 1).trim();
            }
        }
        if (!value.isEmpty() && !result.contains(value)) {
            result.add(value);
        }
    }

    private static String extractFrontmatterBlock(String content) {
        return FrontmatterSupport.extractFrontmatterBlock(content);
    }

    /**
     * 统一换行符为 \n，作为原文快照保存。
     */
    /**
     * 切块：按 chunkSize 上限尽量在换行处断开，记录每块在原文中的偏移与行号。
     */
    private List<ChunkPiece> splitIntoChunks(String content) {
        List<int[]> ranges = new ArrayList<>();
        int length = content.length();
        int cursor = 0;
        while (cursor < length) {
            while (cursor < length && Character.isWhitespace(content.charAt(cursor))) {
                cursor++;
            }
            if (cursor >= length) {
                break;
            }
            int start = cursor;
            int hardEnd = Math.min(length, start + chunkSize);
            int end = hardEnd;
            if (hardEnd < length) {
                int nl = content.lastIndexOf('\n', hardEnd - 1);
                if (nl > start) {
                    end = nl;
                }
            }
            while (end > start && Character.isWhitespace(content.charAt(end - 1))) {
                end--;
            }
            if (end <= start) {
                end = hardEnd;
            }
            ranges.add(new int[]{start, end});
            cursor = end;
        }
        List<ChunkPiece> pieces = new ArrayList<>(ranges.size());
        int line = 1;
        int pos = 0;
        for (int[] range : ranges) {
            int start = range[0];
            int end = range[1];
            for (; pos < start; pos++) {
                if (content.charAt(pos) == '\n') {
                    line++;
                }
            }
            int startLine = line;
            for (; pos < end; pos++) {
                if (content.charAt(pos) == '\n') {
                    line++;
                }
            }
            pieces.add(new ChunkPiece(start, end, startLine, line, content.substring(start, end)));
        }
        return pieces;
    }

    /**
     * 解析文档时间：frontmatter > 文件名日期前缀 > 正文开头日期，均无返回 null。
     */
    private static Long parseDocTime(String docKey, String content) {
        Long frontmatterTime = parseFrontmatterTime(content);
        if (frontmatterTime != null) {
            return frontmatterTime;
        }
        Long filenameTime = parseFilenameDate(docKey);
        if (filenameTime != null) {
            return filenameTime;
        }
        return parseHeaderDate(content);
    }

    private static Long parseFrontmatterTime(String content) {
        String block = extractFrontmatterBlock(content);
        if (block == null) {
            return null;
        }
        Map<String, String> fields = new LinkedHashMap<>();
        for (String line : block.split("\n")) {
            int colon = line.indexOf(':');
            if (colon <= 0) {
                continue;
            }
            fields.putIfAbsent(line.substring(0, colon).trim().toLowerCase(Locale.ROOT),
                    line.substring(colon + 1).trim());
        }
        for (String key : List.of("updated_at", "updated", "last_updated", "timestamp", "time", "date")) {
            String raw = fields.get(key);
            if (raw != null && !raw.isEmpty()) {
                Long time = parseDateTime(raw);
                if (time != null) {
                    return time;
                }
            }
        }
        return null;
    }

    private static Long parseFilenameDate(String docKey) {
        int slash = docKey.lastIndexOf('/');
        String name = slash >= 0 ? docKey.substring(slash + 1) : docKey;
        Matcher matcher = FILENAME_DATE.matcher(name);
        if (!matcher.find()) {
            return null;
        }
        try {
            LocalDate date = LocalDate.of(Integer.parseInt(matcher.group(1)),
                    Integer.parseInt(matcher.group(2)), Integer.parseInt(matcher.group(3)));
            return date.atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli();
        } catch (DateTimeException ignored) {
            return null;
        }
    }

    private static Long parseHeaderDate(String content) {
        int limit = Math.min(content.length(), 500);
        Matcher matcher = HEADER_DATE.matcher(content.substring(0, limit));
        if (!matcher.find()) {
            return null;
        }
        try {
            int hour = matcher.group(4) == null ? 0 : Integer.parseInt(matcher.group(4));
            int minute = matcher.group(5) == null ? 0 : Integer.parseInt(matcher.group(5));
            int second = matcher.group(6) == null ? 0 : Integer.parseInt(matcher.group(6));
            LocalDateTime time = LocalDateTime.of(Integer.parseInt(matcher.group(1)),
                    Integer.parseInt(matcher.group(2)), Integer.parseInt(matcher.group(3)), hour, minute, second);
            return time.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
        } catch (DateTimeException ignored) {
            return null;
        }
    }

    private static Long parseDateTime(String raw) {
        String value = raw.trim();
        if (value.length() >= 2) {
            char first = value.charAt(0);
            char last = value.charAt(value.length() - 1);
            if ((first == '"' && last == '"') || (first == '\'' && last == '\'')) {
                value = value.substring(1, value.length() - 1).trim();
            }
        }
        if (value.isEmpty()) {
            return null;
        }
        try {
            return Instant.parse(value).toEpochMilli();
        } catch (DateTimeParseException ignored) {
            // 尝试下一个格式
        }
        try {
            return OffsetDateTime.parse(value).toInstant().toEpochMilli();
        } catch (DateTimeParseException ignored) {
            // 尝试下一个格式
        }
        try {
            return LocalDateTime.parse(value).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
        } catch (DateTimeParseException ignored) {
            // 尝试下一个格式
        }
        for (DateTimeFormatter formatter : List.of(
                DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"),
                DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"),
                DateTimeFormatter.ofPattern("yyyy/MM/dd HH:mm:ss"),
                DateTimeFormatter.ofPattern("yyyy/MM/dd HH:mm"))) {
            try {
                return LocalDateTime.parse(value, formatter).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
            } catch (DateTimeParseException ignored) {
                // 尝试下一个格式
            }
        }
        for (DateTimeFormatter formatter : List.of(
                DateTimeFormatter.ofPattern("yyyy-MM-dd"),
                DateTimeFormatter.ofPattern("yyyy/MM/dd"),
                DateTimeFormatter.ofPattern("yyyy年M月d日"))) {
            try {
                return LocalDate.parse(value, formatter).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli();
            } catch (DateTimeParseException ignored) {
                // 尝试下一个格式
            }
        }
        return null;
    }

    private static boolean probeVecExtension(String jdbcUrl, Path extension) {
        if (extension == null) {
            return false;
        }
        if (!Files.isRegularFile(extension)) {
            log.error("sqlite-vec 扩展文件不存在，使用 JVM 余弦扫描: {}", extension);
            return false;
        }
        SQLiteConfig config = new SQLiteConfig();
        config.enableLoadExtension(true);
        config.setBusyTimeout(5000);
        try (Connection connection = DriverManager.getConnection(jdbcUrl, config.toProperties());
             Statement st = connection.createStatement()) {
            st.execute("SELECT load_extension('" + extension.toString().replace("'", "''") + "')");
            try (ResultSet rs = st.executeQuery("SELECT vec_version()")) {
                if (rs.next()) {
                    log.info("sqlite-vec 扩展加载成功, version={}", rs.getString(1));
                    return true;
                }
            }
            log.error("sqlite-vec 扩展已加载但 vec_version() 无返回值，使用 JVM 余弦扫描");
            return false;
        } catch (SQLException e) {
            log.error("sqlite-vec 扩展加载失败，使用 JVM 余弦扫描, path={}", extension, e);
            return false;
        }
    }

    private static HikariDataSource createDataSource(String jdbcUrl, Path extension, boolean vec0) {
        SQLiteConfig sqliteConfig = new SQLiteConfig();
        sqliteConfig.enforceForeignKeys(true);
        sqliteConfig.setBusyTimeout(5000);
        sqliteConfig.enableLoadExtension(vec0);

        HikariConfig hikari = new HikariConfig();
        hikari.setPoolName("knowledge-memory");
        hikari.setDriverClassName("org.sqlite.JDBC");
        hikari.setJdbcUrl(jdbcUrl);
        hikari.setMaximumPoolSize(1);
        hikari.setMinimumIdle(1);
        hikari.setDataSourceProperties(sqliteConfig.toProperties());
        if (vec0) {
            String path = extension.toString().replace("'", "''");
            hikari.setConnectionInitSql("SELECT load_extension('" + path + "')");
        }
        return new HikariDataSource(hikari);
    }

    private static boolean isIgnored(Path base, Path file) {
        Path relative = base.relativize(file);
        int count = relative.getNameCount();
        for (int i = 0; i < count; i++) {
            String name = relative.getName(i).toString();
            if (name.startsWith(".")) {
                return true;
            }
            if (i < count - 1 && IGNORED_DIRS.contains(name)) {
                return true;
            }
        }
        String fileName = relative.getFileName().toString().toLowerCase(Locale.ROOT);
        int dot = fileName.lastIndexOf('.');
        if (dot < 0 || !SUPPORTED_EXTENSIONS.contains(fileName.substring(dot))) {
            return true;
        }
        try {
            return Files.size(file) > MAX_FILE_SIZE;
        } catch (IOException e) {
            log.error("读取文件大小失败: {}", file, e);
            return true;
        }
    }

    private List<String> selectSyncedDocKeys(String scope) {
        return jdbcTemplate.queryForList(
                "SELECT DISTINCT doc_key FROM doc WHERE scope = ? AND status = 'active' AND source = ?",
                String.class, scope, SOURCE_DIR);
    }

    private void deleteMergeRowsForChunks(List<Long> chunkIds) {
        if (chunkIds.isEmpty()) {
            return;
        }
        jdbcTemplate.batchUpdate("DELETE FROM chunk_merge WHERE summary_chunk_id = ? OR source_chunk_id = ?",
                chunkIds.stream().map(id -> new Object[]{id, id}).toList());
    }

    private void recordEvent(String scope, String actor, String action, String targetType, String targetId,
                             String payload) {
        eventLogStore.record(scope, actor, action, targetType, targetId, payload);
    }

    private static String payload(Object... pairs) {
        return EventLogStore.payload(pairs);
    }

    private static byte[] encode(float[] vector) {
        ByteBuffer buffer = ByteBuffer.allocate(vector.length * Float.BYTES).order(ByteOrder.LITTLE_ENDIAN);
        buffer.asFloatBuffer().put(vector);
        return buffer.array();
    }

    private static float[] decode(byte[] bytes) {
        if (bytes == null || bytes.length == 0) {
            return new float[0];
        }
        ByteBuffer buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        float[] vector = new float[bytes.length / Float.BYTES];
        buffer.asFloatBuffer().get(vector);
        return vector;
    }

    private static double cosine(float[] a, float[] b) {
        int n = Math.min(a.length, b.length);
        double dot = 0;
        double normA = 0;
        double normB = 0;
        for (int i = 0; i < n; i++) {
            dot += a[i] * b[i];
            normA += a[i] * a[i];
            normB += b[i] * b[i];
        }
        if (normA == 0 || normB == 0) {
            return 0;
        }
        return dot / (Math.sqrt(normA) * Math.sqrt(normB));
    }

    /**
     * 带相似度的块主键。
     *
     * @param chunkId    块主键
     * @param similarity 余弦相似度
     */
    private record Scored(long chunkId, double similarity) {
    }

    /**
     * active 文档版本引用。
     *
     * @param id          文档版本主键
     * @param contentHash 内容指纹
     * @param docTime     文档时间
     */
    private record DocRef(long id, String contentHash, long docTime) {
    }

    /**
     * 旧知识点及其向量。
     *
     * @param id      块主键
     * @param text    块文本
     * @param docTime 文档时间
     * @param vector  向量
     */
    private record OldChunk(long id, String text, long docTime, float[] vector) {
    }

    /**
     * 疑似冲突的旧知识点匹配。
     *
     * @param chunkId 旧知识点主键
     * @param reason  判定原因（包含相似度关键值）
     */
    private record SuspectMatch(long chunkId, String reason) {
    }


    /**
     * 新知识点的匹配判定结果。
     *
     * @param newStale     新知识点是否过时（被更新版本覆盖）
     * @param supersededBy 新知识点过时时的覆盖方块主键
     * @param supersedeIds 需要被覆盖的旧知识点主键
     * @param suspects     疑似冲突的旧知识点匹配列表
     */
    private record MatchDecision(boolean newStale, Long supersededBy, List<Long> supersedeIds,
                                 List<SuspectMatch> suspects) {
    }

    /**
     * 带作用域的记录主键。
     *
     * @param id    记录主键
     * @param scope 作用域
     */
    private record ScopedId(long id, String scope) {
    }

    /**
     * 排序后的候选行。
     *
     * @param score 加权后的融合得分
     * @param row   知识点行
     */
    private record RankedRow(double score, ChunkRow row) {
    }

    /**
     * 确认操作用的知识点行。
     *
     * @param id         知识点主键
     * @param scope      所属作用域
     * @param confidence 当前置信度
     */
    /**
     * 置信度衰减扫描行。
     *
     * @param id             知识点主键
     * @param scope          作用域
     * @param confidence     当前置信度
     * @param createdAt      创建时间
     * @param lastVerifiedAt 最近确认时间，可为 null
     * @param decayedAt      最近一次衰减时间，可为 null
     */
    private record DecayRow(long id, String scope, double confidence, long createdAt,
                            Long lastVerifiedAt, Long decayedAt) {
    }

    private record ChunkConfirmRow(long id, String scope, double confidence) {
    }

    /**
     * 续期操作的文档行。
     *
     * @param id     文档版本主键
     * @param status 文档状态
     */
    private record RenewDocRow(long id, String status) {
    }

    /**
     * 续期操作的知识点行。
     *
     * @param id     知识点主键
     * @param status 知识点状态
     * @param text   知识点文本
     */
    private record RenewChunkRow(long id, String status, String text) {
    }


    /**
     * 切块结果。
     *
     * @param start     起始字符偏移（含）
     * @param end       结束字符偏移（不含）
     * @param lineStart 起始行号
     * @param lineEnd   结束行号
     * @param text      块文本
     */
    private record ChunkPiece(int start, int end, int lineStart, int lineEnd, String text) {
    }

    /**
     * 检索使用的知识点行数据。
     *
     * @param id             块主键
     * @param docKey         文档标识
     * @param scope          作用域
     * @param text           块文本
     * @param textHash       文本指纹
     * @param startOffset    原文起始偏移
     * @param endOffset      原文结束偏移
     * @param lineStart      起始行号
     * @param lineEnd        结束行号
     * @param status         知识点状态
     * @param conflict       是否疑似冲突
     * @param docTime        文档时间
     * @param authority      权威度
     * @param confidence     置信度
     * @param lastVerifiedAt 最近确认时间，可为 null
     */
    private record ChunkRow(long id, String docKey, String scope, String text, String textHash,
                            int startOffset, int endOffset, int lineStart, int lineEnd,
                            String status, boolean conflict, long docTime, double authority, double confidence,
                            Long lastVerifiedAt) {
    }

    /**
     * 目录同步待处理文件。
     *
     * @param docKey  相对路径
     * @param content 归一化后的文本内容
     * @param docTime 解析后的文档时间
     * @param updated 是否已存在旧版本（更新而非新增）
     */
    private record FileTask(String docKey, String content, long docTime, boolean updated) {
    }


    /**
     * 压缩时源知识点行。
     *
     * @param id   知识点主键
     * @param text 知识点文本
     */
    private record MergeChunkRow(long id, String text) {
    }


}
