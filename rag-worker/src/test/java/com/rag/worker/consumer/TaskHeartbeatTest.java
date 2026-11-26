package com.rag.worker.consumer;

import com.rag.api.infrastructure.persistence.mapper.PipelineTaskMapper;
import org.junit.jupiter.api.Test;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 任务心跳：只刷新本进程正在执行的任务，单个失败不影响其他任务。 */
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
}
