package com.qoder.cs.kb;

import com.qoder.cs.facade.dto.KbEntryDTO;
import com.qoder.cs.facade.dto.KbRevisionDTO;
import com.qoder.cs.facade.request.KbUpsertRequest;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Slf4j
@Service
@RequiredArgsConstructor
public class KbService {

    private final KbMapper kbMapper;
    private final KbRevisionMapper revisionMapper;
    private final com.qoder.cs.common.id.IdGenerator ids;
    private final com.qoder.cs.kb.vector.VectorIndex vector;
    private final Bm25Index index = new Bm25Index();

    /** 向量检索旁路线程池：与内存 BM25 并行执行，墙钟时间取两者较慢者 */
    private final java.util.concurrent.ExecutorService vectorPool = new java.util.concurrent.ThreadPoolExecutor(
            4, 8, 60L, java.util.concurrent.TimeUnit.SECONDS,
            new java.util.concurrent.ArrayBlockingQueue<>(32), r -> {
                Thread t = new Thread(r, "cs-kb-vector");
                t.setDaemon(true);
                return t;
            }, new java.util.concurrent.ThreadPoolExecutor.CallerRunsPolicy());

    @jakarta.annotation.PreDestroy
    public void shutdownVectorPool() {
        vectorPool.shutdownNow();
    }

    @org.springframework.beans.factory.annotation.Value("${cs.vector.rrf-k:60}")
    private int rrfK;

    /** 精排开关与低置信阈值：关闭时保持 RRF/BM25 原顺序（一键回滚） */
    @org.springframework.beans.factory.annotation.Value("${cs.kb.rerank-enabled:true}")
    private boolean rerankEnabled;

    @org.springframework.beans.factory.annotation.Value("${cs.kb.low-confidence-threshold:0.32}")
    private double lowConfidenceThreshold;

    @org.springframework.beans.factory.annotation.Value("${cs.kb.direct-threshold:1.0}")
    private double directThreshold;

    @org.springframework.beans.factory.annotation.Value("${cs.kb.vector-direct-threshold:0.65}")
    private double vectorDirectThreshold;

    @org.springframework.beans.factory.annotation.Value("${cs.kb.expand-queries:true}")
    private boolean expandQueries;

    /** TopK 结果短 TTL 缓存：高频重复问题免重复检索；KB 任何变更（rebuildIndex）即失效 */
    @org.springframework.beans.factory.annotation.Value("${cs.kb.cache-ttl-ms:30000}")
    private long cacheTtlMs;
    private final Map<String, CachedHits> searchCache = new java.util.concurrent.ConcurrentHashMap<>();
    private static final int CACHE_MAX = 512;

    private record CachedHits(List<Hit> hits, long at) {
    }

    /** score 为 BM25 分，vectorScore 为向量 cosine 分，rerankScore 为本地精排 [0,1]；直答判定用 BM25/向量各自阈值。 */
    public record Hit(KbEntryDTO entry, double score, double vectorScore, double rerankScore) {
        public Hit(KbEntryDTO entry, double score) {
            this(entry, score, 0.0, 0.0);
        }

        public Hit(KbEntryDTO entry, double score, double vectorScore) {
            this(entry, score, vectorScore, 0.0);
        }
    }

    @PostConstruct
    public void init() {
        rebuildIndex();
    }

    public synchronized void rebuildIndex() {
        Map<String, String> docs = new LinkedHashMap<>();
        for (KbEntryDTO e : kbMapper.selectEnabled()) {
            docs.put(e.getId(), Bm25Index.docText(e.getQuestion(), e.getKeywords(), e.getAnswer()));
        }
        index.rebuild(docs);
        searchCache.clear();
        log.info("KB 索引重建完成 entries={}", docs.size());
    }

    public List<Hit> search(String query, int limit) {
        String key = normalizeKey(query) + "|" + limit;
        long now = System.currentTimeMillis();
        CachedHits cached = searchCache.get(key);
        if (cached != null && now - cached.at() < cacheTtlMs) {
            return cached.hits();
        }
        int fetch = Math.max(limit * 3, 10);
        // 向量检索（HTTP 服务）与内存 BM25 并行：先提交向量任务，再本地跑 BM25
        java.util.concurrent.Future<List<com.qoder.cs.kb.vector.VectorIndex.VectorHit>> vecFuture =
                vectorPool.submit(() -> vector.search(query, fetch));
        List<Bm25Index.Scored> bm25 = index.search(query, fetch);
        List<com.qoder.cs.kb.vector.VectorIndex.VectorHit> vec;
        try {
            vec = vecFuture.get();
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            vecFuture.cancel(true);
            vec = List.of();
        } catch (Exception e) {
            vec = List.of();
        }
        Map<String, Double> bmScores = new LinkedHashMap<>();
        Map<String, Double> vecScores = new LinkedHashMap<>();
        List<String> ids;
        if (vec.isEmpty()) {
            ids = new ArrayList<>(Math.min(limit, bm25.size()));
            for (int i = 0; i < Math.min(limit, bm25.size()); i++) {
                Bm25Index.Scored s = bm25.get(i);
                ids.add(s.id());
                bmScores.put(s.id(), s.score());
            }
        } else {
            List<String> bmIds = new ArrayList<>(bm25.size());
            for (Bm25Index.Scored s : bm25) {
                bmIds.add(s.id());
                bmScores.put(s.id(), s.score());
            }
            List<String> vecIds = new ArrayList<>(vec.size());
            for (var v : vec) {
                vecIds.add(v.kbId());
                vecScores.put(v.kbId(), v.score());
            }
            ids = com.qoder.cs.kb.vector.VectorIndex.rrfFuse(bmIds, vecIds, rrfK, limit);
        }
        List<Hit> hits = buildHits(ids, query, bmScores, vecScores);
        if (cacheTtlMs > 0) {
            if (searchCache.size() >= CACHE_MAX) {
                evictCache(now);
            }
            searchCache.put(key, new CachedHits(hits, now));
        }
        return hits;
    }

    /** 按 id 取条目并做本地精排；精排开启时按 rerankScore 降序（稳定排序），关闭时保持原顺序。 */
    private List<Hit> buildHits(List<String> ids, String rerankQuery, Map<String, Double> bmScores,
                                Map<String, Double> vecScores, Map<String, Double> extraRank) {
        List<Hit> hits = new ArrayList<>(ids.size());
        if (!ids.isEmpty()) {
            Map<String, KbEntryDTO> byId = new LinkedHashMap<>();
            for (KbEntryDTO e : kbMapper.selectByIds(ids)) {
                byId.put(e.getId(), e);
            }
            for (String id : ids) {
                KbEntryDTO e = byId.get(id);
                if (e != null && Boolean.TRUE.equals(e.getEnabled())) {
                    hits.add(new Hit(e, bmScores.getOrDefault(id, 0.0), vecScores.getOrDefault(id, 0.0)));
                }
            }
        }
        double maxBm = 0.0;
        for (Hit h : hits) {
            maxBm = Math.max(maxBm, h.score());
        }
        List<Hit> scored = new ArrayList<>(hits.size());
        for (Hit h : hits) {
            double rr = LocalReranker.score(rerankQuery, h.entry(), h.score(), maxBm, h.vectorScore());
            scored.add(new Hit(h.entry(), h.score(), h.vectorScore(), rr));
        }
        if (rerankEnabled) {
            scored.sort(java.util.Comparator.comparingDouble(Hit::rerankScore).reversed());
        }
        return scored;
    }

    private List<Hit> buildHits(List<String> ids, String rerankQuery, Map<String, Double> bmScores,
                                Map<String, Double> vecScores) {
        return buildHits(ids, rerankQuery, bmScores, vecScores, Map.of());
    }

    /**
     * 多查询融合检索：追问改写/英文扩展/去实体查询各自召回，RRF 融合后本地精排。
     * 单查询直接复用 search（保留原缓存与顺序语义）。
     */
    public List<Hit> searchExpanded(String current, String prevUser, int limit) {
        if (!expandQueries) {
            return search(current, limit);
        }
        List<String> queries = QueryRewriter.buildQueries(current, prevUser, 4);
        if (queries.size() <= 1) {
            return search(queries.isEmpty() ? current : queries.get(0), limit);
        }
        String key = "expanded|" + normalizeKey(current) + "|" + normalizeKey(prevUser) + "|" + limit;
        long now = System.currentTimeMillis();
        CachedHits cached = searchCache.get(key);
        if (cached != null && now - cached.at() < cacheTtlMs) {
            return cached.hits();
        }
        int fetch = Math.max(limit * 2, 6);
        Map<String, Double> fused = new LinkedHashMap<>();
        Map<String, Double> bm = new LinkedHashMap<>();
        Map<String, Double> vec = new LinkedHashMap<>();
        for (String q : queries) {
            List<Hit> sub = search(q, fetch);
            for (int i = 0; i < sub.size(); i++) {
                Hit h = sub.get(i);
                String id = h.entry().getId();
                fused.merge(id, 1.0 / (rrfK + i + 1), Double::sum);
                bm.merge(id, h.score(), Math::max);
                vec.merge(id, h.vectorScore(), Math::max);
            }
        }
        List<String> ids = new ArrayList<>(fused.entrySet().stream()
                .sorted((a, b) -> Double.compare(b.getValue(), a.getValue()))
                .limit(fetch)
                .map(Map.Entry::getKey)
                .toList());
        List<Hit> hits = buildHits(ids, current + " " + String.join(" ", queries), bm, vec);
        List<Hit> limited = hits.size() > limit ? new ArrayList<>(hits.subList(0, limit)) : hits;
        if (cacheTtlMs > 0) {
            if (searchCache.size() >= CACHE_MAX) {
                evictCache(now);
            }
            searchCache.put(key, new CachedHits(limited, now));
        }
        return limited;
    }

    /** 低置信判定：空结果、或精排分与 BM25/向量直答阈值均未过线 → 提示模型/用户澄清而非硬答。 */
    public boolean isLowConfidence(List<Hit> hits) {
        if (hits == null || hits.isEmpty()) {
            return true;
        }
        Hit top = hits.get(0);
        if (top.score() >= directThreshold || top.vectorScore() >= vectorDirectThreshold) {
            return false;
        }
        return !rerankEnabled || top.rerankScore() < lowConfidenceThreshold;
    }

    public double getLowConfidenceThreshold() {
        return lowConfidenceThreshold;
    }

    public boolean isRerankEnabled() {
        return rerankEnabled;
    }

    /** 缓存键规范化：小写 + 去首尾空白 + 折叠空白，规避大小写/空白导致的假未命中。 */
    private static String normalizeKey(String query) {
        if (query == null) {
            return "";
        }
        return query.trim().toLowerCase(java.util.Locale.ROOT).replaceAll("\\s+", " ");
    }

    /** 满额淘汰：先清过期，仍满则逐个淘汰最久未使用的条目（不再整表清空）。 */
    private void evictCache(long now) {
        searchCache.entrySet().removeIf(e -> now - e.getValue().at() >= cacheTtlMs);
        while (searchCache.size() >= CACHE_MAX) {
            String oldestKey = null;
            long oldestAt = Long.MAX_VALUE;
            for (Map.Entry<String, CachedHits> e : searchCache.entrySet()) {
                if (e.getValue().at() < oldestAt) {
                    oldestAt = e.getValue().at();
                    oldestKey = e.getKey();
                }
            }
            if (oldestKey == null) {
                break;
            }
            searchCache.remove(oldestKey);
        }
    }

    /** 管理端全量重建向量索引（失败抛出，BM25 不受影响）。 */
    public int reindexVectors() {
        try {
            int n = vector.reindex(kbMapper.selectEnabled());
            searchCache.clear();
            return n;
        } catch (Exception e) {
            throw com.qoder.cs.common.exception.BizException.conflict("向量服务不可用: " + e);
        }
    }

    public Map<String, Object> vectorStatus() {
        var s = vector.status();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("enabled", s.enabled());
        out.put("embeddingUp", s.embeddingUp());
        out.put("qdrantUp", s.qdrantUp());
        out.put("indexed", s.indexed());
        out.put("kbTotal", kbMapper.selectEnabled().size());
        out.put("model", s.model());
        out.put("dim", s.dim());
        return out;
    }

    public void recordHit(String id) {
        kbMapper.incrementHit(id);
    }

    public List<KbEntryDTO> list() {
        return kbMapper.selectAll();
    }

    public List<KbEntryDTO> hot(int limit) {
        return kbMapper.topHit(limit);
    }

    public KbEntryDTO get(String id) {
        return kbMapper.selectById(id);
    }

    public synchronized KbEntryDTO create(KbUpsertRequest req) {
        validate(req);
        if (kbMapper.selectByQuestion(req.getQuestion()) != null) {
            throw com.qoder.cs.common.exception.BizException.conflict("FAQ 问题已存在: " + req.getQuestion());
        }
        KbEntryDTO e = toEntry(req);
        e.setId("K" + ids.next("seq_kb"));
        e.setUpdatedAt(System.currentTimeMillis());
        kbMapper.insert(e);
        rebuildIndex();
        vector.syncEntry(e);
        return e;
    }

    /** 播种用：按 question 去重只增不删。 */
    public synchronized boolean seedIfAbsent(String question, String answer, String category, String keywords) {
        if (kbMapper.selectByQuestion(question) != null) {
            return false;
        }
        KbEntryDTO e = new KbEntryDTO();
        e.setId("K" + ids.next("seq_kb"));
        e.setQuestion(question);
        e.setAnswer(answer);
        e.setCategory(category);
        e.setKeywords(keywords);
        e.setEnabled(true);
        e.setUpdatedAt(System.currentTimeMillis());
        kbMapper.insert(e);
        rebuildIndex();
        vector.syncEntry(e);
        return true;
    }

    public synchronized KbEntryDTO update(String id, KbUpsertRequest req) {
        validate(req);
        KbEntryDTO e = kbMapper.selectById(id);
        if (e == null) {
            throw com.qoder.cs.common.exception.BizException.notFound("FAQ 不存在: " + id);
        }
        snapshot(e, "admin"); // 改写前旧版快照，支持回滚
        KbEntryDTO upd = toEntry(req);
        upd.setId(id);
        upd.setUpdatedAt(System.currentTimeMillis());
        kbMapper.update(upd);
        rebuildIndex();
        KbEntryDTO saved = kbMapper.selectById(id);
        vector.syncEntry(saved);
        return saved;
    }

    // ---- KB 版本化与回滚 ----

    private void snapshot(KbEntryDTO e, String savedBy) {
        KbRevisionDTO rev = new KbRevisionDTO();
        rev.setKbId(e.getId());
        rev.setQuestion(e.getQuestion());
        rev.setAnswer(e.getAnswer());
        rev.setCategory(e.getCategory());
        rev.setKeywords(e.getKeywords());
        rev.setSavedBy(savedBy);
        rev.setSavedAt(System.currentTimeMillis());
        revisionMapper.insert(rev);
    }

    public List<KbRevisionDTO> listVersions(String kbId) {
        if (kbMapper.selectById(kbId) == null) {
            throw com.qoder.cs.common.exception.BizException.notFound("FAQ 不存在: " + kbId);
        }
        return revisionMapper.selectByKb(kbId);
    }

    /** 回滚到指定历史版本：当前内容先存为新版本（回滚本身也可再回滚）。 */
    public synchronized KbEntryDTO rollback(String kbId, long revisionId) {
        KbEntryDTO cur = kbMapper.selectById(kbId);
        if (cur == null) {
            throw com.qoder.cs.common.exception.BizException.notFound("FAQ 不存在: " + kbId);
        }
        KbRevisionDTO rev = revisionMapper.selectById(revisionId);
        if (rev == null || !kbId.equals(rev.getKbId())) {
            throw com.qoder.cs.common.exception.BizException.notFound("版本不存在或不属于该 FAQ: " + revisionId);
        }
        snapshot(cur, "rollback");
        cur.setQuestion(rev.getQuestion());
        cur.setAnswer(rev.getAnswer());
        cur.setCategory(rev.getCategory());
        cur.setKeywords(rev.getKeywords());
        cur.setUpdatedAt(System.currentTimeMillis());
        kbMapper.update(cur);
        rebuildIndex();
        vector.syncEntry(kbMapper.selectById(kbId));
        log.info("KB 回滚 id={} revisionId={}", kbId, revisionId);
        return kbMapper.selectById(kbId);
    }

    // ---- 引用与解决率 ----

    /** BOT 回答引用了哪些条目就计哪些（去重） */
    public void recordCited(List<Hit> hits) {
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (Hit h : hits) {
            if (seen.add(h.entry().getId())) {
                kbMapper.incrementCited(h.entry().getId());
            }
        }
    }

    /**
     * 引用解决率（近似口径）：引用满 7 天观察期、会话后续 7 天无工单且会话无差评 = 已解决。
     * 每次读取时重算并回写 cited_resolved_count，管理端展示即最新。
     */
    public List<Map<String, Object>> citationStats() {
        long cutoff = System.currentTimeMillis() - 7L * 86_400_000L;
        List<KbEntryDTO> all = kbMapper.selectAll();
        Map<String, long[]> counts = new java.util.HashMap<>();
        for (Map<String, Object> row : kbMapper.citedRefsMatured(cutoff)) {
            Object refsObj = getIgnoreCase(row, "kb_refs");
            if (refsObj == null) {
                continue;
            }
            Object resObj = getIgnoreCase(row, "resolved");
            boolean resolved = resObj instanceof Number n && n.longValue() > 0;
            java.util.Set<String> seen = new java.util.HashSet<>();
            for (String part : String.valueOf(refsObj).split(",")) {
                String id = part.trim();
                if (id.isEmpty() || !seen.add(id)) {
                    continue;
                }
                long[] c = counts.computeIfAbsent(id, k -> new long[2]);
                c[0]++;
                if (resolved) {
                    c[1]++;
                }
            }
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (KbEntryDTO e : all) {
            long[] c = counts.getOrDefault(e.getId(), new long[2]);
            long matured = c[0];
            long resolved = c[1];
            long prev = e.getCitedResolvedCount() == null ? 0 : e.getCitedResolvedCount();
            if (prev != resolved) {
                kbMapper.updateResolvedCount(e.getId(), resolved);
            }
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", e.getId());
            row.put("question", e.getQuestion());
            row.put("cited", e.getCitedCount() == null ? 0 : e.getCitedCount());
            row.put("matured", matured);
            row.put("resolved", resolved);
            row.put("rate", matured == 0 ? null : Math.round(resolved * 1000.0 / matured) / 10.0);
            out.add(row);
        }
        return out;
    }

    private static Object getIgnoreCase(Map<String, Object> row, String key) {
        for (Map.Entry<String, Object> e : row.entrySet()) {
            if (e.getKey().equalsIgnoreCase(key)) {
                return e.getValue();
            }
        }
        return null;
    }

    public synchronized void delete(String id) {
        if (kbMapper.delete(id) == 0) {
            throw com.qoder.cs.common.exception.BizException.notFound("FAQ 不存在: " + id);
        }
        rebuildIndex();
        vector.removeEntry(id);
    }

    private static void validate(KbUpsertRequest req) {
        if (req.getQuestion() == null || req.getQuestion().isBlank()) {
            throw com.qoder.cs.common.exception.BizException.param("question 必填");
        }
        if (req.getAnswer() == null || req.getAnswer().isBlank()) {
            throw com.qoder.cs.common.exception.BizException.param("answer 必填");
        }
    }

    private static KbEntryDTO toEntry(KbUpsertRequest req) {
        KbEntryDTO e = new KbEntryDTO();
        e.setQuestion(req.getQuestion().trim());
        e.setAnswer(req.getAnswer().trim());
        e.setCategory(req.getCategory() == null || req.getCategory().isBlank() ? "其他" : req.getCategory().trim());
        e.setKeywords(req.getKeywords());
        e.setEnabled(req.getEnabled() == null || req.getEnabled());
        return e;
    }
}