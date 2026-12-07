package com.rag.api.application;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rag.api.common.BizException;
import com.rag.api.common.TenantContext;
import com.rag.api.infrastructure.llm.LlmClient;
import com.rag.api.infrastructure.persistence.entity.ChatMessageEntity;
import com.rag.api.infrastructure.persistence.entity.ChatSessionEntity;
import com.rag.api.infrastructure.persistence.entity.KnowledgeBaseEntity;
import com.rag.api.infrastructure.persistence.entity.ModelEntity;
import com.rag.api.infrastructure.persistence.entity.PromptTemplateEntity;
import com.rag.api.infrastructure.persistence.entity.ToolConfigEntity;
import com.rag.api.infrastructure.persistence.mapper.ChatMessageMapper;
import com.rag.api.infrastructure.tool.TavilyClient;
import com.rag.api.infrastructure.tool.WeatherClient;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import reactor.core.scheduler.Schedulers;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * SSE 流式问答编排：
 * session → search_start → search_result(引用/工具) → message* → done|error。
 * 工具按标准 function-calling 实现：预判命中后，assistant 的 tool_calls 与 role=tool
 * 结果消息按协议回传，模型可在 {@code rag.agentic.max-rounds} 限制内连续调用，最终答案流式生成。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ChatOrchestrator {

    private final ModelService modelService;
    private final ChatSessionService chatSessionService;
    private final UserManageService userManageService;
    private final PromptTemplateService promptTemplateService;
    private final ToolConfigService toolConfigService;
    private final RetrievalService retrievalService;
    private final QueryRewriteService queryRewriteService;
    private final QuotaService quotaService;
    private final LlmClient llmClient;
    private final WeatherClient weatherClient;
    private final TavilyClient tavilyClient;
    private final ChatMessageMapper chatMessageMapper;
    private final ObjectMapper objectMapper;

    @Value("${rag.llm.timeout-seconds:180}")
    private int timeoutSeconds;
    @Value("${rag.agentic.max-rounds:3}")
    private int maxRounds;

    public void stream(TenantContext.Session session, long kbId, String question, Long promptId,
                       Long sessionId, SseEmitter emitter) {
        StringBuilder answer = new StringBuilder();
        List<RetrievalService.Citation> citations = new ArrayList<>();
        AtomicLong promptTokens = new AtomicLong();
        AtomicLong completionTokens = new AtomicLong();
        Long sid = null;
        try {
            ModelEntity cfg = modelService.requireEnabled(session.tenantId(), ModelService.CHAT);
            if (cfg.getBaseUrl() == null || cfg.getModel() == null) {
                throw BizException.badRequest("启用的对话模型缺少 Base URL 或模型名称");
            }
            KnowledgeBaseEntity kb = userManageService.requireKbAccess(kbId);

            // 会话：首轮发问自动创建（标题取问题前 40 字），继续会话则校验归属并取全部历史
            ChatSessionEntity chatSession = sessionId == null
                    ? chatSessionService.create(session.tenantId(), session.userId(), kbId, titleOf(question))
                    : chatSessionService.requireOwned(session.tenantId(), session.userId(), sessionId);
            // 会话只能在其创建时的知识库内继续，防止把 A 库历史带入 B 库问答（RAG-010）
            if (chatSession.getKbId() != null && !chatSession.getKbId().equals(kbId)) {
                throw BizException.badRequest("会话与知识库不匹配");
            }
            sid = chatSession.getId();
            List<LlmClient.LlmMessage> history =
                    trimHistory(chatSessionService.historyMessages(session.tenantId(), session.userId(), sid));
            send(emitter, "session", Map.of("sessionId", sid));

            // 提示词模板（必须属于当前知识库且用户已获授权；使用 kb.getTenantId() 兼容平台管理员跨租户问答）
            PromptTemplateEntity template = promptId == null
                    ? promptTemplateService.getDefault(kb.getTenantId(), kbId)
                    : promptTemplateService.get(kb.getTenantId(), promptId);
            if (!java.util.Objects.equals(template.getKbId(), kbId)) {
                throw BizException.badRequest("提示词模板与知识库不匹配");
            }
            userManageService.requirePrompt(template.getId());

            // 工具：租户总开关 + 用户个人授权（管理员不限）
            ToolConfigEntity toolsCfg = toolConfigService.getByTenant(session.tenantId());
            JsonNode toolDefs = buildToolDefs(session, toolsCfg);

            // Token 配额
            quotaService.checkTokenQuota(session.tenantId(), question.length() / 2);

            LlmClient.ChatParams params = new LlmClient.ChatParams(
                    cfg.getTemperature(), cfg.getTopP(), cfg.getMaxTokens());
            LlmClient.ChatParams intentParams = new LlmClient.ChatParams(
                    cfg.getTemperature(), cfg.getTopP(), Math.min(cfg.getMaxTokens(), 512));

            // 预判：这句话是否需要工具。失败静默降级为知识库问答
            boolean toolHit = false;
            if (toolDefs != null) {
                try {
                    JsonNode intent = llmClient.chatOnce(cfg.getBaseUrl(), cfg.getApiKey(), cfg.getModel(),
                            withHistory(history, question),
                            toolDefs, intentParams, timeoutSeconds);
                    addUsage(intent, promptTokens, completionTokens);
                    JsonNode intentCalls = intent.path("tool_calls");
                    toolHit = intentCalls.isArray() && !intentCalls.isEmpty();
                    if (toolHit) {
                        runToolLoop(cfg, template, history, question, toolDefs, intentParams, params,
                                intent, toolsCfg, session, kbId, citations, answer,
                                promptTokens, completionTokens, emitter);
                    }
                } catch (ClientDisconnectedException e) {
                    throw e;
                } catch (Exception e) {
                    if (!answer.isEmpty()) {
                        // 已向客户端推送部分回答后不再降级重跑，避免内容拼接错乱
                        throw e;
                    }
                    log.warn("工具调用失败（降级为纯知识库问答）: {}", e.getMessage());
                    toolHit = false;
                }
            }

            if (!toolHit) {
                // 知识库路径：Query 改写 + 实体识别 → 三路混合检索（向量/BM25/图谱）→ 模板渲染 → 流式生成
                send(emitter, "search_start", Map.of("stage", "kb"));
                QueryRewriteService.RewriteOutcome rewritten =
                        queryRewriteService.expandWithEntities(cfg, history, question);
                RetrievalService.RetrievalResult rr =
                        retrievalService.retrieve(session, kbId, question, rewritten.queries(), rewritten.entities());
                citations = rr.citations();
                Map<String, Object> searchPayload = new HashMap<>();
                searchPayload.put("citations", citations);
                searchPayload.put("degraded", rr.degraded());
                searchPayload.put("vectorAvailable", rr.vectorAvailable());
                searchPayload.put("keywordAvailable", rr.keywordAvailable());
                searchPayload.put("graphAvailable", rr.graphAvailable());
                if (!rr.graphNodes().isEmpty() || !rr.graphEdges().isEmpty()) {
                    searchPayload.put("graphNodes", rr.graphNodes());
                    searchPayload.put("graphEdges", rr.graphEdges());
                }
                send(emitter, "search_result", searchPayload);

                String material = buildMaterial(citations);
                if (rr.graphContext() != null && !rr.graphContext().isBlank()) {
                    material = rr.graphContext() + "\n\n" + material;
                }
                String systemPrompt = promptTemplateService.render(
                        template, material, "", question);
                List<LlmClient.LlmMessage> messages = new ArrayList<>();
                messages.add(new LlmClient.LlmMessage("system", systemPrompt));
                messages.addAll(history);
                messages.add(new LlmClient.LlmMessage("user", question));
                runFinalStream(cfg, messages, null, null, params, answer,
                        promptTokens, completionTokens, emitter);
            }

            long usage = promptTokens.get() + completionTokens.get();
            send(emitter, "done", Map.of("usage", Map.of(
                    "promptTokens", promptTokens.get(), "completionTokens", completionTokens.get())));
            persist(session, sid, kbId, question, answer.toString(), citations, (int) usage);
            emitter.complete();
        } catch (ClientDisconnectedException e) {
            // 客户端已断开：不再尝试推送，保留已生成的部分答案与已消耗 Token
            log.info("客户端已断开，终止上游生成 tenant={} kb={}", session.tenantId(), kbId);
            persist(session, sid, kbId, question, answer.toString(), citations,
                    (int) (promptTokens.get() + completionTokens.get()));
            try {
                emitter.complete();
            } catch (Exception ignored) {
                // 连接已失效，无需再完成
            }
        } catch (BizException e) {
            log.warn("问答中断 tenant={} kb={}: {}", session.tenantId(), kbId, e.getMessage());
            safeSendError(emitter, e.getErrorCode().name(), e.getMessage());
            persist(session, sid, kbId, question, answer.toString(), citations,
                    (int) (promptTokens.get() + completionTokens.get()));
            emitter.complete();
        } catch (Exception e) {
            log.error("问答异常 tenant={} kb={}", session.tenantId(), kbId, e);
            safeSendError(emitter, "LLM_ERROR", "生成过程发生异常: " + e.getMessage());
            persist(session, sid, kbId, question, answer.toString(), citations,
                    (int) (promptTokens.get() + completionTokens.get()));
            emitter.complete();
        }
    }

    /**
     * Agentic 工具循环：工具与知识库检索统一编排。
     * system + user 起步，追加预判的 assistant tool_calls，执行工具（含 kb_search）后以 role=tool 回传结果；
     * 模型若在非流式轮直接给出完整答案则直接采用，否则最终强制不调工具、流式生成。
     */
    private void runToolLoop(ModelEntity cfg, PromptTemplateEntity template,
                             List<LlmClient.LlmMessage> history, String question,
                             JsonNode toolDefs, LlmClient.ChatParams intentParams,
                             LlmClient.ChatParams params, JsonNode intent, ToolConfigEntity toolsCfg,
                             TenantContext.Session session, long kbId,
                             List<RetrievalService.Citation> citations,
                             StringBuilder answer, AtomicLong promptTokens, AtomicLong completionTokens,
                             SseEmitter emitter) {
        String systemPrompt = promptTemplateService.render(
                template, buildMaterial(List.of()), "", question);
        List<LlmClient.LlmMessage> messages = new ArrayList<>();
        messages.add(new LlmClient.LlmMessage("system", systemPrompt));
        // 多轮追问需要上文（如“那北京呢？”），工具路由与参数提取同样依赖历史
        messages.addAll(history);
        messages.add(new LlmClient.LlmMessage("user", question));

        // 预判的 assistant 消息（含 tool_calls）+ 工具执行结果
        messages.add(assistantFromResponse(intent));
        executeCalls(intent.path("tool_calls"), toolsCfg, session, kbId, citations, messages, emitter);

        int round = 1;
        boolean answered = false;
        while (round < Math.max(1, maxRounds)) {
            JsonNode resp;
            try {
                resp = llmClient.chatOnce(cfg.getBaseUrl(), cfg.getApiKey(), cfg.getModel(),
                        messages, toolDefs, params, timeoutSeconds);
            } catch (Exception e) {
                log.warn("工具循环第{}轮调用失败，直接生成最终答案: {}", round + 1, e.getMessage());
                break;
            }
            addUsage(resp, promptTokens, completionTokens);
            messages.add(assistantFromResponse(resp));
            JsonNode calls = resp.path("tool_calls");
            if (!calls.isArray() || calls.isEmpty()) {
                String content = textOrNull(resp.get("content"));
                if (content != null && !content.isEmpty()) {
                    answer.append(content);
                    send(emitter, "message", Map.of("delta", content));
                    answered = true;
                }
                break;
            }
            round++;
            executeCalls(calls, toolsCfg, session, kbId, citations, messages, emitter);
        }

        if (!answered) {
            // 带上工具定义并强制不调用，保证含 tool 消息的历史合法，最终答案流式输出
            runFinalStream(cfg, messages, toolDefs, "none", params, answer,
                    promptTokens, completionTokens, emitter);
        }
    }

    /** 执行一轮内的全部工具调用，结果以 role=tool 消息追加。 */
    private void executeCalls(JsonNode toolCalls, ToolConfigEntity toolsCfg,
                              TenantContext.Session session, long kbId,
                              List<RetrievalService.Citation> citations,
                              List<LlmClient.LlmMessage> messages, SseEmitter emitter) {
        for (JsonNode call : toolCalls) {
            String id = call.path("id").asText();
            String name = call.path("function").path("name").asText();
            JsonNode args = safeParse(call.path("function").path("arguments").asText("{}"));
            log.info("[AUDIT] tool call tenant={} user={} kb={} tool={}",
                    session.tenantId(), session.userId(), kbId, name);
            String result = switch (name) {
                case "query_weather" -> {
                    String location = args.path("location").asText();
                    int days = args.path("days").asInt(1);
                    send(emitter, "search_start", Map.of("stage", "tool", "tool", "weather"));
                    yield weatherClient.query(location, days);
                }
                case "tavily_search" -> {
                    String query = args.path("query").asText();
                    send(emitter, "search_start", Map.of("stage", "tool", "tool", "tavily"));
                    yield tavilyClient.search(toolsCfg.getTavilyApiKey(), query);
                }
                case "kb_search" -> {
                    String query = questionFallback(args);
                    send(emitter, "search_start", Map.of("stage", "kb", "tool", "kb_search"));
                    try {
                        RetrievalService.RetrievalResult rr =
                                retrievalService.retrieve(session, kbId, query);
                        // 多次检索按有效单元（parent 优先，否则 child）去重，并统一分配全局递增 seq，
                        // 确保模型引用的角标与前端展示的 citations 编号一一对应
                        List<RetrievalService.Citation> roundCitations = new ArrayList<>();
                        for (RetrievalService.Citation c : rr.citations()) {
                            long unitKey = c.parentChunkId() != null ? c.parentChunkId() : c.chunkId();
                            RetrievalService.Citation existing = citations.stream()
                                    .filter(x -> (x.parentChunkId() != null ? x.parentChunkId() : x.chunkId()) == unitKey)
                                    .findFirst().orElse(null);
                            if (existing != null) {
                                roundCitations.add(existing);
                            } else {
                                RetrievalService.Citation renumbered = new RetrievalService.Citation(
                                        citations.size() + 1, c.chunkId(), c.parentChunkId(), c.documentId(),
                                        c.documentName(), c.page(), c.sectionPath(), c.contentType(),
                                        c.previewUrl(), c.content(), c.bbox(), c.sourceId(), c.blockType(),
                                        c.imageUrl());
                                citations.add(renumbered);
                                roundCitations.add(renumbered);
                            }
                        }
                        send(emitter, "search_result", Map.of("citations", citations,
                                "degraded", rr.degraded(),
                                "vectorAvailable", rr.vectorAvailable(),
                                "keywordAvailable", rr.keywordAvailable()));
                        yield buildMaterial(roundCitations);
                    } catch (Exception e) {
                        log.warn("知识库工具检索失败 tenant={} kb={}: {}",
                                session.tenantId(), kbId, e.getMessage());
                        yield "知识库检索失败：" + e.getMessage();
                    }
                }
                default -> "工具不存在：" + name;
            };
            messages.add(new LlmClient.LlmMessage("tool", result, id, null));
        }
    }

    private String questionFallback(JsonNode args) {
        String query = args.path("query").asText("");
        return query.isBlank() ? "知识库检索" : query;
    }

    /** 历史上下文窗口：条数与 token 双重上限，避免长会话无限膨胀把检索素材挤出上下文。 */
    private static final int MAX_HISTORY_MESSAGES = 20;
    private static final int MAX_HISTORY_TOKENS = 3000;

    /**
     * 截取最近的历史消息（从后往前累计，超出窗口的旧消息丢弃）。
     */
    private List<LlmClient.LlmMessage> trimHistory(List<LlmClient.LlmMessage> history) {
        if (history == null || history.isEmpty()) {
            return List.of();
        }
        List<LlmClient.LlmMessage> kept = new ArrayList<>();
        int tokens = 0;
        for (int i = history.size() - 1; i >= 0 && kept.size() < MAX_HISTORY_MESSAGES; i--) {
            LlmClient.LlmMessage message = history.get(i);
            int cost = estimateTokens(message.content());
            if (!kept.isEmpty() && tokens + cost > MAX_HISTORY_TOKENS) {
                break;
            }
            kept.add(message);
            tokens += cost;
        }
        Collections.reverse(kept);
        // 截断后首条若是 assistant（如超长回复触发上限），移除以满足模型网关 user/assistant 交替约束
        while (!kept.isEmpty() && "assistant".equals(kept.get(0).role())) {
            kept.remove(0);
        }
        return kept;
    }

    /** 历史 + 本轮问题（工具预判与工具循环都带上文）。 */
    private List<LlmClient.LlmMessage> withHistory(List<LlmClient.LlmMessage> history, String question) {
        List<LlmClient.LlmMessage> messages = new ArrayList<>(history);
        messages.add(new LlmClient.LlmMessage("user", question));
        return messages;
    }

    /** 粗略 token 估算：中文 1 字≈1 token，ASCII 约 4 字符/token（与 worker TokenCounter 口径一致）。 */
    private static int estimateTokens(String text) {
        if (text == null || text.isEmpty()) {
            return 0;
        }
        int cjk = 0;
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) > 127) {
                cjk++;
            }
        }
        return cjk + Math.max(1, (text.length() - cjk) / 4);
    }

    /**
     * 非流式轮（意图预判 / 工具循环）的 usage 累加到 Token 统计。
     * 否则模型在工具轮直接给出答案时，整次问答落库 Token 为 0，配额统计失真。
     */
    private void addUsage(JsonNode message, AtomicLong promptTokens, AtomicLong completionTokens) {
        JsonNode usage = message == null ? null : message.get("usage");
        if (usage == null) {
            return;
        }
        promptTokens.addAndGet(usage.path("prompt_tokens").asLong());
        completionTokens.addAndGet(usage.path("completion_tokens").asLong());
    }

    /** 最终生成（流式），tools/toolChoice 非空时随请求携带；最后一帧的 usage 写入 token 统计。 */
    private void runFinalStream(ModelEntity cfg, List<LlmClient.LlmMessage> messages,
                                JsonNode tools, String toolChoice, LlmClient.ChatParams params,
                                StringBuilder answer, AtomicLong promptTokens, AtomicLong completionTokens,
                                SseEmitter emitter) {
        long[] lastUsage = {0, 0};
        boolean[] hasUsage = {false};
        llmClient.chatStream(cfg.getBaseUrl(), cfg.getApiKey(), cfg.getModel(),
                        messages, params, tools, toolChoice, timeoutSeconds)
                // 推送是 Servlet 同步写，不能占用 Reactor Netty 事件循环线程
                .publishOn(Schedulers.boundedElastic())
                .doOnNext(delta -> {
                    if (delta.content() != null && !delta.content().isEmpty()) {
                        answer.append(delta.content());
                        sendDelta(emitter, "message", Map.of("delta", delta.content()));
                    }
                    if (delta.promptTokens() != null) {
                        lastUsage[0] = delta.promptTokens();
                        lastUsage[1] = delta.completionTokens();
                        hasUsage[0] = true;
                    }
                })
                .blockLast();
        if (hasUsage[0]) {
            // 累加而非覆盖：多轮工具调用 + 最终流式回答的 Token 都应计入租户消耗
            promptTokens.addAndGet(lastUsage[0]);
            completionTokens.addAndGet(lastUsage[1]);
        }
    }

    /**
     * 按开关与用户授权组装可用工具定义；都不可用返回 null。
     * 仅当启用至少一个外部工具时才注册 kb_search，避免纯知识库问答多一次意图模型调用。
     */
    private JsonNode buildToolDefs(TenantContext.Session session, ToolConfigEntity tools) {
        boolean weatherOn = userManageService.toolAllowed("weather",
                Boolean.TRUE.equals(tools.getWeatherEnabled()));
        boolean tavilyOn = userManageService.toolAllowed("tavily",
                Boolean.TRUE.equals(tools.getTavilyEnabled())
                        && tools.getTavilyApiKey() != null && !tools.getTavilyApiKey().isBlank());
        if (!weatherOn && !tavilyOn) {
            return null;
        }
        List<JsonNode> defs = new ArrayList<>();
        if (weatherOn) {
            defs.add(llmClient.weatherTool());
        }
        if (tavilyOn) {
            defs.add(llmClient.tavilyTool());
        }
        // 知识库检索作为工具参与多步推理；执行时仍走 retrieve 的租户/KB 归属校验
        defs.add(llmClient.kbSearchTool());
        return objectMapper.valueToTree(defs);
    }

    /** 把模型返回的 assistant 消息转为可回传的 LlmMessage（含 tool_calls 时 content 可为 null）。 */
    private LlmClient.LlmMessage assistantFromResponse(JsonNode message) {
        JsonNode callsNode = message.path("tool_calls");
        if (callsNode.isArray() && !callsNode.isEmpty()) {
            List<LlmClient.ToolCall> calls = new ArrayList<>();
            for (JsonNode tc : callsNode) {
                calls.add(new LlmClient.ToolCall(tc.path("id").asText(),
                        tc.path("function").path("name").asText(),
                        tc.path("function").path("arguments").asText("{}")));
            }
            return new LlmClient.LlmMessage("assistant", textOrNull(message.get("content")), null, calls);
        }
        String content = textOrNull(message.get("content"));
        return new LlmClient.LlmMessage("assistant", content == null ? "" : content);
    }

    /** 节点为 null/显式 null 时返回 null，否则返回文本。 */
    private String textOrNull(JsonNode node) {
        return node == null || node.isNull() ? null : node.asText();
    }

    /** 知识库召回内容块（注入模板的 {{资料}}）。 */
    private String buildMaterial(List<RetrievalService.Citation> citations) {
        if (citations.isEmpty()) {
            return "（知识库未召回相关内容）";
        }
        StringBuilder sb = new StringBuilder();
        for (RetrievalService.Citation c : citations) {
            sb.append(c.material()).append("\n\n");
        }
        return sb.toString().stripTrailing();
    }

    private void persist(TenantContext.Session session, Long sessionId, long kbId,
                         String question, String answer,
                         List<RetrievalService.Citation> citations, int tokenUsage) {
        try {
            ChatMessageEntity msg = new ChatMessageEntity();
            msg.setTenantId(session.tenantId());
            msg.setUserId(session.userId());
            msg.setSessionId(sessionId);
            msg.setKbId(kbId);
            msg.setQuestion(question);
            msg.setAnswer(answer);
            msg.setCitations(objectMapper.writeValueAsString(citations));
            msg.setTokenUsage(tokenUsage);
            chatMessageMapper.insert(msg);
            if (sessionId != null) {
                chatSessionService.touch(sessionId);
            }
        } catch (Exception e) {
            log.warn("问答留痕失败: {}", e.getMessage());
        }
    }

    /** 会话标题：问题去除首尾空白后取前 40 字。 */
    private String titleOf(String question) {
        String q = question.strip();
        return q.length() <= 40 ? q : q.substring(0,40);
    }

    private void send(SseEmitter emitter, String event, Object data) {
        try {
            emitter.send(SseEmitter.event().name(event)
                    .data(objectMapper.writeValueAsString(data),
                            org.springframework.http.MediaType.APPLICATION_JSON));
        } catch (IllegalStateException ignored) {
            // 客户端已断开
        } catch (Exception e) {
            throw new BizException(com.rag.api.common.ErrorCode.INTERNAL, "SSE 推送失败: " + e.getMessage());
        }
    }

    /**
     * 流式增量推送：客户端断开时抛 {@link ClientDisconnectedException}，
     * 让 blockLast 立即失败并取消上游 LLM 请求，避免断连后继续消耗 token 与线程。
     */
    private void sendDelta(SseEmitter emitter, String event, Object data) {
        try {
            emitter.send(SseEmitter.event().name(event)
                    .data(objectMapper.writeValueAsString(data),
                            org.springframework.http.MediaType.APPLICATION_JSON));
        } catch (IllegalStateException e) {
            throw new ClientDisconnectedException();
        } catch (Exception e) {
            throw new BizException(com.rag.api.common.ErrorCode.INTERNAL, "SSE 推送失败: " + e.getMessage());
        }
    }

    /** 客户端连接已断开（SSE 写失败），用于中断上游流式生成。 */
    private static class ClientDisconnectedException extends RuntimeException {
    }

    private void safeSendError(SseEmitter emitter, String code, String message) {
        try {
            send(emitter, "error", Map.of("code", code, "message", message));
        } catch (Exception ignored) {
        }
    }

    private JsonNode safeParse(String json) {
        try {
            return objectMapper.readTree(json);
        } catch (Exception e) {
            return objectMapper.createObjectNode();
        }
    }
}
