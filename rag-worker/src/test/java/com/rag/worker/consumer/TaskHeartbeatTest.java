package com.rag.worker.consumer;

import com.rag.api.infrastructure.persistence.mapper.PipelineTaskMapper;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 任务心跳：只刷新本进程正在执行的任务，单个失败不影响其他任务，卡死任务不无限保活。 */
class TaskHeartbeatTest {

    @Test
    void flushRefreshesOnlyRunningTasks() {
        PipelineTaskMapper mapper = mock(PipelineTaskMapper.class);
        TaskHeartbeat heartbeat = new TaskHeartbeat(mapper);
        heartbeat.start(1L);
        heartbeat.start(2L);
        heartbeat.stop(2L);

        heartbeat.flush();

        verify(mapper).touchRunningById(1L);
        verify(mapper, never()).touchRunningById(2L);
    }

    @Test
    void flushContinuesWhenOneTaskFails() {
        PipelineTaskMapper mapper = mock(PipelineTaskMapper.class);
        when(mapper.touchRunningById(1L)).thenThrow(new IllegalStateException("db down"));
        TaskHeartbeat heartbeat = new TaskHeartbeat(mapper);
        heartbeat.start(1L);
        heartbeat.start(2L);

        heartbeat.flush();

        verify(mapper).touchRunningById(1L);
        verify(mapper).touchRunningById(2L);
    }

    @Test
    void stopsRefreshingAfterKeepAliveLimit() {
        PipelineTaskMapper mapper = mock(PipelineTaskMapper.class);
        TaskHeartbeat heartbeat = new TaskHeartbeat(mapper);
        ReflectionTestUtils.setField(heartbeat, "maxMinutes", 120L);
        // 模拟任务已经卡死 3 小时（默认上限 120 分钟）
        Map<Long, Long> running = new HashMap<>();
        running.put(1L, System.currentTimeMillis() - 3 * 60 * 60 * 1000L);
        ReflectionTestUtils.setField(heartbeat, "running", new ConcurrentHashMap<>(running));

        heartbeat.flush();

        verify(mapper, never()).touchRunningById(1L);
    }
}
