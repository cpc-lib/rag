package com.rag.api.infrastructure.graph;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EntityNormalizerTest {

    @Test
    void normalizeHandlesFullWidthCaseAndWhitespace() {
        assertEquals("spring boot 3", EntityNormalizer.normalize("  Ｓｐｒｉｎｇ　　Boot   3 "));
        assertEquals("订单中心", EntityNormalizer.normalize("  订单中心\t\n "));
        assertEquals("", EntityNormalizer.normalize("   "));
        assertEquals("", EntityNormalizer.normalize(null));
    }

    @Test
    void uidEnforcesTenantAndKbIsolation() {
        String u1 = EntityNormalizer.entityUid("t1", 10L, "milvus");
        String u2 = EntityNormalizer.entityUid("t2", 10L, "milvus");
        String u3 = EntityNormalizer.entityUid("t1", 11L, "milvus");
        assertNotEquals(u1, u2);
        assertNotEquals(u1, u3);
        assertEquals("t1:10:milvus", u1);
        assertEquals("t1:10:c:99", EntityNormalizer.chunkUid("t1", 10L, 99L));
    }

    @Test
    void disabledNeo4jStoreDegradesGracefully() {
        Neo4jProperties props = new Neo4jProperties();
        props.setEnabled(false);
        Neo4jGraphStore store = new Neo4jGraphStore(props);
        assertFalse(store.isAvailable());
        assertTrue(store.querySubgraphForRetrieval("t1", 1L, java.util.List.of("测试"), 5, 2, 20).nodes().isEmpty());
        assertFalse(store.stats("t1", 1L).available());
        assertTrue(store.loadTopEntityTerms("t1", 1L, 100).isEmpty());
    }
}
