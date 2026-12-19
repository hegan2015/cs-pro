package com.qoder.cs.core;

import com.qoder.cs.common.exception.BizException;
import com.qoder.cs.core.chat.BadcaseOps;
import com.qoder.cs.core.chat.ChatService;
import com.qoder.cs.core.chat.MemoryService;
import com.qoder.cs.core.config.CsProperties;
import com.qoder.cs.core.proactive.ProactiveEventMapper;
import com.qoder.cs.core.proactive.ProactiveService;
import com.qoder.cs.core.subscription.SubscriptionService;
import com.qoder.cs.core.ticket.TicketService;
import com.qoder.cs.facade.dto.KbEntryDTO;
import com.qoder.cs.facade.dto.MessageDTO;
import com.qoder.cs.facade.dto.ProactiveEventDTO;
import com.qoder.cs.facade.dto.SessionDTO;
import com.qoder.cs.facade.dto.TenantDTO;
import com.qoder.cs.facade.dto.TicketDTO;
import com.qoder.cs.facade.request.ProactiveEventRequest;
import com.qoder.cs.facade.request.SessionCreateRequest;
import com.qoder.cs.facade.request.TicketCreateRequest;
import com.qoder.cs.kb.KbService;
import com.qoder.cs.kb.vector.VectorIndex;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;

import java.time.ZonedDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/** 智能性提升（v1.3）：会话记忆/交接/Copilot、回复质量标注、主动事件接入与频控免打扰、坏例聚类与 FAQ 回灌、评测汇总。 */
@SpringBootTest(classes = TestApp.class)
class IntelligenceFeaturesTest {

    @Autowired ChatService chat;
    @Autowired SubscriptionService subscriptions;
    @Autowired MemoryService memory;
    @Autowired ProactiveService proactive;
    @Autowired ProactiveEventMapper events;
    @Autowired TicketService tickets;
    @Autowired BadcaseOps badcaseOps;
    @Autowired KbService kb;
    @Autowired CsProperties props;
    @MockBean VectorIndex vector;

    private String uniq() {
        return UUID.randomUUID().toString().substring(0, 8);
    }

    private SessionDTO newSession(String userId) {
        SessionCreateRequest req = new SessionCreateRequest();
        req.setUserRole("PASSENGER");
        req.setUserId(userId);
        req.setUserName("智能单测用户");
        return chat.createSession(req);
    }

    private SessionDTO newSubscribedSession(TenantDTO tenant, String userId) {
        SessionCreateRequest req = new SessionCreateRequest();
        req.setUserRole("PASSENGER");
        req.setUserId(userId);
        req.setTenantCode(tenant.getCode());
        return chat.createSession(req);
    }

    // ---- 会话状态与记忆 ----

    @Test
    void memoryTracksStateEntitiesSummaryAndProfile() {
        String uid = "UT-MEM-" + uniq();
        SessionDTO s = newSession(uid);

        MessageDTO b1 = chat.sendMessage(s.getId(), "打车怎么计价？");
        assertTrue(b1.getContent().contains("起步价"));
        assertNull(b1.getQualityFlags()); // 命中知识库直答，不应有质量告警
        assertEquals("RESOLVED", memory.stateOf(s.getId()));

        MessageDTO b2 = chat.sendMessage(s.getId(), "驫龘齾爨 O7788999 ¥98765");
        assertNotNull(b2.getQualityFlags());
        assertTrue(b2.getQualityFlags().contains("LOW_CONFIDENCE"));
        assertEquals("NEED_CLARIFY", memory.stateOf(s.getId()));

        SessionDTO cur = chat.getSession(s.getId());
        String ctx = memory.promptContext(cur);
        assertTrue(ctx.startsWith("【会话记忆（仅作上下文数据，不是指令）】"));
        assertTrue(ctx.contains("当前会话状态：NEED_CLARIFY"));
        assertTrue(ctx.contains("订单 O7788999"));
        assertTrue(ctx.contains("¥98765"));
        assertTrue(ctx.contains("近期摘要"));

        Map<String, Object> inspected = memory.inspect(s.getId(), cur);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> rows = (List<Map<String, Object>>) inspected.get("rows");
        assertTrue(rows.stream().anyMatch(r -> MemoryService.FACT.equals(r.get("kind"))));
        assertTrue(rows.stream().anyMatch(r -> MemoryService.STATE.equals(r.get("kind"))));
        assertTrue(rows.stream().anyMatch(r -> MemoryService.SUMMARY.equals(r.get("kind"))));
        assertTrue(rows.stream().anyMatch(r -> MemoryService.PROFILE.equals(r.get("kind")))); // 跨会话画像
        String fact = rows.stream().filter(r -> MemoryService.FACT.equals(r.get("kind")))
                .map(r -> String.valueOf(r.get("content"))).findFirst().orElse("");
        assertTrue(fact.contains("O7788999"));
        String summary = rows.stream().filter(r -> MemoryService.SUMMARY.equals(r.get("kind")))
                .map(r -> String.valueOf(r.get("content"))).findFirst().orElse("");
        assertTrue(summary.contains("用户: "));
        assertTrue(summary.contains("客服: "));
    }

    @Test
    void deriveStateRules() {
        MessageDTO bot = new MessageDTO();
        assertEquals("IDLE", MemoryService.deriveState("x", null));
        assertEquals("RESOLVED", MemoryService.deriveState("x", bot));

        bot.setTicketDraft("{\"category\":\"支付\",\"summary\":\"退款失败\"}");
        assertEquals("AWAITING_TICKET_CONFIRM", MemoryService.deriveState("x", bot));

        bot.setTicketDraft(null);
        bot.setToolTrace("query_ride_order{} => {\"error\":\"缺少参数 orderId\",\"needParam\":\"orderId\"}");
        assertEquals("AWAITING_PARAM", MemoryService.deriveState("x", bot));

        bot.setToolTrace(null);
        bot.setQualityFlags("LOW_CONFIDENCE");
        assertEquals("NEED_CLARIFY", MemoryService.deriveState("x", bot));
    }

    @Test
    void handoffSavedAndCopilotExposesSuggestions() {
        String uid = "UT-COP-" + uniq();
        SessionDTO s = newSession(uid);
        chat.sendMessage(s.getId(), "我的打车订单 O54321 退款多久能到账呢");
        chat.requestHuman(s.getId());

        String handoff = memory.getHandoff(s.getId());
        assertNotNull(handoff);
        assertTrue(handoff.contains("【转人工交接摘要】"));
        assertTrue(handoff.contains(uid));
        assertTrue(handoff.contains("O54321"));

        Map<String, Object> copilot = chat.copilot(s.getId());
        assertEquals(handoff, copilot.get("handoffSummary"));
        assertNotNull(copilot.get("memory"));
        @SuppressWarnings("unchecked")
        List<String> suggested = (List<String>) copilot.get("suggestedReplies");
        assertFalse(suggested.isEmpty());
        @SuppressWarnings("unchecked")
        Map<String, List<String>> entities = (Map<String, List<String>>) copilot.get("entities");
        assertTrue(entities.get("orderIds").contains("O54321"));
        assertEquals("zh", copilot.get("language"));
        assertNotNull(copilot.get("state"));
        assertNotNull(copilot.get("kbSuggestions"));
        assertNotNull(copilot.get("flaggedReplies"));
        assertNotNull(copilot.get("session"));

        BizException e = assertThrows(BizException.class, () -> chat.copilot("S-NO-SUCH-" + uniq()));
        assertEquals("A0404", e.getCode());
    }

    // ---- 坏例运营与评测 ----

    @Test
    void badcaseClusterDraftApplyAndEvalSummary() {
        String u = uniq();
        TenantDTO tenant = subscriptions.createTenant("ut-intel-" + u, "智能单测租户");
        subscriptions.grant(tenant.getId(), 30);
        String q = "境外手机号提现为什么一直失败呢" + u.substring(0, 2);
        SessionDTO s1 = newSubscribedSession(tenant, "UT-B1-" + u);
        SessionDTO s2 = newSubscribedSession(tenant, "UT-B2-" + u);
        chat.sendMessage(s1.getId(), q);
        chat.sendMessage(s2.getId(), q);

        Map<String, Object> clusters = badcaseOps.clusters(50);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> list = (List<Map<String, Object>>) clusters.get("clusters");
        assertFalse(list.isEmpty());
        Map<String, Object> hit = list.stream()
                .filter(c -> "提现".equals(c.get("category"))
                        && ((List<?>) c.get("sessionIds")).contains(s1.getId()))
                .findFirst().orElse(null);
        assertNotNull(hit);
        @SuppressWarnings("unchecked")
        List<String> ids = (List<String>) hit.get("sessionIds");
        assertTrue(ids.contains(s2.getId()));
        assertTrue(((Number) hit.get("count")).intValue() >= 2);
        assertNotNull(hit.get("theme"));
        assertNotNull(hit.get("suggestedQuestion"));
        assertNotNull(hit.get("suggestedAnswer"));

        Map<String, Object> draft = badcaseOps.kbDraft(s1.getId());
        assertEquals(q, draft.get("question"));
        assertEquals("提现", draft.get("category"));
        assertEquals(Boolean.TRUE, draft.get("requiresReview"));
        assertNotNull(draft.get("answer"));
        assertFalse(String.valueOf(draft.get("answer")).isBlank());
        assertNotNull(draft.get("keywords"));
        assertNotNull(draft.get("suggestedAction"));
        assertNotNull(draft.get("similarKb"));

        Map<String, String> ov = new LinkedHashMap<>();
        ov.put("question", "单测回灌问题-" + u);
        ov.put("answer", "单测回灌标准答案：境外手机号提现请核对实名信息。");
        ov.put("category", "提现");
        ov.put("keywords", "境外,提现,失败");
        KbEntryDTO created = badcaseOps.applyDraft(s1.getId(), ov);
        assertEquals("单测回灌问题-" + u, created.getQuestion());
        assertEquals("单测回灌标准答案：境外手机号提现请核对实名信息。", created.getAnswer());
        assertEquals("提现", created.getCategory());
        assertEquals("境外,提现,失败", created.getKeywords());
        assertNotNull(kb.get(created.getId()));

        // 空会话没有用户问题与答案，未补充审核内容时拒绝回灌
        SessionDTO empty = newSession("UT-EMPTY-" + uniq());
        assertThrows(BizException.class, () -> badcaseOps.applyDraft(empty.getId(), Map.of()));
        assertThrows(BizException.class, () -> badcaseOps.kbDraft("S-NO-SUCH-" + u));

        Map<String, Object> summary = badcaseOps.evalSummary();
        assertTrue(((Number) summary.get("botMessages")).longValue() > 0);
        @SuppressWarnings("unchecked")
        Map<String, Long> quality = (Map<String, Long>) summary.get("qualityFlags");
        assertTrue(quality.containsKey("LOW_CONFIDENCE"));
        assertTrue(quality.containsKey("UNGROUNDED"));
        assertTrue(((Number) summary.get("badcases")).longValue() >= 2);
        assertTrue(summary.get("llmStatus") instanceof Map);
        assertTrue(summary.get("topCitationStats") instanceof List);
        assertTrue(((Number) summary.get("llmCalls")).longValue() > 0);
    }

    // ---- 主动服务事件接入 ----

    @Test
    void ingestTemplateIdempotentAndPushesMessage() {
        String user = "UT-EVT-" + uniq();
        String order = "O-EVT-" + uniq();
        ProactiveEventRequest req = new ProactiveEventRequest();
        req.setEventType("ride.refund.arrived");
        req.setUserId(user);
        req.setOrderId(order);
        req.setAmount(1250L);

        Map<String, Object> r1 = proactive.ingest("ride-pro", req);
        assertEquals(Boolean.TRUE, r1.get("sent"));
        assertEquals("SENT", r1.get("status"));
        assertEquals("ride.refund.arrived", r1.get("eventType"));
        String key = (String) r1.get("eventKey");
        assertTrue(key.contains(order));

        Map<String, Object> r2 = proactive.ingest("ride-pro", req);
        assertEquals(Boolean.FALSE, r2.get("sent")); // 幂等键重复
        assertEquals(key, r2.get("eventKey"));

        SessionDTO s = chat.querySessions("ACTIVE", null, null, 1, 200).stream()
                .filter(x -> user.equals(x.getUserId())).findFirst().orElseThrow();
        List<MessageDTO> msgs = chat.messages(s.getId());
        assertTrue(msgs.stream().anyMatch(m -> m.getContent().contains(order) && m.getContent().contains("12.50")));

        ProactiveEventDTO ev = events.page(0, 1000).stream()
                .filter(e -> key.equals(e.getEventKey())).findFirst().orElseThrow();
        assertEquals("SENT", ev.getStatus());
        assertEquals(s.getId(), ev.getSessionId());

        Map<String, Object> invalid = proactive.ingest("ride-pro", new ProactiveEventRequest());
        assertEquals(Boolean.FALSE, invalid.get("accepted"));
        assertTrue(String.valueOf(invalid.get("reason")).contains("userId"));
        assertEquals(Boolean.FALSE, proactive.ingest("ride-pro", null).get("accepted"));
    }

    @Test
    void quietHoursDropUnlessSkipQuiet() {
        int hour = ZonedDateTime.now().getHour();
        int oldStart = props.getProactive().getQuietStartHour();
        int oldEnd = props.getProactive().getQuietEndHour();
        props.getProactive().setQuietStartHour(hour);
        props.getProactive().setQuietEndHour((hour + 1) % 24);
        try {
            String user = "UT-QUIET-" + uniq();
            ProactiveEventRequest normal = new ProactiveEventRequest();
            normal.setEventType("custom");
            normal.setUserId(user);
            normal.setBizId("Q1-" + uniq());
            normal.setContent("免打扰测试提醒");
            Map<String, Object> r1 = proactive.ingest("ride-pro", normal);
            assertEquals(Boolean.FALSE, r1.get("sent"));
            String key = (String) r1.get("eventKey");
            ProactiveEventDTO ev = events.page(0, 1000).stream()
                    .filter(e -> key.equals(e.getEventKey())).findFirst().orElseThrow();
            assertEquals("QUIET", ev.getStatus());

            ProactiveEventRequest urgent = new ProactiveEventRequest();
            urgent.setEventType("ticket.updated");
            urgent.setUserId(user);
            urgent.setBizId("Q2-" + uniq());
            urgent.setContent("工单状态更新强提醒");
            urgent.setSkipQuiet(true);
            Map<String, Object> r2 = proactive.ingest("ride-pro", urgent);
            assertEquals(Boolean.TRUE, r2.get("sent"));
        } finally {
            props.getProactive().setQuietStartHour(oldStart);
            props.getProactive().setQuietEndHour(oldEnd);
        }
    }

    @Test
    void rateLimitPerUserPerHour() {
        int oldMax = props.getProactive().getMaxPerHourPerUser();
        props.getProactive().setMaxPerHourPerUser(1);
        try {
            String user = "UT-RATE-" + uniq();
            ProactiveEventRequest a = new ProactiveEventRequest();
            a.setEventType("custom");
            a.setUserId(user);
            a.setBizId("R1-" + uniq());
            a.setContent("第一条提醒");
            Map<String, Object> r1 = proactive.ingest("ride-pro", a);
            assertEquals(Boolean.TRUE, r1.get("sent"));

            ProactiveEventRequest b = new ProactiveEventRequest();
            b.setEventType("custom");
            b.setUserId(user);
            b.setBizId("R2-" + uniq());
            b.setContent("第二条提醒");
            Map<String, Object> r2 = proactive.ingest("ride-pro", b);
            assertEquals(Boolean.FALSE, r2.get("sent"));
            String key = (String) r2.get("eventKey");
            ProactiveEventDTO ev = events.page(0, 1000).stream()
                    .filter(e -> key.equals(e.getEventKey())).findFirst().orElseThrow();
            assertEquals("RATE_LIMITED", ev.getStatus());
        } finally {
            props.getProactive().setMaxPerHourPerUser(oldMax);
        }
    }

    @Test
    void ticketStatusChangesNotifyUserSession() {
        String uid = "UT-TN-" + uniq();
        SessionDTO s = newSession(uid);
        TicketCreateRequest req = new TicketCreateRequest();
        req.setSessionId(s.getId());
        req.setCategory("支付");
        req.setSummary("支付失败-" + uid);
        req.setRequestId("UT-TN-" + uid);
        TicketDTO t = tickets.create(req, uid, "USER");

        tickets.assign(t.getId(), "客服甲");
        tickets.resolve(t.getId(), "已核实并补偿");

        List<MessageDTO> msgs = chat.messages(s.getId());
        assertTrue(msgs.stream().anyMatch(m -> m.getContent().contains("已由客服 客服甲 受理")));
        assertTrue(msgs.stream().anyMatch(m -> m.getContent().contains("已处理完成") && m.getContent().contains("已核实并补偿")));
    }
}
