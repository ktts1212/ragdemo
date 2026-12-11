package com.example.ragdemo.mapper;

import java.util.List;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/** Memory V2: CAS transitions, evidence refs, idempotency receipts. */
@Mapper
public interface MemoryChangeMapper {

    @Update("""
            UPDATE long_term_memories
            SET status = 'SUPERSEDED', superseded_by = #{newId}, updated_at = NOW()
            WHERE memory_id = #{activeId} AND principal_id = #{principalId}
              AND version = #{expectedVersion} AND status = 'ACTIVE' AND deleted_at IS NULL
            """)
    int supersedeCas(@Param("activeId") long activeId, @Param("principalId") String principalId,
            @Param("expectedVersion") int expectedVersion, @Param("newId") long newId);

    @Update("""
            UPDATE long_term_memories
            SET status = 'INVALIDATED', updated_at = NOW()
            WHERE memory_id = #{memoryId} AND principal_id = #{principalId}
              AND version = #{expectedVersion} AND status = 'ACTIVE' AND deleted_at IS NULL
            """)
    int invalidateCas(@Param("memoryId") long memoryId, @Param("principalId") String principalId,
            @Param("expectedVersion") int expectedVersion);

    @Update("""
            UPDATE long_term_memories
            SET status = 'REVOKED', deleted_at = NOW(), updated_at = NOW()
            WHERE memory_id = #{memoryId} AND principal_id = #{principalId}
              AND version = #{expectedVersion} AND status = 'ACTIVE' AND deleted_at IS NULL
            """)
    int deleteCas(@Param("memoryId") long memoryId, @Param("principalId") String principalId,
            @Param("expectedVersion") int expectedVersion);

    @Select("SELECT count(*) FROM long_term_memories WHERE principal_id = #{principalId} "
            + "AND memory_id = #{memoryId} AND status = 'REVOKED'")
    int countRevokedById(@Param("principalId") String principalId, @Param("memoryId") long memoryId);


    @Insert("""
            INSERT INTO long_term_memories
            (memory_id, principal_id, scope_key, memory_type, subject, predicate, canonical_key,
             content, content_hash, embedding, embedding_status, status, version, confidence,
             source_conversation_id, source_message_id, source_run_id, created_at, updated_at)
            VALUES (#{m.memoryId}, #{m.principalId}, #{m.scopeKey}, #{m.memoryType}, #{m.subject}, #{m.predicate},
             #{m.canonicalKey}, #{m.content}, #{m.contentHash}, CAST(#{m.embeddingLiteral} AS vector),
             #{m.embeddingStatus}, #{m.status}, #{m.version}, #{m.confidence},
             #{m.sourceConversationId}, #{m.sourceMessageId}, #{m.sourceRunId}, NOW(), NOW())
            ON CONFLICT DO NOTHING
            """)
    int insertIgnoreConflict(@Param("m") com.example.ragdemo.model.entity.LongTermMemory m);

    @Select("SELECT embedding::text FROM long_term_memories WHERE memory_id = #{memoryId}")
    String selectEmbeddingText(@Param("memoryId") long memoryId);

    @Insert("""
            INSERT INTO memory_evidence_refs
            (memory_id, principal_id, conversation_id, message_id, run_id)
            VALUES (#{memoryId}, #{principalId}, #{conversationId}, #{messageId}, #{runId})
            ON CONFLICT (memory_id, message_id) DO NOTHING
            """)
    int linkEvidence(@Param("memoryId") long memoryId, @Param("principalId") String principalId,
            @Param("conversationId") String conversationId, @Param("messageId") String messageId,
            @Param("runId") String runId);

    @Select("""
            SELECT message_id FROM memory_evidence_refs
            WHERE memory_id = #{memoryId} AND principal_id = #{principalId}
            ORDER BY message_id
            """)
    List<String> evidenceMessageIds(@Param("memoryId") long memoryId,
            @Param("principalId") String principalId);

    @Update("""
            UPDATE long_term_memories SET status = 'ACTIVE', updated_at = NOW()
            WHERE memory_id = #{memoryId} AND principal_id = #{principalId} AND status = 'SUPERSEDED'
            """)
    int activateCas(@Param("memoryId") long memoryId, @Param("principalId") String principalId);

    @org.apache.ibatis.annotations.Delete("DELETE FROM long_term_memories WHERE memory_id = #{memoryId}")
    int deleteRow(@Param("memoryId") long memoryId);
    @Select("""
            SELECT count(*) FROM chat_messages m
            JOIN chat_conversations c ON c.id = m.conversation_id
            WHERE m.id = CAST(#{messageId} AS BIGINT)
              AND m.conversation_id = #{conversationId}
              AND c.principal_id = #{principalId}
            """)
    int countOwnedEvidence(@Param("principalId") String principalId,
            @Param("conversationId") String conversationId, @Param("messageId") String messageId);

    @Insert("""
            INSERT INTO memory_change_receipts
            (principal_id, source, idempotency_key, request_hash, outcome, memory_id, memory_version)
            VALUES (#{principalId}, #{source}, #{key}, #{requestHash}, #{outcome}, #{memoryId}, #{memoryVersion})
            ON CONFLICT (principal_id, source, idempotency_key) DO NOTHING
            """)
    int insertReceipt(@Param("principalId") String principalId, @Param("source") String source,
            @Param("key") String key, @Param("requestHash") String requestHash,
            @Param("outcome") String outcome, @Param("memoryId") Long memoryId,
            @Param("memoryVersion") Integer memoryVersion);

    @Update("""
            UPDATE memory_change_receipts
            SET outcome = #{outcome}, memory_id = #{memoryId}, memory_version = #{memoryVersion}
            WHERE principal_id = #{principalId} AND source = #{source}
              AND idempotency_key = #{key} AND outcome = 'IN_PROGRESS'
            """)
    int finalizeReceipt(@Param("principalId") String principalId, @Param("source") String source,
            @Param("key") String key, @Param("outcome") String outcome,
            @Param("memoryId") Long memoryId, @Param("memoryVersion") Integer memoryVersion);

    @Select("""
            SELECT principal_id, source, idempotency_key, request_hash, outcome, memory_id, memory_version
            FROM memory_change_receipts
            WHERE principal_id = #{principalId} AND source = #{source} AND idempotency_key = #{key}
            """)
    java.util.Map<String, Object> selectReceipt(@Param("principalId") String principalId,
            @Param("source") String source, @Param("key") String key);
}
