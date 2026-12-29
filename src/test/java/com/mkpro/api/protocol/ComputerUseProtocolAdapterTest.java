package com.mkpro.api.protocol;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mkpro.api.ApiGatewayConfig;
import com.mkpro.api.engine.ApiTurnExecutor;
import com.mkpro.api.engine.ResponseStateStore;
import com.mkpro.api.engine.SessionBridge;
import com.mkpro.api.model.CanonicalDtos;
import com.mkpro.api.model.RouteDecision;
import com.mkpro.api.model.VirtualModelRouter;
import com.mkpro.api.security.ApiAuthCorsFilter;
import com.mkpro.core.MkProContext;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit & contract tests for Phase 4 Anthropic computer_20250124 and OpenAI computer_use_preview
 * protocol bridge integration in AnthropicMessagesAdapter and OpenAiResponsesAdapter.
 */
class ComputerUseProtocolAdapterTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void testAnthropicAdapterParsesComputer20250124ToolAndBase64ToolResultImage() throws Exception {
        String fakePngB64 = Base64.getEncoder().encodeToString(new byte[]{(byte) 0x89, 'P', 'N', 'G', 1, 2, 3});
        String payload = """
                {
                  "model": "mkpro-auto:passthrough",
                  "max_tokens": 1024,
                  "tools": [
                    {
                      "type": "computer_20250124",
                      "name": "computer",
                      "display_width_px": 1280,
                      "display_height_px": 800
                    }
                  ],
                  "messages": [
                    {
                      "role": "user",
                      "content": [
                        {
                          "type": "tool_result",
                          "tool_use_id": "toolu_abc123",
                          "content": [
                            {
                              "type": "image",
                              "source": {
                                "type": "base64",
                                "media_type": "image/png",
                                "data": "%s"
                              }
                            }
                          ]
                        }
                      ]
                    }
                  ]
                }
                """.formatted(fakePngB64);

        JsonNode root = MAPPER.readTree(payload);
        CanonicalDtos.CanonicalTurnRequest req = AnthropicMessagesAdapter.parseRequest(root, null);

        // Tool schema synthesized (not empty "{}")
        assertEquals(1, req.tools().size());
        CanonicalDtos.ClientToolDefinition tool = req.tools().get(0);
        assertEquals("computer", tool.name());
        assertTrue(tool.parametersJson().contains("left_click"));
        assertTrue(tool.parametersJson().contains("coordinate"));

        // tool_result image preserved as MediaBlob
        assertEquals(1, req.messages().size());
        CanonicalDtos.CanonicalMessage msg = req.messages().get(0);
        assertEquals("tool", msg.role());
        assertEquals("toolu_abc123", msg.toolCallId());
        assertEquals(1, msg.mediaBlobs().size());
        assertEquals("image/png", msg.mediaBlobs().get(0).mimeType());
        assertEquals(7, msg.mediaBlobs().get(0).data().length);
    }

    @Test
    void testOpenAiResponsesAdapterParsesComputerUsePreviewAndComputerCallOutput() throws Exception {
        String fakePngB64 = Base64.getEncoder().encodeToString(new byte[]{(byte) 0x89, 'P', 'N', 'G', 9, 8, 7});
        String payload = """
                {
                  "model": "mkpro-auto:passthrough",
                  "tools": [
                    {
                      "type": "computer_use_preview",
                      "display_width": 1280,
                      "display_height": 800,
                      "environment": "linux"
                    }
                  ],
                  "input": [
                    {
                      "type": "computer_call_output",
                      "call_id": "call_cu_99",
                      "output": {
                        "type": "computer_screenshot",
                        "image_url": "data:image/png;base64,%s"
                      }
                    }
                  ]
                }
                """.formatted(fakePngB64);

        JsonNode root = MAPPER.readTree(payload);
        CanonicalDtos.CanonicalTurnRequest req = OpenAiResponsesAdapter.parseRequest(root, null, new ResponseStateStore());

        assertEquals(1, req.tools().size());
        CanonicalDtos.ClientToolDefinition tool = req.tools().get(0);
        assertEquals("computer_use_preview", tool.name());
        assertTrue(tool.parametersJson().contains("keypress"));
        assertTrue(tool.parametersJson().contains("scroll_y"));

        assertEquals(1, req.messages().size());
        CanonicalDtos.CanonicalMessage msg = req.messages().get(0);
        assertEquals("tool", msg.role());
        assertEquals("call_cu_99", msg.toolCallId());
        assertEquals(1, msg.mediaBlobs().size());
        assertEquals("image/png", msg.mediaBlobs().get(0).mimeType());
        assertEquals(7, msg.mediaBlobs().get(0).data().length);
    }

    @Test
    void testOpenAiResponsesEmitsComputerCallItemInSyncAndSseResponses() throws Exception {
        ApiGatewayConfig cfg = ApiGatewayConfig.builder()
                .host("127.0.0.1")
                .port(0)
                .build();

        CanonicalDtos.ToolCallYield yield = new CanonicalDtos.ToolCallYield(
                "call_cu_1",
                "computer_use_preview",
                "{\"type\":\"click\",\"x\":640,\"y\":400,\"button\":\"left\"}"
        );

        RouteDecision decision = new RouteDecision(
                RouteDecision.TargetKind.HYBRID_PASSTHROUGH,
                "Coder",
                ApiGatewayConfig.GatewayMode.HYBRID_PASSTHROUGH,
                "mkpro-auto:passthrough",
                "test"
        );

        ResponseStateStore store = new ResponseStateStore();
        ApiTurnExecutor stub = new ApiTurnExecutor(new MkProContext(), cfg, new VirtualModelRouter(), new SessionBridge(store)) {
            @Override
            public boolean isReady() {
                return true;
            }

            @Override
            public TurnResult executeBlocking(CanonicalDtos.CanonicalTurnRequest request) {
                return new TurnResult(
                        "req-1", "sess-1", decision, "", null,
                        List.of(yield), "tool_calls", CanonicalDtos.UsageRollup.ZERO,
                        0, null, null
                );
            }

            @Override
            public RouteDecision executeStreaming(CanonicalDtos.CanonicalTurnRequest request,
                                                  Consumer<CanonicalDtos.TurnStreamEvent> sink,
                                                  TurnCancellation cancellation,
                                                  AtomicReference<String> sessionIdOut) {
                sessionIdOut.set("sess-1");
                sink.accept(CanonicalDtos.TurnStreamEvent.toolCallYield(yield));
                sink.accept(CanonicalDtos.TurnStreamEvent.completed("tool_calls", CanonicalDtos.UsageRollup.ZERO));
                return decision;
            }
        };

        OpenAiResponsesAdapter adapter = new OpenAiResponsesAdapter(stub, store, new ApiAuthCorsFilter(cfg), cfg);
        HttpServer httpServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = httpServer.getAddress().getPort();
        httpServer.createContext("/v1/responses", exchange -> adapter.handle(exchange, exchange.getRequestURI().getPath()));
        var exec = Executors.newVirtualThreadPerTaskExecutor();
        httpServer.setExecutor(exec);
        httpServer.start();
        try {
            HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
            String baseBody = """
                    {
                      "model": "mkpro-auto:passthrough",
                      "tools": [{"type":"computer_use_preview","display_width":1280,"display_height":800,"environment":"linux"}],
                      "input": "Click the center of the screen"
                    }
                    """;

            // 1. Sync response
            HttpResponse<String> syncResp = client.send(
                    HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/v1/responses"))
                            .header("Content-Type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofString(baseBody))
                            .build(),
                    HttpResponse.BodyHandlers.ofString()
            );
            assertEquals(200, syncResp.statusCode(), syncResp.body());
            JsonNode syncJson = MAPPER.readTree(syncResp.body());
            JsonNode outputItem = syncJson.path("output").get(0);
            assertEquals("computer_call", outputItem.path("type").asText());
            assertEquals("call_cu_1", outputItem.path("call_id").asText());
            assertEquals("completed", outputItem.path("status").asText());
            assertTrue(outputItem.path("pending_safety_checks").isArray());
            assertEquals("click", outputItem.path("action").path("type").asText());
            assertEquals(640, outputItem.path("action").path("x").asInt());

            // 2. SSE streaming response
            String streamBody = """
                    {
                      "model": "mkpro-auto:passthrough",
                      "stream": true,
                      "tools": [{"type":"computer_use_preview","display_width":1280,"display_height":800,"environment":"linux"}],
                      "input": "Click the center of the screen"
                    }
                    """;
            HttpResponse<String> sseResp = client.send(
                    HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/v1/responses"))
                            .header("Content-Type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofString(streamBody))
                            .build(),
                    HttpResponse.BodyHandlers.ofString()
            );
            assertEquals(200, sseResp.statusCode(), sseResp.body());
            String sseText = sseResp.body();
            assertTrue(sseText.contains("\"type\":\"computer_call\""), "SSE output should emit computer_call item: " + sseText);
            assertTrue(sseText.contains("\"call_id\":\"call_cu_1\""), sseText);
            assertTrue(sseText.contains("\"pending_safety_checks\":[]"), sseText);
            assertTrue(sseText.contains("event: response.completed"), sseText);
        } finally {
            httpServer.stop(0);
            exec.shutdownNow();
        }
    }
}
