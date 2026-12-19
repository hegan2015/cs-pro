package com.qoder.cs.core.chat;

import com.qoder.cs.common.exception.BizException;
import com.qoder.cs.facade.dto.KbEntryDTO;
import com.qoder.cs.facade.dto.MessageDTO;
import com.qoder.cs.facade.dto.SessionDTO;
import com.qoder.cs.facade.request.KbUpsertRequest;
import com.qoder.cs.kb.KbService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 坏例运营：按意图+关键词聚类 → 生成 FAQ 草稿 → 人工审核后回灌知识库；
 * 以及质量/降级/引用角度的评测汇总（管理端看板用）。
 */
@Service
@RequiredArgsConstructor
public class BadcaseOps {

    private static final Set<String> STOP = Set.of(
            "什么", "怎么", "如何", "可以", "一下", "我的", "请问", "这个", "那个", "为什么", "多少", "怎么办",
            "the", "and", "for", "how", "what", "why", "can", "you", "with", "about", "please");

    private final ChatService chat;
    private final SessionMapper sessionMapper;
    private final MessageMapper messageMapper;
    private final LlmCallMapper llmCalls;
    private final KbService kb;

    /** 坏例聚类：同意图且关键词 Jaccard ≥ 阈值归为一簇，供运营批量建 FAQ。 */
    @SuppressWarnings("unchecked")
    public Map<String, Object> clusters(int limit) {
        int size = Math.max(1, Math.min(limit, 50));
        Map<String, Object> page = chat.badcases(1, size);
        List<Map<String, Object>> items = (List<Map<String, Object>>) page.get("list");
        List<Cluster> groups = new ArrayList<>();
        for (Map<String, Object> item : items) {
            SessionDTO session = (SessionDTO) item.get("session");
            String q = (String) item.get("lastUser");
            if (q == null || q.isBlank()) {
                q = "";
            }
            String category = ChatService.classifyIntent(q);
            Set<String> tokens = tokens(q);
            Cluster best = null;
            double bestSim = 0;
            for (Cluster c : groups) {
                if (!c.category.equals(category)) {
                    continue;
                }
                double sim = jaccard(tokens, c.tokens);
                if (sim >= 0.34 && sim > bestSim) {
                    best = c;
                    bestSim = sim;
                }
            }
            if (best == null) {
                best = new Cluster(category);
                groups.add(best);
            }
            best.add(session.getId(), q, tokens, item.get("lastBot"));
        }
        groups.sort(Comparator.comparingInt((Cluster c) -> c.sessionIds.size()).reversed());
        List<Map<String, Object>> outList = new ArrayList<>();
        for (Cluster c : groups) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("theme", c.category + (c.topTokens().isEmpty() ? "" : "·" + String.join("/", c.topTokens())));
            row.put("category", c.category);
            row.put("count", c.sessionIds.size());
            row.put("sessionIds", c.sessionIds);
            row.put("sampleQuestions", c.samples.size() > 3 ? c.samples.subList(0, 3) : c.samples);
            row.put("suggestedQuestion", c.suggestedQuestion);
            row.put("suggestedAnswer", c.suggestedAnswer);
            outList.add(row);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("total", items.size());
        out.put("clusters", outList);
        return out;
    }

    /** 为单个坏例会话生成 FAQ 草稿（含相似条目与建议动作：新建 / 更新已有）。 */
    public Map<String, Object> kbDraft(String sessionId) {
        SessionDTO s = sessionMapper.selectById(sessionId);
        if (s == null) {
            throw BizException.notFound("会话不存在: " + sessionId);
        }
        List<MessageDTO> recent = messageMapper.recentDialog(sessionId, 10);
        String lastUser = null;
        String lastBot = null;
        String quality = null;
        for (MessageDTO m : recent) {
            if ("USER".equals(m.getRole()) && lastUser == null && m.getContent() != null && !m.getContent().isBlank()) {
                lastUser = m.getContent().trim();
            }
            if ("BOT".equals(m.getRole()) && lastBot == null && m.getContent() != null && !m.getContent().isBlank()) {
                lastBot = m.getContent().trim();
                quality = m.getQualityFlags();
            }
        }
        if (lastUser == null) {
            lastUser = "";
        }
        String cleanedAnswer = lastBot == null ? "" : lastBot
                .replaceFirst("^（智能助手暂不可用，已为您检索知识库）\\n?", "")
                .replaceFirst("^（今日租户智能助手用量已达上限，已为您检索知识库）\\n?", "")
                .trim();
        List<KbService.Hit> hits = lastUser.isBlank() ? List.of() : kb.searchExpanded(lastUser, null, 3);
        List<Map<String, Object>> similar = new ArrayList<>();
        for (KbService.Hit h : hits) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", h.entry().getId());
            row.put("question", h.entry().getQuestion());
            row.put("score", Math.round(h.score() * 100) / 100.0);
            row.put("rerankScore", Math.round(h.rerankScore() * 1000) / 1000.0);
            similar.add(row);
        }
        boolean strongExisting = !hits.isEmpty() && hits.get(0).rerankScore() >= 0.55;
        Map<String, Object> draft = new LinkedHashMap<>();
        draft.put("sessionId", sessionId);
        draft.put("question", lastUser);
        draft.put("answer", cleanedAnswer);
        draft.put("category", ChatService.classifyIntent(lastUser));
        draft.put("keywords", String.join(",", topTokens(tokens(lastUser), 6)));
        draft.put("similarKb", similar);
        draft.put("qualityFlags", quality);
        draft.put("suggestedAction", strongExisting ? "UPDATE_EXISTING" : "CREATE_NEW");
        draft.put("targetKbId", strongExisting ? hits.get(0).entry().getId() : null);
        draft.put("requiresReview", true);
        return draft;
    }

    /** 人工审核后回灌知识库：overrides 可覆盖 question/answer/category/keywords；默认合并草稿字段。 */
    public KbEntryDTO applyDraft(String sessionId, Map<String, String> overrides) {
        Map<String, Object> draft = kbDraft(sessionId);
        Map<String, String> o = overrides == null ? Map.of() : overrides;
        String question = pick(o, "question", (String) draft.get("question"));
        String answer = pick(o, "answer", (String) draft.get("answer"));
        String category = pick(o, "category", (String) draft.get("category"));
        String keywords = pick(o, "keywords", (String) draft.get("keywords"));
        if (question.isBlank()) {
            throw BizException.param("question 必填（坏例中缺少用户问题）");
        }
        if (answer.isBlank()) {
            throw BizException.param("answer 必填（请审核补充标准答案）");
        }
        KbUpsertRequest req = new KbUpsertRequest();
        req.setQuestion(question);
        req.setAnswer(answer);
        req.setCategory(category);
        req.setKeywords(keywords);
        req.setEnabled(true);
        return kb.create(req);
    }

    private static String pick(Map<String, String> o, String key, String fallback) {
        String v = o.get(key);
        String s = v == null || v.isBlank() ? fallback : v;
        return s == null ? "" : s.trim();
    }

    /** 评测汇总：回复质量标注分布、LLM 调用状态分布与降级率、坏例总数与 Top 引用解决率。 */
    public Map<String, Object> evalSummary() {
        long bots = messageMapper.countBot();
        Map<String, Long> quality = new LinkedHashMap<>();
        for (String flag : List.of(ReplyQuality.UNGROUNDED, ReplyQuality.TOOL_ERROR_IGNORED,
                ReplyQuality.SUSPECTED_FABRICATION, ReplyQuality.EMPTY, ReplyQuality.LOW_CONFIDENCE)) {
            quality.put(flag, messageMapper.countBotByQualityFlag(flag));
        }
        long calls = llmCalls.countAll();
        long ok = llmCalls.countByStatus("OK");
        Map<String, Long> callStatus = new LinkedHashMap<>();
        for (String st : List.of("OK", "FALLBACK", "ERROR", "CIRCUIT", "BUDGET", "ABORTED")) {
            callStatus.put(st, llmCalls.countByStatus(st));
        }
        long degraded = callStatus.getOrDefault("FALLBACK", 0L) + callStatus.getOrDefault("CIRCUIT", 0L)
                + callStatus.getOrDefault("BUDGET", 0L) + callStatus.getOrDefault("ABORTED", 0L);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("botMessages", bots);
        out.put("qualityFlags", quality);
        out.put("flaggedRate", bots == 0 ? 0.0 : round4((double) quality.values().stream()
                .mapToLong(Long::longValue).sum() / bots));
        out.put("llmCalls", calls);
        out.put("llmOk", ok);
        out.put("llmStatus", callStatus);
        out.put("degradedRate", calls == 0 ? 0.0 : round4((double) degraded / calls));
        out.put("badcases", sessionMapper.badcasesCount());
        List<Map<String, Object>> cites = new ArrayList<>(kb.citationStats());
        cites.sort(Comparator.comparingDouble(m -> -(m.get("rate") == null ? -1.0 : ((Number) m.get("rate")).doubleValue())));
        out.put("topCitationStats", cites.size() > 5 ? cites.subList(0, 5) : cites);
        return out;
    }

    private static double round4(double v) {
        return Math.round(v * 10_000) / 10_000.0;
    }

    // ---- 轻量分词与聚类 ----

    private static Set<String> tokens(String text) {
        Set<String> out = new LinkedHashSet<>();
        if (text == null || text.isBlank()) {
            return out;
        }
        String lower = text.toLowerCase(Locale.ROOT);
        for (String w : lower.split("[^a-z0-9\\u4e00-\\u9fff]+")) {
            if (w.isBlank()) {
                continue;
            }
            if (w.matches("[a-z0-9]+")) {
                if (w.length() >= 2 && !STOP.contains(w)) {
                    out.add(w);
                }
                continue;
            }
            StringBuilder han = new StringBuilder();
            for (int i = 0; i < w.length(); i++) {
                char c = w.charAt(i);
                if (Character.UnicodeScript.of(c) == Character.UnicodeScript.HAN) {
                    han.append(c);
                } else {
                    flushHan(han, out);
                }
            }
            flushHan(han, out);
        }
        return out;
    }

    private static void flushHan(StringBuilder han, Set<String> out) {
        if (han.length() == 0) {
            return;
        }
        String s = han.toString();
        for (int i = 0; i + 1 < s.length(); i++) {
            String bg = s.substring(i, i + 2);
            if (!STOP.contains(bg)) {
                out.add(bg);
            }
        }
        han.setLength(0);
    }

    private static double jaccard(Set<String> a, Set<String> b) {
        if (a.isEmpty() || b.isEmpty()) {
            return 0;
        }
        Set<String> inter = new HashSet<>(a);
        inter.retainAll(b);
        int union = a.size() + b.size() - inter.size();
        return union == 0 ? 0 : (double) inter.size() / union;
    }

    private static List<String> topTokens(Set<String> tokens, int max) {
        List<String> out = new ArrayList<>(tokens);
        return out.size() > max ? out.subList(0, max) : out;
    }

    private static final class Cluster {
        final String category;
        final Set<String> tokens = new LinkedHashSet<>();
        final List<String> sessionIds = new ArrayList<>();
        final List<String> samples = new ArrayList<>();
        String suggestedQuestion = "";
        String suggestedAnswer = "";

        Cluster(String category) {
            this.category = category;
        }

        void add(String sessionId, String question, Set<String> qTokens, Object lastBot) {
            sessionIds.add(sessionId);
            tokens.addAll(qTokens);
            if (question != null && !question.isBlank()) {
                if (!samples.contains(question)) {
                    samples.add(question);
                }
                if (suggestedQuestion.isBlank() || question.length() < suggestedQuestion.length()) {
                    suggestedQuestion = question;
                }
            }
            if (suggestedAnswer.isBlank() && lastBot instanceof String b && !b.isBlank()) {
                suggestedAnswer = b.length() > 300 ? b.substring(0, 300) : b;
            }
        }

        List<String> topTokens() {
            return BadcaseOps.topTokens(tokens, 3);
        }
    }
}
