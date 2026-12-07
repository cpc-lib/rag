package com.rag.api.application;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.rag.api.infrastructure.etcd.EtcdService;
import com.rag.api.infrastructure.graph.GraphModels;
import com.rag.api.infrastructure.graph.GraphStore;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class KgRetrievalServiceTest {

    @Test
    void retrievesSubgraphAndFormatsContext() {
        GraphStore store = mock(GraphStore.class);
        when(store.isAvailable()).thenReturn(true);
        when(store.loadTopEntityTerms("t1", 1L, 500)).thenReturn(List.of("订单中心", "库存服务"));
        GraphModels.GraphEntity n1 = new GraphModels.GraphEntity(
                "t1:1:订单中心", "订单中心", "订单中心", "系统", "交易系统", List.of(), "AUTO", 3);
        GraphModels.GraphEntity n2 = new GraphModels.GraphEntity(
                "t1:1:库存服务", "库存服务", "库存服务", "系统", "扣减库存", List.of(), "AUTO", 2);
        GraphModels.GraphRelation r1 = new GraphModels.GraphRelation(
                "r1", n1.uid(), "订单中心", n2.uid(), "库存服务", "依赖", "扣减库存", 2.0, "AUTO",
                List.of(10L), List.of(101L, 102L));
        when(store.querySubgraphForRetrieval(eq("t1"), eq(1L), anyList(), anyInt(), anyInt(), anyInt()))
                .thenReturn(new GraphModels.SubgraphResult(List.of(n1, n2), List.of(r1), List.of(101L, 102L)));

        KgRetrievalService svc = new KgRetrievalService(store, null, new ObjectMapper());
        EtcdService.RetrievalConfig rc = new EtcdService.RetrievalConfig();
        KgRetrievalService.KgOutcome out = svc.retrieve("t1", 1L, "订单中心是怎么调用下游的？", List.of(), rc);

        assertTrue(out.available());
        assertEquals(2, out.nodes().size());
        assertEquals(1, out.edges().size());
        assertEquals(List.of(101L, 102L), out.chunkIds());
        assertTrue(out.graphContext().contains("订单中心 --(依赖)--> 库存服务"));
    }

    @Test
    void degradesSilentlyWhenNeo4jThrows() {
        GraphStore store = mock(GraphStore.class);
        when(store.isAvailable()).thenReturn(true);
        when(store.loadTopEntityTerms("t1", 1L, 500)).thenThrow(new RuntimeException("Neo4j timeout"));

        KgRetrievalService svc = new KgRetrievalService(store, null, new ObjectMapper());
        EtcdService.RetrievalConfig rc = new EtcdService.RetrievalConfig();
        KgRetrievalService.KgOutcome out = svc.retrieve("t1", 1L, "订单中心", List.of("订单中心"), rc);

        assertFalse(out.available());
        assertTrue(out.chunkIds().isEmpty());
        assertEquals("", out.graphContext());
    }
}
