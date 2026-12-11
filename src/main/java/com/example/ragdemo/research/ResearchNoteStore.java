package com.example.ragdemo.research;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Map;
import java.util.regex.Pattern;

import org.springframework.stereotype.Service;

import com.example.ragdemo.service.MinioService;
import com.fasterxml.jackson.databind.ObjectMapper;

import lombok.extern.slf4j.Slf4j;

/**
 * Step 3F：最小 ResearchNoteStore（仅 MinIO artifact，不新增数据库表、不写长期记忆）。
 *
 * <p>对象路径：{@code research/<taskId>/notes/<documentId>.json}。
 * 安全：taskId/documentId 白名单字符 + 路径不来自模型；principalId/knowledgeBaseId 写入并在读取时校验；
 * 幂等：内容哈希相同则 no-op；已存在更完整的笔记时拒绝覆盖（避免静默降级）。
 */
@Slf4j
@Service
public class ResearchNoteStore {

    public record Note(String schemaVersion, String taskId, String principalId, long knowledgeBaseId,
            long documentId, String paperTitle, String rawNoteText, String verificationStatus,
            String contentHash, String createdAt, String updatedAt) {
    }

    private static final Pattern SAFE = Pattern.compile("[A-Za-z0-9_-]{1,64}");
    private static final String SCHEMA = "research-note-v1";

    private final MinioService minio;
    private final ObjectMapper mapper;

    public ResearchNoteStore(MinioService minio, ObjectMapper mapper) {
        this.minio = minio;
        this.mapper = mapper;
    }

    public Note save(String taskId, String principalId, long knowledgeBaseId, long documentId,
            String paperTitle, String rawNoteText, String verificationStatus) {
        requireSafe("taskId", taskId);
        if (principalId == null || principalId.isBlank()) {
            throw new IllegalArgumentException("principalId required");
        }
        String path = path(taskId, documentId);
        String hash = sha256(rawNoteText == null ? "" : rawNoteText);
        Note existing = readOrNull(path);
        if (existing != null) {
            if (existing.contentHash().equals(hash)) {
                return existing; // 幂等
            }
            if (existing.rawNoteText() != null && rawNoteText != null
                    && rawNoteText.length() < existing.rawNoteText().length()) {
                throw new IllegalStateException("REFUSE_OVERWRITE_WITH_SHORTER_NOTE: " + path);
            }
        }
        Instant now = Instant.now();
        Note note = new Note(SCHEMA, taskId, principalId, knowledgeBaseId, documentId,
                paperTitle, rawNoteText, verificationStatus == null ? "EXTRACTED_UNVERIFIED" : verificationStatus,
                hash, existing == null ? now.toString() : existing.createdAt(), now.toString());
        try {
            minio.upload(mapper.writeValueAsBytes(note), path, "application/json");
        } catch (Exception e) {
            throw new IllegalStateException("NOTE_STORE_WRITE_FAILED: " + e.getClass().getSimpleName(), e);
        }
        return note;
    }

    public Note load(String taskId, String principalId, long knowledgeBaseId, long documentId) {
        requireSafe("taskId", taskId);
        Note note = readOrNull(path(taskId, documentId));
        if (note == null) {
            return null;
        }
        if (!note.taskId().equals(taskId) || note.knowledgeBaseId() != knowledgeBaseId
                || note.documentId() != documentId || !note.principalId().equals(principalId)) {
            throw new SecurityException("NOTE_SCOPE_MISMATCH");
        }
        return note;
    }

    private Note readOrNull(String path) {
        try (InputStream in = minio.download(path)) {
            return mapper.readValue(in, Note.class);
        } catch (Exception e) {
            return null;
        }
    }

    private static String path(String taskId, long documentId) {
        return "research/" + taskId + "/notes/" + documentId + ".json";
    }

    private static void requireSafe(String name, String value) {
        if (value == null || !SAFE.matcher(value).matches()) {
            throw new IllegalArgumentException("UNSAFE_" + name);
        }
    }

    private static String sha256(String text) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(d);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    static Map<String, String> emptyRefs() {
        return Map.of();
    }
}
