package com.qoder.cs.facade.request;

import lombok.Data;

/** 开放事件接入请求（上游业务事件 → 主动服务推送）；eventKey 幂等，缺省按类型+用户+业务号派生。 */
@Data
public class ProactiveEventRequest {
    private String eventKey;
    /** ride.expired / ride.refund.arrived / payment.failed / payment.pending / ticket.updated / user.inactive / custom */
    private String eventType;
    private String userId;
    private String userRole;
    private String orderId;
    private String bizId;
    /** 金额（分），用于模板换算为元 */
    private Long amount;
    private String reason;
    private String title;
    private String content;
    private Boolean skipQuiet;
}
