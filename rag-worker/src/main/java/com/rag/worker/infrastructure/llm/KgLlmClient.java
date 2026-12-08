package com.rag.worker.infrastructure.llm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.netty.channel.ChannelOption;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.netty.http.client.HttpClient;
import reactor.netty.resources.ConnectionProvider;

import java.time.Duration;

/**
 * 知识图谱抽取专用 LLM 客户端（OpenAI 兼容 /chat/completions）。
 * 使用 ConnectionProvider.newConnection() 避免长耗时请求复用空闲连接被 RST。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class KgLlmClient {

    private final ObjectMapper objectMapper;

    @Value("${rag.worker.kg.llm-timeout-seconds:90}")
    private int timeoutSeconds = 90;

    public String extractJson(String baseUrl, String apiKey, String model,
                              String systemPrompt, String userPrompt) {
        ObjectNode body = objectMapper.createObjectNode();
        body.put("model", model);
        body.put("temperature", 0.1);
        body.put("max_tokens", 4096);
        ArrayNode messages = body.putArray("messages");
        messages.addObject().put("role", "system").put("content", systemPrompt);
        messages.addObject().put("role", "user").put("content", userPrompt);

        HttpClient httpClient = HttpClient.create(ConnectionProvider.newConnection())
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, 10_000)
                .responseTimeout(Duration.ofSeconds(Math.max(15, timeoutSeconds)));

        JsonNode resp = WebClient.builder()
                .baseUrl(baseUrl.trim().replaceAll("/+$", ""))
                .defaultHeader(HttpHeaders.AUTHORIZATION, "Bearer " + (apiKey == null ? "" : apiKey))
                .clientConnector(new ReactorClientHttpConnector(httpClient))
                .build()
                .post().uri("/chat/completions")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(body)
                .retrieve()
                .bodyToMono(JsonNode.class)
                .block(Duration.ofSeconds(Math.max(15, timeoutSeconds) + 5L));

        if (resp == null) {
            return null;
        }
        return resp.path("choices").path(0).path("message").path("content").asText(null);
    }
}
