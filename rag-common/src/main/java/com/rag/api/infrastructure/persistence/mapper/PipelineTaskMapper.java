package com.rag.api.infrastructure.persistence.mapper;

import com.rag.api.infrastructure.persistence.entity.PipelineTaskEntity;
import org.apache.ibatis.annotations.Param;

import java.util.List;

public interface PipelineTaskMapper {

    PipelineTaskEntity selectById(@Param("id") Long id);

    /**
     * 条件领取：仅当任务仍为 PENDING 时原子置为 RUNNING。
     * 返回 1 表示领取成功；0 表示已被其他 Worker 领取或状态已变化（重复消息安全跳过）。
     */
    int claimPending(@Param("id") Long id);

    /** 扫描长时间未更新、可能因 Worker 崩溃而卡住的 PENDING/RUNNING 任务。 */
    List<PipelineTaskEntity> selectStaleTasks(@Param("minutes") int minutes);

    /** 任务心跳：长耗时任务在各阶段刷新 updated_at，避免被僵尸任务扫描误判重复投递。 */
    int touchRunningByDocumentId(@Param("documentId") Long documentId);

    /** 任务心跳（按任务 ID）：由运行中任务注册表定时刷新，单阶段耗时长时也能持续保活。 */
    int touchRunningById(@Param("id") Long id);

    /**
     * 僵尸任务重置（CAS）：仅当任务仍是扫描时的状态、且 updated_at 仍早于阈值时才置回 PENDING。
     * 返回 1 才允许重投，避免把扫描后刚被领取或刚恢复心跳的任务误判重投。
     */
    int resetStaleToPending(@Param("id") Long id, @Param("status") String status,
                            @Param("minutes") int minutes);

    int insert(PipelineTaskEntity entity);

    int updateById(PipelineTaskEntity entity);

    /** 停止处理时直接取消仍在排队（PENDING）的任务。 */
    int cancelPendingByDocumentId(@Param("documentId") Long documentId);

    int logicDeleteByDocumentId(@Param("documentId") Long documentId);

    int logicDeleteByKbId(@Param("kbId") Long kbId);
}
