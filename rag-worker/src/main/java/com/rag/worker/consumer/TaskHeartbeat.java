package com.rag.worker.consumer;

import com.rag.api.infrastructure.persistence.mapper.PipelineTaskMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 任务心跳：记录本进程正在执行的任务，定时刷新 {@code pipeline_task.updated_at}。
 *
 * <p>解析大 PDF/Excel 时单个阶段可能远超僵尸任务扫描阈值，只靠阶段切换刷新心跳不够；
 * 由本组件按固定间隔保活，进程崩溃后停止刷新，{@code StaleTaskRecovery} 才能在较短时间内
 * 判定任务失联并重投（{@code rag.worker.stale-task-minutes}）。</p>
 *
 * <p>保活设有上限（默认 120 分钟）：流水线线程若卡死而非抛异常，心跳不会永久续命，
 * 超过上限后停止刷新，任务最终仍可被僵尸扫描回收。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class TaskHeartbeat {

    private final PipelineTaskMapper taskMapper;
    /** taskId -> 开始执行时间戳 */
    private final Map<Long, Long> running = new ConcurrentHashMap<>();

    @Value("${rag.worker.task-heartbeat-max-minutes:120}")
    private long maxMinutes;

    /** 任务开始执行（条件领取成功后）登记。 */
    public void start(long taskId) {
        running.putIfAbsent(taskId, System.currentTimeMillis());
    }

    /** 任务结束（成功/失败/取消）注销。 */
    public void stop(long taskId) {
        running.remove(taskId);
    }

    @Scheduled(fixedDelayString = "${rag.worker.task-heartbeat-interval-ms:60000}")
    public void flush() {
        long now = System.currentTimeMillis();
        long maxMillis = Math.max(1, maxMinutes) * 60_000L;
        running.forEach((taskId, startedAt) -> {
            if (now - startedAt > maxMillis) {
                running.remove(taskId);
                log.warn("任务保活超过 {} 分钟上限，停止心跳 task={}", maxMinutes, taskId);
                return;
            }
            try {
                taskMapper.touchRunningById(taskId);
            } catch (Exception e) {
                log.warn("任务心跳刷新失败 task={}: {}", taskId, e.getMessage());
            }
        });
    }
}
