package com.rag.worker.pipeline;

import com.fasterxml.jackson.core.type.TypeReference;
import com.rag.worker.infrastructure.llm.EmbeddingClient;
import com.rag.api.infrastructure.graph.GraphStore;
import com.rag.api.infrastructure.persistence.entity.ChunkEntity;
import com.rag.api.infrastructure.persistence.entity.DocumentEntity;
import com.rag.api.infrastructure.persistence.entity.KnowledgeBaseEntity;
import com.rag.api.infrastructure.persistence.entity.ModelEntity;
import com.rag.api.infrastructure.persistence.entity.PipelineTaskEntity;
import com.rag.api.infrastructure.persistence.mapper.ChunkMapper;
import com.rag.api.infrastructure.persistence.mapper.DocumentMapper;
import com.rag.api.infrastructure.persistence.mapper.KnowledgeBaseMapper;
import com.rag.api.infrastructure.persistence.mapper.ModelMapper;
import com.rag.api.infrastructure.persistence.mapper.PipelineTaskMapper;
import com.rag.api.infrastructure.search.IndexNames;
import com.rag.worker.infrastructure.search.EsIndexer;
import com.rag.worker.infrastructure.search.MilvusIndexer;
import com.rag.worker.mq.RetryPublisher;
import com.rag.worker.pipeline.chunk.ChunkContext;
import com.rag.worker.pipeline.chunk.ChunkParams;
import com.rag.worker.pipeline.chunk.ChunkPlan;
import com.rag.worker.pipeline.chunk.ChunkStrategy;
import com.rag.worker.pipeline.chunk.ChunkStrategyRouter;
import com.rag.worker.pipeline.chunk.PlannedChild;
import com.rag.worker.pipeline.image.ImageAssetService;
import com.rag.worker.pipeline.kg.KgExtractService;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 流水线状态机（设计文档 §7）：
 * PARSE: PARSING→CHUNKING→EMBEDDING→INDEXING→READY
 * REINDEX: 保留既有切片（含人工），重新向量化并重建索引。
 * CHUNKING 阶段由 ChunkStrategyRouter 选择具体切片策略（指南 §42）。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class PipelineProcessor {

    private static final List<String> DEFAULT_SEPARATORS =
            List.of("\n\n", "\n", "。", "？", "！", "；", "，");

    private static final String VISION = "VISION";
    private static final String EMBEDDING = "EMBEDDING";
    private static final String CHAT = "CHAT";

    private final ParseService parseService;
    private final ImageAssetService imageAssetService;
    private final ChunkStrategyRouter strategyRouter;
    private final EmbeddingClient embeddingClient;
    private final MilvusIndexer milvusIndexer;
    private final EsIndexer esIndexer;
    private final DocumentMapper documentMapper;
    private final ChunkMapper chunkMapper;
    private final KnowledgeBaseMapper kbMapper;
    private final ModelMapper modelMapper;
    private final PipelineTaskMapper taskMapper;
    private final ObjectMapper objectMapper;
    private final DocProgressPublisher docProgressPublisher;
    private final org.springframework.transaction.support.TransactionTemplate transactionTemplate;
    private final KgExtractService kgExtractService;
    private final GraphStore graphStore;
    private final RetryPublisher retryPublisher;

    public void process(RetryPublisher.IngestMessage msg, PipelineTaskEntity task) {
        long startedAt = System.currentTimeMillis();
        log.info("流水线开始 task={} doc={} tenant={} kb={} type={} retry={} resume={}",
                msg.taskId(), msg.documentId(), msg.tenantId(), msg.kbId(), msg.type(),
                task.getRetryCount(), msg.resume());
        KnowledgeBaseEntity kb = kbMapper.selectById(msg.kbId());
        if (kb == null) {
            throw new IllegalStateException("知识库不存在: " + msg.kbId());
        }
        // 知识图谱任务依赖 CHAT 模型而非 EMBEDDING，单独分支处理
        if ("KG_EXTRACT".equalsIgnoreCase(msg.type())) {
            kgExtractFlow(msg, kb);
            task.setStatus("SUCCESS");
            log.info("文档知识图谱抽取完成 task={} doc={} costMs={}",
                    msg.taskId(), msg.documentId(), System.currentTimeMillis() - startedAt);
            return;
        }
        if ("REBUILD_KG".equalsIgnoreCase(msg.type())) {
            rebuildKgFlow(kb);
            task.setStatus("SUCCESS");
            log.info("知识库知识图谱重建完成 task={} kb={} costMs={}",
                    msg.taskId(), msg.kbId(), System.currentTimeMillis() - startedAt);
            return;
        }
        ModelEntity embedding = findEnabled(msg.tenantId(), EMBEDDING);
        if (embedding == null) {
            throw new NonRetryableException("租户未启用向量(EMBEDDING)模型，无法处理文档");
        }
        // 知识库级重建：无关联文档，走别名级双版本流程
        if ("REBUILD_KB".equalsIgnoreCase(msg.type())) {
            rebuildKbFlow(kb, embedding);
            task.setStatus("SUCCESS");
            log.info("知识库索引重建任务成功 task={} kb={} costMs={}",
                    msg.taskId(), msg.kbId(), System.currentTimeMillis() - startedAt);
            return;
        }
        DocumentEntity doc = documentMapper.selectById(msg.documentId());
        if (doc == null) {
            throw new IllegalStateException("文档不存在: " + msg.documentId());
        }
        // 停止标记由 stopProcessing 单独维护：置 null 避免后续 updateById 回写旧值覆盖用户停止请求
        doc.setStopRequested(null);
        ModelEntity vision = findEnabled(msg.tenantId(), VISION);
        if ("PARSE".equalsIgnoreCase(msg.type())) {
            parseFlow(doc, kb, vision, embedding, msg.resume());
        } else {
            reindexFlow(doc, kb, embedding);
        }
        task.setStatus("SUCCESS");
        log.info("流水线成功 task={} doc={} costMs={}",
                msg.taskId(), msg.documentId(), System.currentTimeMillis() - startedAt);
    }

    private ModelEntity findEnabled(String tenantId, String type) {
        ModelEntity m = modelMapper.selectEnabledByTenantIdAndType(tenantId, type);
        if (m != null && m.getBaseUrl() != null && !m.getBaseUrl().isBlank() && !"000000".equals(tenantId)) {
            try {
                com.rag.api.common.OutboundUrlValidator.validateModelBaseUrl(m.getBaseUrl(), true);
            } catch (IllegalArgumentException e) {
                throw new NonRetryableException("模型 Base URL 违反出站安全策略: " + e.getMessage());
            }
        }
        return m;
    }

    private void parseFlow(DocumentEntity doc, KnowledgeBaseEntity kb,
                           ModelEntity vision, ModelEntity embedding, boolean resume) {
        checkStop(doc);
        if (resume && hasChunks(doc)) {
            // 断点续跑：切片已落库，跳过解析/切片，直接从向量化继续
            log.info("文档从断点继续处理（跳过解析/切片）doc={}", doc.getId());
        } else {
            setStage(doc, "PARSING", 5);
            long parseStart = System.currentTimeMillis();
            ParseService.ParseOutcome outcome = parseService.parse(doc, vision);
            doc.setPageCount(outcome.pages().size());
            doc.setWarning(outcome.warnings().isEmpty() ? null : String.join("；", outcome.warnings()));
            setStage(doc, "PARSING", 20);
            log.info("阶段完成 doc={} stage=PARSING costMs={} pages={} warnings={}",
                    doc.getId(), System.currentTimeMillis() - parseStart, outcome.pages().size(), outcome.warnings());
            checkStop(doc);

            setStage(doc, "CHUNKING", 25);
            long chunkStart = System.currentTimeMillis();
            ChunkContext chunkCtx = new ChunkContext(doc.getTenantId(), doc.getId(), doc.getFileName(),
                    doc.getObjectKey(), outcome.pages(), chunkParams(kb));
            ChunkStrategy strategy = strategyRouter.route(kb.getChunkStrategy(), doc.getFileName());
            List<ChunkPlan> plans = strategy.plan(chunkCtx);
            // PDF 内嵌图片：OCR + 视觉描述后追加为 IMAGE 切片（失败只记 warning）
            ImageAssetService.Result imageResult = imageAssetService.process(doc, outcome.images(), vision);
            if (!imageResult.warnings().isEmpty()) {
                List<String> allWarnings = new ArrayList<>(outcome.warnings());
                allWarnings.addAll(imageResult.warnings());
                doc.setWarning(String.join("；", allWarnings));
            }
            if (plans.stream().noneMatch(p -> !p.children().isEmpty()) && imageResult.assets().isEmpty()) {
                throw new IllegalStateException("文档未提取到可检索内容，请检查文件或 OCR/Vision 配置");
            }
            persistPlans(doc, plans, pageIndex(outcome.pages()), imageResult.assets());
            setStage(doc, "CHUNKING", 40);
            int children = plans.stream().mapToInt(p -> p.children().size()).sum();
            int parents = (int) plans.stream().filter(ChunkPlan::parentChild).count();
            log.info("阶段完成 doc={} stage=CHUNKING costMs={} strategy={} pages={} parents={} children={} images={} warnings={}",
                    doc.getId(), System.currentTimeMillis() - chunkStart, strategy.mode(), outcome.pages().size(),
                    parents, children, imageResult.assets().size(), doc.getWarning());
        }
        checkStop(doc);
        indexAll(doc, kb, embedding, 45, 78, 85);

        setStage(doc, "READY", 100);
        log.info("文档处理完成 doc={} resume={}", doc.getId(), resume);
        enqueueKgExtractIfEnabled(doc, kb);
    }

    /** 知识库开启图谱时，文档 READY 后异步投递 KG_EXTRACT 任务，不阻塞文档上线。 */
    private void enqueueKgExtractIfEnabled(DocumentEntity doc, KnowledgeBaseEntity kb) {
        if (kb.getKgEnabled() == null || kb.getKgEnabled() != 1) {
            return;
        }
        try {
            PipelineTaskEntity kgTask = new PipelineTaskEntity();
            kgTask.setTenantId(doc.getTenantId());
            kgTask.setKbId(kb.getId());
            kgTask.setDocumentId(doc.getId());
            kgTask.setType("KG_EXTRACT");
            kgTask.setStatus("PENDING");
            kgTask.setRetryCount(0);
            taskMapper.insert(kgTask);
            documentMapper.updateKgStatusById(doc.getId(), "PENDING", null);
            RetryPublisher.IngestMessage kgMsg = new RetryPublisher.IngestMessage(
                    kgTask.getId(), "KG_EXTRACT", doc.getTenantId(), kb.getId(),
                    doc.getId(), doc.getObjectKey(), false);
            retryPublisher.publishRetry(kgMsg, 0);
            log.info("已异步投递图谱抽取任务 task={} doc={} kb={}", kgTask.getId(), doc.getId(), kb.getId());
        } catch (Exception e) {
            log.warn("自动投递图谱抽取任务失败（不影响文档 READY）doc={}: {}", doc.getId(), e.getMessage());
            documentMapper.updateKgStatusById(doc.getId(), "FAILED", "自动投递失败: " + e.getMessage());
        }
    }

    private void kgExtractFlow(RetryPublisher.IngestMessage msg, KnowledgeBaseEntity kb) {
        DocumentEntity doc = documentMapper.selectById(msg.documentId());
        if (doc == null) {
            log.info("文档已删除，跳过图谱抽取 doc={}", msg.documentId());
            return;
        }
        ModelEntity chat = findEnabled(msg.tenantId(), CHAT);
        if (chat == null || chat.getBaseUrl() == null || chat.getModel() == null) {
            documentMapper.updateKgStatusById(doc.getId(), "SKIPPED", "租户未启用对话(CHAT)模型，跳过图谱抽取");
            log.warn("租户未启用 CHAT 模型，跳过文档图谱抽取 doc={} tenant={}", doc.getId(), msg.tenantId());
            return;
        }
        documentMapper.updateKgStatusById(doc.getId(), "EXTRACTING", null);
        KgExtractService.ExtractSummary summary = kgExtractService.extractDocument(doc, kb, chat);
        String warn = summary.failedBatches() > 0
                ? "部分批次抽取失败(" + summary.failedBatches() + "/" + summary.batchCount() + ")"
                : null;
        documentMapper.updateKgStatusById(doc.getId(), "READY", warn);
        if (!"BUILDING".equalsIgnoreCase(kb.getKgStatus())) {
            kbMapper.updateKgStatus(kb.getId(), "READY");
        }
        log.info("文档图谱落库完成 doc={} batches={} failed={} entities={} relations={}",
                doc.getId(), summary.batchCount(), summary.failedBatches(),
                summary.entityCount(), summary.relationCount());
    }

    private void rebuildKgFlow(KnowledgeBaseEntity kb) {
        ModelEntity chat = findEnabled(kb.getTenantId(), CHAT);
        if (chat == null || chat.getBaseUrl() == null || chat.getModel() == null) {
            kbMapper.updateKgStatus(kb.getId(), "FAILED");
            throw new NonRetryableException("租户未启用对话(CHAT)模型，无法构建知识图谱");
        }
        if (!graphStore.isAvailable()) {
            throw new IllegalStateException("知识图谱服务（Neo4j）暂不可用");
        }
        kbMapper.updateKgStatus(kb.getId(), "BUILDING");
        List<Long> docIds = documentMapper.selectIdsByKbId(kb.getId());
        int ok = 0;
        int failed = 0;
        for (Long docId : docIds) {
            DocumentEntity doc = documentMapper.selectById(docId);
            if (doc == null || !"READY".equalsIgnoreCase(doc.getStatus())) {
                continue;
            }
            try {
                documentMapper.updateKgStatusById(docId, "EXTRACTING", null);
                KgExtractService.ExtractSummary s = kgExtractService.extractDocument(doc, kb, chat);
                String warn = s.failedBatches() > 0
                        ? "部分批次抽取失败(" + s.failedBatches() + "/" + s.batchCount() + ")"
                        : null;
                documentMapper.updateKgStatusById(docId, "READY", warn);
                ok++;
            } catch (Exception e) {
                failed++;
                documentMapper.updateKgStatusById(docId, "FAILED",
                        e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
                log.warn("重建图谱单文档失败（继续下一篇）kb={} doc={}: {}", kb.getId(), docId, e.getMessage());
            }
        }
        kbMapper.updateKgStatus(kb.getId(), failed > 0 && ok == 0 ? "FAILED" : "READY");
        log.info("知识库图谱重建结束 kb={} ok={} failed={}", kb.getId(), ok, failed);
    }

    /** 该文档是否已有有效切片（断点续跑判定依据）。 */
    private boolean hasChunks(DocumentEntity doc) {
        return chunkMapper.countActiveByDocumentId(doc.getId()) > 0;
    }

    /**
     * 停止检查：用户点击停止后 stop_requested=1，在阶段边界/向量化批次间生效。
     * 检测到后文档置为 STOPPED（保留当前进度），抛出 StoppedException 中断流水线（不重试）。
     */
    private void checkStop(DocumentEntity doc) {
        DocumentEntity cur = documentMapper.selectStopRequestedById(doc.getId());
        if (cur != null && cur.getStopRequested() != null && cur.getStopRequested() == 1) {
            documentMapper.updateStatusById(doc.getId(), "STOPPED");
            doc.setStatus("STOPPED");
            log.info("检测到停止请求，流水线中止 doc={} progress={}", doc.getId(), doc.getProgress());
            throw new StoppedException(doc.getId());
        }
    }

    private void reindexFlow(DocumentEntity doc, KnowledgeBaseEntity kb, ModelEntity embedding) {
        checkStop(doc);
        indexAll(doc, kb, embedding, 10, 70, 80);
        setStage(doc, "READY", 100);
        log.info("文档重建索引完成 doc={}", doc.getId());
    }

    /**
     * 知识库级重建（RAG-003 别名级双版本）：
     * 写入新版本物理索引 → 逐文档校验 → 原子切换读别名 → 更新版本号 → 清理旧版本。
     *
     * <p>失败时保持 BUILDING，读别名仍指向旧版本，重试从头重建目标版本（开始即清空，幂等）。
     */
    private void rebuildKbFlow(KnowledgeBaseEntity kb, ModelEntity embedding) {
        if (embedding.getModel() == null) {
            throw new NonRetryableException("启用的向量(EMBEDDING)模型缺少模型名称");
        }
        int current = kb.getIndexVersion() == null ? 0 : kb.getIndexVersion();
        int target = kb.getIndexTargetVersion() != null ? kb.getIndexTargetVersion() : current + 1;
        String esBase = kb.getEsIndex();
        String milvusBase = kb.getMilvusCollection();
        String esActive = IndexNames.physical(esBase, current);
        String milvusActive = IndexNames.physical(milvusBase, current);
        String esTarget = IndexNames.physical(esBase, target);
        String milvusTarget = IndexNames.physical(milvusBase, target);

        kb.setIndexState("BUILDING");
        kb.setIndexTargetVersion(target);
        kbMapper.updateById(kb);
        log.info("知识库索引重建开始 kb={} current={} target={} es={} milvus={}",
                kb.getId(), current, target, esTarget, milvusTarget);

        // 上次重试可能中断在别名切换阶段：先把两侧别名归位到当前可读版本，再清空目标版本
        try {
            if (!esIndexer.aliasPointsTo(esBase, esActive) && esIndexer.hasIndex(esActive)) {
                esIndexer.switchAlias(esBase, esActive);
            }
            if (!milvusIndexer.aliasPointsTo(milvusBase, milvusActive)
                    && milvusIndexer.hasCollection(milvusActive)) {
                milvusIndexer.switchAlias(milvusBase, milvusActive);
            }
        } catch (Exception e) {
            log.warn("重建前置别名归位失败（继续重建）kb={}: {}", kb.getId(), e.getMessage());
        }
        if (!esTarget.equals(esActive)) {
            esIndexer.deleteIndex(esTarget);
        }
        if (!milvusTarget.equals(milvusActive)) {
            try {
                if (milvusIndexer.hasCollection(milvusTarget)) {
                    milvusIndexer.dropCollection(milvusTarget);
                }
            } catch (Exception e) {
                throw new IllegalStateException("清理残留目标集合失败: " + milvusTarget
                        + "（" + e.getMessage() + "）", e);
            }
        }

        long startedAt = System.currentTimeMillis();
        List<Long> docIds = documentMapper.selectIdsByKbId(kb.getId());
        int docs = 0;
        int totalChunks = 0;
        int dim = 0;
        for (Long docId : docIds) {
            DocumentEntity doc = documentMapper.selectById(docId);
            if (doc == null) {
                continue;
            }
            List<ChunkEntity> chunks = chunkMapper.selectChildrenByDocumentId(docId);
            if (chunks.isEmpty()) {
                continue;
            }
            List<String> contents = chunks.stream().map(c -> embeddingText(doc, c)).toList();
            List<float[]> vectors = embeddingClient.embed(embedding.getBaseUrl(), embedding.getApiKey(),
                    embedding.getModel(), contents, done -> { });
            if (vectors.size() != chunks.size()) {
                throw new IllegalStateException("向量数量与切片不一致 doc=" + docId
                        + " expected=" + chunks.size() + " actual=" + vectors.size());
            }
            dim = embedding.getEmbeddingDim() == null ? vectors.get(0).length : embedding.getEmbeddingDim();
            milvusIndexer.ensureCollection(milvusTarget, dim);
            milvusIndexer.upsert(milvusTarget,
                    chunks.stream().map(c -> new long[]{c.getId(), doc.getId()}).toList(), vectors);
            esIndexer.ensureIndex(esTarget);
            esIndexer.indexDocs(esTarget, chunks.stream()
                    .map(c -> new EsIndexer.EsDoc(c.getId(), doc.getId(), kb.getId(),
                            doc.getFileName(), c.getPage() == null ? 0 : c.getPage(),
                            embeddingText(doc, c)))
                    .toList());
            List<String> mismatches = verifyCounts(List.of(esTarget), List.of(milvusTarget),
                    doc.getId(), chunks.size());
            if (!mismatches.isEmpty()) {
                throw new IllegalStateException("重建索引写入不一致 doc=" + doc.getId() + " 偏差=" + mismatches);
            }
            docs++;
            totalChunks += chunks.size();
        }
        // 空知识库也要创建目标索引，保证别名切换后读侧不落空
        if (dim == 0) {
            dim = embedding.getEmbeddingDim() == null ? 1024 : embedding.getEmbeddingDim();
            milvusIndexer.ensureCollection(milvusTarget, dim);
            esIndexer.ensureIndex(esTarget);
        }

        // 原子切换：两侧别名都指向目标版本后才更新版本号，读侧无感
        esIndexer.switchAlias(esBase, esTarget);
        milvusIndexer.switchAlias(milvusBase, milvusTarget);
        kbMapper.finishIndexRebuild(kb.getId(), target);
        log.info("知识库索引重建完成 kb={} version={} docs={} chunks={} costMs={}",
                kb.getId(), target, docs, totalChunks, System.currentTimeMillis() - startedAt);

        // 旧版本清理尽力而为：失败不影响读取（别名已切换）
        if (!esActive.equals(esTarget)) {
            esIndexer.deleteIndex(esActive);
        }
        if (!milvusActive.equals(milvusTarget)) {
            try {
                if (milvusIndexer.hasCollection(milvusActive)) {
                    milvusIndexer.dropCollection(milvusActive);
                }
            } catch (Exception e) {
                log.warn("旧版本 Milvus 集合清理失败 collection={}: {}", milvusActive, e.getMessage());
            }
        }
    }

    /**
     * 全量重嵌 + 双写索引（先写新后删旧）。
     * 写入新版本期间旧索引保持可读；双路写入成功后才按 chunk_id 清理陈旧条目，
     * 任一步失败由 MQ 重试幂等收敛，避免"先删后写"中途失败导致知识不可用。
     *
     * @param embStart 向量化阶段起始进度
     * @param embEnd   向量化阶段结束进度
     * @param idxStart 索引阶段起始进度
     */
    private void indexAll(DocumentEntity doc, KnowledgeBaseEntity kb, ModelEntity embedding,
                          int embStart, int embEnd, int idxStart) {
        if (embedding.getModel() == null) {
            throw new NonRetryableException("启用的向量(EMBEDDING)模型缺少模型名称");
        }
        List<ChunkEntity> chunks = chunkMapper.selectChildrenByDocumentId(doc.getId());
        if (chunks.isEmpty()) {
            // 切片被清空（如一键清空）：清理该文档在 ES/Milvus 的旧索引
            log.warn("文档无有效切片，清理旧索引 doc={}", doc.getId());
            for (String esName : writeNames(kb.getEsIndex(), kb)) {
                esIndexer.ensureIndex(esName);
                esIndexer.deleteByDocument(esName, doc.getId());
            }
            for (String milvusName : writeNames(kb.getMilvusCollection(), kb)) {
                try {
                    milvusIndexer.deleteByDocument(milvusName, doc.getId());
                } catch (Exception e) {
                    log.warn("Milvus 旧向量清理失败（集合可能不存在）doc={} collection={} err={}",
                            doc.getId(), milvusName, e.getMessage());
                }
            }
            return;
        }
        setStage(doc, "EMBEDDING", embStart);
        long embedStart = System.currentTimeMillis();
        List<String> contents = chunks.stream().map(c -> embeddingText(doc, c)).toList();
        int totalBatches = (contents.size() + 9) / 10;
        List<float[]> vectors;
        try {
            vectors = embeddingClient.embed(
                    embedding.getBaseUrl(), embedding.getApiKey(), embedding.getModel(), contents,
                    done -> {
                        setStage(doc, "EMBEDDING",
                                embStart + (int) Math.round((double) (embEnd - embStart) * done / totalBatches));
                        // 批次间检查停止标志：向量化整阶段续跑时本就重做，批次粒度停止不损失已完成工作
                        checkStop(doc);
                    });
        } catch (java.util.concurrent.CompletionException ce) {
            // 并发批次回调抛出的 StoppedException 会被 CompletableFuture 包装，拆包还原
            if (ce.getCause() instanceof StoppedException se) {
                throw se;
            }
            throw ce;
        }
        setStage(doc, "EMBEDDING", embEnd);
        log.info("阶段完成 doc={} stage=EMBEDDING costMs={} chunks={} batches={}",
                doc.getId(), System.currentTimeMillis() - embedStart, chunks.size(), totalBatches);
        checkStop(doc);

        // 写入索引前复查文档是否已被删除，避免并发删除产生永久幽灵索引
        if (documentMapper.selectById(doc.getId()) == null) {
            throw new StoppedException(doc.getId());
        }
        // 刷新知识库最新索引版本/重建状态，避免 REBUILD_KB 期间旧快照导致丢数
        KnowledgeBaseEntity latestKb = kbMapper.selectById(kb.getId());
        if (latestKb == null) {
            throw new StoppedException(doc.getId());
        }
        setStage(doc, "INDEXING", idxStart);
        long indexStart = System.currentTimeMillis();
        int dim = embedding.getEmbeddingDim() == null ? vectors.get(0).length : embedding.getEmbeddingDim();
        List<Long> keepIds = chunks.stream().map(ChunkEntity::getId).toList();
        List<String> milvusNames = writeNames(latestKb.getMilvusCollection(), latestKb);
        List<String> esNames = writeNames(latestKb.getEsIndex(), latestKb);
        List<long[]> ids = chunks.stream().map(c -> new long[]{c.getId(), doc.getId()}).toList();
        // 先写新版本（upsert 按 chunk_id 覆盖），旧向量在新版本写完前一直可读；
        // 知识库重建期间同时写目标版本，避免重建期间新增/更新的文档在切换后丢失
        for (String milvusName : milvusNames) {
            milvusIndexer.ensureCollection(milvusName, dim);
            milvusIndexer.upsert(milvusName, ids, vectors);
        }
        setStage(doc, "INDEXING", idxStart + (100 - idxStart) / 2);

        for (String esName : esNames) {
            esIndexer.ensureIndex(esName);
            esIndexer.indexDocs(esName, chunks.stream()
                    .map(c -> new EsIndexer.EsDoc(c.getId(), doc.getId(), kb.getId(),
                            doc.getFileName(), c.getPage() == null ? 0 : c.getPage(),
                            embeddingText(doc, c)))
                    .toList());
        }
        setStage(doc, "INDEXING", 95);

        // 双路新索引均已写成功，再清理旧版本残留；失败由 MQ 重试幂等收敛
        for (String milvusName : milvusNames) {
            milvusIndexer.deleteStale(milvusName, doc.getId(), keepIds);
        }
        for (String esName : esNames) {
            esIndexer.deleteStale(esName, doc.getId(), keepIds);
        }

        // 双写一致性校验：两侧数量必须等于预期 child 数，否则不允许进入 READY
        List<String> mismatches = verifyCounts(esNames, milvusNames, doc.getId(), chunks.size());
        // Milvus 删除异步生效，对账时陈旧行可能仍可见；有限次重清并重查，收敛不了才判失败
        for (int recheck = 0; recheck < 5 && !mismatches.isEmpty(); recheck++) {
            try {
                Thread.sleep(2000);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                break;
            }
            for (String milvusName : milvusNames) {
                milvusIndexer.deleteStale(milvusName, doc.getId(), keepIds);
            }
            mismatches = verifyCounts(esNames, milvusNames, doc.getId(), chunks.size());
        }
        if (!mismatches.isEmpty()) {
            throw new IllegalStateException("双索引写入数量不一致 doc=" + doc.getId()
                    + " expected=" + chunks.size() + " 偏差=" + mismatches);
        }
        // 写完后二次确认：若写入窗口内文档被删除，立即回滚清理刚写入的索引数据
        if (documentMapper.selectById(doc.getId()) == null) {
            for (String milvusName : milvusNames) {
                try { milvusIndexer.deleteByDocument(milvusName, doc.getId()); } catch (Exception ignored) {}
            }
            for (String esName : esNames) {
                try { esIndexer.deleteByDocument(esName, doc.getId()); } catch (Exception ignored) {}
            }
            throw new StoppedException(doc.getId());
        }
        log.info("阶段完成 doc={} stage=INDEXING costMs={} chunks={} es={} milvus={}",
                doc.getId(), System.currentTimeMillis() - indexStart, chunks.size(), esNames, milvusNames);
    }

    /**
     * 写入目标：当前可读物理版本；知识库重建期间额外写入目标版本。
     * 双写保证重建期间新增/更新的文档在别名切换后仍可见，重建失败时旧版本数据也完整。
     */
    private List<String> writeNames(String base, KnowledgeBaseEntity kb) {
        List<String> names = new ArrayList<>();
        int current = kb.getIndexVersion() == null ? 0 : kb.getIndexVersion();
        names.add(IndexNames.physical(base, current));
        if ("BUILDING".equals(kb.getIndexState()) && kb.getIndexTargetVersion() != null) {
            String target = IndexNames.physical(base, kb.getIndexTargetVersion());
            if (!names.contains(target)) {
                names.add(target);
            }
        }
        return names;
    }

    /** 返回与预期数量不一致的索引明细，空列表表示双路一致。 */
    private List<String> verifyCounts(List<String> esNames, List<String> milvusNames,
                                      long documentId, int expected) {
        List<String> mismatches = new ArrayList<>();
        for (String name : esNames) {
            long count = esIndexer.countByDocument(name, documentId);
            if (count != expected) {
                mismatches.add("es:" + name + "=" + count);
            }
        }
        for (String name : milvusNames) {
            long count = milvusIndexer.countByDocument(name, documentId, expected);
            if (count != expected) {
                mismatches.add("milvus:" + name + "=" + count);
            }
        }
        return mismatches;
    }

    /** 页索引：同一页码优先保留带块区间（spans）的解析页，供切片元数据定位使用。 */
    private Map<Integer, ParseService.RawPage> pageIndex(List<ParseService.RawPage> pages) {
        Map<Integer, ParseService.RawPage> index = new HashMap<>();
        for (ParseService.RawPage page : pages) {
            index.merge(page.page(), page, (a, b) -> a.spans().isEmpty() ? b : a);
        }
        return index;
    }

    /**
     * 持久化策略输出：删除旧 AUTO 行（含旧 parent），保留 MANUAL；
     * parentChild 计划先插 PARENT 再插关联 CHILDREN；独立计划直接插 CHILD。
     */
    private void persistPlans(DocumentEntity doc, List<ChunkPlan> plans,
                              Map<Integer, ParseService.RawPage> pageIndex,
                              List<ImageAssetService.ImageAsset> images) {
        // 原子事务：避免中途失败留下半成品切片，被 startProcessing 误判为可断点续跑
        transactionTemplate.executeWithoutResult(status -> doPersistPlans(doc, plans, pageIndex, images));
    }

    private void doPersistPlans(DocumentEntity doc, List<ChunkPlan> plans,
                                Map<Integer, ParseService.RawPage> pageIndex,
                                List<ImageAssetService.ImageAsset> images) {
        chunkMapper.logicDeleteAutoByDocumentId(doc.getId());
        ChunkEntity maxSeqChunk = chunkMapper.selectMaxSeqByDocumentId(doc.getId());
        Integer maxSeq = maxSeqChunk == null ? null : maxSeqChunk.getSeq();
        int seq = maxSeq == null ? 1 : maxSeq + 1;

        for (ChunkPlan plan : plans) {
            Long parentId = null;
            if (plan.parentChild()) {
                ChunkEntity parent = newChunk(doc, seq++, 0);
                parent.setChunkType("PARENT");
                parent.setContentType("TEXT");
                parent.setContent(plan.parentContent());
                parent.setSectionTitle(plan.sectionTitle());
                parent.setSectionPath(plan.sectionPath());
                parent.setContentHash(plan.contentHash());
                chunkMapper.insert(parent);
                parentId = parent.getId();
            }
            for (PlannedChild child : plan.children()) {
                if (child.content() == null || child.content().isBlank()) {
                    continue;
                }
                ChunkEntity c = newChunk(doc, seq++, child.page());
                c.setChunkType("CHILD");
                c.setParentChunkId(parentId);
                c.setContent(child.content());
                c.setContentType(contentType(doc.getFileName(), child.content()));
                c.setSectionTitle(plan.sectionTitle());
                c.setSectionPath(plan.sectionPath());
                // PDF 版面元数据：按 child 内容回查所在块，写入 bbox / sourceId / blockType（非 PDF 为空）
                ChunkMetadataResolver.Metadata meta =
                        ChunkMetadataResolver.resolve(pageIndex.get(child.page()), child.content());
                c.setBbox(meta.bbox());
                c.setSourceId(meta.sourceId());
                c.setBlockType(meta.blockType());
                chunkMapper.insert(c);
            }
        }
        // 图片切片：独立 CHILD、无 parent，content 为 OCR/视觉描述文本（参与 embedding 与 BM25）
        for (ImageAssetService.ImageAsset image : images) {
            ChunkEntity c = newChunk(doc, seq++, image.page());
            c.setChunkType("CHILD");
            c.setContentType("IMAGE");
            c.setContent(imageContent(image));
            c.setImageKey(image.objectKey());
            c.setImageOcr(image.ocr());
            c.setImageVision(image.vision());
            chunkMapper.insert(c);
        }
    }

    private String imageContent(ImageAssetService.ImageAsset image) {
        StringBuilder sb = new StringBuilder("图片（第").append(image.page() + 1).append("页）");
        if (image.ocr() != null) {
            sb.append("\nOCR：").append(image.ocr());
        }
        if (image.vision() != null) {
            sb.append("\n视觉描述：").append(image.vision());
        }
        return sb.toString();
    }

    private ChunkParams chunkParams(KnowledgeBaseEntity kb) {
        return new ChunkParams(
                kb.getParentChunkSize() == null ? 2000 : kb.getParentChunkSize(),
                kb.getChildChunkSize() == null ? 500 : kb.getChildChunkSize(),
                kb.getChildOverlap() == null ? 80 : kb.getChildOverlap(),
                parseSeparators(kb.getSeparators()));
    }

    private List<String> parseSeparators(String json) {
        try {
            if (json != null && !json.isBlank()) {
                List<String> list = objectMapper.readValue(json, new TypeReference<List<String>>() {
                });
                if (list != null && !list.isEmpty()) {
                    return list;
                }
            }
        } catch (Exception ignored) {
        }
        return DEFAULT_SEPARATORS;
    }

    private ChunkEntity newChunk(DocumentEntity doc, int seq, int page) {
        ChunkEntity c = new ChunkEntity();
        c.setKbId(doc.getKbId());
        c.setDocumentId(doc.getId());
        c.setTenantId(doc.getTenantId());
        c.setSeq(seq);
        c.setPage(page);
        c.setStatus("AUTO");
        return c;
    }

    private String contentType(String fileName, String content) {
        String lower = fileName == null ? "" : fileName.toLowerCase(java.util.Locale.ROOT);
        if (lower.endsWith(".png") || lower.endsWith(".jpg") || lower.endsWith(".jpeg")) {
            return "IMAGE";
        }
        String text = content.stripLeading();
        if (text.startsWith("|") && text.lines().skip(1).findFirst().orElse("")
                .matches("^\\|\\s*:?-{2,}.*")) {
            return "TABLE";
        }
        if (text.startsWith("```") || text.startsWith("~~~")) {
            return "CODE";
        }
        return "TEXT";
    }

    /** Embedding 内容增强（指南 §9/28）：文档标题 + 章节路径 + 正文。 */
    private String embeddingText(DocumentEntity doc, ChunkEntity c) {
        StringBuilder sb = new StringBuilder("文档：").append(doc.getFileName()).append('\n');
        if (c.getSectionPath() != null && !c.getSectionPath().isBlank()) {
            sb.append("章节：").append(c.getSectionPath()).append('\n');
        }
        sb.append("类型：").append(c.getContentType() == null ? "TEXT" : c.getContentType())
                .append("\n\n");
        return sb.append(c.getContent()).toString();
    }

    private void setStage(DocumentEntity doc, String status, int progress) {
        if ("READY".equals(status)) {
            // 成功后清掉历史失败信息与可能残留在 INDEXING 阶段的停止标记
            doc.setErrorMsg("");
            doc.setStopRequested(0);
        }
        DocumentStage from = DocumentStage.of(doc.getStatus());
        DocumentStage to = DocumentStage.of(status);
        if (!DocumentStage.canTransit(from, to)) {
            throw new IllegalStateException("非法文档状态转换 doc=" + doc.getId()
                    + " " + from + " -> " + to);
        }
        doc.setStatus(status);
        doc.setProgress(progress);
        documentMapper.updateById(doc);
        // 任务心跳：大文档单阶段可能耗时十几分钟，不同步刷新会被僵尸任务扫描误判后重复投递
        try {
            taskMapper.touchRunningByDocumentId(doc.getId());
        } catch (Exception e) {
            log.warn("刷新任务心跳失败 doc={}: {}", doc.getId(), e.getMessage());
        }
        docProgressPublisher.publish(doc.getId(), status, progress);
    }
}
