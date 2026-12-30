package cn.net.pap.knowledge.memory;

import cn.net.pap.knowledge.memory.config.KnowledgeMemoryProperties;
import cn.net.pap.knowledge.memory.dto.ConflictEntry;
import cn.net.pap.knowledge.memory.dto.KbHit;
import cn.net.pap.knowledge.memory.dto.SearchOptions;
import cn.net.pap.knowledge.memory.embedding.EmbeddingFunction;
import cn.net.pap.knowledge.memory.service.KnowledgeMemoryService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 记忆治理三项修复的回归单测（轻量、无外部语料）：
 * A1 置信度按来源注入 + TTL 随置信度缩放 + 半衰衰减；A2 图谱扩展走头部种子与一跳关联实体；A3 冲突只保留最相似的一条。
 */
class KnowledgeMemoryGovernanceFixTest {

    private static final long DAY = 86_400_000L;
    private static final int DIM = 64;

    @Test
    void confidenceInjectedBySourceAndScaledIntoTtl(@TempDir Path tempDir) throws Exception {
        Path db = tempDir.resolve("confidence-ttl.db");
        long now = System.currentTimeMillis();
        try (KnowledgeMemoryService service = new KnowledgeMemoryService(confidenceProperties(db, 30, 0.55d, 0.95d),
                KnowledgeMemoryTestSupport.fakeEmbedder(DIM))) {
            service.ingest("low.md", "令牌桶限流策略说明。", "official", now);
            service.ingest("high.md", "布隆过滤器缓存穿透说明。", "inferred", now);
            service.ingest("default.md", "幂等设计唯一单号说明。", "unknown", now);
            service.ingest("override.md", "---\nconfidence: 0.3\n---\n熔断降级策略说明。", "inferred", now);

            assertEquals(0.55d, confidenceOf(service, "low.md", "令牌桶限流策略"), 0.0001d);
            assertEquals(0.95d, confidenceOf(service, "high.md", "布隆过滤器缓存穿透"), 0.0001d);
            assertEquals(1.0d, confidenceOf(service, "default.md", "幂等设计唯一单号"), 0.0001d);
            assertEquals(0.3d, confidenceOf(service, "override.md", "熔断降级策略"), 0.0001d);

            Long lowValidTo = KnowledgeMemoryTestSupport.selectDocValidTo(db, "low.md");
            Long highValidTo = KnowledgeMemoryTestSupport.selectDocValidTo(db, "high.md");
            Long defaultValidTo = KnowledgeMemoryTestSupport.selectDocValidTo(db, "default.md");
            assertNotNull(lowValidTo);
            assertNotNull(highValidTo);
            assertNotNull(defaultValidTo);
            assertTrue(lowValidTo > now + 16 * DAY && lowValidTo < now + 18 * DAY,
                    "confidence 0.55 的 30 天 TTL 应缩放到约 17 天");
            assertTrue(highValidTo > now + 28 * DAY && highValidTo < now + 30 * DAY,
                    "confidence 0.95 的 30 天 TTL 应缩放到约 29 天");
            assertTrue(defaultValidTo > now + 29 * DAY, "confidence 1.0 应保持满额 30 天 TTL");
            assertTrue(lowValidTo < highValidTo, "低置信度 TTL 必须短于高置信度 TTL");
        }
    }

    @Test
    void confirmDecayRenewFollowConfidence(@TempDir Path tempDir) throws Exception {
        Path db = tempDir.resolve("confidence-decay.db");
        long now = System.currentTimeMillis();
        try (KnowledgeMemoryService service = new KnowledgeMemoryService(confidenceProperties(db, 30, 0.5d, 0.95d),
                KnowledgeMemoryTestSupport.fakeEmbedder(DIM))) {
            service.ingest("low.md", "令牌桶限流策略说明。", "official", now);
            KbHit hit = service.search("令牌桶限流策略", 5).get(0);
            assertEquals(0.5d, hit.confidence(), 0.0001d);

            assertTrue(service.confirm(hit.chunkId()));
            assertEquals(0.55d, confidenceOf(service, "low.md", "令牌桶限流策略"), 0.0001d,
                    "confirm 应让注入的置信度上升");

            int decayed = service.decayConfidence(now + 180L * DAY);
            assertEquals(1, decayed, "空闲 180 天应衰减 1 条");
            assertEquals(0.275d, confidenceOf(service, "low.md", "令牌桶限流策略"), 0.0001d,
                    "半衰期 180 天空闲 180 天应衰减到 0.5 倍");
            assertEquals(0, service.decayConfidence(now + 180L * DAY), "同一时间点重复衰减应幂等");

            assertTrue(service.renew("default", "low.md", 30));
            Long validTo = KnowledgeMemoryTestSupport.selectDocValidTo(db, "low.md");
            assertNotNull(validTo);
            assertTrue(validTo < now + 12 * DAY, "衰减后 renew(30d) 的 TTL 应按低置信度缩小");
        }
    }

    @Test
    void decayDisabledWhenHalfLifeNotPositive(@TempDir Path tempDir) throws Exception {
        Path db = tempDir.resolve("confidence-no-decay.db");
        KnowledgeMemoryProperties properties = confidenceProperties(db, 0, 0.5d, 0.95d);
        properties.setConfidenceHalfLifeDays(0);
        try (KnowledgeMemoryService service = new KnowledgeMemoryService(properties,
                KnowledgeMemoryTestSupport.fakeEmbedder(DIM))) {
            service.ingest("low.md", "令牌桶限流策略说明。", "official", System.currentTimeMillis());
            assertEquals(0, service.decayConfidence(System.currentTimeMillis() + 3650L * DAY),
                    "halfLifeDays <= 0 时应关闭衰减");
        }
    }

    @Test
    void graphExpansionIntroducesOneHopRelatedDocument(@TempDir Path tempDir) throws Exception {
        Path db = tempDir.resolve("graph-expand.db");
        EmbeddingFunction embedder = text -> {
            float[] vector = new float[DIM];
            String content = text == null ? "" : text;
            if (content.contains("seedterm")) {
                vector[0] = 1f;
            } else if (content.contains("target doc")) {
                vector[0] = -1f;
            } else {
                vector[1] = 1f;
            }
            return vector;
        };
        try (KnowledgeMemoryService service = new KnowledgeMemoryService(baseProperties(db), embedder)) {
            long docTime = KnowledgeMemoryTestSupport.epochOf(2024, 1, 1);
            service.ingest("default", "seed.md", "---\nentities: alpha\n---\nseedterm 种子文档内容说明。", "s", docTime);
            service.ingest("default", "target.md", "---\nentities: beta\n---\ntarget doc 关联目标文档内容说明。",
                    "s", docTime);
            for (int i = 0; i < 60; i++) {
                service.ingest("default", "filler-" + i + ".md",
                        "filler content token" + i + " alpha" + (i * 7) + " beta" + (i * 11), "s", docTime);
            }
            assertTrue(service.relateEntities("default", "alpha", "rel", "beta", null) > 0);
            assertEquals(1, service.relatedEntities("default", "alpha").size());

            List<KbHit> plain = service.search("seedterm", 10);
            assertTrue(plain.stream().anyMatch(hit -> "seed.md".equals(hit.docKey())));
            assertTrue(plain.stream().noneMatch(hit -> "target.md".equals(hit.docKey())),
                    "未开启图谱扩展时不应命中一跳关联文档");

            List<KbHit> expanded = service.search("seedterm", 10,
                    new SearchOptions("default", false, true, 0.0d, 0.0d, true));
            assertTrue(expanded.stream().anyMatch(hit -> "target.md".equals(hit.docKey())),
                    "开启图谱扩展后应把一跳关联实体的知识点并入结果");
            assertTrue(service.verifyProvenance(null).ok());
        }
    }

    @Test
    void conflictKeepsOnlyBestSuspectPerNewChunk(@TempDir Path tempDir) throws Exception {
        Path db = tempDir.resolve("conflict-dedupe.db");
        KnowledgeMemoryProperties properties = baseProperties(db);
        properties.setChunkSize(30);
        try (KnowledgeMemoryService service = new KnowledgeMemoryService(properties,
                KnowledgeMemoryTestSupport.fakeEmbedder(DIM))) {
            long oldTime = KnowledgeMemoryTestSupport.epochOf(2024, 1, 1);
            service.ingest("default", "old.md",
                    "缓存击穿的解决方案：使用互斥锁。\n缓存击穿的解决方案：使用互斥锁加锁。", "s", oldTime);
            assertEquals(2, KnowledgeMemoryTestSupport.countActiveChunks(db, "old.md"));
            service.ingest("default", "new.md", "缓存穿透的解决方案：使用布隆过滤器。", "s", oldTime + DAY);

            List<ConflictEntry> pending = service.listPendingConflicts("default");
            assertEquals(1, pending.size(), "同一新知识点只能保留最相似的一条冲突");
            assertNotNull(pending.get(0).oldText());
            assertTrue(pending.get(0).oldText().contains("使用互斥锁。"), "保留的应是 textSim 最高的那条旧知识点");
            assertEquals(2, KnowledgeMemoryTestSupport.countActiveChunks(db, "old.md"),
                    "待确认冲突不应删除旧知识点");
            assertTrue(service.verifyProvenance(null).ok());
        }
    }

    private static KnowledgeMemoryProperties baseProperties(Path db) {
        KnowledgeMemoryProperties properties = new KnowledgeMemoryProperties();
        properties.setDbPath(db.toString());
        properties.setDim(DIM);
        properties.setChunkSize(800);
        return properties;
    }

    private static KnowledgeMemoryProperties confidenceProperties(Path db, int defaultTtlDays,
                                                                  double officialConfidence,
                                                                  double inferredConfidence) {
        KnowledgeMemoryProperties properties = baseProperties(db);
        properties.setDefaultTtlDays(defaultTtlDays);
        Map<String, Double> confidenceBySource = new LinkedHashMap<>();
        confidenceBySource.put("official", officialConfidence);
        confidenceBySource.put("inferred", inferredConfidence);
        properties.setConfidenceBySource(confidenceBySource);
        return properties;
    }

    private static double confidenceOf(KnowledgeMemoryService service, String docKey, String query) {
        return service.search(query, 20, new SearchOptions("default", false, true, 0.0d, 0.0d, false))
                .stream()
                .filter(hit -> docKey.equals(hit.docKey()))
                .mapToDouble(KbHit::confidence)
                .max()
                .orElseThrow(() -> new AssertionError("未命中目标文档: " + docKey));
    }

}
