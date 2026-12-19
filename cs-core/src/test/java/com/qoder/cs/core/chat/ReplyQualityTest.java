package com.qoder.cs.core.chat;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class ReplyQualityTest {

    @Test
    void emptyAnswersFlagged() {
        assertEquals(ReplyQuality.EMPTY, ReplyQuality.evaluate(null, null, null, false));
        assertEquals(ReplyQuality.EMPTY, ReplyQuality.evaluate("   ", "KB1", null, false));
    }

    @Test
    void groundedAnswersPass() {
        String ans = "根据打车计价规则，起步价 10 元（3 公里内），超出后按里程计费。";
        assertNull(ReplyQuality.evaluate(ans, "KB1", null, false));
        assertNull(ReplyQuality.evaluate("您的钱包余额为 1250 分，即 12.50 元。", null, "query_wallet{} => {\"balance\":1250}", false));
    }

    @Test
    void ungroundedLongAnswerFlagged() {
        String ans = "您可以先打开应用然后进入设置页面找到相关选项再进行操作即可完成整个流程。";
        String flags = ReplyQuality.evaluate(ans, null, null, false);
        assertNotNull(flags);
        assertTrue(flags.contains(ReplyQuality.UNGROUNDED));
    }

    @Test
    void lowConfidenceAndShortAnswers() {
        String flags = ReplyQuality.evaluate("抱歉，知识库暂未找到匹配答案，请换个说法。", null, null, true);
        assertNotNull(flags);
        assertTrue(flags.contains(ReplyQuality.LOW_CONFIDENCE));
        // 短回复/寒暄不误报无依据
        assertNull(ReplyQuality.evaluate("您好，请问有什么可以帮您？", null, null, false));
    }

    @Test
    void toolErrorIgnoredFlaggedUnlessAcknowledged() {
        String trace = "query_ride_order{\"orderId\":\"O1\"} => {\"error\":\"ride-pro 不可达\"}";
        String flags = ReplyQuality.evaluate("您的订单目前状态正常，预计十分钟后到达目的地。", null, trace, false);
        assertNotNull(flags);
        assertTrue(flags.contains(ReplyQuality.TOOL_ERROR_IGNORED));
        // 明确致歉/说明失败则不标记
        assertNull(ReplyQuality.evaluate("抱歉，订单查询服务暂时不可用，请稍后重试。", null, trace, false));
    }

    @Test
    void suspectedFabricationWithoutToolTrace() {
        String flags = ReplyQuality.evaluate("已为您退款成功，款项将在两个工作日内退回您的钱包余额。", null, null, false);
        assertNotNull(flags);
        assertTrue(flags.contains(ReplyQuality.SUSPECTED_FABRICATION));
        // 有工具轨迹时不由规则误判虚构
        assertNull(ReplyQuality.evaluate("已为您退款成功，款项将在两个工作日内退回您的钱包余额。",
                "KB1", "query_ledger{} => {\"items\":[]}", false));
    }
}
