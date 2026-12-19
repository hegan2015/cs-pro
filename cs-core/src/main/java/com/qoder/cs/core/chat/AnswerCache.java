package com.qoder.cs.core.chat;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 语义缓存（确定性问答复用）：对无个人信息、无工具的简短知识型问题按
 * tenant|role|promptVariant|normalizedQuery 缓存答案与引用，短 TTL + 上限淘汰。
 * 任何 KB 变更不主动清理，30s TTL 自然过期，避免引入跨模块耦合。
 */
@Component
public class AnswerCache {

    public record Answer(String content, String kbRefs) {
    }

    private record Entry(Answer answer, long at) {
    }

    private final Map<String, Entry> cache = new ConcurrentHashMap<>();
    private static final int MAX = 256;

    @Value("${cs.chat.answer-cache-ttl-ms:30000}")
    private long ttlMs;

    public Answer get(String key) {
        if (ttlMs <= 0 || key == null) {
            return null;
        }
        Entry e = cache.get(key);
        if (e == null) {
            return null;
        }
        if (System.currentTimeMillis() - e.at() >= ttlMs) {
            cache.remove(key);
            return null;
        }
        return e.answer();
    }

    public void put(String key, Answer answer) {
        if (ttlMs <= 0 || key == null || answer == null) {
            return;
        }
        long now = System.currentTimeMillis();
        if (cache.size() >= MAX) {
            cache.entrySet().removeIf(e -> now - e.getValue().at() >= ttlMs);
            if (cache.size() >= MAX) {
                String oldest = null;
                long oldestAt = Long.MAX_VALUE;
                for (Map.Entry<String, Entry> e : cache.entrySet()) {
                    if (e.getValue().at() < oldestAt) {
                        oldestAt = e.getValue().at();
                        oldest = e.getKey();
                    }
                }
                if (oldest != null) {
                    cache.remove(oldest);
                }
            }
        }
        cache.put(key, new Entry(answer, now));
    }

    public void clear() {
        cache.clear();
    }

    public long getTtlMs() {
        return ttlMs;
    }
}
