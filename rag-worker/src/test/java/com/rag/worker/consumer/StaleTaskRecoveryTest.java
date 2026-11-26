package com.rag.worker.consumer;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.rag.api.infrastructure.persistence.entity.PipelineTaskEntity;
import com.rag.api.infrastructure.persistence.mapper.PipelineTaskMapper;
import com.rag.worker.mq.RetryPublisher;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 僵尸任务恢复：重置必须是 CAS，扫描后被领取/心跳恢复的任务不得重投。 */
class StaleTaskRecoveryTest {

    private final PipelineTaskMapper taskMapper = mock(PipelineTaskMapper.class);
    private final RetryPublisher retryPublisher = mock(RetryPublisher.class);
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final StaleTaskRecovery recovery = new StaleTaskRecovery(taskMapper, retryPublisher, objectMapper);

    @Test
    void doesNotRepublishWhenTaskWasClaimedAfterScan() throws Exception {
        PipelineTaskEntity task = staleTask();
        when(taskMapper.selectStaleTasks(anyInt())).thenReturn(List.of(task));
        when(taskMapper.resetStaleToPending(1L, "RUNNING", 15)).thenReturn(0);

        recovery.recoverStaleTasks();

        verify(retryPublisher, never()).publishRetry(any(), anyLong());
    }

    @Test
    void republishesWhenCasSucceeds() throws Exception {
        PipelineTaskEntity task = staleTask();
        when(taskMapper.selectStaleTasks(anyInt())).thenReturn(List.of(task));
        when(taskMapper.resetStaleToPending(1L, "RUNNING", 15)).thenReturn(1);

        recovery.recoverStaleTasks();

        verify(retryPublisher).publishRetry(any(), anyLong());
    }

    private PipelineTaskEntity staleTask() throws Exception {
        PipelineTaskEntity task = new PipelineTaskEntity();
        task.setId(1L);
        task.setTenantId("t1");
        task.setKbId(2L);
        task.setDocumentId(3L);
        task.setType("PARSE");
        task.setStatus("RUNNING");
        task.setPayload(objectMapper.writeValueAsString(
                new RetryPublisher.IngestMessage(1L, "PARSE", "t1", 2L, 3L, "k", false)));
        ReflectionTestUtils.setField(recovery, "staleMinutes", 15);
        return task;
    }
}
