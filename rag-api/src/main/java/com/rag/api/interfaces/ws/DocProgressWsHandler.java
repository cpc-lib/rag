package com.rag.api.interfaces.ws;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.rag.api.common.TenantContext;
import com.rag.api.infrastructure.persistence.entity.DocumentEntity;
import com.rag.api.infrastructure.persistence.mapper.DocumentMapper;
import com.rag.api.infrastructure.persistence.mapper.UserKbMapper;
import com.rag.api.interfaces.security.JwtAuthFilter;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.TextWebSocketHandler;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 文档处理进度 WebSocket：浏览器连接 /ws/doc-progress?token=xxx 后发送 {"docId":N} 订阅，
 * 后端将 Worker 经 Redis 广播的进度事件按 docId 推给已订阅的会话。
 * 鉴权：握手时复用 JwtAuthFilter 校验签名 + Redis 会话与黑名单；订阅时校验文档归属与 user_kb 授权。
 */
@Component
@Slf4j
@RequiredArgsConstructor
public class DocProgressWsHandler extends TextWebSocketHandler {

    /** docId → 订阅该文档的会话集合。 */
    private final Map<Long, Set<WebSocketSession>> subscribers = new ConcurrentHashMap<>();

    private final JwtAuthFilter jwtAuthFilter;
    private final DocumentMapper documentMapper;
    private final UserKbMapper userKbMapper;
    private final ObjectMapper objectMapper;

    @Override
    public void afterConnectionEstablished(WebSocketSession session) throws Exception {
        TenantContext.Session auth = jwtAuthFilter.authenticateToken(tokenOf(session.getUri()));
        if (auth == null) {
            session.close(CloseStatus.POLICY_VIOLATION.withReason("凭证无效或已失效"));
            return;
        }
        session.getAttributes().put("userId", auth.userId());
        session.getAttributes().put("tenantId", auth.tenantId());
        session.getAttributes().put("userType", auth.userType());
    }

    @Override
    protected void handleTextMessage(WebSocketSession session, TextMessage message) throws Exception {
        var node = objectMapper.readTree(message.getPayload());
        long docId = node.path("docId").asLong(0);
        if (docId <= 0) {
            return;
        }
        Set<WebSocketSession> set = subscribers.get(docId);
        if (node.path("unsubscribe").asBoolean(false)) {
            if (set != null) {
                set.remove(session);
            }
            return;
        }
        Long userId = (Long) session.getAttributes().get("userId");
        String tenantId = (String) session.getAttributes().get("tenantId");
        Integer userType = (Integer) session.getAttributes().get("userType");
        DocumentEntity e = documentMapper.selectById(docId);
        // 跨租户或未授权知识库订阅静默忽略，不泄露资源存在性
        if (e == null || tenantId == null || userId == null || userType == null
                || !tenantId.equals(e.getTenantId())) {
            return;
        }
        if (userType == 2 && userKbMapper.countByUserIdAndKbId(userId, e.getKbId()) == 0) {
            return;
        }
        subscribers.computeIfAbsent(docId, k -> ConcurrentHashMap.newKeySet()).add(session);
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        subscribers.entrySet().removeIf(entry -> {
            Set<WebSocketSession> set = entry.getValue();
            set.remove(session);
            // 集合清空后移除 key，避免每个被订阅过的 docId 残留空集合
            return set.isEmpty();
        });
    }

    /** 推送进度事件（由 Redis 监听线程调用），payload 原样转发。 */
    public void push(long docId, String payload) {
        Set<WebSocketSession> set = subscribers.get(docId);
        if (set == null || set.isEmpty()) {
            return;
        }
        for (WebSocketSession s : set) {
            try {
                // TextWebSocketHandler 会话发送需串行化，避免并发写帧错乱
                synchronized (s) {
                    if (s.isOpen()) {
                        s.sendMessage(new TextMessage(payload));
                    }
                }
            } catch (Exception ignored) {
                // 单个会话发送失败不影响其他订阅者
            }
        }
    }

    /** 从 ws://host/ws/doc-progress?token=xxx 提取 token。 */
    private String tokenOf(URI uri) {
        if (uri == null || uri.getQuery() == null) {
            throw new IllegalArgumentException("缺少 token");
        }
        for (String kv : uri.getQuery().split("&")) {
            if (kv.startsWith("token=")) {
                return URLDecoder.decode(kv.substring(6), StandardCharsets.UTF_8);
            }
        }
        throw new IllegalArgumentException("缺少 token");
    }
}
