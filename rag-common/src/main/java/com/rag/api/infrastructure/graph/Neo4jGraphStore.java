package com.rag.api.infrastructure.graph;

import org.neo4j.driver.AuthTokens;
import org.neo4j.driver.Config;
import org.neo4j.driver.Driver;
import org.neo4j.driver.GraphDatabase;
import org.neo4j.driver.Record;
import org.neo4j.driver.Session;
import org.neo4j.driver.SessionConfig;
import org.neo4j.driver.TransactionConfig;
import org.neo4j.driver.Value;
import org.neo4j.driver.Values;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 基于 Neo4j 5 Bolt 驱动的知识图谱存储实现：
 * - 单库多租户：所有节点/边强制携带 tenantId & kbId 属性，UID 内嵌 {tenantId}:{kbId}: 前缀；
 * - 固定关系类型 :RELATES（业务谓词存 relationType 属性），全部参数化 Cypher 杜绝注入；
 * - 不可达时启动不阻塞，检索侧显式降级。
 */
public class Neo4jGraphStore implements GraphStore, DisposableBean {

    private static final Logger log = LoggerFactory.getLogger(Neo4jGraphStore.class);
    private static final long RECHECK_INTERVAL_MS = 10_000L;
    private static final int MAX_DESC_LEN = 2000;
    private static final int MAX_REL_DESC_LEN = 1000;
    private static final int MAX_EXCERPT_LEN = 200;

    private static final List<String> SCHEMA_STATEMENTS = List.of(
            "CREATE CONSTRAINT entity_uid_unique IF NOT EXISTS FOR (e:Entity) REQUIRE e.uid IS UNIQUE",
            "CREATE CONSTRAINT chunk_uid_unique IF NOT EXISTS FOR (c:Chunk) REQUIRE c.uid IS UNIQUE",
            "CREATE INDEX entity_tenant_kb_norm IF NOT EXISTS FOR (e:Entity) ON (e.tenantId, e.kbId, e.normalizedName)",
            "CREATE INDEX entity_tenant_kb_type IF NOT EXISTS FOR (e:Entity) ON (e.tenantId, e.kbId, e.entityType)",
            "CREATE INDEX chunk_tenant_kb_doc IF NOT EXISTS FOR (c:Chunk) ON (c.tenantId, c.kbId, c.documentId)",
            "CREATE INDEX relates_tenant_kb IF NOT EXISTS FOR ()-[r:RELATES]-() ON (r.tenantId, r.kbId, r.weight)"
    );

    private final Neo4jProperties props;
    private volatile Driver driver;
    private volatile boolean available;
    private volatile long lastCheckAt;
    private final AtomicBoolean schemaInitialized = new AtomicBoolean(false);

    public Neo4jGraphStore(Neo4jProperties props) {
        this.props = props;
        if (props != null && props.isEnabled()) {
            tryConnect();
        }
    }

    /** 供单元测试注入自定义 Driver 或空驱动。 */
    Neo4jGraphStore(Neo4jProperties props, Driver driver, boolean available) {
        this.props = props;
        this.driver = driver;
        this.available = available;
        this.lastCheckAt = System.currentTimeMillis();
        this.schemaInitialized.set(true);
    }

    private synchronized void tryConnect() {
        if (props == null || !props.isEnabled()) {
            this.available = false;
            return;
        }
        this.lastCheckAt = System.currentTimeMillis();
        try {
            if (this.driver == null) {
                Config cfg = Config.builder()
                        .withConnectionTimeout(Math.max(1, props.getConnectionTimeoutSeconds()), TimeUnit.SECONDS)
                        .withMaxConnectionPoolSize(Math.max(4, props.getMaxConnectionPoolSize()))
                        .withConnectionAcquisitionTimeout(Math.max(2, props.getConnectionTimeoutSeconds()), TimeUnit.SECONDS)
                        .build();
                this.driver = GraphDatabase.driver(
                        props.getUri(),
                        AuthTokens.basic(props.getUsername(), props.getPassword()),
                        cfg);
            }
            this.driver.verifyConnectivity();
            this.available = true;
            ensureSchema();
        } catch (Exception e) {
            this.available = false;
            log.warn("Neo4j 暂不可用（uri={}，检索将自动降级）: {}", props.getUri(), e.getMessage());
        }
    }

    private void ensureSchema() {
        if (!schemaInitialized.compareAndSet(false, true)) {
            return;
        }
        try (Session session = openSession()) {
            for (String stmt : SCHEMA_STATEMENTS) {
                session.run(stmt).consume();
            }
            log.info("Neo4j 知识图谱约束与索引初始化完成 uri={}", props.getUri());
        } catch (Exception e) {
            schemaInitialized.set(false);
            log.warn("Neo4j 索引初始化失败（后续重试）: {}", e.getMessage());
        }
    }

    @Override
    public boolean isAvailable() {
        if (props == null || !props.isEnabled()) {
            return false;
        }
        if (available && driver != null) {
            return true;
        }
        if (System.currentTimeMillis() - lastCheckAt > RECHECK_INTERVAL_MS) {
            tryConnect();
        }
        return available;
    }

    private Session openSession() {
        if (!isAvailable() || driver == null) {
            throw new IllegalStateException("知识图谱服务（Neo4j）暂不可用");
        }
        SessionConfig.Builder builder = SessionConfig.builder();
        if (props.getDatabase() != null && !props.getDatabase().isBlank()) {
            builder.withDatabase(props.getDatabase());
        }
        return driver.session(builder.build());
    }

    private TransactionConfig txConfig() {
        int sec = props == null ? 5 : Math.max(1, props.getQueryTimeoutSeconds());
        return TransactionConfig.builder().withTimeout(Duration.ofSeconds(sec)).build();
    }

    @Override
    public void upsertDocumentGraph(String tenantId, long kbId, long documentId,
                                    List<GraphModels.ChunkExtraction> batches) {
        if (batches == null || batches.isEmpty()) {
            return;
        }
        long now = System.currentTimeMillis();
        Map<String, Map<String, Object>> entityRows = new LinkedHashMap<>();
        List<Map<String, Object>> evidenceRows = new ArrayList<>();
        Map<String, Map<String, Object>> relationRows = new LinkedHashMap<>();
        Set<Long> allChunkIds = new LinkedHashSet<>();

        for (GraphModels.ChunkExtraction batch : batches) {
            if (batch == null || batch.chunkIds() == null || batch.chunkIds().isEmpty()) {
                continue;
            }
            List<Long> chunkIds = batch.chunkIds();
            allChunkIds.addAll(chunkIds);
            long primaryChunkId = chunkIds.get(0);

            if (batch.entities() != null) {
                for (GraphModels.EntityInput ei : batch.entities()) {
                    if (ei == null) {
                        continue;
                    }
                    String norm = EntityNormalizer.normalize(ei.name());
                    if (norm.isEmpty()) {
                        continue;
                    }
                    String uid = EntityNormalizer.entityUid(tenantId, kbId, norm);
                    String display = EntityNormalizer.cleanDisplayName(ei.name());
                    String type = (ei.entityType() == null || ei.entityType().isBlank())
                            ? "CONCEPT" : ei.entityType().trim();
                    if (type.length() > 32) {
                        type = type.substring(0, 32);
                    }
                    String desc = truncate(ei.description(), MAX_DESC_LEN);
                    List<String> aliases = cleanAliases(ei.aliases(), norm);

                    Map<String, Object> existing = entityRows.get(uid);
                    if (existing == null) {
                        Map<String, Object> row = new HashMap<>();
                        row.put("uid", uid);
                        row.put("name", display);
                        row.put("normalizedName", norm);
                        row.put("entityType", type);
                        row.put("description", desc);
                        row.put("aliases", new ArrayList<>(aliases));
                        entityRows.put(uid, row);
                    } else {
                        String oldDesc = (String) existing.get("description");
                        if (desc.length() > (oldDesc == null ? 0 : oldDesc.length())) {
                            existing.put("description", desc);
                        }
                        @SuppressWarnings("unchecked")
                        List<String> mergedAliases = (List<String>) existing.get("aliases");
                        for (String a : aliases) {
                            if (!mergedAliases.contains(a)) {
                                mergedAliases.add(a);
                            }
                        }
                    }

                    Map<String, Object> ev = new HashMap<>();
                    ev.put("entityUid", uid);
                    ev.put("chunkUid", EntityNormalizer.chunkUid(tenantId, kbId, primaryChunkId));
                    ev.put("chunkId", primaryChunkId);
                    ev.put("excerpt", truncate(ei.excerpt(), MAX_EXCERPT_LEN));
                    evidenceRows.add(ev);
                }
            }

            if (batch.relations() != null) {
                for (GraphModels.RelationInput ri : batch.relations()) {
                    if (ri == null) {
                        continue;
                    }
                    String srcNorm = EntityNormalizer.normalize(ri.sourceName());
                    String tgtNorm = EntityNormalizer.normalize(ri.targetName());
                    if (srcNorm.isEmpty() || tgtNorm.isEmpty() || srcNorm.equals(tgtNorm)) {
                        continue;
                    }
                    String srcUid = EntityNormalizer.entityUid(tenantId, kbId, srcNorm);
                    String tgtUid = EntityNormalizer.entityUid(tenantId, kbId, tgtNorm);
                    // 关系引用到未显式声明的实体时自动补建，防止悬空边
                    entityRows.computeIfAbsent(srcUid, k -> defaultEntityRow(srcUid, ri.sourceName(), srcNorm));
                    entityRows.computeIfAbsent(tgtUid, k -> defaultEntityRow(tgtUid, ri.targetName(), tgtNorm));

                    String relType = EntityNormalizer.cleanRelationType(ri.relationType());
                    String relUid = EntityNormalizer.relationUid(srcUid, relType, tgtUid);
                    double weight = ri.weight() > 0 ? Math.min(ri.weight(), 10.0) : 1.0;

                    Map<String, Object> existingRel = relationRows.get(relUid);
                    if (existingRel == null) {
                        Map<String, Object> row = new HashMap<>();
                        row.put("uid", relUid);
                        row.put("sourceUid", srcUid);
                        row.put("targetUid", tgtUid);
                        row.put("relationType", relType);
                        row.put("description", truncate(ri.description(), MAX_REL_DESC_LEN));
                        row.put("weight", weight);
                        row.put("chunkIds", new ArrayList<>(List.of(primaryChunkId)));
                        relationRows.put(relUid, row);
                    } else {
                        existingRel.put("weight", ((Double) existingRel.get("weight")) + weight);
                        @SuppressWarnings("unchecked")
                        List<Long> cids = (List<Long>) existingRel.get("chunkIds");
                        if (!cids.contains(primaryChunkId)) {
                            cids.add(primaryChunkId);
                        }
                    }
                }
            }
        }

        if (entityRows.isEmpty() && relationRows.isEmpty()) {
            return;
        }

        List<Map<String, Object>> chunkRows = new ArrayList<>();
        for (Long cid : allChunkIds) {
            chunkRows.add(Map.of(
                    "uid", EntityNormalizer.chunkUid(tenantId, kbId, cid),
                    "chunkId", cid));
        }

        try (Session session = openSession()) {
            session.executeWrite(tx -> {
                // 1. 写入 Chunk 引用节点
                if (!chunkRows.isEmpty()) {
                    tx.run("""
                            UNWIND $rows AS row
                            MERGE (c:Chunk {uid: row.uid})
                            SET c.tenantId = $tenantId,
                                c.kbId = $kbId,
                                c.documentId = $docId,
                                c.chunkId = row.chunkId
                            """,
                            Values.parameters("rows", chunkRows, "tenantId", tenantId,
                                    "kbId", kbId, "docId", documentId)).consume();
                }

                // 2. 批量合并 Entity 节点（保护 MANUAL 节点不被自动覆盖）
                if (!entityRows.isEmpty()) {
                    tx.run("""
                            UNWIND $rows AS row
                            MERGE (e:Entity {uid: row.uid})
                            ON CREATE SET
                                e.tenantId = $tenantId,
                                e.kbId = $kbId,
                                e.name = row.name,
                                e.normalizedName = row.normalizedName,
                                e.entityType = row.entityType,
                                e.description = row.description,
                                e.aliases = row.aliases,
                                e.source = 'AUTO',
                                e.mentionCount = 1,
                                e.createdAt = $now,
                                e.updatedAt = $now
                            ON MATCH SET
                                e.name = CASE WHEN e.source = 'MANUAL' THEN e.name ELSE row.name END,
                                e.entityType = CASE WHEN e.source = 'MANUAL' THEN e.entityType
                                                    WHEN e.entityType = 'CONCEPT' AND row.entityType <> 'CONCEPT' THEN row.entityType
                                                    ELSE e.entityType END,
                                e.description = CASE WHEN e.source = 'MANUAL' THEN e.description
                                                     WHEN size(coalesce(row.description, '')) > size(coalesce(e.description, '')) THEN row.description
                                                     ELSE e.description END,
                                e.aliases = [x IN coalesce(e.aliases, []) + [a IN row.aliases WHERE NOT a IN coalesce(e.aliases, [])] | x],
                                e.updatedAt = $now
                            """,
                            Values.parameters("rows", new ArrayList<>(entityRows.values()),
                                    "tenantId", tenantId, "kbId", kbId, "now", now)).consume();
                }

                // 3. 写入 Entity -> Chunk 证据边并刷新 mentionCount
                if (!evidenceRows.isEmpty()) {
                    tx.run("""
                            UNWIND $rows AS row
                            MATCH (e:Entity {uid: row.entityUid, tenantId: $tenantId, kbId: $kbId})
                            MATCH (c:Chunk {uid: row.chunkUid, tenantId: $tenantId, kbId: $kbId})
                            MERGE (e)-[ev:EVIDENCED_BY {documentId: $docId, chunkId: row.chunkId}]->(c)
                            SET ev.tenantId = $tenantId,
                                ev.kbId = $kbId,
                                ev.excerpt = CASE WHEN size(coalesce(row.excerpt, '')) > 0 THEN row.excerpt ELSE coalesce(ev.excerpt, '') END
                            WITH DISTINCT e
                            OPTIONAL MATCH (e)-[allEv:EVIDENCED_BY]->(:Chunk)
                            WITH e, count(allEv) AS cnt
                            SET e.mentionCount = CASE WHEN cnt > 0 THEN cnt ELSE 1 END
                            """,
                            Values.parameters("rows", evidenceRows, "tenantId", tenantId,
                                    "kbId", kbId, "docId", documentId)).consume();
                }

                // 4. 批量合并 RELATES 关系边
                if (!relationRows.isEmpty()) {
                    tx.run("""
                            UNWIND $rows AS row
                            MATCH (s:Entity {uid: row.sourceUid, tenantId: $tenantId, kbId: $kbId})
                            MATCH (t:Entity {uid: row.targetUid, tenantId: $tenantId, kbId: $kbId})
                            MERGE (s)-[r:RELATES {uid: row.uid}]->(t)
                            ON CREATE SET
                                r.tenantId = $tenantId,
                                r.kbId = $kbId,
                                r.relationType = row.relationType,
                                r.description = row.description,
                                r.weight = row.weight,
                                r.source = 'AUTO',
                                r.docIds = [$docId],
                                r.chunkIds = row.chunkIds,
                                r.updatedAt = $now
                            ON MATCH SET
                                r.description = CASE WHEN r.source = 'MANUAL' THEN r.description
                                                     WHEN size(coalesce(row.description, '')) > size(coalesce(r.description, '')) THEN row.description
                                                     ELSE r.description END,
                                r.weight = coalesce(r.weight, 1.0) + row.weight,
                                r.docIds = CASE WHEN $docId IN coalesce(r.docIds, []) THEN coalesce(r.docIds, [])
                                                ELSE coalesce(r.docIds, []) + [$docId] END,
                                r.chunkIds = coalesce(r.chunkIds, []) + [cid IN row.chunkIds WHERE NOT cid IN coalesce(r.chunkIds, [])],
                                r.updatedAt = $now
                            """,
                            Values.parameters("rows", new ArrayList<>(relationRows.values()),
                                    "tenantId", tenantId, "kbId", kbId, "docId", documentId, "now", now)).consume();
                }
                return null;
            }, txConfig());
        }
    }

    @Override
    public void deleteByDocument(String tenantId, long kbId, long documentId) {
        try (Session session = openSession()) {
            session.executeWrite(tx -> {
                // 1. 删除该文档的 Chunk 节点及其 EVIDENCED_BY 边
                tx.run("""
                        MATCH (c:Chunk {tenantId: $tenantId, kbId: $kbId, documentId: $docId})
                        DETACH DELETE c
                        """,
                        Values.parameters("tenantId", tenantId, "kbId", kbId, "docId", documentId)).consume();

                // 2. 清理关系中的 docId 引用，若 AUTO 关系不再有支撑文档则删除
                tx.run("""
                        MATCH (:Entity {tenantId: $tenantId, kbId: $kbId})-[r:RELATES {tenantId: $tenantId, kbId: $kbId}]->(:Entity)
                        WHERE $docId IN coalesce(r.docIds, [])
                        WITH r, [d IN coalesce(r.docIds, []) WHERE d <> $docId] AS remDocs
                        SET r.docIds = remDocs
                        WITH r, remDocs
                        WHERE coalesce(r.source, 'AUTO') = 'AUTO' AND size(remDocs) = 0
                        DELETE r
                        """,
                        Values.parameters("tenantId", tenantId, "kbId", kbId, "docId", documentId)).consume();

                // 3. 回收无证据且无关系的 AUTO 孤儿实体（保护 MANUAL）
                tx.run("""
                        MATCH (e:Entity {tenantId: $tenantId, kbId: $kbId})
                        WHERE coalesce(e.source, 'AUTO') = 'AUTO'
                          AND NOT (e)-[:EVIDENCED_BY]->(:Chunk)
                          AND NOT (e)-[:RELATES]-()
                        DELETE e
                        """,
                        Values.parameters("tenantId", tenantId, "kbId", kbId)).consume();

                // 4. 刷新存活实体 mentionCount
                tx.run("""
                        MATCH (e:Entity {tenantId: $tenantId, kbId: $kbId})
                        OPTIONAL MATCH (e)-[ev:EVIDENCED_BY]->(:Chunk)
                        WITH e, count(ev) AS cnt
                        SET e.mentionCount = CASE WHEN cnt > 0 THEN cnt ELSE 1 END
                        """,
                        Values.parameters("tenantId", tenantId, "kbId", kbId)).consume();
                return null;
            }, txConfig());
        }
    }

    @Override
    public void deleteByChunk(String tenantId, long kbId, long chunkId) {
        try (Session session = openSession()) {
            session.executeWrite(tx -> {
                tx.run("""
                        MATCH (c:Chunk {uid: $chunkUid, tenantId: $tenantId, kbId: $kbId})
                        DETACH DELETE c
                        """,
                        Values.parameters("chunkUid", EntityNormalizer.chunkUid(tenantId, kbId, chunkId),
                                "tenantId", tenantId, "kbId", kbId)).consume();

                tx.run("""
                        MATCH (:Entity {tenantId: $tenantId, kbId: $kbId})-[r:RELATES {tenantId: $tenantId, kbId: $kbId}]->(:Entity)
                        WHERE $chunkId IN coalesce(r.chunkIds, [])
                        WITH r, [cid IN coalesce(r.chunkIds, []) WHERE cid <> $chunkId] AS remChunks
                        SET r.chunkIds = remChunks
                        WITH r, remChunks
                        WHERE coalesce(r.source, 'AUTO') = 'AUTO' AND size(remChunks) = 0
                        DELETE r
                        """,
                        Values.parameters("tenantId", tenantId, "kbId", kbId, "chunkId", chunkId)).consume();

                tx.run("""
                        MATCH (e:Entity {tenantId: $tenantId, kbId: $kbId})
                        WHERE coalesce(e.source, 'AUTO') = 'AUTO'
                          AND NOT (e)-[:EVIDENCED_BY]->(:Chunk)
                          AND NOT (e)-[:RELATES]-()
                        DELETE e
                        """,
                        Values.parameters("tenantId", tenantId, "kbId", kbId)).consume();
                return null;
            }, txConfig());
        }
    }

    @Override
    public void deleteByKb(String tenantId, long kbId) {
        try (Session session = openSession()) {
            session.executeWrite(tx -> {
                tx.run("""
                        MATCH (n)
                        WHERE (n:Entity OR n:Chunk) AND n.tenantId = $tenantId AND n.kbId = $kbId
                        DETACH DELETE n
                        """,
                        Values.parameters("tenantId", tenantId, "kbId", kbId)).consume();
                return null;
            }, txConfig());
        }
    }

    @Override
    public GraphModels.SubgraphResult querySubgraphForRetrieval(String tenantId, long kbId,
                                                                List<String> seedNames,
                                                                int seedTopN, int maxHops, int maxTriples) {
        if (seedNames == null || seedNames.isEmpty() || !isAvailable()) {
            return GraphModels.SubgraphResult.empty();
        }
        List<String> norms = seedNames.stream()
                .map(EntityNormalizer::normalize)
                .filter(s -> !s.isEmpty())
                .distinct()
                .toList();
        if (norms.isEmpty()) {
            return GraphModels.SubgraphResult.empty();
        }
        int safeSeedTopN = Math.max(1, Math.min(seedTopN, 20));
        int safeMaxTriples = Math.max(1, Math.min(maxTriples, 50));
        int hops = maxHops >= 2 ? 2 : 1;

        try (Session session = openSession()) {
            return session.executeRead(tx -> {
                // 1. 匹配种子实体（精确归一化名 / 别名 / 包含匹配）
                List<Record> seedRecords = tx.run("""
                        MATCH (e:Entity {tenantId: $tenantId, kbId: $kbId})
                        WHERE e.normalizedName IN $norms
                           OR any(a IN coalesce(e.aliases, []) WHERE toLower(a) IN $norms)
                           OR any(q IN $norms WHERE size(q) >= 2 AND e.normalizedName CONTAINS q)
                        WITH e,
                             CASE WHEN e.normalizedName IN $norms THEN 3
                                  WHEN any(a IN coalesce(e.aliases, []) WHERE toLower(a) IN $norms) THEN 2
                                  ELSE 1 END AS matchScore
                        ORDER BY matchScore DESC, coalesce(e.mentionCount, 1) DESC
                        LIMIT $seedTopN
                        RETURN e
                        """,
                        Values.parameters("tenantId", tenantId, "kbId", kbId,
                                "norms", norms, "seedTopN", safeSeedTopN)).list();

                if (seedRecords.isEmpty()) {
                    return GraphModels.SubgraphResult.empty();
                }

                Map<String, GraphModels.GraphEntity> nodeMap = new LinkedHashMap<>();
                List<String> seedUids = new ArrayList<>();
                for (Record rec : seedRecords) {
                    GraphModels.GraphEntity ge = mapEntity(rec.get("e"));
                    nodeMap.put(ge.uid(), ge);
                    seedUids.add(ge.uid());
                }

                // 2. 扩展 1~2 跳子图（按跳数与权重截断，防超级节点爆炸）
                String relCypher = hops == 2
                        ? """
                          MATCH (seed:Entity {tenantId: $tenantId, kbId: $kbId})
                          WHERE seed.uid IN $seedUids
                          MATCH (seed)-[r1:RELATES {tenantId: $tenantId, kbId: $kbId}]-(n1:Entity {tenantId: $tenantId, kbId: $kbId})
                          WITH collect(DISTINCT r1) AS hop1Rels, collect(DISTINCT n1) AS hop1Nodes
                          UNWIND hop1Rels AS hr1
                          WITH hop1Nodes, hr1 ORDER BY coalesce(hr1.weight, 1.0) DESC LIMIT $maxTriples
                          WITH hop1Nodes, collect(hr1) AS kept1
                          OPTIONAL MATCH (n1)-[r2:RELATES {tenantId: $tenantId, kbId: $kbId}]-(n2:Entity {tenantId: $tenantId, kbId: $kbId})
                          WHERE n1 IN hop1Nodes AND NOT r2 IN kept1
                          WITH kept1, r2 ORDER BY coalesce(r2.weight, 1.0) DESC LIMIT $maxTriples
                          WITH kept1 + collect(r2) AS allRels
                          UNWIND allRels AS r
                          WITH DISTINCT r
                          WHERE r IS NOT NULL
                          RETURN startNode(r) AS s, r, endNode(r) AS t
                          ORDER BY coalesce(r.weight, 1.0) DESC
                          LIMIT $maxTriples
                          """
                        : """
                          MATCH (seed:Entity {tenantId: $tenantId, kbId: $kbId})
                          WHERE seed.uid IN $seedUids
                          MATCH (seed)-[r:RELATES {tenantId: $tenantId, kbId: $kbId}]-(n:Entity {tenantId: $tenantId, kbId: $kbId})
                          WITH DISTINCT r
                          RETURN startNode(r) AS s, r, endNode(r) AS t
                          ORDER BY coalesce(r.weight, 1.0) DESC
                          LIMIT $maxTriples
                          """;

                List<Record> edgeRecords = tx.run(relCypher,
                        Values.parameters("tenantId", tenantId, "kbId", kbId,
                                "seedUids", seedUids, "maxTriples", safeMaxTriples)).list();

                Map<String, GraphModels.GraphRelation> edgeMap = new LinkedHashMap<>();
                Map<Long, Double> chunkScores = new HashMap<>();

                for (Record rec : edgeRecords) {
                    GraphModels.GraphEntity s = mapEntity(rec.get("s"));
                    GraphModels.GraphEntity t = mapEntity(rec.get("t"));
                    nodeMap.putIfAbsent(s.uid(), s);
                    nodeMap.putIfAbsent(t.uid(), t);
                    GraphModels.GraphRelation rel = mapRelation(rec.get("r"), s, t);
                    edgeMap.putIfAbsent(rel.uid(), rel);
                    double relScore = Math.max(0.5, rel.weight());
                    for (Long cid : rel.chunkIds()) {
                        chunkScores.merge(cid, relScore, Double::sum);
                    }
                }

                // 3. 反查命中实体的 EVIDENCED_BY 切片（种子节点权重更高）
                List<String> allNodeUids = new ArrayList<>(nodeMap.keySet());
                List<Record> evRecords = tx.run("""
                        MATCH (e:Entity {tenantId: $tenantId, kbId: $kbId})-[ev:EVIDENCED_BY]->(c:Chunk {tenantId: $tenantId, kbId: $kbId})
                        WHERE e.uid IN $uids
                        RETURN e.uid AS uid, c.chunkId AS chunkId
                        LIMIT 200
                        """,
                        Values.parameters("tenantId", tenantId, "kbId", kbId, "uids", allNodeUids)).list();

                Set<String> seedSet = new LinkedHashSet<>(seedUids);
                for (Record rec : evRecords) {
                    String uid = rec.get("uid").asString("");
                    long cid = rec.get("chunkId").asLong(-1L);
                    if (cid > 0) {
                        double bonus = seedSet.contains(uid) ? 2.0 : 1.0;
                        chunkScores.merge(cid, bonus, Double::sum);
                    }
                }

                List<Long> rankedChunkIds = chunkScores.entrySet().stream()
                        .sorted(Map.Entry.<Long, Double>comparingByValue(Comparator.reverseOrder()))
                        .map(Map.Entry::getKey)
                        .toList();

                return new GraphModels.SubgraphResult(
                        new ArrayList<>(nodeMap.values()),
                        new ArrayList<>(edgeMap.values()),
                        rankedChunkIds);
            }, txConfig());
        }
    }

    @Override
    public List<String> loadTopEntityTerms(String tenantId, long kbId, int limit) {
        if (!isAvailable()) {
            return List.of();
        }
        int safeLimit = Math.max(10, Math.min(limit, 1000));
        try (Session session = openSession()) {
            return session.executeRead(tx -> {
                List<Record> records = tx.run("""
                        MATCH (e:Entity {tenantId: $tenantId, kbId: $kbId})
                        RETURN e.name AS name, coalesce(e.aliases, []) AS aliases
                        ORDER BY coalesce(e.mentionCount, 1) DESC
                        LIMIT $limit
                        """,
                        Values.parameters("tenantId", tenantId, "kbId", kbId, "limit", safeLimit)).list();
                Set<String> terms = new LinkedHashSet<>();
                for (Record r : records) {
                    String name = r.get("name").asString("");
                    if (name.length() >= 2) {
                        terms.add(name);
                    }
                    for (Value a : r.get("aliases").values()) {
                        String alias = a.asString("");
                        if (alias.length() >= 2) {
                            terms.add(alias);
                        }
                    }
                }
                return new ArrayList<>(terms);
            }, txConfig());
        } catch (Exception e) {
            log.warn("加载高频实体词典失败 kb={}: {}", kbId, e.getMessage());
            return List.of();
        }
    }

    @Override
    public GraphModels.GraphStats stats(String tenantId, long kbId) {
        if (!isAvailable()) {
            return new GraphModels.GraphStats(0, 0, false);
        }
        try (Session session = openSession()) {
            return session.executeRead(tx -> {
                long entities = tx.run("""
                        MATCH (e:Entity {tenantId: $tenantId, kbId: $kbId})
                        RETURN count(e) AS cnt
                        """,
                        Values.parameters("tenantId", tenantId, "kbId", kbId))
                        .single().get("cnt").asLong(0);
                long relations = tx.run("""
                        MATCH (:Entity {tenantId: $tenantId, kbId: $kbId})-[r:RELATES {tenantId: $tenantId, kbId: $kbId}]->(:Entity)
                        RETURN count(r) AS cnt
                        """,
                        Values.parameters("tenantId", tenantId, "kbId", kbId))
                        .single().get("cnt").asLong(0);
                return new GraphModels.GraphStats(entities, relations, true);
            }, txConfig());
        } catch (Exception e) {
            log.warn("统计知识图谱失败 kb={}: {}", kbId, e.getMessage());
            return new GraphModels.GraphStats(0, 0, false);
        }
    }

    @Override
    public GraphModels.SubgraphResult browseGraph(String tenantId, long kbId, String keyword,
                                                  String entityType, String centerUid,
                                                  int depth, int limit) {
        int safeLimit = Math.max(10, Math.min(limit, 200));
        int safeDepth = depth >= 2 ? 2 : 1;
        String kw = keyword == null ? "" : EntityNormalizer.normalize(keyword);
        String type = entityType == null ? "" : entityType.trim();

        try (Session session = openSession()) {
            return session.executeRead(tx -> {
                Map<String, GraphModels.GraphEntity> nodeMap = new LinkedHashMap<>();
                Map<String, GraphModels.GraphRelation> edgeMap = new LinkedHashMap<>();

                if (centerUid != null && !centerUid.isBlank()) {
                    // 中心节点下钻 1~2 跳
                    String cypher = safeDepth == 2
                            ? """
                              MATCH (c:Entity {uid: $centerUid, tenantId: $tenantId, kbId: $kbId})
                              OPTIONAL MATCH (c)-[r1:RELATES {tenantId: $tenantId, kbId: $kbId}]-(n1:Entity {tenantId: $tenantId, kbId: $kbId})
                              WITH c, collect(DISTINCT n1)[0..$limit] AS hop1Nodes, collect(DISTINCT r1)[0..$limit] AS hop1Rels
                              OPTIONAL MATCH (n1)-[r2:RELATES {tenantId: $tenantId, kbId: $kbId}]-(n2:Entity {tenantId: $tenantId, kbId: $kbId})
                              WHERE n1 IN hop1Nodes
                              WITH [c] + hop1Nodes + collect(DISTINCT n2)[0..$limit] AS rawNodes,
                                   hop1Rels + collect(DISTINCT r2)[0..$limit] AS rawRels
                              RETURN rawNodes[0..$limit] AS nodes, rawRels[0..$limit] AS rels
                              """
                            : """
                              MATCH (c:Entity {uid: $centerUid, tenantId: $tenantId, kbId: $kbId})
                              OPTIONAL MATCH (c)-[r:RELATES {tenantId: $tenantId, kbId: $kbId}]-(n:Entity {tenantId: $tenantId, kbId: $kbId})
                              WITH c, collect(DISTINCT n)[0..$limit] AS neighbors, collect(DISTINCT r)[0..$limit] AS rels
                              RETURN ([c] + neighbors)[0..$limit] AS nodes, rels
                              """;
                    List<Record> recs = tx.run(cypher,
                            Values.parameters("centerUid", centerUid, "tenantId", tenantId,
                                    "kbId", kbId, "limit", safeLimit)).list();
                    if (!recs.isEmpty()) {
                        Record rec = recs.get(0);
                        for (Value v : rec.get("nodes").values()) {
                            if (!v.isNull()) {
                                GraphModels.GraphEntity ge = mapEntity(v);
                                nodeMap.putIfAbsent(ge.uid(), ge);
                            }
                        }
                    }
                } else {
                    // 按关键词 / 类型筛选 Top 实体
                    List<Record> nodeRecs = tx.run("""
                            MATCH (e:Entity {tenantId: $tenantId, kbId: $kbId})
                            WHERE ($type = '' OR e.entityType = $type)
                              AND ($kw = '' OR e.normalizedName CONTAINS $kw
                                   OR any(a IN coalesce(e.aliases, []) WHERE toLower(a) CONTAINS $kw))
                            RETURN e
                            ORDER BY coalesce(e.mentionCount, 1) DESC, e.updatedAt DESC
                            LIMIT $limit
                            """,
                            Values.parameters("tenantId", tenantId, "kbId", kbId,
                                    "type", type, "kw", kw, "limit", safeLimit)).list();
                    for (Record rec : nodeRecs) {
                        GraphModels.GraphEntity ge = mapEntity(rec.get("e"));
                        nodeMap.put(ge.uid(), ge);
                    }
                }

                if (!nodeMap.isEmpty()) {
                    List<String> uids = new ArrayList<>(nodeMap.keySet());
                    List<Record> relRecs = tx.run("""
                            MATCH (s:Entity {tenantId: $tenantId, kbId: $kbId})-[r:RELATES {tenantId: $tenantId, kbId: $kbId}]->(t:Entity {tenantId: $tenantId, kbId: $kbId})
                            WHERE s.uid IN $uids AND t.uid IN $uids
                            RETURN s, r, t
                            ORDER BY coalesce(r.weight, 1.0) DESC
                            LIMIT $edgeLimit
                            """,
                            Values.parameters("tenantId", tenantId, "kbId", kbId,
                                    "uids", uids, "edgeLimit", safeLimit * 3)).list();
                    for (Record rec : relRecs) {
                        GraphModels.GraphEntity s = mapEntity(rec.get("s"));
                        GraphModels.GraphEntity t = mapEntity(rec.get("t"));
                        GraphModels.GraphRelation rel = mapRelation(rec.get("r"), s, t);
                        edgeMap.putIfAbsent(rel.uid(), rel);
                    }
                }
                return new GraphModels.SubgraphResult(
                        new ArrayList<>(nodeMap.values()),
                        new ArrayList<>(edgeMap.values()),
                        List.of());
            }, txConfig());
        }
    }

    @Override
    public GraphModels.EntityPage listEntities(String tenantId, long kbId, String keyword,
                                               String entityType, int page, int size) {
        int safePage = Math.max(1, page);
        int safeSize = Math.max(1, Math.min(size, 100));
        long skip = (long) (safePage - 1) * safeSize;
        String kw = keyword == null ? "" : EntityNormalizer.normalize(keyword);
        String type = entityType == null ? "" : entityType.trim();

        try (Session session = openSession()) {
            return session.executeRead(tx -> {
                long total = tx.run("""
                        MATCH (e:Entity {tenantId: $tenantId, kbId: $kbId})
                        WHERE ($type = '' OR e.entityType = $type)
                          AND ($kw = '' OR e.normalizedName CONTAINS $kw
                               OR any(a IN coalesce(e.aliases, []) WHERE toLower(a) CONTAINS $kw))
                        RETURN count(e) AS cnt
                        """,
                        Values.parameters("tenantId", tenantId, "kbId", kbId, "type", type, "kw", kw))
                        .single().get("cnt").asLong(0);

                List<Record> recs = tx.run("""
                        MATCH (e:Entity {tenantId: $tenantId, kbId: $kbId})
                        WHERE ($type = '' OR e.entityType = $type)
                          AND ($kw = '' OR e.normalizedName CONTAINS $kw
                               OR any(a IN coalesce(e.aliases, []) WHERE toLower(a) CONTAINS $kw))
                        RETURN e
                        ORDER BY coalesce(e.mentionCount, 1) DESC, e.updatedAt DESC
                        SKIP $skip LIMIT $limit
                        """,
                        Values.parameters("tenantId", tenantId, "kbId", kbId,
                                "type", type, "kw", kw, "skip", skip, "limit", safeSize)).list();

                List<GraphModels.GraphEntity> list = recs.stream().map(r -> mapEntity(r.get("e"))).toList();
                return new GraphModels.EntityPage(list, total);
            }, txConfig());
        }
    }

    @Override
    public List<GraphModels.GraphEvidence> listEntityEvidences(String tenantId, long kbId, String entityUid) {
        try (Session session = openSession()) {
            return session.executeRead(tx -> {
                List<Record> recs = tx.run("""
                        MATCH (e:Entity {uid: $uid, tenantId: $tenantId, kbId: $kbId})-[ev:EVIDENCED_BY]->(c:Chunk {tenantId: $tenantId, kbId: $kbId})
                        RETURN c.documentId AS docId, c.chunkId AS chunkId, coalesce(ev.excerpt, '') AS excerpt
                        LIMIT 50
                        """,
                        Values.parameters("uid", entityUid, "tenantId", tenantId, "kbId", kbId)).list();
                List<GraphModels.GraphEvidence> list = new ArrayList<>();
                for (Record r : recs) {
                    list.add(new GraphModels.GraphEvidence(
                            r.get("docId").asLong(),
                            r.get("chunkId").asLong(),
                            r.get("excerpt").asString("")));
                }
                return list;
            }, txConfig());
        }
    }

    @Override
    public GraphModels.GraphEntity upsertManualEntity(String tenantId, long kbId, String name,
                                                      String entityType, String description,
                                                      List<String> aliases) {
        String norm = EntityNormalizer.normalize(name);
        if (norm.isEmpty()) {
            throw new IllegalArgumentException("实体名称不能为空");
        }
        String uid = EntityNormalizer.entityUid(tenantId, kbId, norm);
        String display = EntityNormalizer.cleanDisplayName(name);
        String type = (entityType == null || entityType.isBlank()) ? "CONCEPT" : entityType.trim();
        String desc = truncate(description, MAX_DESC_LEN);
        List<String> cleanAliases = cleanAliases(aliases, norm);
        long now = System.currentTimeMillis();

        try (Session session = openSession()) {
            return session.executeWrite(tx -> {
                Record rec = tx.run("""
                        MERGE (e:Entity {uid: $uid})
                        ON CREATE SET
                            e.tenantId = $tenantId,
                            e.kbId = $kbId,
                            e.name = $name,
                            e.normalizedName = $norm,
                            e.entityType = $type,
                            e.description = $desc,
                            e.aliases = $aliases,
                            e.source = 'MANUAL',
                            e.mentionCount = 1,
                            e.createdAt = $now,
                            e.updatedAt = $now
                        ON MATCH SET
                            e.name = $name,
                            e.entityType = $type,
                            e.description = $desc,
                            e.aliases = $aliases,
                            e.source = 'MANUAL',
                            e.updatedAt = $now
                        RETURN e
                        """,
                        Values.parameters("uid", uid, "tenantId", tenantId, "kbId", kbId,
                                "name", display, "norm", norm, "type", type,
                                "desc", desc, "aliases", cleanAliases, "now", now)).single();
                return mapEntity(rec.get("e"));
            }, txConfig());
        }
    }

    @Override
    public GraphModels.GraphEntity updateManualEntity(String tenantId, long kbId, String uid, String name,
                                                      String entityType, String description,
                                                      List<String> aliases) {
        String display = EntityNormalizer.cleanDisplayName(name);
        String norm = EntityNormalizer.normalize(display);
        String type = (entityType == null || entityType.isBlank()) ? "CONCEPT" : entityType.trim();
        String desc = truncate(description, MAX_DESC_LEN);
        List<String> cleanAliases = cleanAliases(aliases, norm);
        long now = System.currentTimeMillis();

        try (Session session = openSession()) {
            return session.executeWrite(tx -> {
                List<Record> recs = tx.run("""
                        MATCH (e:Entity {uid: $uid, tenantId: $tenantId, kbId: $kbId})
                        SET e.name = CASE WHEN $name <> '' THEN $name ELSE e.name END,
                            e.entityType = $type,
                            e.description = $desc,
                            e.aliases = $aliases,
                            e.source = 'MANUAL',
                            e.updatedAt = $now
                        RETURN e
                        """,
                        Values.parameters("uid", uid, "tenantId", tenantId, "kbId", kbId,
                                "name", display, "type", type, "desc", desc,
                                "aliases", cleanAliases, "now", now)).list();
                return recs.isEmpty() ? null : mapEntity(recs.get(0).get("e"));
            }, txConfig());
        }
    }

    @Override
    public boolean deleteEntity(String tenantId, long kbId, String uid) {
        try (Session session = openSession()) {
            return session.executeWrite(tx -> {
                long deleted = tx.run("""
                        MATCH (e:Entity {uid: $uid, tenantId: $tenantId, kbId: $kbId})
                        WITH e, count(e) AS cnt
                        DETACH DELETE e
                        RETURN cnt
                        """,
                        Values.parameters("uid", uid, "tenantId", tenantId, "kbId", kbId))
                        .list().stream().mapToLong(r -> r.get("cnt").asLong(0)).sum();
                return deleted > 0;
            }, txConfig());
        }
    }

    @Override
    public GraphModels.GraphRelation upsertManualRelation(String tenantId, long kbId, String sourceUid,
                                                          String targetUid, String relationType,
                                                          String description, double weight) {
        String relType = EntityNormalizer.cleanRelationType(relationType);
        String relUid = EntityNormalizer.relationUid(sourceUid, relType, targetUid);
        String desc = truncate(description, MAX_REL_DESC_LEN);
        double w = weight > 0 ? Math.min(weight, 100.0) : 1.0;
        long now = System.currentTimeMillis();

        try (Session session = openSession()) {
            return session.executeWrite(tx -> {
                List<Record> recs = tx.run("""
                        MATCH (s:Entity {uid: $sourceUid, tenantId: $tenantId, kbId: $kbId})
                        MATCH (t:Entity {uid: $targetUid, tenantId: $tenantId, kbId: $kbId})
                        MERGE (s)-[r:RELATES {uid: $uid}]->(t)
                        ON CREATE SET
                            r.tenantId = $tenantId,
                            r.kbId = $kbId,
                            r.relationType = $relType,
                            r.description = $desc,
                            r.weight = $weight,
                            r.source = 'MANUAL',
                            r.docIds = [],
                            r.chunkIds = [],
                            r.updatedAt = $now
                        ON MATCH SET
                            r.description = $desc,
                            r.weight = $weight,
                            r.source = 'MANUAL',
                            r.updatedAt = $now
                        RETURN s, r, t
                        """,
                        Values.parameters("sourceUid", sourceUid, "targetUid", targetUid,
                                "tenantId", tenantId, "kbId", kbId, "uid", relUid,
                                "relType", relType, "desc", desc, "weight", w, "now", now)).list();
                if (recs.isEmpty()) {
                    return null;
                }
                Record rec = recs.get(0);
                return mapRelation(rec.get("r"), mapEntity(rec.get("s")), mapEntity(rec.get("t")));
            }, txConfig());
        }
    }

    @Override
    public boolean deleteRelation(String tenantId, long kbId, String uid) {
        try (Session session = openSession()) {
            return session.executeWrite(tx -> {
                long deleted = tx.run("""
                        MATCH (:Entity {tenantId: $tenantId, kbId: $kbId})-[r:RELATES {uid: $uid, tenantId: $tenantId, kbId: $kbId}]->(:Entity)
                        WITH r, count(r) AS cnt
                        DELETE r
                        RETURN cnt
                        """,
                        Values.parameters("uid", uid, "tenantId", tenantId, "kbId", kbId))
                        .list().stream().mapToLong(r -> r.get("cnt").asLong(0)).sum();
                return deleted > 0;
            }, txConfig());
        }
    }

    @Override
    public void destroy() {
        Driver d = this.driver;
        if (d != null) {
            try {
                d.close();
            } catch (Exception e) {
                log.warn("关闭 Neo4j Driver 失败: {}", e.getMessage());
            }
        }
    }

    private static Map<String, Object> defaultEntityRow(String uid, String rawName, String norm) {
        Map<String, Object> row = new HashMap<>();
        row.put("uid", uid);
        row.put("name", EntityNormalizer.cleanDisplayName(rawName));
        row.put("normalizedName", norm);
        row.put("entityType", "CONCEPT");
        row.put("description", "");
        row.put("aliases", new ArrayList<String>());
        return row;
    }

    private static List<String> cleanAliases(List<String> aliases, String norm) {
        if (aliases == null || aliases.isEmpty()) {
            return List.of();
        }
        Set<String> set = new LinkedHashSet<>();
        for (String a : aliases) {
            String display = EntityNormalizer.cleanDisplayName(a);
            if (!display.isEmpty() && !EntityNormalizer.normalize(display).equals(norm)) {
                set.add(display);
            }
            if (set.size() >= 10) {
                break;
            }
        }
        return new ArrayList<>(set);
    }

    private static String truncate(String s, int max) {
        if (s == null) {
            return "";
        }
        String trimmed = s.trim();
        return trimmed.length() > max ? trimmed.substring(0, max) : trimmed;
    }

    private static GraphModels.GraphEntity mapEntity(Value v) {
        var node = v.asNode();
        List<String> aliases = new ArrayList<>();
        if (node.containsKey("aliases") && !node.get("aliases").isNull()) {
            for (Value a : node.get("aliases").values()) {
                aliases.add(a.asString(""));
            }
        }
        return new GraphModels.GraphEntity(
                node.get("uid").asString(""),
                node.get("name").asString(""),
                node.get("normalizedName").asString(""),
                node.get("entityType").asString("CONCEPT"),
                node.get("description").asString(""),
                aliases,
                node.get("source").asString("AUTO"),
                node.get("mentionCount").asInt(1));
    }

    private static GraphModels.GraphRelation mapRelation(Value v,
                                                         GraphModels.GraphEntity source,
                                                         GraphModels.GraphEntity target) {
        var rel = v.asRelationship();
        List<Long> docIds = new ArrayList<>();
        if (rel.containsKey("docIds") && !rel.get("docIds").isNull()) {
            for (Value d : rel.get("docIds").values()) {
                docIds.add(d.asLong());
            }
        }
        List<Long> chunkIds = new ArrayList<>();
        if (rel.containsKey("chunkIds") && !rel.get("chunkIds").isNull()) {
            for (Value c : rel.get("chunkIds").values()) {
                chunkIds.add(c.asLong());
            }
        }
        return new GraphModels.GraphRelation(
                rel.get("uid").asString(""),
                source.uid(),
                source.name(),
                target.uid(),
                target.name(),
                rel.get("relationType").asString("关联"),
                rel.get("description").asString(""),
                rel.get("weight").asDouble(1.0),
                rel.get("source").asString("AUTO"),
                docIds,
                chunkIds);
    }
}
