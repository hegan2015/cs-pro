package com.qoder.cs.llm;

import com.qoder.cs.llm.LlmModel.ChatMessage;
import org.junit.jupiter.api.Test;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class LlmClientTest {

    @Test
    void unconfiguredClientIsUnavailable() {
        LlmProperties props = new LlmProperties();
        LlmClient client = new LlmClient(props);
        assertFalse(client.available());
        assertThrows(LlmException.class,
                () -> client.chat(List.of(ChatMessage.user("hi")), null, null));
    }

    @Test
    void configuredWhenApiKeyPresent() {
        LlmProperties props = new LlmProperties();
        props.setApiKey("sk-test");
        assertTrue(props.configured());
        assertTrue(new LlmClient(props).available());
    }

    @Test
    void modelOverrideRoutesSmallModelOnSameEndpoint() throws Exception {
        AtomicReference<String> captured = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat/completions", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            captured.set(body);
            byte[] resp = ("{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"ok\"},"
                    + "\"finish_reason\":\"stop\"}],\"usage\":{\"prompt_tokens\":3,\"completion_tokens\":1}}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, resp.length);
            exchange.getResponseBody().write(resp);
            exchange.close();
        });
        server.start();
        try {
            LlmProperties props = new LlmProperties();
            props.setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort());
            props.setApiKey("sk-test");
            props.setModel("default-model");
            LlmClient client = new LlmClient(props);

            var r1 = client.chat(List.of(ChatMessage.user("打车怎么计价")), null, null, 64, "small-model");
            assertEquals("ok", r1.getContent());
            assertEquals("small-model", r1.getModel());
            assertTrue(captured.get().contains("\"model\":\"small-model\""));

            var r2 = client.chat(List.of(ChatMessage.user("帮我查订单 O1")), null, null);
            assertEquals("default-model", r2.getModel());
            assertTrue(captured.get().contains("\"model\":\"default-model\""));
        } finally {
            server.stop(0);
        }
    }
}