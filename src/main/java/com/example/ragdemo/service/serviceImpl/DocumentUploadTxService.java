package com.example.ragdemo.service.serviceImpl;

import java.time.LocalDateTime;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.example.ragdemo.mapper.DocumentsMapper;
import com.example.ragdemo.mapper.IngestionTaskMapper;
import com.example.ragdemo.model.entity.IngestionTask;
import com.example.ragdemo.model.entity.KnowledgeDocument;

/**
 * 上传阶段的**短事务**边界（P1-D / D1）。
 *
 * <p>MinIO 网络上传必须发生在事务之外；本类只负责三件事：
 * <ol>
 *   <li>{@link #createPending} 先插入 documents（拿到 id，用于 MinIO key）；</li>
 *   <li>{@link #confirmUploaded} 回填 storage_path 并创建 ingestion_tasks(pending)；</li>
 *   <li>{@link #markUploadFailed} 上传/确认失败时把文档置为 failed（不创建任务）。</li>
 * </ol>
 *
 * <p>跨存储一致性：MinIO 成功但确认事务失败 ⇒ 文档行存在但未回填 key、无任务；
 * 按 id 命名的对象可能成为孤儿（记录为残余风险，不做无保护的删除补偿）。
 */
@Service
public class DocumentUploadTxService {

    private final DocumentsMapper documentsMapper;
    private final IngestionTaskMapper ingestionTaskMapper;

    public DocumentUploadTxService(DocumentsMapper documentsMapper, IngestionTaskMapper ingestionTaskMapper) {
        this.documentsMapper = documentsMapper;
        this.ingestionTaskMapper = ingestionTaskMapper;
    }

    @Transactional
    public void createPending(KnowledgeDocument document) {
        documentsMapper.insert(document);
    }

    @Transactional
    public IngestionTask confirmUploaded(long documentId, String storagePath, long knowledgeBaseId) {
        // P1-Final-E：CAS —— 若悬挂扫描已把文档收敛为 failed，迟到确认必须失败（回滚，不建 task）
        if (documentsMapper.confirmStoragePath(documentId, storagePath) != 1) {
            throw new IllegalStateException("UPLOAD_INTERRUPTED: document " + documentId
                    + " is no longer in uploaded state (swept or already confirmed)");
        }
        IngestionTask task = new IngestionTask();
        task.setDocumentId(documentId);
        task.setKnowledgeBaseId(knowledgeBaseId);
        task.setStatus("pending");
        task.setProgress(0);
        task.setCreatedAt(LocalDateTime.now());
        task.setUpdatedAt(LocalDateTime.now());
        ingestionTaskMapper.insert(task);
        return task;
    }

    @Transactional
    public void markUploadFailed(long documentId, String message) {
        String safe = message == null ? "UPLOAD_FAILED"
                : (message.length() > 500 ? message.substring(0, 500) : message);
        documentsMapper.updateStatus(documentId, "failed", 100, safe);
    }
}
