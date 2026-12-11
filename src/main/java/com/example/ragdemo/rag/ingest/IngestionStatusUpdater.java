package com.example.ragdemo.rag.ingest;

import java.time.LocalDateTime;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.example.ragdemo.mapper.DocumentsMapper;
import com.example.ragdemo.mapper.IngestionTaskMapper;

import lombok.extern.slf4j.Slf4j;

/**
 * 入库状态/任务状态更新的唯一入口（两条链路共用）。
 * <p>
 * 抽出来的原因：GENERIC 与 ACADEMIC 两条链路必须表现<b>一致的失败语义</b>
 * （skill §10），若各自实现一套状态更新，迟早会漂移。
 */
@Slf4j
@Service
public class IngestionStatusUpdater {

    private final DocumentsMapper documentsMapper;
    private final IngestionTaskMapper ingestionTaskMapper;

    public IngestionStatusUpdater(DocumentsMapper documentsMapper,
            IngestionTaskMapper ingestionTaskMapper) {
        this.documentsMapper = documentsMapper;
        this.ingestionTaskMapper = ingestionTaskMapper;
    }

    public void markTaskRunning(Long taskId) {
        ingestionTaskMapper.markRunning(taskId);
        log.info("任务开始执行: taskId={}", taskId);
    }

    public void markTaskSuccess(Long taskId) {
        ingestionTaskMapper.updateStatus(taskId, "success", null, LocalDateTime.now());
        log.info("任务执行成功: taskId={}", taskId);
    }

    public void markTaskFailed(Long taskId, String errorMessage) {
        ingestionTaskMapper.updateStatus(taskId, "failed", errorMessage, LocalDateTime.now());
        log.error("任务执行失败: taskId={}, error={}", taskId, errorMessage);
    }

    public void updateDocumentStatus(Long documentId, String status, int progress, String errorMessage) {
        documentsMapper.updateStatus(documentId, status, progress, errorMessage);
        log.info("文档状态更新: documentId={}, status={}, progress={}", documentId, status, progress);
    }

    /**
     * P1-A（R-B2）：**受执行权保护的**文档状态写入。
     *
     * <p>在同一个事务内先 {@code SELECT … FOR UPDATE} 校验 `task_id + lease_owner + fencing_token + running`，
     * 通过后才写 `documents.status`；校验失败返回 false（**调用方不得把它当成功**）。
     * <p>没有租约的调用（旧链路/无 fencing 的 PoC）请继续使用 {@link #updateDocumentStatus}。
     */
    @Transactional
    public boolean updateDocumentStatusGuarded(long taskId, long documentId, String owner, long token,
            String status, int progress, String errorMessage) {
        if (owner == null || owner.isBlank() || token <= 0) {
            return false;
        }
        Long locked = ingestionTaskMapper.lockOwnedToken(taskId, owner, token);
        if (locked == null) {
            log.warn("[ingestion-fencing] 文档状态写入被拒绝（执行权失效）: taskId={}, documentId={}, owner={}, token={}",
                    taskId, documentId, owner, token);
            return false;
        }
        documentsMapper.updateStatus(documentId, status, progress, errorMessage);
        return true;
    }

    /**
     * 图节点使用的便捷入口（P1-A）：有租约 ⇒ 走守卫写入，失败抛 {@code FENCING_REJECTED}；
     * 无租约（PoC/旧路径）⇒ 保持原有行为。
     */
    @Transactional
    public void updateDocumentStatusForLease(long taskId, long documentId, String owner, long token,
            String status, int progress, String errorMessage) {
        if (owner == null || owner.isBlank() || token <= 0) {
            updateDocumentStatus(documentId, status, progress, errorMessage);
            return;
        }
        if (!updateDocumentStatusGuarded(taskId, documentId, owner, token, status, progress, errorMessage)) {
            throw new IllegalStateException("FENCING_REJECTED: 文档状态写入被拒绝（执行权失效）taskId="
                    + taskId + ", documentId=" + documentId);
        }
        log.info("文档状态更新（受租约保护）: taskId={}, documentId={}, status={}, progress={}", taskId, documentId,
                status, progress);
    }

    /**
     * P1-A（R-B1/R-B2）：**同一事务内**校验执行权 → 写 task 终态 → 写 document 终态。
     * <p>先锁任务行（owner+token+running），任何一步失败都整体回滚；
     * 返回 false 表示执行权已失效（调用方不得再写任何状态）。
     */
    @Transactional
    public boolean markFailedGuarded(long taskId, long documentId, String owner, long token, String errorCode,
            String errorMessage) {
        if (owner == null || owner.isBlank() || token <= 0) {
            return false;
        }
        Long locked = ingestionTaskMapper.lockOwnedToken(taskId, owner, token);
        if (locked == null) {
            log.warn("[ingestion-fencing] 终态写入被拒绝（执行权失效）: taskId={}, owner={}, token={}", taskId, owner,
                    token);
            return false;
        }
        int rows = ingestionTaskMapper.markFailedOrRetryIfOwner(taskId, owner, token, "failed", errorCode,
                errorMessage, 0);
        if (rows != 1) {
            throw new IllegalStateException("FENCING_REJECTED: task 终态写入被拒绝 taskId=" + taskId);
        }
        if (documentId > 0) {
            documentsMapper.updateStatus(documentId, "failed", 100, errorMessage);
        }
        log.error("任务最终失败: taskId={}, documentId={}, code={}", taskId, documentId, errorCode);
        return true;
    }

    /**
     * P1-A：**仅当任务仍未被任何 Worker 持有**时才标记 failed（协调层之前发生意外异常时的安全兜底）。
     *
     * @return 1 = 已标记；0 = 任务已被领取/已终态（不得再写文档失败）
     */
    public int failTaskIfUnclaimed(long taskId, String errorMessage) {
        int updated = ingestionTaskMapper.markFailedIfUnclaimed(taskId, errorMessage);
        if (updated == 1) {
            log.error("任务失败（未被领取）: taskId={}, error={}", taskId, errorMessage);
        } else {
            log.warn("任务已被领取或已终态，跳过兜底 failed: taskId={}", taskId);
        }
        return updated;
    }

    public void updateChunkCount(Long documentId, int count) {
        documentsMapper.updateChunkCount(documentId, count);
        log.info("更新 chunk 数量: documentId={}, chunkCount={}", documentId, count);
    }
}
