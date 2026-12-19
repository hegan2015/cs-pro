package com.qoder.cs.core.chat;

import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.jupiter.api.Assertions.*;

class AnswerCacheTest {

    @Test
    void putGetAndExpireByTtl() throws Exception {
        AnswerCache cache = new AnswerCache();
        ReflectionTestUtils.setField(cache, "ttlMs", 60L);
        AnswerCache.Answer a = new AnswerCache.Answer("起步价 10 元", "KB1");
        cache.put("k", a);
        assertEquals(a, cache.get("k"));
        Thread.sleep(90);
        assertNull(cache.get("k"));
    }

    @Test
    void disabledWhenTtlNonPositiveAndClear() {
        AnswerCache cache = new AnswerCache();
        ReflectionTestUtils.setField(cache, "ttlMs", 0L);
        cache.put("k", new AnswerCache.Answer("a", null));
        assertNull(cache.get("k"));

        ReflectionTestUtils.setField(cache, "ttlMs", 5000L);
        cache.put("k", new AnswerCache.Answer("a", null));
        assertNotNull(cache.get("k"));
        cache.clear();
        assertNull(cache.get("k"));
    }
}
