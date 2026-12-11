package com.example.ragdemo.workflow.runtime;

import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

import org.springframework.stereotype.Service;

import com.example.ragdemo.config.RagProperties;
import com.example.ragdemo.mapper.DocumentsMapper;
import com.example.ragdemo.model.entity.KnowledgeDocument;
import com.example.ragdemo.workflow.ingestion.IngestionState;
import com.example.ragdemo.workflow.ingestion.IngestionWorkflowRunner;
import com.example.ragdemo.workflow.runtime.TaskLeaseService.Lease;

import lombok.extern.slf4j.Slf4j;

/**
 * 统一的图执行入口（Step 5 §9）：<b>Kafka Consumer 与恢复调度器都必须经由此处</b>，
 * 不允许绕过它直接调用 {@link IngestionWorkflowRunner}。
 * <p>
 * 职责：
 * <ol>
 *   <li>原子抢占任务执行权（{@link TaskLeaseService#tryAcquire}）——未抢到则直接返回，不启动 Graph；</li>
 *   <li>把 {@code owner + fencingToken} 注入 Graph State，使 {@code persist}/{@code finalize}
 *       的写入受同事务 fencing 保护；</li>
 *   <li>按需选择 {@code args} / {@code resume}（由 Runner 依据 checkpoint 决定）；</li>
 *   <li>失败分类：永久 → {@code failed}；瞬时 → {@code retry_wait} + 退避；
 *       <b>执行权丢失 → 不写任务状态</b>（交给新持有者，避免破坏其状态机）。</li>
 * </ol>
 * <b>注意</b>：本类<b>不</b>标 {@code @Service}，只在 {@code IngestionGraphConfig}
 * （受 {@code rag.workflow.ingestion.enabled} 约束）里注册为 Bean —— 否则开关关闭时
 * 会因缺少 {@link IngestionWorkflowRunner} 而启动失败。
 */
@Slf4j
public class WorkflowExecutionCoordinator {

    private final TaskLeaseService leaseService;
    private final IngestionWorkflowRunner ingestionWorkflowRunner;
    private final DocumentsMapper documentsMapper;
    private final FailureClassifier failureClassifier;
    private final com.example.ragdemo.rag.ingest.IngestionStatusUpdater statusUpdater;
    private final com.example.ragdemo.metrics.RagMetrics metrics;
    private final long leaseTtlSeconds;
    private final long retryBackoffSeconds;
    private final long retryBackoffMaxSeconds;
    private final int maxAttempts;

    /** 本进程内所有执行共用的 Worker ID（同进程内可区分不同 Worker 进程）。 */
    private final String workerId = TaskLeaseService.newWorkerId("worker");

    /** 租约续租调度器（守护线程，单线程足够）。 */
    private final ScheduledExecutorService leaseRenewer = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread thread = new Thread(r, "ingestion-lease-renewer");
        thread.setDaemon(true);
        return thread;
    });

    public WorkflowExecutionCoordinator(TaskLeaseService leaseService,
            IngestionWorkflowRunner ingestionWorkflowRunner, DocumentsMapper documentsMapper,
            FailureClassifier failureClassifier, com.example.ragdemo.rag.ingest.IngestionStatusUpdater statusUpdater,
            com.example.ragdemo.metrics.RagMetrics metrics, RagProperties ragProperties) {
        this.leaseService = leaseService;
        this.ingestionWorkflowRunner = ingestionWorkflowRunner;
        this.documentsMapper = documentsMapper;
        this.failureClassifier = failureClassifier;
        this.statusUpdater = statusUpdater;
        this.metrics = metrics;
        this.leaseTtlSeconds = ragProperties.getWorkflow().getIngestion().getLeaseTtlSeconds();
        this.retryBackoffSeconds = ragProperties.getWorkflow().getIngestion().getRetryBackoffSeconds();
        this.retryBackoffMaxSeconds = ragProperties.getWorkflow().getIngestion().getRetryBackoffMaxSeconds();
        this.maxAttempts = Math.max(1, ragProperties.getWorkflow().getIngestion().getMaxAttempts());
    }

    public String workerId() {
        return workerId;
    }

    public long leaseTtlSeconds() {
        return leaseTtlSeconds;
    }

    /** 按 documentId 执行（供调度器使用）。 */
    public Optional<IngestionState> execute(long documentId, long taskId) {
        KnowledgeDocument document = documentsMapper.selectById(documentId);
        if (document == null) {
            throw new IllegalStateException("ACADEMIC_DOWNLOAD_FAILED: 文档不存在 documentId=" + documentId);
        }
        return execute(document, taskId);
    }

    /**
     * 唯一运行入口。
     *
     * @return 未取得执行权时为空；否则返回图终态（异常会向上抛出，任务状态已按分类处理）
     */
    public Optional<IngestionState> execute(KnowledgeDocument document, long taskId) {
        long started = System.currentTimeMillis();
        try (var ignored = com.example.ragdemo.common.RequestContext.openScope(
                com.example.ragdemo.common.RequestContext.TASK_ID, taskId)) {
            return doExecute(document, taskId, started);
        }
    }

    private Optional<IngestionState> doExecute(KnowledgeDocument document, long taskId, long started) {
        Optional<Lease> acquired = leaseService.tryAcquire(taskId, workerId, leaseTtlSeconds);
        if (acquired.isEmpty()) {
            log.info("未取得执行权，跳过本次执行: taskId={}, worker={}", taskId, workerId);
            return Optional.empty();
        }
        Lease lease = acquired.get();
        try {
            IngestionState state = runGraphWithRenewal(document, taskId, lease);
            if ("FINISHED".equals(state.status())) {
                // finalize 节点已用 owner+token 标记成功；此处仅记录
                log.info("入库图完成: taskId={}, owner={}, token={}", taskId, lease.owner(),
                        lease.fencingToken());
                metrics.ingestion("success", System.currentTimeMillis() - started);
                return Optional.of(state);
            }
            // 图未走到 END（例如被人工中断/状态未收敛）：不标成功，交给调度器继续
            log.warn("入库图未到达 END，转入待恢复: taskId={}, status={}", taskId, state.status());
            leaseService.markRetryWait(lease, "GRAPH_NOT_FINISHED", "status=" + state.status(),
                    retryBackoffSeconds);
            metrics.ingestion("retry_wait", System.currentTimeMillis() - started);
            return Optional.of(state);
        } catch (RuntimeException e) {
            FailureClassifier.Result result = failureClassifier.classify(e);
            String message = brief(e);
            switch (result.kind()) {
                case LEASE_LOST -> log.warn("执行权已易主，旧 Worker 不写任何状态: taskId={}, owner={}",
                        taskId, lease.owner());
                case PERMANENT -> {
                    statusUpdater.markFailedGuarded(taskId, document.getId(), lease.owner(), lease.fencingToken(),
                            result.code(), message);
                }
                case TRANSIENT -> {
                    int attempts = leaseService.attempts(taskId);
                    if (attempts >= maxAttempts) {
                        // P1-A（R-B4）：重试预算耗尽 ⇒ 明确终态，不再进入 retry_wait
                        log.warn("重试预算耗尽: taskId={}, attempts={}, max={}", taskId, attempts, maxAttempts);
                        statusUpdater.markFailedGuarded(taskId, document.getId(), lease.owner(),
                                lease.fencingToken(), "MAX_ATTEMPTS_EXCEEDED", message);
                    } else {
                        long backoff = backoffSeconds(attempts);
                        leaseService.markRetryWait(lease, result.code(), message, backoff);
                        log.info("瞬态失败，进入重试等待: taskId={}, attempts={}, backoffSeconds={}", taskId, attempts,
                                backoff);
                    }
                }
            }
            // 状态转换已由本协调层完成 ⇒ 用受检异常告知上层"不要再兜底写状态"
            String outcome = switch (result.kind()) {
                case LEASE_LOST -> "fencing_rejected";
                case PERMANENT -> "failed";
                case TRANSIENT -> leaseService.attempts(taskId) >= maxAttempts ? "failed" : "retry_wait";
            };
            metrics.ingestion(outcome, System.currentTimeMillis() - started);
            throw new WorkflowHandledException(result.kind(), result.code(), message, e);
        }
    }

    /** 指数退避：base * 2^(attempts-1)，上限 retryBackoffMaxSeconds（不阻塞线程）。 */
    long backoffSeconds(int attempts) {
        int exponent = Math.max(0, Math.min(attempts - 1, 10));
        long value = retryBackoffSeconds * (1L << exponent);
        return Math.max(retryBackoffSeconds, Math.min(value, retryBackoffMaxSeconds));
    }


    private static String brief(Throwable e) {
        String message = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
        return message.length() > 1000 ? message.substring(0, 1000) : message;
    }

    /**
     * 执行图并在执行期间<b>周期性续租</b>（step5 §4.2：长 Marker 解析不得因超过初始 TTL 被误接管）。
     * <p>
     * 续租失败不直接中止运行 —— 真正的保护是 {@code persist}/{@code finalize} 里
     * <b>同事务的 owner+token 校验</b>：一旦执行权被接管，迟到写入会被 {@code FENCING_REJECTED} 拒绝。
     */
    private IngestionState runGraphWithRenewal(KnowledgeDocument document, long taskId, Lease lease) {
        long periodSeconds = Math.max(1L, leaseTtlSeconds / 3);
        ScheduledFuture<?> renewal = leaseRenewer.scheduleAtFixedRate(() -> {
            try {
                if (!leaseService.renew(lease, leaseTtlSeconds)) {
                    log.warn("续租失败（执行权可能已易主）: taskId={}, owner={}, token={}",
                            taskId, lease.owner(), lease.fencingToken());
                }
            } catch (Exception e) {
                log.warn("续租异常: taskId={}, err={}", taskId, e.toString());
            }
        }, periodSeconds, periodSeconds, TimeUnit.SECONDS);
        try {
            return ingestionWorkflowRunner.startOrResume(document, taskId, lease)
                    .orElseThrow(() -> new IllegalStateException(
                            "INGESTION_STATE_MISMATCH: 图未返回状态 taskId=" + taskId));
        } finally {
            renewal.cancel(false);
        }
    }
}
