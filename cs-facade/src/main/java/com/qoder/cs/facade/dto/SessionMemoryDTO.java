package com.qoder.cs.facade.dto;

import lombok.Data;

@Data
public class SessionMemoryDTO {
    private String id;
    /** 会话级记忆用 sessionId；跨会话画像用 U:{tenant}:{userId} */
    private String scopeKey;
    private String userId;
    private String tenantCode;
    /** FACT / STATE / SUMMARY / HANDOFF / PROFILE */
    private String kind;
    private String content;
    private Long createdAt;
    private Long updatedAt;
}
