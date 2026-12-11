package com.example.ragdemo.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.example.ragdemo.model.entity.KnowledgeDocument;
import com.example.ragdemo.model.vo.DocumentVO;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;

import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Update;

import java.util.List;

/**
 * documents 表 Mapper
 * <p>
 * 继承 BaseMapper 获得内置 CRUD 方法，再加自定义查询。
 */
@Mapper
public interface DocumentsMapper extends BaseMapper<KnowledgeDocument> {

    /**
     * 获取所有已上传文档列表，按上传时间倒序
     */
    @Select("SELECT id, file_name AS fileName, status, TO_CHAR(created_at, 'YYYY-MM-DD HH24:MI:SS') AS uploadTime FROM documents ORDER BY created_at DESC")
    List<DocumentVO> selectDocumentList();

    /**
     * 更新文档状态和进度
     */
    @Update("UPDATE documents SET status = #{status}, progress = #{progress}, error_message = #{errorMessage}, updated_at = NOW() WHERE id = #{id}")
    int updateStatus(@Param("id") Long id,
                     @Param("status") String status,
                     @Param("progress") int progress,
                     @Param("errorMessage") String errorMessage);

    /**
     * 更新文档的 chunk 数量
     */
    @Update("UPDATE documents SET chunk_count = #{chunkCount}, updated_at = NOW() WHERE id = #{id}")
    int updateChunkCount(@Param("id") Long id, @Param("chunkCount") int chunkCount);

    /**
     * 回填存储路径。
     * <p>
     * 上传流程为「先插 documents 行取 id → 再算 artifact key → 再上传 MinIO」，
     * 因为 ACADEMIC 链路的 key 含 documentId（决策 D2），必须先有 id。
     */
    @Update("UPDATE documents SET storage_path = #{storagePath}, updated_at = NOW() WHERE id = #{id}")
    int updateStoragePath(@Param("id") Long id, @Param("storagePath") String storagePath);

    /**
     * P1-Final-E：确认上传时的 CAS 写入。
     * <p>仅当文档仍处于 uploaded 且 storage_path 为空时成功；若已被悬挂扫描判定为 failed，
     * 返回 0，调用方必须回滚（不得把迟到的确认写成成功）。
     */
    @Update("UPDATE documents SET storage_path = #{storagePath}, updated_at = NOW() "
            + "WHERE id = #{id} AND status = 'uploaded' AND (storage_path IS NULL OR storage_path = '')")
    int confirmStoragePath(@Param("id") Long id, @Param("storagePath") String storagePath);

    /**
     * P1-Final-E：候选悬挂上传（uploaded + storage_path 为空 + 无 task + 超过安全时限）。
     */
    @Select("SELECT d.id FROM documents d WHERE d.status = 'uploaded' AND (d.storage_path IS NULL OR d.storage_path = '') "
            + "AND d.created_at < #{cutoff} AND NOT EXISTS "
            + "(SELECT 1 FROM ingestion_tasks t WHERE t.document_id = d.id) "
            + "ORDER BY d.id LIMIT #{limit}")
    List<Long> findStaleUploads(@Param("cutoff") java.time.LocalDateTime cutoff, @Param("limit") int limit);

    /**
     * P1-Final-E：原子收敛悬挂上传（条件更新；并发 confirm 先提交则本语句不命中）。
     */
    @Update("UPDATE documents SET status = 'failed', progress = 100, "
            + "error_message = 'UPLOAD_INTERRUPTED: upload confirmation never committed', updated_at = NOW() "
            + "WHERE id = #{id} AND status = 'uploaded' AND (storage_path IS NULL OR storage_path = '') "
            + "AND NOT EXISTS (SELECT 1 FROM ingestion_tasks t WHERE t.document_id = documents.id)")
    int markUploadInterrupted(@Param("id") Long id);
}