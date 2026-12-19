package com.qoder.cs.core.chat;

import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/** 会话级 SSE 推送（token/tool/message/done）。POST 同步返回为准，SSE 仅增强体验。 */
@Slf4j
@Component
public class SseHub {

    /** 单会话允许多条 SSE 连接（多标签页/重连重叠），互不顶掉；发送时逐条投递，失败单独摘除。 */
    private final Map<String, List<SseEmitter>> emitters = new ConcurrentHashMap<>();
    private final ObjectMapper json;

    public SseHub(ObjectMapper json) {
        this.json = json;
    }

    public SseEmitter register(String sessionId) {
        SseEmitter emitter = new SseEmitter(600_000L);
        emitters.computeIfAbsent(sessionId, k -> new CopyOnWriteArrayList<>()).add(emitter);
        emitter.onCompletion(() -> remove(sessionId, emitter));
        emitter.onTimeout(() -> remove(sessionId, emitter));
        emitter.onError(e -> remove(sessionId, emitter));
        sendTo(emitter, "hello", Map.of("sessionId", sessionId));
        return emitter;
    }

    private void remove(String sessionId, SseEmitter emitter) {
        List<SseEmitter> list = emitters.get(sessionId);
        if (list != null) {
            list.remove(emitter);
            if (list.isEmpty()) {
                emitters.remove(sessionId, list);
            }
        }
    }

    /** 当前活跃 SSE 连接数（metrics 用）。 */
    public int activeCount() {
        int n = 0;
        for (List<SseEmitter> list : emitters.values()) {
            n += list.size();
        }
        return n;
    }

    public void send(String sessionId, String event, Object data) {
        List<SseEmitter> list = emitters.get(sessionId);
        if (list == null || list.isEmpty()) {
            return;
        }
        String payload;
        try {
            payload = json.writeValueAsString(data);
        } catch (Exception e) {
            log.debug("SSE 序列化失败 session={} event={}: {}", sessionId, event, e.getMessage());
            return;
        }
        for (SseEmitter emitter : list) {
            sendPayload(sessionId, emitter, event, payload);
        }
    }

    private void sendTo(SseEmitter emitter, String event, Object data) {
        try {
            emitter.send(SseEmitter.event().name(event).data(json.writeValueAsString(data)));
        } catch (Exception ignored) {
            // hello 发送失败：连接立即可由 onError/onCompletion 清理
        }
    }

    private void sendPayload(String sessionId, SseEmitter emitter, String event, String payload) {
        try {
            emitter.send(SseEmitter.event().name(event).data(payload));
        } catch (Exception e) {
            remove(sessionId, emitter);
            try {
                emitter.complete();
            } catch (Exception ignored) {
                // 连接已断，忽略
            }
        }
    }
}
