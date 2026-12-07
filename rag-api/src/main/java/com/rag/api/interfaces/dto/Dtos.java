package com.rag.api.interfaces.dto;

import com.rag.api.application.RetrievalService;
import com.rag.api.infrastructure.graph.GraphModels;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;

import java.util.List;
import java.time.LocalDateTime;

/**
 * REST 请求/响应 DTO 集合（嵌套 record 组织）。
 */
public final class Dtos {

    private Dtos() {
    }

    public record LoginReq(@NotBlank String username, @NotBlank String password, String tenantCode) {
    }

    public record LoginResp(String token, UserInfo user) {
    }

    public record UserInfo(long id, String username, String tenantId, int userType, String tenantName,
                           List<String> menuCodes) {
    }

    public record UserCreateReq(@NotBlank String username) {
    }

    public record UserView(long id, String username, int status, List<String> menuCodes,
                           List<String> toolCodes, List<Long> kbIds, List<Long> promptIds) {
    }

    public record UserCredentialResp(UserView user, String initialPassword) {
    }

    public record ResetUserPasswordResp(long userId, String initialPassword) {
    }

    public record UpdateUserReq(Integer status, List<String> menuCodes, List<String> toolCodes) {
    }

    public record GrantKbReq(List<Long> kbIds, List<Long> promptIds) {
    }

    public record ChangePasswordReq(@NotBlank String oldPassword, @NotBlank String newPassword) {
    }

    /** 侧边栏菜单（后端目录下发，前端不再硬编码）。 */
    public record MenuView(String code, String name, String path, String icon) {
    }

    /** 可授权给普通用户的功能菜单 + 租户总开关状态。 */
    public record GrantableMenuView(String code, String name, boolean enabled) {
    }

    /** 功能菜单租户总开关更新：menuCodes=启用的菜单码集合（全量替换）。 */
    public record TenantMenuReq(List<String> menuCodes) {
    }

    /** 工具目录 + 租户开关 + Key 是否已配置。 */
    public record ToolCatalogView(String code, String name, String fnName, String description,
                                  boolean requiresKey, boolean enabled, boolean apiKeyConfigured) {
    }

    public record TenantCreateReq(@NotBlank String name, @NotBlank String code, String adminUsername,
                                  Integer maxStorageMb, Integer maxMqConcurrency,
                                  Long maxLlmTokensMonth, Integer maxSseConnections) {
    }

    public record TenantUpdateReq(String name, Integer status,
                                  Integer maxStorageMb, Integer maxMqConcurrency,
                                  Long maxLlmTokensMonth, Integer maxSseConnections) {
    }

    public record ResetAdminReq(String username) {
    }

    public record ResetAdminResp(long userId, String username, String initialPassword) {
    }

    /** 模型池新增/编辑请求；编辑时 apiKey 留空表示不修改。 */
    public record ModelReq(@NotBlank String name, @NotBlank String type,
                           String baseUrl, String apiKey, String model,
                           Double temperature, Double topP, Integer maxTokens,
                           Integer embeddingDim) {
    }

    /** 模型池视图。列表不回传 apiKey（为 null），详情/编辑按租户管理员请求返回明文。 */
    public record ModelView(long id, String name, String type, String baseUrl, String model,
                            boolean apiKeyConfigured, String apiKey,
                            java.math.BigDecimal temperature, java.math.BigDecimal topP,
                            Integer maxTokens, Integer embeddingDim, boolean enabled,
                            java.time.LocalDateTime createdAt) {
    }

    public record ImageGenerateReq(@NotBlank String prompt, String negativePrompt, String size, Long seed,
                                   Boolean promptExtend, Boolean watermark) {
    }

    public record KbCreateReq(@NotBlank String name, String description,
                              Integer parentChunkSize, Integer childChunkSize, Integer childOverlap,
                              String chunkStrategy,
                              java.util.List<String> separators,
                              Boolean kgEnabled,
                              java.util.List<String> kgEntityTypes) {
    }

    public record KbUpdateReq(String name, String description,
                              Integer parentChunkSize, Integer childChunkSize, Integer childOverlap,
                              String chunkStrategy,
                              java.util.List<String> separators,
                              Boolean kgEnabled,
                              java.util.List<String> kgEntityTypes) {
    }

    public record KgStatsView(boolean kgEnabled, String kgStatus, boolean neo4jAvailable,
                              long entityCount, long relationCount,
                              long readyDocs, long pendingDocs, long extractingDocs,
                              long failedDocs, long skippedDocs) {
    }

    public record KgGraphView(List<GraphModels.GraphEntity> nodes,
                              List<GraphModels.GraphRelation> edges) {
    }

    public record KgEntityReq(@NotBlank String name, String entityType,
                              String description, List<String> aliases) {
    }

    public record KgEntityUpdateReq(String name, String entityType,
                                    String description, List<String> aliases) {
    }

    public record KgRelationReq(@NotBlank String sourceUid, @NotBlank String targetUid,
                                @NotBlank String relationType, String description, Double weight) {
    }

    public record KgEvidenceView(long documentId, String documentName, long chunkId,
                                 int page, String excerpt, String content) {
    }

    public record KgTaskView(long taskId, String type) {
    }

    public record ChunkCreateReq(@NotNull Long documentId, @NotBlank String content, Integer page,
                                 String sectionTitle) {
    }

    public record ChunkUpdateReq(String content, Integer page, String sectionTitle) {
    }

    /**
     * 文档级双索引对账（RAG-003）：DB 可索引 child 数 vs ES/Milvus 实际条数。
     * consistent=true 表示三方数量一致；探测失败的通道返回 null 并给出 error。
     */
    public record IndexStatusView(long documentId, long dbChunkCount, Long esCount, Long milvusCount,
                                  boolean consistent, String esError, String milvusError) {
    }

    /** 知识库索引重建（RAG-003 别名级双版本）：返回任务与目标版本。 */
    public record KbRebuildView(long taskId, int targetVersion) {
    }

    public record ToolConfigReq(Boolean weatherEnabled, Boolean tavilyEnabled, String tavilyApiKey) {
    }

    public record ChatStreamReq(@NotNull Long kbId, @NotBlank String question,
                                Long promptId, Long sessionId) {
    }

    public record ChatSessionView(long id, long kbId, String title,
                                  java.time.LocalDateTime createdAt,
                                  java.time.LocalDateTime updatedAt) {
    }

    /** 会话内一条消息（每行 chat_message 拆成 user/assistant 两条视图）。 */
    public record ChatMessageView(long dbId, String role, String content,
                                  java.util.List<RetrievalService.Citation> citations,
                                  Integer tokenUsage, java.time.LocalDateTime createdAt) {
    }

    public record ChatSessionDetail(Dtos.ChatSessionView session,
                                    java.util.List<Dtos.ChatMessageView> messages) {
    }

    public record PromptReq(@NotNull Long kbId, @NotBlank String name, @NotBlank String content,
                            Boolean isDefault) {
    }

    // ---- 字幕转换 ----

    /** 单条字幕：序号 + 起止时间轴（SRT 格式 HH:MM:SS,mmm）+ 原文 + 译文。时间轴不可改。 */
    public record SubtitleCue(int index, String start, String end, String text, String translated) {
    }

    /** 字幕详情：含全部字幕条。 */
    public record SubtitleView(long id, String originalName, String sourceLang, String targetLang,
                               java.util.List<SubtitleCue> cues,
                               java.time.LocalDateTime createdAt, java.time.LocalDateTime updatedAt) {
    }

    /** 字幕列表项。 */
    public record SubtitleListItem(long id, String originalName, String sourceLang, String targetLang,
                                   int cueCount, java.time.LocalDateTime updatedAt) {
    }

    /** 编辑字幕：只更新文本，时间轴取自已存记录。 */
    public record SubtitleUpdateReq(@NotNull java.util.List<SubtitleCue> cues) {
    }

    /**
     * 翻译请求：targetLang 为租户维护列表中的语言名；
     * indices 为勾选的序号（1 起，与页面序号一致），为空时翻译全部条目。
     */
    public record SubtitleTranslateReq(@NotBlank String targetLang,
                                       java.util.List<Integer> indices) {
    }

    /** 翻译目标语言（租户级维护）。 */
    public record TranslateLangView(long id, String name) {
    }

    /** 新增翻译目标语言。 */
    public record TranslateLangReq(@NotBlank String name) {
    }

    /**
     * 文件库条目。
     * bizType 业务类型：SUBTITLE=字幕文件（关联字幕记录，可用条目编辑器查看），OTHER=其他文件（只读预览）。
     */
    public record LibraryFileView(long id, String fileName, String contentType, long fileSize,
                                  Long subtitleId, String bizType, boolean deletable,
                                  String playbackStatus, Integer playbackProgress,
                                  java.time.LocalDateTime updatedAt) {
    }

    /** 更新字幕翻译提示词内容。 */
    public record SubtitlePromptReq(@NotBlank String content) {
    }

    /**
     * 分片上传初始化请求：
     * biz=LIBRARY（默认，文件库）/ KB_DOCUMENT（知识库文档，此时 kbId 必填）。
     */
    public record UploadInitReq(@NotBlank String fileName, @Positive long fileSize, String contentType,
                                String sha256, String biz, Long kbId) {
    }

    /**
     * 分片上传初始化响应：
     * - 秒传命中时 instant=true，sessionId=-1，file 为已入库条目，前端无需再传分片；
     * - 非秒传时 instant=false，返回 sessionId + chunkSize。
     */
    public record UploadInitResp(boolean instant, long sessionId, long chunkSize, LibraryFileView file) {
    }

    /** 分片会话视图：断点续传时前端按 uploadedParts 跳过已传分片。 */
    public record UploadSessionView(long sessionId, String status, long chunkSize, int totalChunks,
                                    List<Integer> uploadedParts) {
    }

    /** 分片上传响应。 */
    public record UploadPartResp(int partNumber, String etag) {
    }

    /**
     * 在线播放准备结果：
     * status=NONE/PROCESSING/READY/FAILED/NATIVE；
     * hls=true 表示产物为 HLS（走 /hls/ 接口）；
     * progress 为转码进度 0-100；
     * positionMs 为当前用户在该视频上的最新播放进度（毫秒，0 表示从头播放或无记录）；
     * videoWidth/videoHeight 为视频分辨率（转码探测写入，READY 后有效）。
     */
    public record PlaybackResp(String status, boolean hls, Integer progress, Long positionMs,
                               Integer videoWidth, Integer videoHeight) {
    }

    /** 保存视频播放进度请求：positionMs=当前播放位置（毫秒），durationMs=视频总时长（毫秒）。 */
    public record PlaybackPositionReq(@NotNull Long positionMs, Long durationMs) {
    }

    /** 视频播放记录视图：每次播放会话一条记录，按用户维度展示。 */
    public record PlaybackHistoryView(long id, long fileId, String fileName, long positionMs, long durationMs,
                                      long fileSize, String playbackStatus,
                                      java.time.LocalDateTime updatedAt) {
    }
}
