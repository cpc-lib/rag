package com.rag.api.application;

import com.rag.api.common.BizException;
import com.rag.api.infrastructure.persistence.entity.TenantEntity;
import com.rag.api.infrastructure.persistence.mapper.ChatMessageMapper;
import com.rag.api.infrastructure.persistence.mapper.LibraryFileMapper;
import com.rag.api.infrastructure.persistence.mapper.TenantMapper;
import com.rag.api.infrastructure.storage.ObjectStorage;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 存储配额：校验与累加必须在同一个 Redis 脚本内完成（并发上传不能都通过旧值检查）。 */
class QuotaServiceTest {

    private final TenantMapper tenantMapper = mock(TenantMapper.class);
    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    private final QuotaService quotaService = new QuotaService(
            mock(ChatMessageMapper.class), tenantMapper, mock(ObjectStorage.class),
            mock(LibraryFileMapper.class), redis);

    @Test
    void rejectsWhenAtomicReserveExceedsQuota() {
        stubTenant(1);
        stubCachedUsage(0L);
        stubReserve(-1L);

        assertThrows(BizException.class, () -> quotaService.checkStorage("t1", 2L * 1024 * 1024));
    }

    @Test
    void passesWhenAtomicReserveFitsQuota() {
        stubTenant(10);
        stubCachedUsage(1024L);
        stubReserve(1024L + 2048);

        assertDoesNotThrow(() -> quotaService.checkStorage("t1", 2048));
    }

    private void stubTenant(int maxMb) {
        TenantEntity tenant = new TenantEntity();
        tenant.setId("t1");
        tenant.setMaxStorageMb(maxMb);
        when(tenantMapper.selectById("t1")).thenReturn(tenant);
    }

    @SuppressWarnings("unchecked")
    private void stubCachedUsage(long used) {
        ValueOperations<String, String> ops = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(ops);
        when(ops.get(anyString())).thenReturn(String.valueOf(used));
    }

    @SuppressWarnings("unchecked")
    private void stubReserve(long result) {
        when(redis.execute(any(RedisScript.class), anyList(), any(), any(), any())).thenReturn(result);
    }
}
