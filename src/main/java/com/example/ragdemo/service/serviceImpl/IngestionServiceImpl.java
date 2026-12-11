package com.example.ragdemo.service.serviceImpl;

import com.example.ragdemo.config.RagProperties;
import com.example.ragdemo.mapper.DocumentChunkMapper;
import com.example.ragdemo.mapper.DocumentsMapper;
import com.example.ragdemo.model.entity.KnowledgeDocument;
import com.example.ragdemo.rag.ingest.AcademicIngestionService;
import com.example.ragdemo.rag.ingest.IngestionStatusUpdater;
import com.example.ragdemo.rag.ingest.ParseMode;
import com.example.ragdemo.rag.parser.DocumentParseService;
import com.example.ragdemo.service.IngestionService;
import com.example.ragdemo.service.MinioService;
import com.example.ragdemo.model.param.DocumentChunkInsertParam;
import com.example.ragdemo.util.VectorUtils;
import com.example.ragdemo.workflow.runtime.WorkflowExecutionCoordinator;
import com.example.ragdemo.workflow.runtime.WorkflowReconciliationService;

import dev.langchain4j.data.document.Document;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.EmbeddingModel;
import lombok.extern.slf4j.Slf4j;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

import java.io.InputStream;
import java.time.LocalDateTime;
import java.util.List;

@Slf4j
@Service
public class IngestionServiceImpl implements IngestionService {

    private final DocumentsMapper documentsMapper;
    private final DocumentChunkMapper documentChunkMapper;
    private final MinioService minioService;
    private final DocumentParseService documentParserService;
    private final EmbeddingModel embeddingModel;
    private final TextSplitterService textSplitterService;
    private final IngestionStatusUpdater statusUpdater;
    private final AcademicIngestionService academicIngestionService;
    private final RagProperties ragProperties;
    /** 图组件仅当 {@code rag.workflow.ingestion.enabled=true} 时存在 ⇒ 用 Provider 避免强制依赖 */
    private final ObjectProvider<WorkflowExecutionCoordinator> ingestionCoordinatorProvider;
    private final ObjectProvider<WorkflowReconciliationService> ingestionReconciliationProvider;

    public IngestionServiceImpl(DocumentsMapper documentsMapper,
            DocumentChunkMapper documentChunkMapper,
            MinioService minioService,
            DocumentParseService documentParserService,
            EmbeddingModel embeddingModel,
            TextSplitterService textSplitterService,
            IngestionStatusUpdater statusUpdater,
            AcademicIngestionService academicIngestionService,
            RagProperties ragProperties,
            ObjectProvider<WorkflowExecutionCoordinator> ingestionCoordinatorProvider,
            ObjectProvider<WorkflowReconciliationService> ingestionReconciliationProvider) {
        this.documentsMapper = documentsMapper;
        this.documentChunkMapper = documentChunkMapper;
        this.minioService = minioService;
        this.documentParserService = documentParserService;
        this.embeddingModel = embeddingModel;
        this.textSplitterService = textSplitterService;
        this.statusUpdater = statusUpdater;
        this.academicIngestionService = academicIngestionService;
        this.ragProperties = ragProperties;
        this.ingestionCoordinatorProvider = ingestionCoordinatorProvider;
        this.ingestionReconciliationProvider = ingestionReconciliationProvider;
    }

    @Override
    public void ingest(Long documentId, Long taskId) {
        /* 解析文档业务步骤 */
        // 1. 更新IngestionTask表任务状态
        statusUpdater.markTaskRunning(taskId);
        // 2. 获取文档原始信息
        KnowledgeDocument knowledgeDocument = documentsMapper.selectById(documentId);
        if (knowledgeDocument == null) {
            statusUpdater.markTaskFailed(taskId, "文档不存在");
            return;
        }
        // 3. 分流：先确定 parseMode（纯解析、无副作用），它决定是否需要"Graph 对账优先"
        ParseMode parseMode = ParseMode.from(knowledgeDocument.getParseMode());
        boolean graphIngestion = parseMode == ParseMode.ACADEMIC
                && ragProperties.getWorkflow().getIngestion().isEnabled();
        log.info("入库分流: documentId={}, parseMode={}, graphIngestion={}",
                documentId, parseMode, graphIngestion);

        // 4. 图入库路径（Step 5）：先做三态对账再决定是否执行。
        //    必须在 indexed 短路【之前】—— 否则"Persist 已提交、Graph 未 END、task 未 success"
        //    会被永久跳过 Finalize（step5 §3-A3 强制验收项）。
        if (graphIngestion) {
            try {
                WorkflowReconciliationService reconciliation = ingestionReconciliationProvider.getIfAvailable();
                WorkflowExecutionCoordinator coordinator = ingestionCoordinatorProvider.getIfAvailable();
                if (reconciliation == null || coordinator == null) {
                    throw new IllegalStateException("rag.workflow.ingestion.enabled=true 但图组件未装配"
                            + "（检查 IngestionGraphConfig 的条件与属性名）");
                }
                // 统一入口（与恢复调度器共用同一实现）：
                // 无 checkpoint ⇒ 首次执行；Graph 未 END ⇒ resume 补完；
                // Graph 已 END ⇒ 对齐 task 状态（幂等）；已 failed ⇒ 不自动重跑。
                WorkflowReconciliationService.Result result =
                        reconciliation.recoverOrExecute(knowledgeDocument, taskId);
                log.info("ACADEMIC 图对账/执行: taskId={}, outcome={}, detail={}",
                        taskId, result.outcome(), result.detail());
            } catch (com.example.ragdemo.workflow.runtime.WorkflowHandledException e) {
                // P1-A（R-B1）：协调层已完成状态转换（failed / retry_wait / 失权不写）。
                // 外层**不得**再无条件覆盖，只记录可观测信息。
                log.info("入库异常已由协调层处理，保持其状态: taskId={}, kind={}, code={}", taskId, e.kind(),
                        e.code());
            } catch (Exception e) {
                String message = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
                // P1-A（R-B2）：兜底只在"任务仍未被任何 Worker 持有"时生效，避免覆盖他人状态。
                int updated = statusUpdater.failTaskIfUnclaimed(taskId, message);
                if (updated == 1) {
                    statusUpdater.updateDocumentStatus(documentId, "failed", 100, message);
                }
                log.error("图入库异常（协调层之前）: taskId={}, documentId={}", taskId, documentId, e);
            }
            return;
        }

        // 5. 旧链路（GENERIC；或 ACADEMIC 未开启图开关）：行为与 Step 4 之前完全一致
        if ("indexed".equals(knowledgeDocument.getStatus())) {
            statusUpdater.markTaskSuccess(taskId);
            return;
        }
        try {
            if (parseMode == ParseMode.ACADEMIC) {
                // 学术链路自己管理 parsing/chunking/embedding/indexed 与任务状态
                academicIngestionService.ingest(knowledgeDocument, taskId);
            } else {
                ingestGeneric(knowledgeDocument, taskId);
            }
        } catch (Exception e) {
            String message = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
            statusUpdater.updateDocumentStatus(documentId, "failed", 100, message);
            statusUpdater.markTaskFailed(taskId, message);
        }
    }

    /** GENERIC 链路（原有逻辑，行为不变）。 */
    private void ingestGeneric(KnowledgeDocument knowledgeDocument, Long taskId) {
        Long documentId = knowledgeDocument.getId();
        // 5. 更新文档状态
        updateDocumentStatus(documentId, "parsing", 20, null);

        // 5. 从 MinIO 下载原始文件
        try (InputStream inputStream = minioService.download(knowledgeDocument.getStoragePath())) {

            // 6. 解析文档
            Document document = documentParserService.parse(
                    inputStream,
                    knowledgeDocument.getFileName());

            if (document == null || document.text() == null || document.text().isBlank()) {
                updateDocumentStatus(documentId, "failed", 100, "文档未提取到有效文本");
                markTaskFailed(taskId, "文档未提取到有效文本");
                return;
            }

            // 7. 更新状态：分块中
            updateDocumentStatus(documentId, "chunking", 45, null);

            // 8. 文档分块
            List<TextSegment> segments = textSplitterService.split(document);

            if (segments == null || segments.isEmpty()) {
                updateDocumentStatus(documentId, "failed", 100, "文档分块结果为空");
                markTaskFailed(taskId, "文档分块结果为空");
                return;
            }

            // 9. 更新 chunk 数量
            updateChunkCount(documentId, segments.size());

            // 10. 更新状态：向量化中
            updateDocumentStatus(documentId, "embedding", 70, null);

            // 11. 生成 embedding
            List<Embedding> embeddings = embeddingModel.embedAll(segments).content();

            // 12. 保存 chunk + embedding，并标记 indexed
            saveChunksAndMarkIndexed(
                    knowledgeDocument,
                    taskId,
                    segments,
                    embeddings);

        } catch (Exception e) {
            String msg = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
            updateDocumentStatus(documentId, "failed", 100, msg);
            markTaskFailed(taskId, msg);
        }
    }

    // ==================== 状态更新（统一委托给 IngestionStatusUpdater，两条链路共用一份实现） ====================

    private void markTaskRunning(Long taskId) {
        statusUpdater.markTaskRunning(taskId);
    }

    private void markTaskSuccess(Long taskId) {
        statusUpdater.markTaskSuccess(taskId);
    }

    private void markTaskFailed(Long taskId, String errorMessage) {
        statusUpdater.markTaskFailed(taskId, errorMessage);
    }

    private void updateDocumentStatus(Long documentId, String status, int progress, String errorMessage) {
        statusUpdater.updateDocumentStatus(documentId, status, progress, errorMessage);
    }

    private void updateChunkCount(Long documentId, int count) {
        statusUpdater.updateChunkCount(documentId, count);
    }

    private void saveChunksAndMarkIndexed(KnowledgeDocument doc, Long taskId,
            List<TextSegment> segments, List<Embedding> embeddings) {
        // 1. 先清空旧 chunk（支持重试幂等）
        documentChunkMapper.deleteByDocumentId(doc.getId());

        // 2. 逐条插入 chunk + embedding
        for (int i = 0; i < segments.size(); i++) {
            TextSegment segment = segments.get(i);
            Embedding embedding = embeddings.get(i);

            DocumentChunkInsertParam param = new DocumentChunkInsertParam();
            param.setDocumentId(doc.getId());
            param.setKnowledgeBaseId(doc.getKnowledgeBaseId());
            param.setChunkIndex(i);
            param.setContent(segment.text());
            param.setEmbedding(VectorUtils.toPgVector(embedding.vector()));
            // 修复（Step 5 排查中发现）：document_chunks.metadata 为 NOT NULL（DDL 默认 '{}'::jsonb），
            // 但本 INSERT 会【显式】写入 metadata 列 ⇒ 传 null 时数据库默认值不生效，直接违反 NOT NULL，
            // 导致 GENERIC 入库必然失败。GENERIC 链路没有长尾字段，显式写空 JSON。
            param.setMetadata("{}");

            documentChunkMapper.insertChunkWithEmbedding(param);
        }

        // 3. 更新文档状态为 indexed + 标记任务成功
        updateDocumentStatus(doc.getId(), "indexed", 100, null);
        markTaskSuccess(taskId);

        log.info("chunk 入库完成: documentId={}, chunkCount={}", doc.getId(), segments.size());
    }
}
