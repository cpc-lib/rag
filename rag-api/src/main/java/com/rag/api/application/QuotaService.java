package com.rag.api.application;

import com.rag.api.common.BizException;
import com.rag.api.common.ErrorCode;
import com.rag.api.infrastructure.persistence.entity.ChatMessageEntity;
import com.rag.api.infrastructure.persistence.entity.TenantEntity;
import com.rag.api.infrastructure.persistence.mapper.ChatMessageMapper;
import com.rag.api.infrastructure.persistence.mapper.TenantMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 配额（spec 3.1）：对象存储用量、Token 月度消耗。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class QuotaService {

    private static final String STORAGE_CACHE_PREFIX = "rag:quota:storage:";
    /** 对象存储用量缓存：避免每次上传都全量 List S3；删除/对账由 TTL 过期后自然校准 */
    private static final Duration STORAGE_CACHE_TTL = Duration.ofMinutes(10);

    private final ChatMessageMapper chatMessageMapper;
    private final TenantMapper tenantMapper;
    private final com.rag.api.infrastructure.storage.ObjectStorage minioStorage;
    private final com.rag.api.infrastructure.persistence.mapper.LibraryFileMapper libraryFileMapper;
    private final StringRedisTemplate redis;

    /** 原子"校验+预留"：并发上传共用同一计数 key 时，避免都读到旧值后一起超配额。 */
    private static final DefaultRedisScript<Long> RESERVE_SCRIPT = new DefaultRedisScript<>(
            "local cur = tonumber(redis.call('GET', KEYS[1]) or '0')"
                    + " local add = tonumber(ARGV[1])"
                    + " local quota = tonumber(ARGV[2])"
                    + " if cur + add > quota then return -1 end"
                    + " redis.call('INCRBY', KEYS[1], add)"
                    + " redis.call('EXPIRE', KEYS[1], ARGV[3])"
                    + " return cur + add",
            Long.class);

    public Map<String, Object> usage(String tenantId) {
        TenantEntity tenant = tenantMapper.selectById(tenantId);
        if (tenant == null) {
            throw BizException.notFound("租户不存在");
        }
        long storageUsed = storageUsedBytes(tenantId);
        long tokensUsed = tokensUsedThisMonth(tenantId);
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("storageUsedBytes", storageUsed);
        // 保留两位小数的 MB，避免整型除法把不足 1MB 的真实用量显示成 0
        map.put("storageUsedMb", Math.round(storageUsed / 1024.0 / 1024.0 * 100) / 100.0);
        map.put("storageMaxMb", tenant.getMaxStorageMb());
        map.put("tokensUsedThisMonth", tokensUsed);
        map.put("tokensMaxThisMonth", tenant.getMaxLlmTokensMonth());
        return map;
    }

    public long storageUsedBytes(String tenantId) {
        String cacheKey = STORAGE_CACHE_PREFIX + tenantId;
        try {
            String cached = redis.opsForValue().get(cacheKey);
            if (cached != null) {
                return Long.parseLong(cached);
            }
        } catch (Exception e) {
            log.warn("读取存储用量缓存失败，直接统计对象存储: {}", e.getMessage());
        }
        long used;
        // 优先对象存储真实用量（含文件库直传、AI 图片、字幕归档、HLS 转码产物等）
        try {
            used = minioStorage.sumSizeByPrefix(tenantId + "/");
        } catch (Exception e) {
            log.warn("对象存储用量统计失败，回退到 DB 求和: {}", e.getMessage());
            // 回退：仅 library_file（document 上传时已双写到 library_file，避免重复计数；
            // 不含转码产物与对象存储残留对象）
            Long vLib = libraryFileMapper.sumFileSizeByTenantId(tenantId);
            return vLib == null ? 0L : vLib;
        }
        try {
            redis.opsForValue().set(cacheKey, String.valueOf(used), STORAGE_CACHE_TTL);
        } catch (Exception e) {
            log.warn("写入存储用量缓存失败: {}", e.getMessage());
        }
        return used;
    }

    public long tokensUsedThisMonth(String tenantId) {
        Long v = chatMessageMapper.sumTokenUsageByTenantIdSince(
                tenantId, LocalDate.now().withDayOfMonth(1).atTime(LocalTime.MIN));
        return v == null ? 0L : v;
    }

    public void checkStorage(String tenantId, long addBytes) {
        TenantEntity tenant = tenantMapper.selectById(tenantId);
        if (tenant == null) {
            throw BizException.notFound("租户不存在");
        }
        long quotaBytes = tenant.getMaxStorageMb() * 1024L * 1024L;
        String cacheKey = STORAGE_CACHE_PREFIX + tenantId;
        // 确保缓存已建立（miss 时回源对象存储并写入），后续在一个 Lua 脚本里完成校验与累加
        long used = storageUsedBytes(tenantId);
        try {
            Long reserved = redis.execute(RESERVE_SCRIPT, List.of(cacheKey),
                    String.valueOf(addBytes), String.valueOf(quotaBytes),
                    String.valueOf(STORAGE_CACHE_TTL.toSeconds()));
            if (reserved != null && reserved < 0) {
                throw quotaExceeded(used + addBytes, tenant.getMaxStorageMb());
            }
            return;
        } catch (BizException e) {
            throw e;
        } catch (Exception e) {
            log.warn("存储配额原子校验失败，退化为非原子校验: {}", e.getMessage());
        }
        if (used + addBytes > quotaBytes) {
            throw quotaExceeded(used + addBytes, tenant.getMaxStorageMb());
        }
    }

    private BizException quotaExceeded(long usedBytes, long maxMb) {
        return new BizException(ErrorCode.QUOTA_EXCEEDED,
                "存储配额超限（%dMB/%dMB），请联系平台管理员调整".formatted(
                        usedBytes / 1024 / 1024, maxMb));
    }

    public void checkTokenQuota(String tenantId, int estimatedPromptTokens) {
        TenantEntity tenant = tenantMapper.selectById(tenantId);
        if (tenant == null) {
            throw BizException.notFound("租户不存在");
        }
        long used = tokensUsedThisMonth(tenantId);
        if (used + estimatedPromptTokens > tenant.getMaxLlmTokensMonth()) {
            throw new BizException(ErrorCode.TOKEN_QUOTA,
                    "Token 月度配额超限（已用 %d / %d）".formatted(used, tenant.getMaxLlmTokensMonth()));
        }
    }
}
