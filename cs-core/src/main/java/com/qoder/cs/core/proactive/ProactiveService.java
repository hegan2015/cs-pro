package com.qoder.cs.core.proactive;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.qoder.cs.core.biz.RideClient;
import com.qoder.cs.core.chat.ChatService;
import com.qoder.cs.core.chat.SessionMapper;
import com.qoder.cs.core.config.CsProperties;
import com.qoder.cs.core.support.TaskLease;
import com.qoder.cs.facade.dto.ProactiveEventDTO;
import com.qoder.cs.facade.dto.SessionDTO;
import com.qoder.cs.facade.dto.TicketDTO;
import com.qoder.cs.facade.request.ProactiveEventRequest;
import com.qoder.cs.facade.request.SessionCreateRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.ZonedDateTime;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * 主动服务：轮询上游异常事件（ride 超时关闭订单 / payment-pro 失败支付单），
 * 对受影响用户自动开/续会话推送 BOT 提醒。上游未启动时静默跳过。
 * 幂等：event_key 主键先插入后推送，多实例并发轮询仅一方成功；只关注 lookback 窗口内事件。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ProactiveService {

    private final RideClient ride;
    private final ProactiveEventMapper events;
    private final SessionMapper sessions;
    private final ChatService chat;
    private final CsProperties props;
    private final TaskLease lease;
    private final ObjectMapper json = new ObjectMapper();
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(3)).build();

    /** payment-pro 内部只读 API（区别于 HMAC OpenAPI）；留空=禁用该事件源 */
    @Value("${cs.pp.poll-base-url:}")
    private String ppPollBaseUrl;

    @Scheduled(fixedDelayString = "${cs.proactive.interval-ms:60000}", initialDelay = 20_000)
    public void poll() {
        if (!props.getProactive().isEnabled()) {
            return;
        }
        if (!lease.tryAcquire("proactive-poll", 30_000)) {
            return; // 其他实例正在轮询，本轮跳过（event_key 主键仍兜底幂等）
        }
        try {
            try {
                pollRideExpired();
            } catch (Exception e) {
                log.debug("主动服务 ride 事件源跳过: {}", e.getMessage());
            }
            try {
                pollPaymentFailed();
            } catch (Exception e) {
                log.debug("主动服务 payment 事件源跳过: {}", e.getMessage());
            }
        } finally {
            lease.release("proactive-poll");
        }
    }

    /** ride-pro 无人接单超时关闭（EXPIRED）的订单 → 提醒乘客 */
    private void pollRideExpired() {
        JsonNode page = ride.get("/api/orders/query?status=EXPIRED&page=1&size=20");
        long cutoff = cutoff();
        int sent = 0;
        for (JsonNode o : page.path("items")) {
            if (sent >= props.getProactive().getMaxPerPoll()) {
                break;
            }
            if (o.path("createdAt").asLong(0) < cutoff) {
                continue;
            }
            String orderId = o.path("id").asText();
            String text = "【主动服务】检测到您的打车订单 " + orderId + " 因超时无人接单已关闭。"
                    + "如仍需用车请重新下单；有疑问可直接回复本会话，或点击「转人工」。";
            if (notify("ride-expired:" + orderId, "ride-pro",
                    o.path("passengerId").asText(), "PASSENGER", text, orderId)) {
                sent++;
            }
        }
    }

    /** payment-pro 失败支付单 → 提醒付款方（payerAccountId 即商户用户） */
    private void pollPaymentFailed() throws Exception {
        if (ppPollBaseUrl == null || ppPollBaseUrl.isBlank()) {
            return;
        }
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(ppPollBaseUrl.replaceAll("/+$", "") + "/api/payments"))
                .timeout(Duration.ofSeconds(5)).GET().build();
        HttpResponse<String> resp = http.send(request, HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() / 100 != 2) {
            return;
        }
        JsonNode list = json.readTree(resp.body());
        long cutoff = cutoff();
        int sent = 0;
        for (JsonNode p : list) {
            if (sent >= props.getProactive().getMaxPerPoll()) {
                break;
            }
            if (!"FAILED".equals(p.path("status").asText())
                    || p.path("createdAt").asLong(0) < cutoff) {
                continue;
            }
            String payId = p.path("id").asText();
            String reason = p.path("failReason").asText("未知原因");
            String text = "【主动服务】检测到您的支付单 " + payId + "（订单 "
                    + p.path("orderId").asText("-") + "）支付失败：" + reason
                    + "。可更换支付方式重试；有疑问可直接回复本会话，或点击「转人工」。";
            if (notify("pp-failed:" + payId, "payment-pro",
                    p.path("payerAccountId").asText(), "MERCHANT", text, payId)) {
                sent++;
            }
        }
    }

    /** 先占幂等键再推送：重复事件/多实例竞争返回 false；会话复用用户最新 ACTIVE，无则新建。 */
    public boolean notify(String eventKey, String tenantCode, String userId,
                          String userRole, String text, String payload) {
        return notify(eventKey, tenantCode, userId, userRole, text, payload, false);
    }

    /**
     * 推送主入口：幂等占位 → 免打扰/频控判定（命中记 QUIET/RATE_LIMITED 不推送）→ 复用会话推送。
     * skipQuiet=true 用于工单状态等用户强相关通知，跳过免打扰但仍受频控约束。
     */
    public boolean notify(String eventKey, String tenantCode, String userId,
                          String userRole, String text, String payload, boolean skipQuiet) {
        if (userId == null || userId.isBlank()) {
            return false;
        }
        long now = System.currentTimeMillis();
        ProactiveEventDTO ev = new ProactiveEventDTO();
        ev.setEventKey(eventKey);
        ev.setTenantId(tenantCode);
        ev.setUserId(userId);
        ev.setPayload(payload);
        ev.setStatus("SENT");
        ev.setCreatedAt(now);
        try {
            events.insert(ev);
        } catch (DuplicateKeyException e) {
            return false;
        }
        if (!skipQuiet && inQuietHours(ZonedDateTime.now().getHour())) {
            events.updateStatus(eventKey, "QUIET");
            log.info("主动服务免打扰丢弃 event={} user={}", eventKey, userId);
            return false;
        }
        int maxPerHour = props.getProactive().getMaxPerHourPerUser();
        if (maxPerHour > 0 && events.countUserSince(userId, tenantCode, now - 3_600_000L) > maxPerHour) {
            events.updateStatus(eventKey, "RATE_LIMITED");
            log.info("主动服务频控丢弃 event={} user={} maxPerHour={}", eventKey, userId, maxPerHour);
            return false;
        }
        try {
            SessionDTO s = sessions.latestActiveByUser(userId, tenantCode);
            if (s == null) {
                SessionCreateRequest req = new SessionCreateRequest();
                req.setUserRole(userRole == null || userRole.isBlank() ? "PASSENGER" : userRole);
                req.setUserId(userId);
                req.setTenantCode(tenantCode);
                s = chat.createSession(req);
            }
            events.updateSession(eventKey, s.getId());
            chat.pushProactiveMessage(s.getId(), text);
            log.info("主动服务推送 event={} session={} user={}", eventKey, s.getId(), userId);
            return true;
        } catch (Exception e) {
            // 推送失败不回收幂等键：避免上游持续异常时每轮重试刷屏，留痕人工排查
            log.warn("主动服务推送失败 event={} err={}", eventKey, e.getMessage());
            return false;
        }
    }

    private boolean inQuietHours(int hour) {
        int start = props.getProactive().getQuietStartHour();
        int end = props.getProactive().getQuietEndHour();
        if (start < 0 || end < 0 || start == end) {
            return false;
        }
        return start < end ? (hour >= start && hour < end) : (hour >= start || hour < end);
    }

    /** 开放事件接入：按事件类型选模板、幂等键缺省派生、频控与免打扰统一走 notify。 */
    public Map<String, Object> ingest(String tenantCode, ProactiveEventRequest req) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (req == null || req.getUserId() == null || req.getUserId().isBlank()) {
            out.put("accepted", false);
            out.put("reason", "userId 必填");
            return out;
        }
        String type = req.getEventType() == null || req.getEventType().isBlank()
                ? "custom" : req.getEventType().trim().toLowerCase();
        String biz = req.getOrderId() != null && !req.getOrderId().isBlank() ? req.getOrderId()
                : (req.getBizId() != null && !req.getBizId().isBlank() ? req.getBizId() : "");
        String key = req.getEventKey();
        if (key == null || key.isBlank()) {
            key = biz.isBlank()
                    ? "evt:" + tenantCode + ":" + type + ":" + req.getUserId() + ":" + UUID.randomUUID()
                    : "evt:" + tenantCode + ":" + type + ":" + req.getUserId() + ":" + biz;
        }
        String role = req.getUserRole() == null || req.getUserRole().isBlank() ? "PASSENGER" : req.getUserRole().trim();
        String text = templateMessage(type, req, role);
        String payload = biz.isBlank() ? type : type + ":" + biz;
        boolean sent = notify(key, tenantCode, req.getUserId().trim(), role, text, payload,
                Boolean.TRUE.equals(req.getSkipQuiet()));
        out.put("eventKey", key);
        out.put("eventType", type);
        out.put("sent", sent);
        out.put("status", sent ? "SENT" : "SKIPPED_OR_DUPLICATE");
        return out;
    }

    /** 多事件模板：未知类型优先使用上游提供的 content/title，否则给通用提醒。 */
    static String templateMessage(String type, ProactiveEventRequest req, String role) {
        String orderId = req.getOrderId() == null ? "-" : req.getOrderId();
        String amount = req.getAmount() == null ? "" : ("（¥" + yuan(req.getAmount()) + "）");
        String reason = req.getReason() == null || req.getReason().isBlank() ? "" : "，原因：" + req.getReason();
        if (type.contains("expire") || type.contains("expired") || type.contains("超时")) {
            return "【主动服务】检测到您的打车订单 " + orderId + " 因超时无人接单已关闭。"
                    + "如仍需用车请重新下单；有疑问可直接回复本会话，或点击「转人工」。";
        }
        if (type.contains("refund")) {
            return "【主动服务】您的订单 " + orderId + " 退款" + amount + "已退回钱包余额，请查收。"
                    + "如未收到或有疑问可直接回复本会话。";
        }
        if (type.contains("payment") || type.contains("pay")) {
            if (type.contains("fail")) {
                return "【主动服务】检测到您的支付单 " + (req.getBizId() == null ? orderId : req.getBizId())
                        + "（订单 " + orderId + "）支付失败" + reason + "。可更换支付方式重试；"
                        + "有疑问可直接回复本会话，或点击「转人工」。";
            }
            if (type.contains("pending")) {
                return "【主动服务】您的订单 " + orderId + " 支付尚未完成" + amount
                        + "，请尽快在订单页完成支付；如遇问题可直接回复本会话。";
            }
        }
        if (type.contains("ticket")) {
            if (req.getContent() != null && !req.getContent().isBlank()) {
                return "【主动服务】" + req.getContent().trim();
            }
            return "【主动服务】您的工单 " + (req.getBizId() == null ? orderId : req.getBizId())
                    + " 状态有更新" + reason + "，可在工单详情查看进展。";
        }
        if (type.contains("inactive") || type.contains("recall") || type.contains("沉默")) {
            if (req.getContent() != null && !req.getContent().isBlank()) {
                return "【主动服务】" + req.getContent().trim();
            }
            return "【主动服务】好久不见，您的钱包与订单有任何疑问都可以直接回复本会话，智能助手随时为您服务。";
        }
        if (req.getContent() != null && !req.getContent().isBlank()) {
            String title = req.getTitle() == null || req.getTitle().isBlank() ? "" : req.getTitle().trim() + "：";
            return "【主动服务】" + title + req.getContent().trim();
        }
        return "【主动服务】您有一条新的业务提醒" + (req.getTitle() == null ? "" : "：" + req.getTitle());
    }

    private static String yuan(long fen) {
        return String.format("%.2f", fen / 100.0);
    }

    /** 工单状态变更主动通知：跳过免打扰（用户强相关），仍受频控；会话缺失时静默跳过。 */
    public void notifyTicketUpdate(TicketDTO ticket, String status, String solution) {
        if (ticket == null || ticket.getSessionId() == null || ticket.getUserId() == null) {
            return;
        }
        try {
            SessionDTO s = sessions.selectById(ticket.getSessionId());
            if (s == null) {
                return;
            }
            String text = switch (status) {
                case "PROCESSING" -> "【主动服务】您的工单 " + ticket.getId() + " 已由客服 "
                        + (ticket.getAssignee() == null ? "" : ticket.getAssignee()) + " 受理，正在处理中。";
                case "RESOLVED" -> "【主动服务】您的工单 " + ticket.getId() + " 已处理完成"
                        + (solution == null || solution.isBlank() ? "。" : "：" + solution + "。")
                        + "如有疑问可直接回复本会话。";
                case "CLOSED" -> "【主动服务】您的工单 " + ticket.getId() + " 已关闭。";
                default -> "【主动服务】您的工单 " + ticket.getId() + " 状态已更新为 " + status + "。";
            };
            String key = "ticket-updated:" + ticket.getId() + ":" + status;
            notify(key, s.getTenantCode(), ticket.getUserId(), s.getUserRole(), text, ticket.getId(), true);
        } catch (Exception e) {
            log.debug("工单状态通知失败 ticket={} status={} err={}", ticket.getId(), status, e.getMessage());
        }
    }

    private long cutoff() {
        return System.currentTimeMillis()
                - props.getProactive().getLookbackHours() * 3_600_000L;
    }
}