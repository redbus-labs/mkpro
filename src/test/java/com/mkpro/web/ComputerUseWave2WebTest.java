package com.mkpro.web;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.mkpro.events.MkProEvent;
import com.mkpro.events.WebSocketSink;
import com.mkpro.infra.computer.VmDesktopSandbox;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for Wave 2 /api/computer/* CSRF/Origin/Bearer hardening and WebSocketSink real-time events.
 */
class ComputerUseWave2WebTest {

    @Test
    void testComputerMutationAuthCsrfOriginBearerAndLoopback() {
        String csrf = "csrf-secret-uuid-123";
        String apiKey = "mkpro-api-key-999";

        // Cross-site Origin rejected regardless of loopback or CSRF
        Optional<String> crossSite = RestApiHandler.validateComputerMutationAuth(
                "https://evil.example.com", "localhost:8080", 8080, true, csrf, csrf, null, null, apiKey);
        assertTrue(crossSite.isPresent());
        assertTrue(crossSite.get().contains("cross-site Origin"));

        // Null Origin rejected
        assertTrue(RestApiHandler.validateComputerMutationAuth(
                "null", "localhost:8080", 8080, true, null, csrf, null, null, apiKey).isPresent());

        // Same-origin with valid CSRF token -> allowed
        assertTrue(RestApiHandler.validateComputerMutationAuth(
                "http://localhost:8080", "localhost:8080", 8080, false, csrf, csrf, null, null, apiKey).isEmpty());

        // Non-loopback with valid Bearer token -> allowed
        assertTrue(RestApiHandler.validateComputerMutationAuth(
                null, "10.0.0.5:8080", 8080, false, null, csrf, "Bearer " + apiKey, null, apiKey).isEmpty());

        // Non-loopback with valid x-api-key -> allowed
        assertTrue(RestApiHandler.validateComputerMutationAuth(
                null, "10.0.0.5:8080", 8080, false, null, csrf, null, apiKey, apiKey).isEmpty());

        // Loopback with no Origin (curl / CLI / local tests) -> allowed
        assertTrue(RestApiHandler.validateComputerMutationAuth(
                null, "127.0.0.1:8080", 8080, true, null, csrf, null, null, apiKey).isEmpty());

        // Non-loopback with no CSRF and no API key -> rejected
        assertTrue(RestApiHandler.validateComputerMutationAuth(
                null, "10.0.0.5:8080", 8080, false, null, csrf, null, null, apiKey).isPresent());
    }

    @Test
    void testWebSocketSinkBroadcastsComputerEvents() {
        List<ObjectNode> captured = new ArrayList<>();
        WebChatServer stubServer = new WebChatServer(18080) {
            @Override
            public void broadcast(ObjectNode message) {
                captured.add(message);
            }
        };
        assertNotNull(stubServer.getCsrfToken());
        assertFalse(stubServer.getCsrfToken().isBlank());

        WebSocketSink sink = new WebSocketSink(stubServer);

        VmDesktopSandbox.INSTANCE.setLastFrame("ZmFrZWZyYW1l", "/tmp/frame.png", "click(500,500)");
        sink.onEvent(MkProEvent.computerFrame("vm", "ssh_x11", "/tmp/frame.png", "click(500,500)", 1280, 800, 4.25));
        sink.onEvent(MkProEvent.computerControlState("PAUSED", "Operator paused"));
        sink.onEvent(MkProEvent.computerActionProposal("cu-123", "LOCAL_SUPERVISED", "local", "click", "500,500"));
        sink.onEvent(MkProEvent.computerActionApproved("cu-123", "click"));
        sink.onEvent(MkProEvent.computerActionRejected("cu-456", "type", "timeout"));

        assertEquals(5, captured.size());

        ObjectNode frameMsg = captured.get(0);
        assertEquals("computer_frame", frameMsg.path("type").asText());
        assertEquals("ZmFrZWZyYW1l", frameMsg.path("frame_base64").asText());
        assertEquals("click(500,500)", frameMsg.path("action").asText());
        assertEquals(4.25, frameMsg.path("diff_percent").asDouble(), 0.01);

        ObjectNode stateMsg = captured.get(1);
        assertEquals("computer_control_state", stateMsg.path("type").asText());
        assertEquals("Operator paused", stateMsg.path("reason").asText());
        assertTrue(stateMsg.has("tripped"));
        assertTrue(stateMsg.has("paused"));
        assertTrue(stateMsg.has("mode"));

        ObjectNode propMsg = captured.get(2);
        assertEquals("computer_action_proposal", propMsg.path("type").asText());
        assertEquals("cu-123", propMsg.path("id").asText());
        assertEquals("click(500,500)", propMsg.path("summary").asText());

        ObjectNode appMsg = captured.get(3);
        assertEquals("computer_action_approved", appMsg.path("type").asText());
        assertEquals("approved", appMsg.path("resolution").asText());

        ObjectNode rejMsg = captured.get(4);
        assertEquals("computer_action_rejected", rejMsg.path("type").asText());
        assertEquals("rejected", rejMsg.path("resolution").asText());
        assertEquals("timeout", rejMsg.path("reason").asText());
    }
}
