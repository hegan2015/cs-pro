package com.qoder.cs.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.qoder.cs.core.biz.RideClient;
import com.qoder.cs.core.biz.ToolService;
import com.qoder.cs.facade.dto.SessionDTO;
import com.qoder.cs.kb.vector.VectorIndex;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

@SpringBootTest(classes = TestApp.class)
class ToolServiceTest {

    @Autowired
    ToolService tools;
    @MockBean
    VectorIndex vector;
    @MockBean
    RideClient ride;

    private final ObjectMapper json = new ObjectMapper();

    private SessionDTO session(String role, String userId) {
        SessionDTO s = new SessionDTO();
        s.setId("S-TOOL-" + UUID.randomUUID().toString().substring(0, 8));
        s.setUserRole(role);
        s.setUserId(userId);
        s.setTenantCode("ride-pro");
        return s;
    }

    private String uid() {
        return "UT-TOOL-" + UUID.randomUUID().toString().substring(0, 8);
    }

    @Test
    void specsIncludeSearchKbAndDraftForAllRoles() {
        List<String> passenger = tools.specsFor(session("PASSENGER", uid())).stream()
                .map(t -> t.getName()).toList();
        assertTrue(passenger.containsAll(List.of("search_kb", "create_ticket", "query_ride_order", "list_ride_orders")));
        List<String> merchant = tools.specsFor(session("MERCHANT", uid())).stream()
                .map(t -> t.getName()).toList();
        assertTrue(merchant.containsAll(List.of("search_kb", "create_ticket")));
    }

    @Test
    void searchKbToolReturnsRankedHits() throws Exception {
        String out = tools.execute(session("PASSENGER", uid()), "search_kb",
                "{\"query\":\"打车怎么计价\",\"topK\":2}");
        JsonNode root = json.readTree(out);
        assertTrue(root.path("hits").isArray());
        assertTrue(root.path("hits").size() >= 1);
        String all = root.path("hits").toString();
        assertTrue(all.contains("计价") || all.contains("起步价"));
        assertTrue(root.path("hits").get(0).has("rerankScore"));
    }

    @Test
    void missingRequiredParamReturnsNeedParamWithoutUpstreamCall() throws Exception {
        reset(ride);
        String out = tools.execute(session("PASSENGER", uid()), "query_ride_order", "{}");
        JsonNode root = json.readTree(out);
        assertEquals("orderId", root.path("needParam").asText());
        assertTrue(root.path("error").asText().contains("缺少参数"));
        verifyNoInteractions(ride);
    }

    @Test
    void transientFailureRetriedThenCached() throws Exception {
        reset(ride);
        String user = uid();
        when(ride.get(anyString()))
                .thenThrow(new RuntimeException("connect timeout"))
                .thenReturn(json.readTree("{\"items\":[{\"id\":\"O-UT-1\"}]}"));
        SessionDTO s = session("PASSENGER", user);
        String first = tools.execute(s, "list_ride_orders", "{\"status\":\"COMPLETED\"}");
        assertTrue(first.contains("O-UT-1"));
        verify(ride, times(2)).get(anyString());

        String second = tools.execute(s, "list_ride_orders", "{\"status\":\"COMPLETED\"}");
        assertEquals(first, second);
        verify(ride, times(2)).get(anyString()); // 短 TTL 缓存命中，不再打上游
    }

    @Test
    void bizErrorNotRetriedAndFailureNotCached() throws Exception {
        reset(ride);
        String user = uid();
        when(ride.get(anyString()))
                .thenReturn(json.readTree("{\"id\":\"O999\",\"passengerId\":\"SOMEONE-ELSE\"}"));
        SessionDTO s = session("PASSENGER", user);
        String denied = tools.execute(s, "query_ride_order", "{\"orderId\":\"O999\"}");
        assertTrue(denied.contains("error"));
        verify(ride, times(1)).get(anyString()); // 业务异常（越权）不重试

        reset(ride);
        when(ride.get(anyString())).thenThrow(new RuntimeException("boom"));
        String fail1 = tools.execute(s, "query_wallet", "{}");
        assertTrue(fail1.contains("error"));
        verify(ride, times(2)).get(anyString()); // 瞬时异常重试 1 次
        String fail2 = tools.execute(s, "query_wallet", "{}");
        assertTrue(fail2.contains("error"));
        verify(ride, times(4)).get(anyString()); // 失败结果不缓存
    }
}
