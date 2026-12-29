package cn.net.pap.knowledge.memory;

import cn.net.pap.knowledge.memory.config.KnowledgeMemoryProperties;
import cn.net.pap.knowledge.memory.dto.KbHit;
import cn.net.pap.knowledge.memory.embedding.EmbeddingFunction;
import cn.net.pap.knowledge.memory.service.KnowledgeMemoryService;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

/**
 * 知识记忆模块测试共享辅助。
 */
final class KnowledgeMemoryTestSupport {

    private KnowledgeMemoryTestSupport() {
    }

        static EmbeddingFunction fakeEmbedder(int dim) {
            return text -> {
                float[] vector = new float[dim];
                String content = text == null ? "" : text;
                for (int i = 0; i < content.length(); i++) {
                    vector[Math.floorMod((int) content.charAt(i) * 31 + 7, dim)] += 1f;
                    if (i + 1 < content.length()) {
                        String bigram = content.substring(i, i + 2);
                        vector[Math.floorMod(bigram.hashCode(), dim)] += 1f;
                    }
                }
                double norm = 0;
                for (float value : vector) {
                    norm += (double) value * value;
                }
                if (norm > 0) {
                    float scale = (float) (1.0 / Math.sqrt(norm));
                    for (int i = 0; i < dim; i++) {
                        vector[i] *= scale;
                    }
                }
                return vector;
            };
        }

        static KnowledgeMemoryService openService(Path dbPath) {
            return openService(dbPath, 800, null);
        }

        static KnowledgeMemoryService openService(Path dbPath, int chunkSize, String vecExtension) {
            KnowledgeMemoryProperties properties = new KnowledgeMemoryProperties();
            properties.setDbPath(dbPath.toString());
            properties.setDim(64);
            properties.setChunkSize(chunkSize);
            properties.setVecExtension(vecExtension);
            return new KnowledgeMemoryService(properties, fakeEmbedder(64));
        }

        static KnowledgeMemoryService openServiceWithEmbedder(Path dbPath, EmbeddingFunction embeddingFunction) {
            KnowledgeMemoryProperties properties = new KnowledgeMemoryProperties();
            properties.setDbPath(dbPath.toString());
            properties.setDim(64);
            properties.setChunkSize(800);
            return new KnowledgeMemoryService(properties, embeddingFunction);
        }

        static EmbeddingFunction constantEmbedder() {
            return text -> {
                float[] vector = new float[64];
                for (int i = 0; i < vector.length; i++) {
                    vector[i] = 1f;
                }
                return vector;
            };
        }

        static void updateChunkConfidence(Path dbPath, String docKey, double confidence) throws SQLException {
            try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + dbPath.toAbsolutePath());
                 PreparedStatement ps = connection.prepareStatement(
                         "UPDATE chunk SET confidence = ? WHERE doc_key = ? AND status = 'active'")) {
                ps.setDouble(1, confidence);
                ps.setString(2, docKey);
                ps.executeUpdate();
            }
        }

        static void updateSessionExpiresAt(Path dbPath, String scope, String sessionKey,
                                                   String key, long expiresAt) throws SQLException {
            try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + dbPath.toAbsolutePath());
                 PreparedStatement ps = connection.prepareStatement(
                         "UPDATE session_kv SET expires_at = ? WHERE scope = ? AND session_key = ? AND kv_key = ?")) {
                ps.setLong(1, expiresAt);
                ps.setString(2, scope);
                ps.setString(3, sessionKey);
                ps.setString(4, key);
                ps.executeUpdate();
            }
        }

        static int countSessionRows(Path dbPath, String scope, String sessionKey, String key) throws SQLException {
            try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + dbPath.toAbsolutePath());
                 PreparedStatement ps = connection.prepareStatement(
                         "SELECT count(*) FROM session_kv WHERE scope = ? AND session_key = ? AND kv_key = ?")) {
                ps.setString(1, scope);
                ps.setString(2, sessionKey);
                ps.setString(3, key);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? rs.getInt(1) : 0;
                }
            }
        }

        static Long selectDocValidTo(Path dbPath, String docKey) throws SQLException {
            try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + dbPath.toAbsolutePath());
                 PreparedStatement ps = connection.prepareStatement(
                         "SELECT valid_to FROM doc WHERE doc_key = ? ORDER BY id DESC LIMIT 1")) {
                ps.setString(1, docKey);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        return null;
                    }
                    long value = rs.getLong(1);
                    return rs.wasNull() ? null : value;
                }
            }
        }

        static int countActiveChunks(Path dbPath, String docKey) throws SQLException {
            try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + dbPath.toAbsolutePath());
                 PreparedStatement ps = connection.prepareStatement(
                         "SELECT count(*) FROM chunk WHERE doc_key = ? AND status = 'active'")) {
                ps.setString(1, docKey);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? rs.getInt(1) : 0;
                }
            }
        }

        static KnowledgeMemoryService openServiceWithTtlBySource(Path dbPath, int defaultTtlDays,
                                                                 Map<String, Integer> ttlBySource) {
            KnowledgeMemoryProperties properties = new KnowledgeMemoryProperties();
            properties.setDbPath(dbPath.toString());
            properties.setDim(64);
            properties.setDefaultTtlDays(defaultTtlDays);
            properties.setTtlBySource(ttlBySource);
            return new KnowledgeMemoryService(properties, fakeEmbedder(64));
        }

        static KnowledgeMemoryService openServiceWithTtl(Path dbPath, int ttlDays) {
            KnowledgeMemoryProperties properties = new KnowledgeMemoryProperties();
            properties.setDbPath(dbPath.toString());
            properties.setDim(64);
            properties.setDefaultTtlDays(ttlDays);
            return new KnowledgeMemoryService(properties, fakeEmbedder(64));
        }

        static long epochOf(int year, int month, int day) {
            return LocalDate.of(year, month, day).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli();
        }

        static String selectDocContent(Path dbPath, String docKey) throws SQLException {
            try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + dbPath.toAbsolutePath());
                 PreparedStatement ps = connection.prepareStatement(
                         "SELECT content FROM doc WHERE doc_key = ? AND status = 'active' ORDER BY id DESC LIMIT 1")) {
                ps.setString(1, docKey);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? rs.getString(1) : null;
                }
            }
        }

        static String selectChunkStatus(Path dbPath, String docKey, String textPart) throws SQLException {
            try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + dbPath.toAbsolutePath());
                 PreparedStatement ps = connection.prepareStatement(
                         "SELECT status FROM chunk WHERE doc_key = ? AND text LIKE ?")) {
                ps.setString(1, docKey);
                ps.setString(2, "%" + textPart + "%");
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? rs.getString(1) : null;
                }
            }
        }

        static String sha256Hex(String text) {
            try {
                MessageDigest digest = MessageDigest.getInstance("SHA-256");
                return HexFormat.of().formatHex(digest.digest(text.getBytes(StandardCharsets.UTF_8)));
            } catch (NoSuchAlgorithmException e) {
                throw new IllegalStateException("当前 JVM 不支持 SHA-256", e);
            }
        }

        static byte[] encodeVector(float[] vector) {
            ByteBuffer buffer = ByteBuffer.allocate(vector.length * Float.BYTES).order(ByteOrder.LITTLE_ENDIAN);
            buffer.asFloatBuffer().put(vector);
            return buffer.array();
        }

        static String selectScopedChunkStatus(Path dbPath, String scope, String docKey, String textPart)
                throws SQLException {
            try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + dbPath.toAbsolutePath());
                 PreparedStatement ps = connection.prepareStatement(
                         "SELECT status FROM chunk WHERE scope = ? AND doc_key = ? AND text LIKE ? ORDER BY id DESC LIMIT 1")) {
                ps.setString(1, scope);
                ps.setString(2, docKey);
                ps.setString(3, "%" + textPart + "%");
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? rs.getString(1) : null;
                }
            }
        }

        static int selectScopedConflict(Path dbPath, String scope, String docKey, String textPart)
                throws SQLException {
            try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + dbPath.toAbsolutePath());
                 PreparedStatement ps = connection.prepareStatement(
                         "SELECT suspect_conflict FROM chunk WHERE scope = ? AND doc_key = ? AND text LIKE ? "
                                 + "ORDER BY id DESC LIMIT 1")) {
                ps.setString(1, scope);
                ps.setString(2, docKey);
                ps.setString(3, "%" + textPart + "%");
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? rs.getInt(1) : -1;
                }
            }
        }

        static Long selectSupersededBy(Path dbPath, String docKey) throws SQLException {
            try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + dbPath.toAbsolutePath());
                 PreparedStatement ps = connection.prepareStatement(
                         "SELECT superseded_by FROM chunk WHERE doc_key = ? ORDER BY id DESC LIMIT 1")) {
                ps.setString(1, docKey);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        return null;
                    }
                    long value = rs.getLong(1);
                    return rs.wasNull() ? null : value;
                }
            }
        }

        static String selectDocStatus(Path dbPath, String docKey) throws SQLException {
            try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + dbPath.toAbsolutePath());
                 PreparedStatement ps = connection.prepareStatement(
                         "SELECT status FROM doc WHERE doc_key = ? ORDER BY id DESC LIMIT 1")) {
                ps.setString(1, docKey);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? rs.getString(1) : null;
                }
            }
        }

        static KbHit findHit(KnowledgeMemoryService service, String query, String docKey) {
            return service.search(query, 10).stream()
                    .filter(hit -> docKey.equals(hit.docKey()))
                    .findFirst()
                    .orElseThrow(() -> new AssertionError("未命中文档: " + docKey));
        }

}
