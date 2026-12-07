package com.rag.worker.pipeline.kg;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.rag.api.infrastructure.graph.GraphModels;
import com.rag.api.infrastructure.graph.GraphStore;
import com.rag.api.infrastructure.persistence.entity.ChunkEntity;
import com.rag.api.infrastructure.persistence.entity.DocumentEntity;
import com.rag.api.infrastructure.persistence.entity.KnowledgeBaseEntity;
import com.rag.api.infrastructure.persistence.entity.ModelEntity;
import com.rag.api.infrastructure.persistence.mapper.ChunkMapper;
import com.rag.api.infrastructure.persistence.mapper.DocumentMapper;
import com.rag.worker.infrastructure.llm.KgLlmClient;
import com.rag.worker.pipeline.TokenCounter;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class KgExtractServiceTest {

    @Test
    void parseMarkdownFencedJsonAndUpsertIdempotently() {
        ChunkMapper chunkMapper = mock(ChunkMapper.class);
        DocumentMapper documentMapper = mock(DocumentMapper.class);
        KgLlmClient llmClient = mock(KgLlmClient.class);
        GraphStore graphStore = mock(GraphStore.class);

        when(graphStore.isAvailable()).thenReturn(true);
        ChunkEntity c1 = new ChunkEntity();
        c1.setId(101L);
        c1.setContent("订单中心依赖库存服务完成扣减库存。");
        when(chunkMapper.selectChildrenByDocumentId(10L)).thenReturn(List.of(c1));
        when(llmClient.extractJson(anyString(), any(), anyString(), anyString(), anyString()))
                .thenReturn("""
                        ```json
                        {
                          "entities": [
                            {"name": "订单中心", "type": "系统", "description": "核心交易系统", "aliases": ["OrderCenter"], "excerpt": "订单中心依赖库存服务"},
                            {"name": "库存服务", "type": "系统", "description": "负责扣减库存"}
                          ],
                          "relations": [
                            {"source": "订单中心", "target": "库存服务", "relation": "依赖", "description": "扣减库存", "weight": 1.5}
                          ]
                        }
                        ```
                        """);

        KgExtractService svc = new KgExtractService(chunkMapper, documentMapper, llmClient, graphStore, new TokenCounter(), new ObjectMapper());
        DocumentEntity doc = new DocumentEntity();
        doc.setId(10L);
        doc.setTenantId("t1");
        doc.setFileName("arch.md");
        KnowledgeBaseEntity kb = new KnowledgeBaseEntity();
        kb.setId(2L);
        ModelEntity chat = new ModelEntity();
        chat.setBaseUrl("http://localhost:11434/v1");
        chat.setModel("qwen");

        KgExtractService.ExtractSummary summary = svc.extractDocument(doc, kb, chat);
        assertEquals(1, summary.batchCount());
        assertEquals(0, summary.failedBatches());
        assertEquals(2, summary.entityCount());
        assertEquals(1, summary.relationCount());

        // 幂等验证：先按文档清理，再写入
        verify(graphStore).deleteByDocument("t1", 2L, 10L);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<GraphModels.ChunkExtraction>> captor = ArgumentCaptor.forClass(List.class);
        verify(graphStore).upsertDocumentGraph(eq("t1"), eq(2L), eq(10L), captor.capture());
        assertEquals(1, captor.getValue().size());
        assertEquals(List.of(101L), captor.getValue().get(0).chunkIds());
    }

    @Test
    void throwsWhenAllBatchesFail() {
        ChunkMapper chunkMapper = mock(ChunkMapper.class);
        DocumentMapper documentMapper = mock(DocumentMapper.class);
        KgLlmClient llmClient = mock(KgLlmClient.class);
        GraphStore graphStore = mock(GraphStore.class);

        when(graphStore.isAvailable()).thenReturn(true);
        ChunkEntity c1 = new ChunkEntity();
        c1.setId(101L);
        c1.setContent("测试文本内容");
        when(chunkMapper.selectChildrenByDocumentId(anyLong())).thenReturn(List.of(c1));
        when(llmClient.extractJson(anyString(), any(), anyString(), anyString(), anyString()))
                .thenReturn("not valid json");

        KgExtractService svc = new KgExtractService(chunkMapper, documentMapper, llmClient, graphStore, new TokenCounter(), new ObjectMapper());
        DocumentEntity doc = new DocumentEntity();
        doc.setId(10L);
        doc.setTenantId("t1");
        doc.setFileName("a.txt");
        KnowledgeBaseEntity kb = new KnowledgeBaseEntity();
        kb.setId(2L);
        ModelEntity chat = new ModelEntity();
        chat.setBaseUrl("http://localhost:11434/v1");
        chat.setModel("qwen");

        assertThrows(IllegalStateException.class, () -> svc.extractDocument(doc, kb, chat));
    }
}
