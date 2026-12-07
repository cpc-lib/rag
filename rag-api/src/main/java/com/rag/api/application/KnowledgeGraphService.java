package com.rag.api.application;

import com.rag.api.common.BizException;
import com.rag.api.common.TenantContext;
import com.rag.api.infrastructure.graph.GraphModels;
import com.rag.api.infrastructure.graph.GraphStore;
import com.rag.api.infrastructure.mq.IngestPublisher;
import com.rag.api.infrastructure.persistence.entity.ChunkEntity;
import com.rag.api.infrastructure.persistence.entity.DocumentEntity;
import com.rag.api.infrastructure.persistence.entity.KnowledgeBaseEntity;
import com.rag.api.infrastructure.persistence.entity.PipelineTaskEntity;
import com.rag.api.infrastructure.persistence.mapper.ChunkMapper;
import com.rag.api.infrastructure.persistence.mapper.DocumentMapper;
import com.rag.api.infrastructure.persistence.mapper.KnowledgeBaseMapper;
import com.rag.api.infrastructure.persistence.mapper.PipelineTaskMapper;
import com.rag.api.interfaces.dto.Dtos;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 知识图谱管理服务：统计、子图浏览、实体/关系人工维护、单文档抽取与整库重建。
 * 严格校验租户与知识库归属，跨租户统一返回 404（不泄露存在性）。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class KnowledgeGraphService {

    private final KnowledgeBaseService knowledgeBaseService;
    private final KnowledgeBaseMapper kbMapper;
    private final DocumentMapper documentMapper;
    private final ChunkMapper chunkMapper;
    private final PipelineTaskMapper taskMapper;
    private final IngestPublisher publisher;
    private final GraphStore graphStore;
    private final KgRetrievalService kgRetrievalService;

    public Dtos.KgStatsView stats(long kbId) {
        KnowledgeBaseEntity kb = knowledgeBaseService.getAccessible(kbId);
        GraphModels.GraphStats gs = graphStore.stats(kb.getTenantId(), kbId);
        List<Map<String, Object>> rows = documentMapper.countKgStatusByKbId(kb.getTenantId(), kbId);
        long ready = 0, pending = 0, extracting = 0, failed = 0, skipped = 0;
        if (rows != null) {
            for (Map<String, Object> r : rows) {
                String st = String.valueOf(r.getOrDefault("kgStatus", "NONE")).toUpperCase();
                long cnt = ((Number) r.getOrDefault("cnt", 0)).longValue();
                switch (st) {
                    case "READY" -> ready += cnt;
                    case "PENDING" -> pending += cnt;
                    case "EXTRACTING" -> extracting += cnt;
                    case "FAILED" -> failed += cnt;
                    case "SKIPPED" -> skipped += cnt;
                    default -> {
                    }
                }
            }
        }
        return new Dtos.KgStatsView(
                kb.getKgEnabled() != null && kb.getKgEnabled() == 1,
                kb.getKgStatus() == null ? "IDLE" : kb.getKgStatus(),
                gs.available(),
                gs.entityCount(),
                gs.relationCount(),
                ready, pending, extracting, failed, skipped);
    }

    public Dtos.KgGraphView browseGraph(long kbId, String keyword, String entityType,
                                        String centerUid, int depth, int limit) {
        KnowledgeBaseEntity kb = knowledgeBaseService.getAccessible(kbId);
        requireAvailable();
        int safeLimit = Math.max(10, Math.min(limit, 200));
        GraphModels.SubgraphResult sub = graphStore.browseGraph(
                kb.getTenantId(), kbId, keyword, entityType, centerUid, depth, safeLimit);
        return new Dtos.KgGraphView(sub.nodes(), sub.edges());
    }

    public GraphModels.EntityPage listEntities(long kbId, String keyword, String entityType, int page, int size) {
        KnowledgeBaseEntity kb = knowledgeBaseService.getAccessible(kbId);
        requireAvailable();
        return graphStore.listEntities(kb.getTenantId(), kbId, keyword, entityType, page, size);
    }

    public List<Dtos.KgEvidenceView> listEntityEvidences(long kbId, String uid) {
        KnowledgeBaseEntity kb = knowledgeBaseService.getAccessible(kbId);
        requireAvailable();
        List<GraphModels.GraphEvidence> raw = graphStore.listEntityEvidences(kb.getTenantId(), kbId, uid);
        if (raw.isEmpty()) {
            return List.of();
        }
        List<Long> chunkIds = raw.stream().map(GraphModels.GraphEvidence::chunkId).distinct().toList();
        Map<Long, ChunkEntity> chunks = chunkMapper.selectByIds(kb.getTenantId(), chunkIds).stream()
                .filter(c -> kb.getId().equals(c.getKbId()))
                .collect(Collectors.toMap(ChunkEntity::getId, Function.identity(), (a, b) -> a));

        List<Long> docIds = raw.stream().map(GraphModels.GraphEvidence::documentId).distinct().toList();
        Map<Long, DocumentEntity> docs = documentMapper.selectByIds(kb.getTenantId(), docIds).stream()
                .filter(d -> kb.getId().equals(d.getKbId()))
                .collect(Collectors.toMap(DocumentEntity::getId, Function.identity(), (a, b) -> a));

        List<Dtos.KgEvidenceView> views = new ArrayList<>();
        for (GraphModels.GraphEvidence ev : raw) {
            DocumentEntity doc = docs.get(ev.documentId());
            ChunkEntity chunk = chunks.get(ev.chunkId());
            if (doc == null || chunk == null || "DELETED".equals(chunk.getStatus())) {
                continue;
            }
            views.add(new Dtos.KgEvidenceView(
                    doc.getId(),
                    doc.getFileName() == null ? "" : doc.getFileName(),
                    chunk.getId(),
                    chunk.getPage() == null ? 0 : chunk.getPage(),
                    ev.excerpt(),
                    chunk.getContent() == null ? "" : chunk.getContent()));
        }
        return views;
    }

    public GraphModels.GraphEntity createEntity(long kbId, Dtos.KgEntityReq req) {
        KnowledgeBaseEntity kb = requireTenantAdminKb(kbId);
        requireAvailable();
        GraphModels.GraphEntity created = graphStore.upsertManualEntity(
                kb.getTenantId(), kbId, req.name(), req.entityType(), req.description(), req.aliases());
        kgRetrievalService.evictDictCache(kb.getTenantId(), kbId);
        return created;
    }

    public GraphModels.GraphEntity updateEntity(long kbId, String uid, Dtos.KgEntityUpdateReq req) {
        KnowledgeBaseEntity kb = requireTenantAdminKb(kbId);
        requireAvailable();
        GraphModels.GraphEntity updated = graphStore.updateManualEntity(
                kb.getTenantId(), kbId, uid, req.name(), req.entityType(), req.description(), req.aliases());
        if (updated == null) {
            throw BizException.notFound("图谱实体不存在");
        }
        kgRetrievalService.evictDictCache(kb.getTenantId(), kbId);
        return updated;
    }

    public void deleteEntity(long kbId, String uid) {
        KnowledgeBaseEntity kb = requireTenantAdminKb(kbId);
        requireAvailable();
        if (!graphStore.deleteEntity(kb.getTenantId(), kbId, uid)) {
            throw BizException.notFound("图谱实体不存在");
        }
        kgRetrievalService.evictDictCache(kb.getTenantId(), kbId);
    }

    public GraphModels.GraphRelation createRelation(long kbId, Dtos.KgRelationReq req) {
        KnowledgeBaseEntity kb = requireTenantAdminKb(kbId);
        requireAvailable();
        if (req.sourceUid().equals(req.targetUid())) {
            throw BizException.badRequest("起点实体与终点实体不能相同");
        }
        double weight = req.weight() == null ? 1.0 : req.weight();
        GraphModels.GraphRelation rel = graphStore.upsertManualRelation(
                kb.getTenantId(), kbId, req.sourceUid(), req.targetUid(),
                req.relationType(), req.description(), weight);
        if (rel == null) {
            throw BizException.notFound("起点或终点实体不存在");
        }
        return rel;
    }

    public void deleteRelation(long kbId, String uid) {
        KnowledgeBaseEntity kb = requireTenantAdminKb(kbId);
        requireAvailable();
        if (!graphStore.deleteRelation(kb.getTenantId(), kbId, uid)) {
            throw BizException.notFound("图谱关系不存在");
        }
    }

    public Dtos.KgTaskView triggerRebuild(long kbId) {
        KnowledgeBaseEntity kb = requireTenantAdminKb(kbId);
        requireAvailable();
        if (kb.getKgEnabled() == null || kb.getKgEnabled() != 1) {
            throw BizException.badRequest("请先在知识库设置中开启知识图谱开关");
        }
        if (kbMapper.markKgBuilding(kbId) != 1) {
            throw BizException.badRequest("知识图谱正在构建中，请稍后再试");
        }
        PipelineTaskEntity task = new PipelineTaskEntity();
        task.setTenantId(kb.getTenantId());
        task.setKbId(kbId);
        task.setDocumentId(0L);
        task.setType("REBUILD_KG");
        task.setStatus("PENDING");
        task.setRetryCount(0);
        taskMapper.insert(task);
        publisher.publish(new IngestPublisher.IngestMessage(
                task.getId(), "REBUILD_KG", kb.getTenantId(), kbId, 0L, null, false));
        kgRetrievalService.evictDictCache(kb.getTenantId(), kbId);
        return new Dtos.KgTaskView(task.getId(), "REBUILD_KG");
    }

    public Dtos.KgTaskView triggerDocumentExtract(long kbId, long docId) {
        KnowledgeBaseEntity kb = requireTenantAdminKb(kbId);
        requireAvailable();
        DocumentEntity doc = documentMapper.selectById(docId);
        if (doc == null || !kb.getId().equals(doc.getKbId()) || !kb.getTenantId().equals(doc.getTenantId())) {
            throw BizException.notFound("文档不存在");
        }
        if (!"READY".equalsIgnoreCase(doc.getStatus())) {
            throw BizException.badRequest("仅已完成索引（READY）的文档可抽取知识图谱");
        }
        PipelineTaskEntity task = new PipelineTaskEntity();
        task.setTenantId(kb.getTenantId());
        task.setKbId(kbId);
        task.setDocumentId(docId);
        task.setType("KG_EXTRACT");
        task.setStatus("PENDING");
        task.setRetryCount(0);
        taskMapper.insert(task);
        documentMapper.updateKgStatusById(docId, "PENDING", null);
        publisher.publish(new IngestPublisher.IngestMessage(
                task.getId(), "KG_EXTRACT", kb.getTenantId(), kbId, docId, doc.getObjectKey(), false));
        kgRetrievalService.evictDictCache(kb.getTenantId(), kbId);
        return new Dtos.KgTaskView(task.getId(), "KG_EXTRACT");
    }

    private KnowledgeBaseEntity requireTenantAdminKb(long kbId) {
        if (TenantContext.require().userType() != 1) {
            throw BizException.forbidden("仅租户管理员可执行图谱维护操作");
        }
        return knowledgeBaseService.getOwned(kbId);
    }

    private void requireAvailable() {
        if (!graphStore.isAvailable()) {
            throw BizException.badRequest("知识图谱服务（Neo4j）暂不可用，请检查服务状态");
        }
    }
}
