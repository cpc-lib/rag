package com.rag.worker.mq;

import com.rag.api.infrastructure.persistence.entity.TenantEntity;
import com.rag.api.infrastructure.persistence.mapper.TenantMapper;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 租户 MQ 并发信号量：额度判定、TTL 取自配置、归零删 key。 */
class TenantMqSemaphoreTest {

    private static final String KEY = "rag:mq:conc:t1";

    @Test
    @SuppressWarnings("unchecked")
    void acquireSetsConfiguredTtlOnFirstPermit() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> ops = mock(ValueOperations.class);
        TenantMapper mapper = mock(TenantMapper.class);
        TenantEntity tenant = new TenantEntity();
        tenant.setMaxMqConcurrency(4);
        when(mapper.selectById("t1")).thenReturn(tenant);
        when(redis.opsForValue()).thenReturn(ops);
        when(ops.increment(KEY)).thenReturn(1L);

        TenantMqSemaphore semaphore = new TenantMqSemaphore(redis, mapper);
        ReflectionTestUtils.setField(semaphore, "ttlMinutes", 45L);

        assertTrue(semaphore.tryAcquire("t1"));
        verify(redis).expire(KEY, Duration.ofMinutes(45));
    }

    @Test
    @SuppressWarnings("unchecked")
    void acquireRejectsWhenTenantLimitExceeded() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> ops = mock(ValueOperations.class);
        TenantMapper mapper = mock(TenantMapper.class);
        TenantEntity tenant = new TenantEntity();
        tenant.setMaxMqConcurrency(2);
        when(mapper.selectById("t1")).thenReturn(tenant);
        when(redis.opsForValue()).thenReturn(ops);
        when(ops.increment(KEY)).thenReturn(3L);

        TenantMqSemaphore semaphore = new TenantMqSemaphore(redis, mapper);

        assertFalse(semaphore.tryAcquire("t1"));
        // 超额时立即归还本次占用
        verify(redis).execute(any(DefaultRedisScript.class), eq(List.of(KEY)));
        verify(redis, never()).expire(eq(KEY), any(Duration.class));
    }

    @Test
    void releaseScriptDeletesKeyWhenCounterReachesZero() {
        Object script = ReflectionTestUtils.getField(TenantMqSemaphore.class, "RELEASE_SCRIPT");
        DefaultRedisScript<?> release = (DefaultRedisScript<?>) script;
        String lua = release.getScriptAsString();
        assertTrue(lua.contains("DECR"));
        // 归零后必须 DEL，否则会留下无 TTL 的常驻 0 值 key
        assertTrue(lua.contains("DEL"));
    }
}
