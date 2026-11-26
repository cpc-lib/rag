package com.rag.worker.consumer;

import com.rag.api.infrastructure.persistence.mapper.PipelineTaskMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 任务心跳：记录本进程正在执行的任务，定时刷新 {@code pipeline_task.updated_at}。
 *
 * <p>解析大 PDF/Excel 时单个阶段可能远超僵尸任务扫描阈值，只靠阶段切换刷新心跳不够；
 * 由本组件按固定间隔保活，进程崩溃后停止刷新，{@code StaleTaskRecovery} 才能在较短时间内
 * 判定任务失联并重投（{@code rag.worker.stale-task-minutes}）。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class TaskHeartbeat {

    private final PipelineTaskMapper taskMapper;
    private final Set<Long> running = ConcurrentHashMap.newKeySet();

    /** 任务开始执行（条件领取成功后）登记。 */
    public void start(long taskId) {
        running.add(taskId);
    }

    /** 任务结束（成功/失败/取消）注销。 */
    public void stop(long taskId) {
        running.remove(taskId);
    }

    @Scheduled(fixedDelayString = "${rag.worker.task-heartbeat-interval-ms:60000}")
    public void flush() {
        for (Long taskId : running) {
            try {
                taskMapper.touchRunningById(taskId);
            } catch (Exception e) {
                log.warn("任务心跳刷新失败 task={}: {}", taskId, e.getMessage());
            }
        }
    }
}
