package com.example.ragdemo.config;

import java.util.List;

import javax.sql.DataSource;

import org.springframework.jdbc.core.JdbcTemplate;

/**
 * 历史数据库 Schema 一致性判定（P1-Final-A / F1）。
 *
 * <p><b>禁止</b>仅因为"库非空"就 baseline 到 V11：必须先核对结构指纹。
 * 判定结果：
 * <ul>
 *   <li>{@link State#EMPTY}：没有任何业务表 ⇒ 由 Flyway 执行 V1 全量基线；</li>
 *   <li>{@link State#V11}：关键表/列/扩展全部存在 ⇒ 允许受控 baseline=11 后继续迁移；</li>
 *   <li>{@link State#UNKNOWN}：非空但不匹配 V11 指纹 ⇒ <b>拒绝自动迁移</b>（fail closed）。</li>
 * </ul>
 */
public final class SchemaCompatibility {

    public enum State {
        EMPTY,
        V11,
        UNKNOWN
    }

    /** V11 结构指纹：任何一项缺失都不能认定为 V11。 */
    private static final List<String[]> REQUIRED_COLUMNS = List.of(
            new String[] {"documents", "parse_mode"},
            new String[] {"documents", "version"},
            new String[] {"document_chunks", "chunk_key"},
            new String[] {"document_chunks", "embedding_text"},
            new String[] {"ingestion_tasks", "fencing_token"},
            new String[] {"ingestion_tasks", "lease_expires_at"},
            new String[] {"agent_runs", "lease_owner"},
            new String[] {"agent_runs", "fencing_token"},
            new String[] {"agent_runs", "deadline_at"},
            new String[] {"agent_runs", "cancel_requested_at"},
            new String[] {"agent_runs", "resume_count"},
            new String[] {"long_term_memories", "canonical_key"},
            new String[] {"memory_extraction_jobs", "idempotency_key"},
            new String[] {"chat_conversations", "session_state"},
            new String[] {"chat_messages", "role"});

    private static final List<String> REQUIRED_TABLES = List.of(
            "knowledge_bases", "documents", "document_chunks", "ingestion_tasks",
            "chat_conversations", "chat_messages", "agent_runs",
            "long_term_memories", "memory_extraction_jobs");

    private SchemaCompatibility() {
    }

    public static State decide(JdbcTemplate jdbc) {
        Integer anyTable = jdbc.queryForObject(
                "SELECT count(*) FROM information_schema.tables WHERE table_schema='public' "
                        + "AND table_name <> 'flyway_schema_history'",
                Integer.class);
        if (anyTable == null || anyTable == 0) {
            return State.EMPTY;
        }
        int businessTables = jdbc.queryForObject(
                "SELECT count(*) FROM information_schema.tables WHERE table_schema='public' AND table_name = ANY(?)",
                Integer.class, (Object) REQUIRED_TABLES.toArray(new String[0]));
        if (businessTables < REQUIRED_TABLES.size()) {
            return State.UNKNOWN;
        }
        for (String[] column : REQUIRED_COLUMNS) {
            Integer present = jdbc.queryForObject(
                    "SELECT count(*) FROM information_schema.columns WHERE table_schema='public' "
                            + "AND table_name = ? AND column_name = ?",
                    Integer.class, column[0], column[1]);
            if (present == null || present == 0) {
                return State.UNKNOWN;
            }
        }
        Integer vector = jdbc.queryForObject(
                "SELECT count(*) FROM pg_extension WHERE extname = 'vector'", Integer.class);
        if (vector == null || vector == 0) {
            return State.UNKNOWN;
        }
        return State.V11;
    }

    public static boolean hasFlywayHistory(JdbcTemplate jdbc) {
        Integer count = jdbc.queryForObject(
                "SELECT count(*) FROM information_schema.tables WHERE table_schema='public' "
                        + "AND table_name = 'flyway_schema_history'",
                Integer.class);
        return count != null && count > 0;
    }
}
