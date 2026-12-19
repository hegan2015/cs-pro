package com.qoder.cs.kb;

import com.qoder.cs.facade.dto.KbEntryDTO;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 轻量本地精排器（零额外模型依赖）：融合查询词覆盖率（问题/关键词/答案分层权重）、
 * 精确匹配、BM25 归一化分与向量分，输出 [0,1] rerankScore。
 */
public final class LocalReranker {

    private LocalReranker() {
    }

    public static double score(String query, KbEntryDTO entry, double bm25Score, double maxBm25,
                               double vectorScore) {
        if (query == null || query.isBlank() || entry == null) {
            return 0.0;
        }
        Set<String> qTokens = significantTokens(Bm25Index.tokenize(query).keySet());
        double coverage = 0.0;
        if (!qTokens.isEmpty()) {
            Map<String, Integer> question = Bm25Index.tokenize(entry.getQuestion());
            Map<String, Integer> keywords = Bm25Index.tokenize(entry.getKeywords());
            Map<String, Integer> answer = Bm25Index.tokenize(entry.getAnswer());
            double sum = 0.0;
            for (String t : qTokens) {
                if (question.containsKey(t)) {
                    sum += 1.0;
                } else if (keywords.containsKey(t)) {
                    sum += 0.8;
                } else if (answer.containsKey(t)) {
                    sum += 0.35;
                }
            }
            coverage = sum / qTokens.size();
        }
        double exact = exactMatch(query, entry.getQuestion()) ? 1.0 : 0.0;
        double bmNorm = maxBm25 > 0 ? clamp(bm25Score / maxBm25) : 0.0;
        double vecNorm = clamp(vectorScore);
        return clamp(0.55 * coverage + 0.15 * exact + 0.12 * bmNorm + 0.18 * vecNorm);
    }

    /** 丢弃单字 CJK 噪声，保留 bigram/ASCII 词；若查询全是单字则回落全量 token。 */
    private static Set<String> significantTokens(Set<String> tokens) {
        Set<String> out = new HashSet<>();
        for (String t : tokens) {
            if (t.length() >= 2) {
                out.add(t);
            }
        }
        return out.isEmpty() ? new HashSet<>(tokens) : out;
    }

    private static boolean exactMatch(String query, String question) {
        if (question == null || question.isBlank()) {
            return false;
        }
        String q = norm(query);
        String d = norm(question);
        return !q.isEmpty() && !d.isEmpty() && (q.contains(d) || d.contains(q));
    }

    private static String norm(String s) {
        return s.toLowerCase(Locale.ROOT).replaceAll("[\\s，。！？,.!?:：;；\"'（）()]", "");
    }

    private static double clamp(double v) {
        return Math.max(0.0, Math.min(1.0, v));
    }
}
