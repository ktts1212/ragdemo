package com.example.ragdemo.memory.l3;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.example.ragdemo.mapper.LongTermMemoryMapper;
import com.example.ragdemo.mapper.MemoryChangeMapper;
import com.example.ragdemo.model.entity.LongTermMemory;

/**
 * P2-D2b unified formal-memory change protocol.
 * Append-only version history: UPDATE supersedes the ACTIVE row and inserts v+1.
 */
@Service
public class MemoryChangeService {

    public enum Op { CREATE, UPDATE, INVALIDATE, DELETE, CONFLICT }

    public enum Status { SUCCESS, NO_OP, DUPLICATE, VERSION_CONFLICT, NOT_FOUND,
        INVALID_EVIDENCE, MEMORY_DELETED, ACCESS_DENIED, VALIDATION_FAILED, IDEMPOTENCY_CONFLICT }

    public record EvidenceRef(String conversationId, String messageId, String runId) { }

    public record Request(Op op, String principalId, String source, String idempotencyKey,
            Long memoryId, Integer expectedVersion, String scopeKey, String memoryType,
            String subject, String predicate, String canonicalKey, String content,
            String embeddingLiteral, Float confidence, List<EvidenceRef> evidence) { }

    public record Result(Status status, Long memoryId, Integer version, String message) {
        static Result of(Status s, Long id, Integer v, String m) { return new Result(s, id, v, m); }
    }

    private final LongTermMemoryMapper memories;
    private final MemoryChangeMapper changes;

    public MemoryChangeService(LongTermMemoryMapper memories, MemoryChangeMapper changes) {
        this.memories = memories;
        this.changes = changes;
    }

    public boolean evidenceLinked(long memoryId, String principalId, String messageId) {
        return changes.evidenceMessageIds(memoryId, principalId).contains(messageId);
    }

    @Transactional
    public Result apply(Request r) {
        if (r.principalId() == null || r.principalId().isBlank()) {
            return Result.of(Status.VALIDATION_FAILED, null, null, "principal required");
        }
        String source = r.source() == null ? "EXTRACT" : r.source();
        String key = r.idempotencyKey();
        String hash = hashOf(r);
        if (key != null && !key.isBlank()) {
            int inserted = changes.insertReceipt(r.principalId(), source, key, hash, "IN_PROGRESS", null, null);
            if (inserted == 0) {
                Map<String, Object> prior = changes.selectReceipt(r.principalId(), source, key);
                if (prior == null) {
                    return Result.of(Status.IDEMPOTENCY_CONFLICT, null, null, "receipt race; retry");
                }
                if (!hash.equals(prior.get("request_hash"))) {
                    return Result.of(Status.IDEMPOTENCY_CONFLICT, null, null, "same key, different request");
                }
                return storedResult(prior);
            }
        }
        Result out = dispatch(r);
        if (key != null && !key.isBlank()) {
            // Receipt row already exists; finalize by atomic overwrite of outcome fields.
            changes.finalizeReceipt(r.principalId(), source, key, out.status().name(),
                    out.memoryId(), out.version());
        }
        return out;
    }

    private Result dispatch(Request r) {
        return switch (r.op()) {
            case CREATE -> create(r);
            case UPDATE -> update(r);
            case INVALIDATE -> invalidate(r);
            case DELETE -> delete(r);
            case CONFLICT -> conflict(r);
        };
    }

    private Result create(Request r) {
        if (isBlank(r.memoryType()) || isBlank(r.canonicalKey()) || isBlank(r.content())) {
            return Result.of(Status.VALIDATION_FAILED, null, null, "type/canonicalKey/content required");
        }
        if (r.expectedVersion() != null) {
            return Result.of(Status.VALIDATION_FAILED, null, null, "CREATE must not carry expectedVersion");
        }
        String principal = r.principalId();
        LongTermMemory active = memories.selectActiveForUpdate(principal, r.scopeKey(), r.canonicalKey());
        if (active != null) {
            return Result.of(Status.DUPLICATE, active.getMemoryId(), active.getVersion(), "active slot exists");
        }
        if (memories.countRevoked(principal, r.scopeKey(), r.canonicalKey()) > 0) {
            return Result.of(Status.MEMORY_DELETED, null, null, "slot revoked; rebuild requires D3");
        }
        if (!validateEvidence(r)) {
            return Result.of(Status.INVALID_EVIDENCE, null, null, "evidence not owned by principal");
        }
        int version = memories.maxVersion(principal, r.scopeKey(), r.canonicalKey()) + 1;
        long id = memories.nextMemoryId();
        LongTermMemory row = row(r, id, version, "ACTIVE");
        if (changes.insertIgnoreConflict(row) == 0) {
            return Result.of(Status.DUPLICATE, null, null, "concurrent active slot");
        }
        link(id, principal, r.evidence());
        return Result.of(Status.SUCCESS, id, version, "created");
    }

    private Result update(Request r) {
        if (r.memoryId() == null || r.expectedVersion() == null) {
            return Result.of(Status.VALIDATION_FAILED, null, null, "memoryId/expectedVersion required");
        }
        LongTermMemory current = memories.selectById(r.memoryId());
        if (current == null) {
            return Result.of(Status.NOT_FOUND, r.memoryId(), null, "not found");
        }
        if (!r.principalId().equals(current.getPrincipalId())) {
            return Result.of(Status.ACCESS_DENIED, r.memoryId(), null, "principal mismatch");
        }
        if (current.getDeletedAt() != null || "REVOKED".equals(current.getStatus())) {
            return Result.of(Status.MEMORY_DELETED, r.memoryId(), current.getVersion(), "deleted");
        }
        if (!"ACTIVE".equals(current.getStatus())) {
            return Result.of(Status.VERSION_CONFLICT, r.memoryId(), current.getVersion(),
                    "not ACTIVE: " + current.getStatus());
        }
        if (!Objects.equals(current.getVersion(), r.expectedVersion())) {
            return Result.of(Status.VERSION_CONFLICT, r.memoryId(), current.getVersion(), "stale version");
        }
        if (!validateEvidence(r)) {
            return Result.of(Status.INVALID_EVIDENCE, r.memoryId(), null, "evidence not owned by principal");
        }
        Set<String> existing = new LinkedHashSet<>(changes.evidenceMessageIds(r.memoryId(), r.principalId()));
        List<EvidenceRef> refs = normalized(r.evidence());
        String nextContent = r.content() == null ? current.getContent() : r.content();
        boolean sameContent = Objects.equals(current.getContent(), nextContent);
        boolean sameEvidence = existing.equals(messageIds(refs));
        if (sameContent && sameEvidence) {
            return Result.of(Status.NO_OP, r.memoryId(), current.getVersion(), "no change");
        }
        long newId = memories.nextMemoryId();
        int nextVersion = Math.max(current.getVersion(), memories.maxVersion(
                r.principalId(), current.getScopeKey(), current.getCanonicalKey())) + 1;
        // Insert as SUPERSEDED first to satisfy superseded_by FK and ACTIVE-slot uniqueness,
        // then CAS the old row, then activate the new row.
        int moved = changes.supersedeCas(r.memoryId(), r.principalId(), r.expectedVersion(), newId);
        if (moved == 0) {
            return Result.of(Status.VERSION_CONFLICT, r.memoryId(), current.getVersion(), "cas failed");
        }
        LongTermMemory row = row(withDefaults(r, current), newId, nextVersion, "SUPERSEDED");
        if (sameContent && "DONE".equals(current.getEmbeddingStatus())) {
            String reusable = changes.selectEmbeddingText(current.getMemoryId());
            if (reusable != null && !reusable.isBlank() && reusable.chars().filter(c -> c == ',').count() == 1023) {
                row.setEmbeddingLiteral(reusable);
                row.setEmbeddingStatus("DONE");
            }
        }
        memories.insert(row);
        changes.activateCas(newId, r.principalId());
        List<EvidenceRef> merged = new ArrayList<>(refs);
        for (String mid : existing) {
            if (refs.stream().noneMatch(e -> e.messageId().equals(mid))) {
                merged.add(new EvidenceRef(current.getSourceConversationId(), mid, current.getSourceRunId()));
            }
        }
        link(newId, r.principalId(), merged);
        return Result.of(Status.SUCCESS, newId, nextVersion, "updated");
    }

    private Result conflict(Request r) {
        if (r.memoryId() == null || r.expectedVersion() == null) {
            return Result.of(Status.VALIDATION_FAILED, null, null, "memoryId/expectedVersion required");
        }
        LongTermMemory current = memories.selectById(r.memoryId());
        if (current == null) {
            return Result.of(Status.NOT_FOUND, r.memoryId(), null, "not found");
        }
        if (!r.principalId().equals(current.getPrincipalId())) {
            return Result.of(Status.ACCESS_DENIED, r.memoryId(), null, "principal mismatch");
        }
        if (current.getDeletedAt() != null || "REVOKED".equals(current.getStatus())) {
            return Result.of(Status.MEMORY_DELETED, r.memoryId(), current.getVersion(), "deleted");
        }
        if (!"ACTIVE".equals(current.getStatus()) || !Objects.equals(current.getVersion(), r.expectedVersion())) {
            return Result.of(Status.VERSION_CONFLICT, r.memoryId(), current.getVersion(), "not current ACTIVE");
        }
        long newId = memories.nextMemoryId();
        int nextVersion = Math.max(current.getVersion(), memories.maxVersion(
                r.principalId(), current.getScopeKey(), current.getCanonicalKey())) + 1;
        // Legacy semantics: CONFLICT is an additional version; the ACTIVE row stays ACTIVE.
        memories.insert(row(withDefaults(r, current), newId, nextVersion, "CONFLICT"));
        return Result.of(Status.SUCCESS, newId, nextVersion, "conflict recorded");
    }

    private Result invalidate(Request r) {
        return transition(r, "INVALIDATE");
    }

    private Result delete(Request r) {
        String principal = r.principalId();
        if (r.memoryId() == null || r.expectedVersion() == null) {
            return Result.of(Status.VALIDATION_FAILED, null, null, "memoryId/expectedVersion required");
        }
        LongTermMemory current = memories.selectById(r.memoryId());
        if (current == null) {
            return Result.of(Status.NOT_FOUND, r.memoryId(), null, "not found");
        }
        if (!principal.equals(current.getPrincipalId())) {
            return Result.of(Status.ACCESS_DENIED, r.memoryId(), null, "principal mismatch");
        }
        if (current.getDeletedAt() != null) {
            return Result.of(Status.MEMORY_DELETED, r.memoryId(), current.getVersion(), "already deleted");
        }
        int done = changes.deleteCas(r.memoryId(), principal, r.expectedVersion());
        if (done == 0) {
            return Result.of(Status.VERSION_CONFLICT, r.memoryId(), current.getVersion(), "cas failed");
        }
        return Result.of(Status.SUCCESS, r.memoryId(), current.getVersion(), "deleted");
    }

    private Result transition(Request r, String op) {
        String principal = r.principalId();
        if (r.memoryId() == null || r.expectedVersion() == null) {
            return Result.of(Status.VALIDATION_FAILED, null, null, "memoryId/expectedVersion required");
        }
        LongTermMemory current = memories.selectById(r.memoryId());
        if (current == null) {
            return Result.of(Status.NOT_FOUND, r.memoryId(), null, "not found");
        }
        if (!principal.equals(current.getPrincipalId())) {
            return Result.of(Status.ACCESS_DENIED, r.memoryId(), null, "principal mismatch");
        }
        if (current.getDeletedAt() != null || "REVOKED".equals(current.getStatus())) {
            return Result.of(Status.MEMORY_DELETED, r.memoryId(), current.getVersion(), "deleted");
        }
        int rows = changes.invalidateCas(r.memoryId(), principal, r.expectedVersion());
        if (rows == 0) {
            return Result.of(Status.VERSION_CONFLICT, r.memoryId(), current.getVersion(), "cas failed");
        }
        return Result.of(Status.SUCCESS, r.memoryId(), current.getVersion(), op.toLowerCase() + "d");
    }

    private boolean validateEvidence(Request r) {
        if (r.evidence() == null) {
            return true;
        }
        for (EvidenceRef e : r.evidence()) {
            if (e.messageId() == null || e.conversationId() == null) {
                return false;
            }
            if (changes.countOwnedEvidence(r.principalId(), e.conversationId(), e.messageId()) == 0) {
                return false;
            }
        }
        return true;
    }

    private void link(long memoryId, String principalId, List<EvidenceRef> refs) {
        for (EvidenceRef e : normalized(refs)) {
            changes.linkEvidence(memoryId, principalId, e.conversationId(), e.messageId(), e.runId());
        }
    }

    private static List<EvidenceRef> normalized(List<EvidenceRef> refs) {
        if (refs == null) {
            return List.of();
        }
        List<EvidenceRef> out = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (EvidenceRef e : refs) {
            if (e != null && e.messageId() != null && seen.add(e.messageId())) {
                out.add(e);
            }
        }
        return out;
    }

    private static Set<String> messageIds(List<EvidenceRef> refs) {
        Set<String> ids = new LinkedHashSet<>();
        for (EvidenceRef e : refs) {
            ids.add(e.messageId());
        }
        return ids;
    }

    private static Request withDefaults(Request r, LongTermMemory current) {
        return new Request(r.op(), r.principalId(), r.source(), r.idempotencyKey(), r.memoryId(),
                r.expectedVersion(),
                r.scopeKey() == null ? current.getScopeKey() : r.scopeKey(),
                r.memoryType() == null ? current.getMemoryType() : r.memoryType(),
                r.subject() == null ? current.getSubject() : r.subject(),
                r.predicate() == null ? current.getPredicate() : r.predicate(),
                r.canonicalKey() == null ? current.getCanonicalKey() : r.canonicalKey(),
                r.content() == null ? current.getContent() : r.content(),
                r.embeddingLiteral(), r.confidence(), r.evidence());
    }

    private static LongTermMemory row(Request r, long id, int version, String status) {
        LongTermMemory row = new LongTermMemory();
        row.setMemoryId(id);
        row.setPrincipalId(r.principalId());
        row.setScopeKey(r.scopeKey());
        row.setMemoryType(r.memoryType());
        row.setSubject(r.subject());
        row.setPredicate(r.predicate());
        row.setCanonicalKey(r.canonicalKey());
        row.setContent(r.content());
        row.setContentHash(LongTermMemoryStore.contentHash(r.content()));
        row.setEmbeddingLiteral(r.embeddingLiteral());
        row.setEmbeddingStatus(r.embeddingLiteral() == null ? "PENDING" : "DONE");
        row.setStatus(status);
        row.setVersion(version);
        row.setConfidence(r.confidence() == null ? 0.5f : r.confidence());
        if (r.evidence() != null && !r.evidence().isEmpty()) {
            row.setSourceConversationId(r.evidence().get(0).conversationId());
            row.setSourceMessageId(r.evidence().get(0).messageId());
            row.setSourceRunId(r.evidence().get(0).runId());
        }
        row.setCreatedAt(LocalDateTime.now());
        row.setUpdatedAt(LocalDateTime.now());
        return row;
    }

    private static Result storedResult(Map<String, Object> prior) {
        String outcome = String.valueOf(prior.get("outcome"));
        if ("IN_PROGRESS".equals(outcome)) {
            return Result.of(Status.IDEMPOTENCY_CONFLICT, null, null, "request still in progress");
        }
        Status status;
        try {
            status = Status.valueOf(outcome);
        } catch (RuntimeException e) {
            status = Status.VALIDATION_FAILED;
        }
        Object id = prior.get("memory_id");
        Object ver = prior.get("memory_version");
        return Result.of(status, id == null ? null : ((Number) id).longValue(),
                ver == null ? null : ((Number) ver).intValue(), "idempotent replay");
    }

    private static String hashOf(Request r) {
        String raw = String.join("|", String.valueOf(r.op()), r.principalId(), String.valueOf(r.memoryId()),
                String.valueOf(r.expectedVersion()), String.valueOf(r.scopeKey()), String.valueOf(r.memoryType()),
                String.valueOf(r.subject()), String.valueOf(r.predicate()), String.valueOf(r.canonicalKey()),
                String.valueOf(r.content()), String.valueOf(r.evidence()));
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(raw.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : d) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (Exception e) {
            throw new IllegalStateException("sha256 unavailable", e);
        }
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }
}
