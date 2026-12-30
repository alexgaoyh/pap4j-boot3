package cn.net.pap.knowledge.memory.service;

import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;

/**
 * 知识记忆库表结构定义与幂等迁移的唯一入口。
 */
final class SchemaManager {

    private final JdbcTemplate jdbcTemplate;
    private final int dim;

    /**
     * 创建表结构管理器。
     *
     * @param jdbcTemplate JDBC 模板
     * @param dim          向量维度（vec0 虚拟表建表时写死）
     */
    SchemaManager(JdbcTemplate jdbcTemplate, int dim) {
        this.jdbcTemplate = jdbcTemplate;
        this.dim = dim;
    }

    /**
     * 初始化或幂等升级全部表结构。
     *
     * @param vec0 是否启用 sqlite-vec vec0 索引
     */
    void initSchema(boolean vec0) {
        jdbcTemplate.execute("PRAGMA journal_mode=WAL");
        jdbcTemplate.execute("PRAGMA synchronous=NORMAL");

        jdbcTemplate.execute("CREATE TABLE IF NOT EXISTS doc ("
                + "id INTEGER PRIMARY KEY AUTOINCREMENT, "
                + "scope TEXT NOT NULL DEFAULT 'default', "
                + "doc_key TEXT NOT NULL, "
                + "content TEXT NOT NULL, "
                + "content_hash TEXT NOT NULL, "
                + "source TEXT, "
                + "doc_time INTEGER NOT NULL, "
                + "recorded_at INTEGER NOT NULL, "
                + "status TEXT NOT NULL DEFAULT 'active', "
                + "valid_to INTEGER)");
        jdbcTemplate.execute("CREATE TABLE IF NOT EXISTS chunk ("
                + "id INTEGER PRIMARY KEY AUTOINCREMENT, "
                + "doc_id INTEGER NOT NULL, "
                + "scope TEXT NOT NULL DEFAULT 'default', "
                + "doc_key TEXT NOT NULL, "
                + "ordinal INTEGER NOT NULL, "
                + "start_offset INTEGER NOT NULL, "
                + "end_offset INTEGER NOT NULL, "
                + "line_start INTEGER NOT NULL, "
                + "line_end INTEGER NOT NULL, "
                + "text TEXT NOT NULL, "
                + "text_hash TEXT NOT NULL, "
                + "status TEXT NOT NULL DEFAULT 'active', "
                + "superseded_by INTEGER, "
                + "suspect_conflict INTEGER NOT NULL DEFAULT 0, "
                + "authority REAL NOT NULL DEFAULT 1.0, "
                + "confidence REAL NOT NULL DEFAULT 1.0, "
                + "last_verified_at INTEGER, "
                + "decayed_at INTEGER, "
                + "valid_to INTEGER, "
                + "created_at INTEGER NOT NULL)");
        ensureColumn("doc", "scope", "TEXT NOT NULL DEFAULT 'default'");
        ensureColumn("chunk", "scope", "TEXT NOT NULL DEFAULT 'default'");
        ensureColumn("chunk", "confidence", "REAL NOT NULL DEFAULT 1.0");
        ensureColumn("chunk", "last_verified_at", "INTEGER");
        ensureColumn("chunk", "decayed_at", "INTEGER");
        jdbcTemplate.update("UPDATE doc SET scope = 'default' WHERE scope IS NULL OR trim(scope) = ''");
        jdbcTemplate.update("UPDATE chunk SET scope = 'default' WHERE scope IS NULL OR trim(scope) = ''");

        jdbcTemplate.execute("CREATE INDEX IF NOT EXISTS idx_doc_key ON doc(doc_key)");
        jdbcTemplate.execute("CREATE INDEX IF NOT EXISTS idx_doc_scope_key ON doc(scope, doc_key)");
        jdbcTemplate.execute("CREATE INDEX IF NOT EXISTS idx_chunk_doc_key ON chunk(doc_key)");
        jdbcTemplate.execute("CREATE INDEX IF NOT EXISTS idx_chunk_scope_key ON chunk(scope, doc_key)");
        jdbcTemplate.execute("CREATE INDEX IF NOT EXISTS idx_chunk_status ON chunk(status)");
        jdbcTemplate.execute("CREATE INDEX IF NOT EXISTS idx_chunk_text_hash ON chunk(text_hash)");

        jdbcTemplate.execute("CREATE TABLE IF NOT EXISTS chunk_vec ("
                + "chunk_id INTEGER PRIMARY KEY, embedding BLOB NOT NULL)");
        jdbcTemplate.execute("CREATE VIRTUAL TABLE IF NOT EXISTS chunk_fts USING fts5(text, tokenize='trigram')");

        jdbcTemplate.execute("CREATE TABLE IF NOT EXISTS event_log ("
                + "id INTEGER PRIMARY KEY AUTOINCREMENT, "
                + "scope TEXT NOT NULL, "
                + "ts INTEGER NOT NULL, "
                + "actor TEXT, "
                + "action TEXT NOT NULL, "
                + "target_type TEXT, "
                + "target_id TEXT, "
                + "payload TEXT, "
                + "created_at INTEGER NOT NULL)");
        jdbcTemplate.execute("CREATE INDEX IF NOT EXISTS idx_event_scope_ts ON event_log(scope, ts)");

        jdbcTemplate.execute("CREATE TABLE IF NOT EXISTS conflict ("
                + "id INTEGER PRIMARY KEY AUTOINCREMENT, "
                + "scope TEXT NOT NULL, "
                + "new_chunk_id INTEGER NOT NULL, "
                + "old_chunk_id INTEGER NOT NULL, "
                + "reason TEXT, "
                + "status TEXT NOT NULL DEFAULT 'pending', "
                + "resolution TEXT, "
                + "resolved_by TEXT, "
                + "resolved_at INTEGER, "
                + "created_at INTEGER NOT NULL)");
        jdbcTemplate.execute("CREATE INDEX IF NOT EXISTS idx_conflict_scope_status ON conflict(scope, status)");
        jdbcTemplate.execute("CREATE INDEX IF NOT EXISTS idx_conflict_new_chunk ON conflict(new_chunk_id)");
        jdbcTemplate.execute("CREATE INDEX IF NOT EXISTS idx_conflict_old_chunk ON conflict(old_chunk_id)");

        jdbcTemplate.execute("CREATE TABLE IF NOT EXISTS chunk_merge ("
                + "summary_chunk_id INTEGER NOT NULL, "
                + "source_chunk_id INTEGER NOT NULL, "
                + "PRIMARY KEY (summary_chunk_id, source_chunk_id))");
        jdbcTemplate.execute("CREATE INDEX IF NOT EXISTS idx_chunk_merge_source ON chunk_merge(source_chunk_id)");

        jdbcTemplate.execute("CREATE TABLE IF NOT EXISTS rule ("
                + "id INTEGER PRIMARY KEY AUTOINCREMENT, "
                + "scope TEXT NOT NULL, "
                + "rule_key TEXT NOT NULL, "
                + "content TEXT NOT NULL, "
                + "category TEXT, "
                + "authority REAL NOT NULL DEFAULT 1.0, "
                + "status TEXT NOT NULL DEFAULT 'active', "
                + "created_at INTEGER NOT NULL, "
                + "updated_at INTEGER NOT NULL, "
                + "UNIQUE (scope, rule_key))");
        jdbcTemplate.execute("CREATE INDEX IF NOT EXISTS idx_rule_scope_category ON rule(scope, category)");

        jdbcTemplate.execute("CREATE TABLE IF NOT EXISTS session_kv ("
                + "scope TEXT NOT NULL, "
                + "session_key TEXT NOT NULL, "
                + "kv_key TEXT NOT NULL, "
                + "value TEXT NOT NULL, "
                + "expires_at INTEGER, "
                + "updated_at INTEGER NOT NULL, "
                + "PRIMARY KEY (scope, session_key, kv_key))");
        jdbcTemplate.execute("CREATE INDEX IF NOT EXISTS idx_session_kv_expires ON session_kv(expires_at)");

        jdbcTemplate.execute("CREATE TABLE IF NOT EXISTS retrieval_log ("
                + "id INTEGER PRIMARY KEY AUTOINCREMENT, "
                + "scope TEXT NOT NULL, "
                + "query TEXT NOT NULL, "
                + "hit_chunk_ids TEXT, "
                + "used_chunk_ids TEXT, "
                + "rating INTEGER, "
                + "created_at INTEGER NOT NULL)");
        jdbcTemplate.execute(
                "CREATE INDEX IF NOT EXISTS idx_retrieval_log_scope_time ON retrieval_log(scope, created_at)");

        jdbcTemplate.execute("CREATE TABLE IF NOT EXISTS entity ("
                + "id INTEGER PRIMARY KEY AUTOINCREMENT, "
                + "scope TEXT NOT NULL, "
                + "name TEXT NOT NULL, "
                + "type TEXT NOT NULL, "
                + "created_at INTEGER NOT NULL, "
                + "UNIQUE (scope, name, type))");
        jdbcTemplate.execute("CREATE TABLE IF NOT EXISTS chunk_entity ("
                + "chunk_id INTEGER NOT NULL, "
                + "entity_id INTEGER NOT NULL, "
                + "PRIMARY KEY (chunk_id, entity_id))");
        jdbcTemplate.execute("CREATE INDEX IF NOT EXISTS idx_chunk_entity_entity ON chunk_entity(entity_id)");
        jdbcTemplate.execute("CREATE TABLE IF NOT EXISTS entity_relation ("
                + "id INTEGER PRIMARY KEY AUTOINCREMENT, "
                + "scope TEXT NOT NULL, "
                + "from_entity_id INTEGER NOT NULL, "
                + "to_entity_id INTEGER NOT NULL, "
                + "relation TEXT NOT NULL, "
                + "source_chunk_id INTEGER, "
                + "created_at INTEGER NOT NULL)");
        jdbcTemplate.execute("CREATE INDEX IF NOT EXISTS idx_entity_relation_scope ON entity_relation(scope)");
        jdbcTemplate.execute("CREATE INDEX IF NOT EXISTS idx_entity_relation_from ON entity_relation(from_entity_id)");
        jdbcTemplate.execute("CREATE INDEX IF NOT EXISTS idx_entity_relation_to ON entity_relation(to_entity_id)");

        if (vec0) {
            jdbcTemplate.execute("CREATE VIRTUAL TABLE IF NOT EXISTS chunk_vec0 USING vec0("
                    + "chunk_id INTEGER PRIMARY KEY, embedding float[" + dim + "] distance_metric=cosine)");
            syncVec0IfNeeded();
        }
    }

    /**
     * 幂等补充缺失的列，用于旧库升级。
     */
    private void ensureColumn(String table, String column, String definition) {
        List<String> columns = jdbcTemplate.query("PRAGMA table_info(" + table + ")",
                (rs, rowNum) -> rs.getString("name"));
        for (String existing : columns) {
            if (existing.equalsIgnoreCase(column)) {
                return;
            }
        }
        jdbcTemplate.execute("ALTER TABLE " + table + " ADD COLUMN " + column + " " + definition);
    }

    /**
     * 启用 vec0 打开先前以非 vec0 模式写入的库时，从 chunk_vec 补建 chunk_vec0。
     */
    private void syncVec0IfNeeded() {
        Long rawCount = jdbcTemplate.queryForObject("SELECT count(*) FROM chunk_vec", Long.class);
        Long vec0Count = jdbcTemplate.queryForObject("SELECT count(*) FROM chunk_vec0", Long.class);
        if (vec0Count != null && vec0Count == 0 && rawCount != null && rawCount > 0) {
            jdbcTemplate.update("INSERT INTO chunk_vec0(chunk_id, embedding) SELECT chunk_id, embedding FROM chunk_vec");
        }
    }

}
