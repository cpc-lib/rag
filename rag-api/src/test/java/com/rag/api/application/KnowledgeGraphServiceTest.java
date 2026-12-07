package com.rag.api.application;

import com.rag.api.common.BizException;
import com.rag.api.common.ErrorCode;
import com.rag.api.common.TenantContext;
import com.rag.api.infrastructure.graph.GraphModels;
import com.rag.api.infrastructure.graph.GraphStore;
import com.rag.api.infrastructure.mq.IngestPublisher;
import com.rag.api.infrastructure.persistence.entity.KnowledgeBaseEntity;
import com.rag.api.infrastructure.persistence.mapper.ChunkMapper;
import com.rag.api.infrastructure.persistence.mapper.DocumentMapper;
import com.rag.api.infrastructure.persistence.mapper.KnowledgeBaseMapper;
import com.rag.api.infrastructure.persistence.mapper.PipelineTaskMapper;
import com.rag.api.interfaces.dto.Dtos;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class KnowledgeGraphServiceTest {

    @AfterEach
    void clear() {
        TenantContext.clear();
    }

    @Test
    void statsAggregatesNeo4jAndDocumentCounts() {
        KnowledgeBaseService kbService = mock(KnowledgeBaseService.class);
        KnowledgeBaseMapper kbMapper = mock(KnowledgeBaseMapper.class);
        DocumentMapper docMapper = mock(DocumentMapper.class);
        ChunkMapper chunkMapper = mock(ChunkMapper.class);
        PipelineTaskMapper taskMapper = mock(PipelineTaskMapper.class);
        IngestPublisher publisher = mock(IngestPublisher.class);
        GraphStore graphStore = mock(GraphStore.class);
        KgRetrievalService kgRetrievalService = mock(KgRetrievalService.class);

        KnowledgeBaseEntity kb = new KnowledgeBaseEntity();
        kb.setId(1L);
        kb.setTenantId("t1");
        kb.setKgEnabled(1);
        kb.setKgStatus("READY");
        when(kbService.getAccessible(1L)).thenReturn(kb);
        when(graphStore.stats("t1", 1L)).thenReturn(new GraphModels.GraphStats(12, 18, true));
        when(docMapper.countKgStatusByKbId("t1", 1L)).thenReturn(List.of(
                Map.of("kgStatus", "READY", "cnt", 3L),
                Map.of("kgStatus", "FAILED", "cnt", 1L)));

        KnowledgeGraphService svc = new KnowledgeGraphService(
                kbService, kbMapper, docMapper, chunkMapper, taskMapper, publisher, graphStore, kgRetrievalService);
        Dtos.KgStatsView view = svc.stats(1L);

        assertTrue(view.kgEnabled());
        assertTrue(view.neo4jAvailable());
        assertEquals(12, view.entityCount());
        assertEquals(18, view.relationCount());
        assertEquals(3, view.readyDocs());
        assertEquals(1, view.failedDocs());
    }

    @Test
    void browseGraphClampsLimitTo200AndRejectsNonAdminMutations() {
        KnowledgeBaseService kbService = mock(KnowledgeBaseService.class);
        KnowledgeBaseMapper kbMapper = mock(KnowledgeBaseMapper.class);
        DocumentMapper docMapper = mock(DocumentMapper.class);
        ChunkMapper chunkMapper = mock(ChunkMapper.class);
        PipelineTaskMapper taskMapper = mock(PipelineTaskMapper.class);
        IngestPublisher publisher = mock(IngestPublisher.class);
        GraphStore graphStore = mock(GraphStore.class);
        KgRetrievalService kgRetrievalService = mock(KgRetrievalService.class);

        KnowledgeBaseEntity kb = new KnowledgeBaseEntity();
        kb.setId(1L);
        kb.setTenantId("t1");
        when(kbService.getAccessible(1L)).thenReturn(kb);
        when(graphStore.isAvailable()).thenReturn(true);
        when(graphStore.browseGraph(eq("t1"), eq(1L), any(), any(), any(), eq(1), eq(200)))
                .thenReturn(GraphModels.SubgraphResult.empty());

        KnowledgeGraphService svc = new KnowledgeGraphService(
                kbService, kbMapper, docMapper, chunkMapper, taskMapper, publisher, graphStore, kgRetrievalService);
        svc.browseGraph(1L, null, null, null, 1, 999);
        verify(graphStore).browseGraph("t1", 1L, null, null, null, 1, 200);

        // 普通用户（userType=2）不可新增实体
        TenantContext.set(new TenantContext.Session(10L, "t1", 2, "u1"));
        BizException ex = assertThrows(BizException.class,
                () -> svc.createEntity(1L, new Dtos.KgEntityReq("订单中心", "系统", "desc", List.of())));
        assertEquals(ErrorCode.FORBIDDEN, ex.getErrorCode());
    }
}
