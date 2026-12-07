package com.rag.api.interfaces;

import com.rag.api.application.KnowledgeGraphService;
import com.rag.api.common.ApiResult;
import com.rag.api.infrastructure.graph.GraphModels;
import com.rag.api.interfaces.dto.Dtos;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 知识图谱管理与可视化接口（/api/v1/knowledge-bases/{kbId}/kg）。
 */
@RestController
@RequestMapping("/api/v1/knowledge-bases/{kbId}/kg")
@RequiredArgsConstructor
public class KnowledgeGraphController {

    private final KnowledgeGraphService knowledgeGraphService;

    @GetMapping("/stats")
    public ApiResult<Dtos.KgStatsView> stats(@PathVariable long kbId) {
        return ApiResult.ok(knowledgeGraphService.stats(kbId));
    }

    @GetMapping("/graph")
    public ApiResult<Dtos.KgGraphView> graph(@PathVariable long kbId,
                                             @RequestParam(required = false) String keyword,
                                             @RequestParam(required = false) String entityType,
                                             @RequestParam(required = false) String centerUid,
                                             @RequestParam(defaultValue = "1") int depth,
                                             @RequestParam(defaultValue = "100") int limit) {
        return ApiResult.ok(knowledgeGraphService.browseGraph(kbId, keyword, entityType, centerUid, depth, limit));
    }

    @GetMapping("/entities")
    public ApiResult<GraphModels.EntityPage> entities(@PathVariable long kbId,
                                                      @RequestParam(required = false) String keyword,
                                                      @RequestParam(required = false) String entityType,
                                                      @RequestParam(defaultValue = "1") int page,
                                                      @RequestParam(defaultValue = "20") int size) {
        return ApiResult.ok(knowledgeGraphService.listEntities(kbId, keyword, entityType, page, size));
    }

    @GetMapping("/entities/evidences")
    public ApiResult<List<Dtos.KgEvidenceView>> evidences(@PathVariable long kbId,
                                                          @RequestParam String uid) {
        return ApiResult.ok(knowledgeGraphService.listEntityEvidences(kbId, uid));
    }

    @PostMapping("/entities")
    public ApiResult<GraphModels.GraphEntity> createEntity(@PathVariable long kbId,
                                                           @Valid @RequestBody Dtos.KgEntityReq req) {
        return ApiResult.ok(knowledgeGraphService.createEntity(kbId, req));
    }

    @PutMapping("/entities")
    public ApiResult<GraphModels.GraphEntity> updateEntity(@PathVariable long kbId,
                                                           @RequestParam String uid,
                                                           @Valid @RequestBody Dtos.KgEntityUpdateReq req) {
        return ApiResult.ok(knowledgeGraphService.updateEntity(kbId, uid, req));
    }

    @DeleteMapping("/entities")
    public ApiResult<Void> deleteEntity(@PathVariable long kbId, @RequestParam String uid) {
        knowledgeGraphService.deleteEntity(kbId, uid);
        return ApiResult.ok();
    }

    @PostMapping("/relations")
    public ApiResult<GraphModels.GraphRelation> createRelation(@PathVariable long kbId,
                                                               @Valid @RequestBody Dtos.KgRelationReq req) {
        return ApiResult.ok(knowledgeGraphService.createRelation(kbId, req));
    }

    @DeleteMapping("/relations")
    public ApiResult<Void> deleteRelation(@PathVariable long kbId, @RequestParam String uid) {
        knowledgeGraphService.deleteRelation(kbId, uid);
        return ApiResult.ok();
    }

    @PostMapping("/rebuild")
    public ApiResult<Dtos.KgTaskView> rebuild(@PathVariable long kbId) {
        return ApiResult.ok(knowledgeGraphService.triggerRebuild(kbId));
    }

    @PostMapping("/documents/{docId}/extract")
    public ApiResult<Dtos.KgTaskView> extractDocument(@PathVariable long kbId,
                                                      @PathVariable long docId) {
        return ApiResult.ok(knowledgeGraphService.triggerDocumentExtract(kbId, docId));
    }
}
