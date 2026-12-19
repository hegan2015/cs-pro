package com.qoder.cs.kb;

import com.qoder.cs.facade.dto.KbEntryDTO;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class QueryRewriterTest {

    @Test
    void detectsLanguage() {
        assertEquals("zh", QueryRewriter.detectLanguage("退款多久到账"));
        assertEquals("en", QueryRewriter.detectLanguage("how long does refund take"));
        assertEquals("mixed", QueryRewriter.detectLanguage("refund 和 withdrawal 分别多久到账"));
        assertEquals("zh", QueryRewriter.detectLanguage(null));
        assertEquals("English", QueryRewriter.languageName("wallet balance"));
        assertEquals("简体中文", QueryRewriter.languageName("钱包余额"));
    }

    @Test
    void extractsEntities() {
        var e = QueryRewriter.extractEntities("订单 O12345 支付单 PAY888 金额 12.50 元 和 ¥30 怎么回事");
        assertEquals(List.of("O12345"), e.orderIds());
        assertEquals(List.of("PAY888"), e.txnIds());
        assertTrue(e.amounts().contains("12.50 元"));
        assertTrue(e.amounts().contains("¥30"));
        assertTrue(QueryRewriter.extractEntities("你好").isEmpty());
    }

    @Test
    void followUpDetection() {
        assertTrue(QueryRewriter.isFollowUp("那退款呢"));
        assertTrue(QueryRewriter.isFollowUp("where?"));
        assertTrue(QueryRewriter.isFollowUp("what about that order"));
        assertFalse(QueryRewriter.isFollowUp("打车怎么计价？"));
    }

    @Test
    void buildsExpandedQueriesForFollowUpAndEnglish() {
        List<String> zh = QueryRewriter.buildQueries("那退款呢", "打车怎么计价", 4);
        assertTrue(zh.contains("那退款呢"));
        assertTrue(zh.contains("那退款呢 打车怎么计价"));

        List<String> en = QueryRewriter.buildQueries("How to withdraw money", null, 4);
        assertTrue(en.stream().anyMatch(q -> q.contains("提现")), "英文查询应扩展中文业务词: " + en);
        assertTrue(QueryRewriter.buildQueries("", null, 4).isEmpty());
    }

    @Test
    void stripEntitiesAndSimpleQuestion() {
        assertEquals("订单 怎么退款", QueryRewriter.stripEntities("订单 O12345 怎么退款"));
        assertTrue(QueryRewriter.isSimpleQuestion("打车怎么计价"));
        assertFalse(QueryRewriter.isSimpleQuestion("我的钱包余额是多少"));
        assertFalse(QueryRewriter.isSimpleQuestion("帮我查订单 O123"));
    }

    @Test
    void localRerankerPrefersQuestionAndKeywordOverlap() {
        KbEntryDTO fare = entry("打车怎么计价？", "计价,价格,费用", "计价 = 起步价 + 里程费");
        KbEntryDTO refund = entry("退款多久到账？", "退款,到账", "退款审核通过后实时退回钱包余额");
        double a = LocalReranker.score("打车计价规则", fare, 2.0, 2.0, 0.2);
        double b = LocalReranker.score("打车计价规则", refund, 0.5, 2.0, 0.1);
        assertTrue(a > b, "相关文档精排分应更高: " + a + " vs " + b);
        assertTrue(a > 0 && a <= 1.0);
        assertEquals(0.0, LocalReranker.score("", fare, 1, 1, 0));
    }

    private static KbEntryDTO entry(String q, String keywords, String answer) {
        KbEntryDTO e = new KbEntryDTO();
        e.setQuestion(q);
        e.setKeywords(keywords);
        e.setAnswer(answer);
        return e;
    }
}
