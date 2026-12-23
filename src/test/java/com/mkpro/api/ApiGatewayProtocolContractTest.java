package com.mkpro.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mkpro.api.engine.ApiTurnExecutor;
import com.mkpro.api.engine.ResponseStateStore;
import com.mkpro.api.engine.SessionBridge;
import com.mkpro.api.model.CanonicalDtos;
import com.mkpro.api.model.RouteDecision;
import com.mkpro.api.model.VirtualModelRouter;
import com.mkpro.core.MkProContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;

/**
 * End-to-end HTTP protocol contract tests running a real embedded {@link ApiGatewayServer}
 * on a free ephemeral localhost port with Java's {@link HttpClient} against a stubbed
 * {@link ApiTurnExecutor}.
 */
class ApiGatewayProtocolContractTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String TEST_API_KEY = "mkpro-test-secret-key-987654";

    private StubApiTurnExecutor stubExecutor;
    private ApiGatewayServer server;
    private HttpClient http;
    private String baseUrl;

    private record SseFrame(String event, String rawData, JsonNode json) {}

    @FunctionalInterface
    interface StreamHandler {
        RouteDecision handle(CanonicalDtos.CanonicalTurnRequest request,
                             Consumer<CanonicalDtos.TurnStreamEvent> sink,
                             ApiTurnExecutor.TurnCancellation cancellation,
                             AtomicReference<String> sessionIdOut);
    }

    /**
     * Lightweight deterministic stub subclass of {@link ApiTurnExecutor} — avoids bytecode
     * instrumentation and records exact invocation counts and payloads.
     */
    static final class StubApiTurnExecutor extends ApiTurnExecutor {
        final AtomicInteger blockingCalls = new AtomicInteger(0);
        final AtomicInteger streamingCalls = new AtomicInteger(0);
        final AtomicReference<CanonicalDtos.CanonicalTurnRequest> lastRequest = new AtomicReference<>();

        volatile Function<CanonicalDtos.CanonicalTurnRequest, TurnResult> blockingHandler;
        volatile StreamHandler streamingHandler;
        volatile boolean ready = true;
        volatile StreamAdmission forcedAdmission = null;

        StubApiTurnExecutor(MkProContext context, ApiGatewayConfig config) {
            super(context, config, new VirtualModelRouter(), new SessionBridge(new ResponseStateStore()));
        }

        @Override
        public boolean isReady() {
            return ready;
        }

        @Override
        public StreamAdmission tryAdmitStream() {
            StreamAdmission forced = this.forcedAdmission;
            if (forced != null) {
                return forced;
            }
            return super.tryAdmitStream();
        }

        @Override
        public TurnResult executeBlocking(CanonicalDtos.CanonicalTurnRequest request) {
            blockingCalls.incrementAndGet();
            lastRequest.set(request);
            Function<CanonicalDtos.CanonicalTurnRequest, TurnResult> handler = this.blockingHandler;
            if (handler == null) {
                throw new AssertionError("Unexpected executeBlocking call with no stub configured");
            }
            return handler.apply(request);
        }

        @Override
        public RouteDecision executeStreaming(CanonicalDtos.CanonicalTurnRequest request,
                                              Consumer<CanonicalDtos.TurnStreamEvent> sink,
                                              TurnCancellation cancellation) {
            return executeStreaming(request, sink, cancellation, new AtomicReference<>());
        }

        @Override
        public RouteDecision executeStreaming(CanonicalDtos.CanonicalTurnRequest request,
                                              Consumer<CanonicalDtos.TurnStreamEvent> sink,
                                              TurnCancellation cancellation,
                                              AtomicReference<String> sessionIdOut) {
            streamingCalls.incrementAndGet();
            lastRequest.set(request);
            StreamHandler handler = this.streamingHandler;
            if (handler == null) {
                throw new AssertionError("Unexpected executeStreaming call with no stub configured");
            }
            return handler.handle(request, sink, cancellation,
                    sessionIdOut != null ? sessionIdOut : new AtomicReference<>());
        }
    }

    @BeforeEach
    void setUp() throws Exception {
        int port = findFreePort();
        ApiGatewayConfig config = ApiGatewayConfig.builder()
                .host("127.0.0.1")
                .port(port)
                .apiKey(TEST_API_KEY)
                .heartbeatSec(60)
                .build();

        MkProContext ctx = new MkProContext();
        stubExecutor = new StubApiTurnExecutor(ctx, config);
        server = new ApiGatewayServer(ctx, config, stubExecutor);
        server.start();

        baseUrl = "http://127.0.0.1:" + port;
        http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .build();
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop();
        }
    }

    private static int findFreePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            socket.setReuseAddress(true);
            return socket.getLocalPort();
        }
    }

    private HttpResponse<String> get(String path, String... headerPairs) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + path))
                .timeout(Duration.ofSeconds(10))
                .GET();
        for (int i = 0; i + 1 < headerPairs.length; i += 2) {
            b.header(headerPairs[i], headerPairs[i + 1]);
        }
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> postJson(String path, String body, String... headerPairs) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + path))
                .timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body));
        for (int i = 0; i + 1 < headerPairs.length; i += 2) {
            b.header(headerPairs[i], headerPairs[i + 1]);
        }
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static List<String> parseUnnamedSseDataLines(String body) {
        List<String> frames = new ArrayList<>();
        String normalized = body.replace("\r\n", "\n");
        for (String line : normalized.split("\n")) {
            if (line.startsWith("data: ")) {
                frames.add(line.substring("data: ".length()));
            }
        }
        return frames;
    }

    private static List<SseFrame> parseNamedSseEvents(String body) throws Exception {
        List<SseFrame> frames = new ArrayList<>();
        String normalized = body.replace("\r\n", "\n");
        String[] blocks = normalized.split("\n\n");
        for (String block : blocks) {
            if (block.isBlank()) continue;
            String eventName = null;
            StringBuilder dataBuf = new StringBuilder();
            for (String line : block.split("\n")) {
                if (line.startsWith(":")) {
                    continue; // SSE comment heartbeat
                } else if (line.startsWith("event:")) {
                    eventName = line.substring("event:".length()).trim();
                } else if (line.startsWith("data:")) {
                    if (!dataBuf.isEmpty()) dataBuf.append("\n");
                    dataBuf.append(line.substring("data:".length()).trim());
                }
            }
            if (eventName != null && !dataBuf.isEmpty() && !"ping".equals(eventName)) {
                String raw = dataBuf.toString();
                JsonNode parsed = MAPPER.readTree(raw);
                frames.add(new SseFrame(eventName, raw, parsed));
            }
        }
        return frames;
    }

    // =========================================================================
    // 1. Auth & CORS
    // =========================================================================

    @Nested
    @DisplayName("Auth & CORS")
    class AuthAndCorsTests {

        @Test
        @DisplayName("OPTIONS /v1/chat/completions returns 204 with full CORS headers")
        void corsPreflightOptionsReturns204() throws Exception {
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(baseUrl + "/v1/chat/completions"))
                    .method("OPTIONS", HttpRequest.BodyPublishers.noBody())
                    .build();

            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());

            assertEquals(204, resp.statusCode());
            assertEquals("*", resp.headers().firstValue("Access-Control-Allow-Origin").orElse(""));
            String methods = resp.headers().firstValue("Access-Control-Allow-Methods").orElse("");
            assertTrue(methods.contains("GET") && methods.contains("POST") && methods.contains("OPTIONS"));
            String allowHeaders = resp.headers().firstValue("Access-Control-Allow-Headers").orElse("");
            assertTrue(allowHeaders.contains("Authorization"));
            assertTrue(allowHeaders.contains("x-api-key"));
            assertTrue(allowHeaders.contains("anthropic-version"));
        }

        @Test
        @DisplayName("Unauthorized requests return 401 with protocol-matched OpenAI and Anthropic error envelopes")
        void unauthorizedReturns401WithProtocolErrorEnvelopes() throws Exception {
            // OpenAI /v1/chat/completions without key -> OpenAI 401 envelope
            HttpResponse<String> openAiNoKey = postJson("/v1/chat/completions",
                    "{\"model\":\"mkpro-auto\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}");
            assertEquals(401, openAiNoKey.statusCode());
            JsonNode openAiErr = MAPPER.readTree(openAiNoKey.body());
            assertTrue(openAiErr.has("error"));
            assertEquals("authentication_error", openAiErr.path("error").path("type").asText());
            assertEquals("invalid_api_key", openAiErr.path("error").path("code").asText());

            // OpenAI /v1/chat/completions with wrong key -> 401
            HttpResponse<String> openAiWrongKey = postJson("/v1/chat/completions",
                    "{\"model\":\"mkpro-auto\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}",
                    "Authorization", "Bearer wrong-key");
            assertEquals(401, openAiWrongKey.statusCode());

            // Anthropic /v1/messages without key -> Anthropic 401 envelope
            HttpResponse<String> anthropicNoKey = postJson("/v1/messages",
                    "{\"model\":\"claude-sonnet-4-5\",\"max_tokens\":100,\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}");
            assertEquals(401, anthropicNoKey.statusCode());
            JsonNode anthErr = MAPPER.readTree(anthropicNoKey.body());
            assertEquals("error", anthErr.path("type").asText());
            assertEquals("authentication_error", anthErr.path("error").path("type").asText());
            assertFalse(anthErr.path("error").path("message").asText().isBlank());
        }

        @Test
        @DisplayName("Valid Authorization: Bearer <key> and x-api-key: <key> both authenticate successfully")
        void validBearerAndXApiKeySucceed() throws Exception {
            HttpResponse<String> bearerResp = get("/v1/models", "Authorization", "Bearer " + TEST_API_KEY);
            assertEquals(200, bearerResp.statusCode());

            HttpResponse<String> xApiKeyResp = get("/v1/models", "x-api-key", TEST_API_KEY);
            assertEquals(200, xApiKeyResp.statusCode());
        }
    }

    // =========================================================================
    // 2. Models / Health / Tokenize
    // =========================================================================

    @Nested
    @DisplayName("Models / Health / Tokenize")
    class ModelsHealthTokenizeTests {

        @Test
        @DisplayName("GET /v1/models lists mkpro-auto and mkpro-auto:passthrough")
        void listModelsReturnsCatalog() throws Exception {
            HttpResponse<String> resp = get("/v1/models", "Authorization", "Bearer " + TEST_API_KEY);
            assertEquals(200, resp.statusCode());

            JsonNode root = MAPPER.readTree(resp.body());
            assertEquals("list", root.path("object").asText());
            List<String> modelIds = new ArrayList<>();
            for (JsonNode item : root.path("data")) {
                assertEquals("model", item.path("object").asText());
                modelIds.add(item.path("id").asText());
            }
            assertTrue(modelIds.contains("mkpro-auto"));
            assertTrue(modelIds.contains("mkpro-auto:passthrough"));
        }

        @Test
        @DisplayName("GET /v1/models?client_version=0.174.0 returns Codex ModelsResponse catalog while GET /v1/models preserves OpenAI list")
        void listModelsSupportsCodexClientVersionDiscovery() throws Exception {
            HttpResponse<String> codexResp = get("/v1/models?client_version=0.174.0",
                    "Authorization", "Bearer " + TEST_API_KEY);
            assertEquals(200, codexResp.statusCode());

            JsonNode codexRoot = MAPPER.readTree(codexResp.body());
            assertTrue(codexRoot.path("models").isArray(), "Expected Codex 'models' array");
            assertFalse(codexRoot.has("data"), "Codex catalog should not use OpenAI 'data' wrapper");

            JsonNode mkproAuto = null;
            JsonNode mkproAutoPassthrough = null;
            for (JsonNode m : codexRoot.path("models")) {
                String slug = m.path("slug").asText();
                if ("mkpro-auto".equals(slug)) {
                    mkproAuto = m;
                } else if ("mkpro-auto:passthrough".equals(slug)) {
                    mkproAutoPassthrough = m;
                }
                if (slug.startsWith("mkpro-")) {
                    assertEquals("list", m.path("visibility").asText());
                } else {
                    assertEquals("hide", m.path("visibility").asText());
                }
                String baseInstructions = m.path("base_instructions").asText();
                assertFalse(baseInstructions.isBlank(), "Expected non-empty base_instructions for " + slug);
                assertTrue(m.path("model_messages").isObject(), "Expected model_messages object for " + slug);
                assertEquals(baseInstructions,
                        m.path("model_messages").path("instructions_template").asText(),
                        "Expected model_messages.instructions_template to match base_instructions for " + slug);
            }

            assertNotNull(mkproAuto, "Codex catalog must contain mkpro-auto");
            assertEquals("mkPro Auto", mkproAuto.path("display_name").asText());
            assertTrue(mkproAuto.path("base_instructions").asText().contains("autonomous multi-agent"));
            assertEquals(mkproAuto.path("base_instructions").asText(),
                    mkproAuto.path("model_messages").path("instructions_template").asText());
            assertEquals("list", mkproAuto.path("visibility").asText());
            assertEquals(0, mkproAuto.path("priority").asInt());
            assertTrue(mkproAuto.path("supported_in_api").asBoolean());
            assertEquals("medium", mkproAuto.path("default_reasoning_level").asText());
            assertEquals("unified_exec", mkproAuto.path("shell_type").asText());
            assertEquals("tokens", mkproAuto.path("truncation_policy").path("mode").asText());
            assertEquals(10000, mkproAuto.path("truncation_policy").path("limit").asInt());
            assertEquals(3, mkproAuto.path("supported_reasoning_levels").size());
            assertEquals("low", mkproAuto.path("supported_reasoning_levels").get(0).path("effort").asText());
            assertEquals("medium", mkproAuto.path("supported_reasoning_levels").get(1).path("effort").asText());
            assertEquals("high", mkproAuto.path("supported_reasoning_levels").get(2).path("effort").asText());
            assertEquals(2, mkproAuto.path("input_modalities").size());
            assertEquals("text", mkproAuto.path("input_modalities").get(0).asText());
            assertEquals("image", mkproAuto.path("input_modalities").get(1).asText());
            assertTrue(mkproAuto.path("context_window").asInt() > 0);
            assertEquals(95, mkproAuto.path("effective_context_window_percent").asInt());

            assertNotNull(mkproAutoPassthrough, "Codex catalog must contain mkpro-auto:passthrough");
            assertEquals("mkPro Auto (Passthrough)", mkproAutoPassthrough.path("display_name").asText());
            assertTrue(mkproAutoPassthrough.path("base_instructions").asText().contains("tool-passthrough"));
            assertEquals(mkproAutoPassthrough.path("base_instructions").asText(),
                    mkproAutoPassthrough.path("model_messages").path("instructions_template").asText());
            assertEquals("list", mkproAutoPassthrough.path("visibility").asText());
            assertEquals(1, mkproAutoPassthrough.path("priority").asInt());

            // Without client_version, standard OpenAI/vLLM list format must be preserved
            HttpResponse<String> openAiResp = get("/v1/models",
                    "Authorization", "Bearer " + TEST_API_KEY);
            assertEquals(200, openAiResp.statusCode());
            JsonNode openAiRoot = MAPPER.readTree(openAiResp.body());
            assertEquals("list", openAiRoot.path("object").asText());
            assertTrue(openAiRoot.path("data").isArray());
            assertFalse(openAiRoot.has("models"));
        }

        @Test
        @DisplayName("GET /v1/models/mkpro-auto returns 200 and unknown model returns 404")
        void getModelKnownAndUnknown() throws Exception {
            HttpResponse<String> known = get("/v1/models/mkpro-auto", "Authorization", "Bearer " + TEST_API_KEY);
            assertEquals(200, known.statusCode());
            JsonNode knownJson = MAPPER.readTree(known.body());
            assertEquals("mkpro-auto", knownJson.path("id").asText());
            assertEquals("model", knownJson.path("object").asText());

            HttpResponse<String> unknown = get("/v1/models/does-not-exist-model-xyz",
                    "Authorization", "Bearer " + TEST_API_KEY);
            assertEquals(404, unknown.statusCode());
            JsonNode errJson = MAPPER.readTree(unknown.body());
            assertEquals("not_found_error", errJson.path("error").path("type").asText());
            assertEquals("model_not_found", errJson.path("error").path("code").asText());
        }

        @Test
        @DisplayName("GET /health returns 200 with status ok")
        void healthEndpointReturnsOk() throws Exception {
            HttpResponse<String> resp = get("/health");
            assertEquals(200, resp.statusCode());
            JsonNode json = MAPPER.readTree(resp.body());
            assertEquals("ok", json.path("status").asText());
            assertTrue(json.path("models").asInt() >= 2);
            assertEquals(8, json.path("max_concurrent_turns").asInt());
        }

        @Test
        @DisplayName("POST /tokenize returns token count and matching tokens array")
        void tokenizeEndpointReturnsCountAndTokens() throws Exception {
            HttpResponse<String> resp = postJson("/tokenize",
                    "{\"prompt\":\"Hello mkPro API gateway!\"}",
                    "Authorization", "Bearer " + TEST_API_KEY);
            assertEquals(200, resp.statusCode());

            JsonNode json = MAPPER.readTree(resp.body());
            int count = json.path("count").asInt();
            assertTrue(count > 0);
            assertTrue(json.path("tokens").isArray());
            assertEquals(count, json.path("tokens").size());
        }
    }

    // =========================================================================
    // 3. OpenAI /v1/chat/completions
    // =========================================================================

    @Nested
    @DisplayName("OpenAI /v1/chat/completions")
    class OpenAiChatCompletionsTests {

        @Test
        @DisplayName("Non-streaming returns chat.completion with reasoning_content, content, finish_reason, and usage")
        void nonStreamingChatCompletion() throws Exception {
            RouteDecision decision = new RouteDecision(
                    RouteDecision.TargetKind.COORDINATOR, "Coordinator",
                    ApiGatewayConfig.GatewayMode.AUTONOMOUS, "mkpro-auto", "test");
            stubExecutor.blockingHandler = req -> new ApiTurnExecutor.TurnResult(
                    "req-1", "sess-1", decision,
                    "All tests passed.",
                    "Checking build output first.",
                    "stop",
                    new CanonicalDtos.UsageRollup(120, 45, 165),
                    0, null, null
            );

            HttpResponse<String> resp = postJson("/v1/chat/completions",
                    """
                    {
                      "model": "mkpro-auto",
                      "messages": [{"role": "user", "content": "Run tests"}]
                    }
                    """,
                    "Authorization", "Bearer " + TEST_API_KEY);

            assertEquals(200, resp.statusCode());
            JsonNode json = MAPPER.readTree(resp.body());
            assertTrue(json.path("id").asText().startsWith("chatcmpl-"));
            assertEquals("chat.completion", json.path("object").asText());
            assertEquals("mkpro-auto", json.path("model").asText());

            JsonNode choice = json.path("choices").get(0);
            assertEquals("assistant", choice.path("message").path("role").asText());
            assertEquals("All tests passed.", choice.path("message").path("content").asText());
            assertEquals("Checking build output first.", choice.path("message").path("reasoning_content").asText());
            assertEquals("stop", choice.path("finish_reason").asText());

            assertEquals(120, json.path("usage").path("prompt_tokens").asLong());
            assertEquals(45, json.path("usage").path("completion_tokens").asLong());
            assertEquals(165, json.path("usage").path("total_tokens").asLong());
        }

        @Test
        @DisplayName("Streaming SSE emits reasoning_content, content, final usage chunk, and [DONE]")
        void streamingChatCompletionSseWithUsage() throws Exception {
            RouteDecision decision = new RouteDecision(
                    RouteDecision.TargetKind.COORDINATOR, "Coordinator",
                    ApiGatewayConfig.GatewayMode.AUTONOMOUS, "mkpro-auto", "test");
            stubExecutor.streamingHandler = (req, sink, cancel, sidOut) -> {
                sink.accept(CanonicalDtos.TurnStreamEvent.turnStart("Coordinator", "mkpro-auto"));
                sink.accept(CanonicalDtos.TurnStreamEvent.reasoningDelta("Thinking..."));
                sink.accept(CanonicalDtos.TurnStreamEvent.contentDelta("Hello "));
                sink.accept(CanonicalDtos.TurnStreamEvent.contentDelta("world!"));
                sink.accept(CanonicalDtos.TurnStreamEvent.completed(
                        "stop", new CanonicalDtos.UsageRollup(50, 12, 62)));
                return decision;
            };

            HttpResponse<String> resp = postJson("/v1/chat/completions",
                    """
                    {
                      "model": "mkpro-auto",
                      "stream": true,
                      "stream_options": {"include_usage": true},
                      "messages": [{"role": "user", "content": "Say hello"}]
                    }
                    """,
                    "Authorization", "Bearer " + TEST_API_KEY);

            assertEquals(200, resp.statusCode());
            assertTrue(resp.headers().firstValue("Content-Type").orElse("").contains("text/event-stream"));

            List<String> frames = parseUnnamedSseDataLines(resp.body());
            assertFalse(frames.isEmpty());
            assertEquals("[DONE]", frames.get(frames.size() - 1));

            StringBuilder reasoning = new StringBuilder();
            StringBuilder content = new StringBuilder();
            String finishReason = null;
            JsonNode usageNode = null;

            for (int i = 0; i < frames.size() - 1; i++) {
                JsonNode chunk = MAPPER.readTree(frames.get(i));
                assertEquals("chat.completion.chunk", chunk.path("object").asText());
                if (chunk.has("usage") && !chunk.get("usage").isNull()) {
                    usageNode = chunk.get("usage");
                }
                if (chunk.path("choices").size() > 0) {
                    JsonNode c = chunk.path("choices").get(0);
                    JsonNode delta = c.path("delta");
                    if (delta.has("reasoning_content")) {
                        reasoning.append(delta.get("reasoning_content").asText());
                    }
                    if (delta.has("content")) {
                        content.append(delta.get("content").asText());
                    }
                    if (c.has("finish_reason") && !c.get("finish_reason").isNull()) {
                        finishReason = c.get("finish_reason").asText();
                    }
                }
            }

            assertEquals("Thinking...", reasoning.toString());
            assertEquals("Hello world!", content.toString());
            assertEquals("stop", finishReason);
            assertNotNull(usageNode, "Final usage chunk must be emitted when include_usage=true");
            assertEquals(50, usageNode.path("prompt_tokens").asLong());
            assertEquals(12, usageNode.path("completion_tokens").asLong());
            assertEquals(62, usageNode.path("total_tokens").asLong());
        }

        @Test
        @DisplayName("Tool call yield in :passthrough mode returns tool_calls and finish_reason=tool_calls (sync and SSE)")
        void toolCallYieldSyncAndSse() throws Exception {
            CanonicalDtos.ToolCallYield yield = new CanonicalDtos.ToolCallYield(
                    "call_999", "read_file", "{\"path\":\"pom.xml\"}");
            RouteDecision decision = new RouteDecision(
                    RouteDecision.TargetKind.HYBRID_PASSTHROUGH, "Coordinator",
                    ApiGatewayConfig.GatewayMode.HYBRID_PASSTHROUGH, "mkpro-auto:passthrough", "test");

            // 1. Blocking sync
            stubExecutor.blockingHandler = req -> new ApiTurnExecutor.TurnResult(
                    "req-tc", "sess-tc", decision,
                    "", "", List.of(yield), "tool_calls",
                    new CanonicalDtos.UsageRollup(40, 15, 55),
                    0, null, null
            );

            String toolPayload = """
                    {
                      "model": "mkpro-auto:passthrough",
                      "messages": [{"role": "user", "content": "Read pom.xml"}],
                      "tools": [{
                        "type": "function",
                        "function": {
                          "name": "read_file",
                          "description": "Read a file",
                          "parameters": {"type":"object","properties":{"path":{"type":"string"}}}
                        }
                      }]
                    }
                    """;

            HttpResponse<String> syncResp = postJson("/v1/chat/completions", toolPayload,
                    "Authorization", "Bearer " + TEST_API_KEY);
            assertEquals(200, syncResp.statusCode());
            JsonNode syncJson = MAPPER.readTree(syncResp.body());
            JsonNode syncChoice = syncJson.path("choices").get(0);
            assertEquals("tool_calls", syncChoice.path("finish_reason").asText());
            JsonNode tc0 = syncChoice.path("message").path("tool_calls").get(0);
            assertEquals("call_999", tc0.path("id").asText());
            assertEquals("function", tc0.path("type").asText());
            assertEquals("read_file", tc0.path("function").path("name").asText());
            assertEquals("{\"path\":\"pom.xml\"}", tc0.path("function").path("arguments").asText());

            // 2. Streaming SSE
            stubExecutor.streamingHandler = (req, sink, cancel, sidOut) -> {
                sink.accept(CanonicalDtos.TurnStreamEvent.toolCallYield(yield));
                sink.accept(CanonicalDtos.TurnStreamEvent.completed("tool_calls",
                        new CanonicalDtos.UsageRollup(40, 15, 55)));
                return decision;
            };

            String streamToolPayload = toolPayload.replace("\"model\": \"mkpro-auto:passthrough\",",
                    "\"model\": \"mkpro-auto:passthrough\", \"stream\": true,");
            HttpResponse<String> sseResp = postJson("/v1/chat/completions", streamToolPayload,
                    "Authorization", "Bearer " + TEST_API_KEY);
            assertEquals(200, sseResp.statusCode());

            List<String> frames = parseUnnamedSseDataLines(sseResp.body());
            assertEquals("[DONE]", frames.get(frames.size() - 1));

            boolean sawToolCallDelta = false;
            String sseFinishReason = null;
            for (int i = 0; i < frames.size() - 1; i++) {
                JsonNode chunk = MAPPER.readTree(frames.get(i));
                if (chunk.path("choices").size() > 0) {
                    JsonNode c = chunk.path("choices").get(0);
                    JsonNode delta = c.path("delta");
                    if (delta.has("tool_calls")) {
                        sawToolCallDelta = true;
                        JsonNode dtc = delta.path("tool_calls").get(0);
                        assertEquals("call_999", dtc.path("id").asText());
                        assertEquals("read_file", dtc.path("function").path("name").asText());
                        assertEquals("{\"path\":\"pom.xml\"}", dtc.path("function").path("arguments").asText());
                    }
                    if (c.has("finish_reason") && !c.get("finish_reason").isNull()) {
                        sseFinishReason = c.get("finish_reason").asText();
                    }
                }
            }
            assertTrue(sawToolCallDelta, "SSE stream must emit delta.tool_calls");
            assertEquals("tool_calls", sseFinishReason);
        }

        @Test
        @DisplayName("Malformed JSON returns 400 OpenAI error envelope")
        void malformedJsonReturns400OpenAiError() throws Exception {
            HttpResponse<String> resp = postJson("/v1/chat/completions",
                    "{not valid json!!!",
                    "Authorization", "Bearer " + TEST_API_KEY);

            assertEquals(400, resp.statusCode());
            JsonNode err = MAPPER.readTree(resp.body());
            assertEquals("invalid_request_error", err.path("error").path("type").asText());
            assertEquals("invalid_json", err.path("error").path("code").asText());
        }
    }

    // =========================================================================
    // 4. OpenAI /v1/responses (Codex CLI)
    // =========================================================================

    @Nested
    @DisplayName("OpenAI /v1/responses (Codex CLI)")
    class OpenAiResponsesTests {

        @Test
        @DisplayName("Non-streaming creates resp_ response with output, output_text, usage, and GET /v1/responses/{id} retrieves it")
        void nonStreamingCreateAndGetResponse() throws Exception {
            RouteDecision decision = new RouteDecision(
                    RouteDecision.TargetKind.COORDINATOR, "Coordinator",
                    ApiGatewayConfig.GatewayMode.AUTONOMOUS, "gpt-5", "test");
            stubExecutor.blockingHandler = req -> new ApiTurnExecutor.TurnResult(
                    "req-resp-1", "sess-resp-1", decision,
                    "Refactored successfully.",
                    "Examined repository structure.",
                    "stop",
                    new CanonicalDtos.UsageRollup(200, 80, 280),
                    0, null, null
            );

            HttpResponse<String> postResp = postJson("/v1/responses",
                    """
                    {
                      "model": "gpt-5",
                      "input": "Refactor the helper utilities"
                    }
                    """,
                    "Authorization", "Bearer " + TEST_API_KEY);

            assertEquals(200, postResp.statusCode());
            JsonNode created = MAPPER.readTree(postResp.body());
            String respId = created.path("id").asText();
            assertTrue(respId.startsWith("resp_"));
            assertEquals("response", created.path("object").asText());
            assertEquals("completed", created.path("status").asText());
            assertEquals("Refactored successfully.", created.path("output_text").asText());
            assertTrue(created.path("output").isArray());
            assertEquals(2, created.path("output").size()); // reasoning + message
            assertEquals("reasoning", created.path("output").get(0).path("type").asText());
            assertEquals("message", created.path("output").get(1).path("type").asText());
            assertEquals(200, created.path("usage").path("input_tokens").asLong());
            assertEquals(80, created.path("usage").path("output_tokens").asLong());
            assertEquals(280, created.path("usage").path("total_tokens").asLong());

            // Retrieve stored response via GET /v1/responses/{id}
            HttpResponse<String> getResp = get("/v1/responses/" + respId,
                    "Authorization", "Bearer " + TEST_API_KEY);
            assertEquals(200, getResp.statusCode());
            JsonNode fetched = MAPPER.readTree(getResp.body());
            assertEquals(respId, fetched.path("id").asText());
            assertEquals("response", fetched.path("object").asText());
            assertEquals("completed", fetched.path("status").asText());
            assertEquals("Refactored successfully.", fetched.path("output_text").asText());
            assertEquals(280, fetched.path("usage").path("total_tokens").asLong());

            // Unknown response ID -> 404
            HttpResponse<String> missing = get("/v1/responses/resp_does_not_exist",
                    "Authorization", "Bearer " + TEST_API_KEY);
            assertEquals(404, missing.statusCode());
        }

        @Test
        @DisplayName("Streaming SSE emits exact typed Responses lifecycle events")
        void streamingResponsesExactTypedEvents() throws Exception {
            RouteDecision decision = new RouteDecision(
                    RouteDecision.TargetKind.COORDINATOR, "Coordinator",
                    ApiGatewayConfig.GatewayMode.AUTONOMOUS, "codex-mini", "test");
            stubExecutor.streamingHandler = (req, sink, cancel, sessionIdOut) -> {
                sessionIdOut.set("sess-codex-stream");
                sink.accept(CanonicalDtos.TurnStreamEvent.reasoningDelta("Inspecting diff..."));
                sink.accept(CanonicalDtos.TurnStreamEvent.contentDelta("Patch "));
                sink.accept(CanonicalDtos.TurnStreamEvent.contentDelta("applied."));
                sink.accept(CanonicalDtos.TurnStreamEvent.completed("stop",
                        new CanonicalDtos.UsageRollup(90, 30, 120)));
                return decision;
            };

            HttpResponse<String> resp = postJson("/v1/responses",
                    """
                    {
                      "model": "codex-mini",
                      "stream": true,
                      "input": "Apply the patch"
                    }
                    """,
                    "Authorization", "Bearer " + TEST_API_KEY);

            assertEquals(200, resp.statusCode());
            assertTrue(resp.headers().firstValue("Content-Type").orElse("").contains("text/event-stream"));

            List<SseFrame> events = parseNamedSseEvents(resp.body());
            List<String> names = events.stream().map(SseFrame::event).toList();

            assertEquals(List.of(
                    "response.created",
                    "response.in_progress",
                    "response.output_item.added",
                    "response.reasoning_summary_text.delta",
                    "response.reasoning_summary_text.done",
                    "response.output_item.done",
                    "response.output_item.added",
                    "response.content_part.added",
                    "response.output_text.delta",
                    "response.output_text.delta",
                    "response.output_text.done",
                    "response.content_part.done",
                    "response.output_item.done",
                    "response.completed"
            ), names);

            // Verify payloads of key events
            SseFrame reasoningDelta = events.get(3);
            assertEquals("Inspecting diff...", reasoningDelta.json().path("delta").asText());

            SseFrame textDone = events.get(10);
            assertEquals("Patch applied.", textDone.json().path("text").asText());

            SseFrame completed = events.get(events.size() - 1);
            assertEquals("completed", completed.json().path("response").path("status").asText());
            assertEquals("Patch applied.", completed.json().path("response").path("output_text").asText());
            assertEquals(120, completed.json().path("response").path("usage").path("total_tokens").asLong());
        }

        @Test
        @DisplayName("function_call yield emits response.function_call_arguments.delta and function_call output item")
        void streamingFunctionCallYield() throws Exception {
            CanonicalDtos.ToolCallYield yield = new CanonicalDtos.ToolCallYield(
                    "call_codex_42", "shell", "{\"command\":\"mvn test\"}");
            RouteDecision decision = new RouteDecision(
                    RouteDecision.TargetKind.HYBRID_PASSTHROUGH, "Coordinator",
                    ApiGatewayConfig.GatewayMode.HYBRID_PASSTHROUGH, "mkpro-auto:passthrough", "test");

            stubExecutor.streamingHandler = (req, sink, cancel, sidOut) -> {
                sink.accept(CanonicalDtos.TurnStreamEvent.toolCallYield(yield));
                sink.accept(CanonicalDtos.TurnStreamEvent.completed("tool_calls",
                        new CanonicalDtos.UsageRollup(60, 20, 80)));
                return decision;
            };

            HttpResponse<String> resp = postJson("/v1/responses",
                    """
                    {
                      "model": "mkpro-auto:passthrough",
                      "stream": true,
                      "input": "Run mvn test",
                      "tools": [{
                        "type": "function",
                        "name": "shell",
                        "description": "Execute shell command",
                        "parameters": {"type":"object","properties":{"command":{"type":"string"}}}
                      }]
                    }
                    """,
                    "Authorization", "Bearer " + TEST_API_KEY);

            assertEquals(200, resp.statusCode());
            List<SseFrame> events = parseNamedSseEvents(resp.body());
            List<String> names = events.stream().map(SseFrame::event).toList();

            assertTrue(names.contains("response.function_call_arguments.delta"));
            assertTrue(names.contains("response.function_call_arguments.done"));
            assertTrue(names.contains("response.completed"));

            SseFrame argsDelta = events.stream()
                    .filter(e -> "response.function_call_arguments.delta".equals(e.event()))
                    .findFirst().orElseThrow();
            assertEquals("{\"command\":\"mvn test\"}", argsDelta.json().path("delta").asText());

            SseFrame argsDone = events.stream()
                    .filter(e -> "response.function_call_arguments.done".equals(e.event()))
                    .findFirst().orElseThrow();
            assertEquals("shell", argsDone.json().path("name").asText());
            assertEquals("{\"command\":\"mvn test\"}", argsDone.json().path("arguments").asText());

            SseFrame completed = events.get(events.size() - 1);
            JsonNode outputItem = completed.json().path("response").path("output").get(0);
            assertEquals("function_call", outputItem.path("type").asText());
            assertEquals("call_codex_42", outputItem.path("call_id").asText());
            assertEquals("shell", outputItem.path("name").asText());
            assertEquals("{\"command\":\"mvn test\"}", outputItem.path("arguments").asText());
        }
    }

    // =========================================================================
    // 5. Anthropic /v1/messages & /v1/messages/count_tokens (Claude Code)
    // =========================================================================

    @Nested
    @DisplayName("Anthropic /v1/messages & /v1/messages/count_tokens (Claude Code)")
    class AnthropicMessagesTests {

        @Test
        @DisplayName("POST /v1/messages/count_tokens returns input_tokens > 0 with zero executor invocation")
        void countTokensZeroExecutorInvocation() throws Exception {
            HttpResponse<String> resp = postJson("/v1/messages/count_tokens",
                    """
                    {
                      "model": "claude-sonnet-4-5",
                      "system": "You are an expert Java engineer.",
                      "messages": [
                        {"role": "user", "content": "Explain how the API gateway routes virtual models."}
                      ]
                    }
                    """,
                    "x-api-key", TEST_API_KEY,
                    "anthropic-version", "2023-06-01");

            assertEquals(200, resp.statusCode());
            JsonNode json = MAPPER.readTree(resp.body());
            assertTrue(json.path("input_tokens").asLong() > 0, "input_tokens must be > 0");
            assertEquals(0, stubExecutor.blockingCalls.get(), "count_tokens must not invoke executeBlocking");
            assertEquals(0, stubExecutor.streamingCalls.get(), "count_tokens must not invoke executeStreaming");
        }

        @Test
        @DisplayName("Non-streaming returns msg_ message with thinking + text blocks, tool_use block, stop_reason, and usage")
        void nonStreamingAnthropicMessageAndToolUse() throws Exception {
            RouteDecision decision = new RouteDecision(
                    RouteDecision.TargetKind.COORDINATOR, "Coordinator",
                    ApiGatewayConfig.GatewayMode.AUTONOMOUS, "claude-sonnet-4-5", "test");

            // 1. Thinking + text response
            stubExecutor.blockingHandler = req -> new ApiTurnExecutor.TurnResult(
                    "req-anth-1", "sess-anth-1", decision,
                    "Here is the answer.",
                    "Step 1: analyze requirements.",
                    "stop",
                    new CanonicalDtos.UsageRollup(150, 35, 185),
                    0, null, null
            );

            HttpResponse<String> resp = postJson("/v1/messages",
                    """
                    {
                      "model": "claude-sonnet-4-5",
                      "max_tokens": 1024,
                      "messages": [{"role": "user", "content": "Explain the architecture"}]
                    }
                    """,
                    "x-api-key", TEST_API_KEY,
                    "anthropic-version", "2023-06-01");

            assertEquals(200, resp.statusCode());
            JsonNode json = MAPPER.readTree(resp.body());
            assertTrue(json.path("id").asText().startsWith("msg_"));
            assertEquals("message", json.path("type").asText());
            assertEquals("assistant", json.path("role").asText());
            assertEquals("end_turn", json.path("stop_reason").asText());
            assertEquals(150, json.path("usage").path("input_tokens").asLong());
            assertEquals(35, json.path("usage").path("output_tokens").asLong());

            JsonNode content = json.path("content");
            assertEquals(2, content.size());
            assertEquals("thinking", content.get(0).path("type").asText());
            assertEquals("Step 1: analyze requirements.", content.get(0).path("thinking").asText());
            assertEquals("text", content.get(1).path("type").asText());
            assertEquals("Here is the answer.", content.get(1).path("text").asText());

            // 2. Tool use yield response -> parsed JSON object in input & stop_reason = "tool_use"
            CanonicalDtos.ToolCallYield toolYield = new CanonicalDtos.ToolCallYield(
                    "toolu_abc789", "Read", "{\"file_path\":\"README.md\",\"limit\":50}");
            stubExecutor.blockingHandler = req -> new ApiTurnExecutor.TurnResult(
                    "req-anth-2", "sess-anth-2", decision,
                    "", "Need to read README.md first.",
                    List.of(toolYield), "tool_calls",
                    new CanonicalDtos.UsageRollup(180, 40, 220),
                    0, null, null
            );

            HttpResponse<String> toolResp = postJson("/v1/messages",
                    """
                    {
                      "model": "mkpro-auto:passthrough",
                      "max_tokens": 1024,
                      "messages": [{"role": "user", "content": "Inspect README.md"}],
                      "tools": [{
                        "name": "Read",
                        "description": "Read file contents",
                        "input_schema": {"type":"object","properties":{"file_path":{"type":"string"},"limit":{"type":"integer"}}}
                      }]
                    }
                    """,
                    "x-api-key", TEST_API_KEY,
                    "anthropic-version", "2023-06-01");

            assertEquals(200, toolResp.statusCode());
            JsonNode toolJson = MAPPER.readTree(toolResp.body());
            assertEquals("tool_use", toolJson.path("stop_reason").asText());
            JsonNode blocks = toolJson.path("content");
            assertEquals(2, blocks.size()); // thinking + tool_use (no empty text block)
            assertEquals("thinking", blocks.get(0).path("type").asText());
            JsonNode toolBlock = blocks.get(1);
            assertEquals("tool_use", toolBlock.path("type").asText());
            assertEquals("toolu_abc789", toolBlock.path("id").asText());
            assertEquals("Read", toolBlock.path("name").asText());
            assertTrue(toolBlock.path("input").isObject(), "tool_use.input must be a parsed JSON object");
            assertEquals("README.md", toolBlock.path("input").path("file_path").asText());
            assertEquals(50, toolBlock.path("input").path("limit").asInt());
        }

        @Test
        @DisplayName("Streaming SSE strictly obeys the Anthropic block state machine ordering")
        void streamingAnthropicBlockStateMachine() throws Exception {
            RouteDecision decision = new RouteDecision(
                    RouteDecision.TargetKind.COORDINATOR, "Coordinator",
                    ApiGatewayConfig.GatewayMode.AUTONOMOUS, "claude-sonnet-4-5", "test");
            stubExecutor.streamingHandler = (req, sink, cancel, sidOut) -> {
                sink.accept(CanonicalDtos.TurnStreamEvent.reasoningDelta("Analyzing code..."));
                sink.accept(CanonicalDtos.TurnStreamEvent.contentDelta("Hello "));
                sink.accept(CanonicalDtos.TurnStreamEvent.contentDelta("Claude Code!"));
                sink.accept(CanonicalDtos.TurnStreamEvent.completed(
                        "stop", new CanonicalDtos.UsageRollup(100, 42, 142)));
                return decision;
            };

            HttpResponse<String> resp = postJson("/v1/messages",
                    """
                    {
                      "model": "claude-sonnet-4-5",
                      "max_tokens": 1024,
                      "stream": true,
                      "messages": [{"role": "user", "content": "Greet me"}]
                    }
                    """,
                    "x-api-key", TEST_API_KEY,
                    "anthropic-version", "2023-06-01");

            assertEquals(200, resp.statusCode());
            assertTrue(resp.headers().firstValue("Content-Type").orElse("").contains("text/event-stream"));

            List<SseFrame> events = parseNamedSseEvents(resp.body());
            assertEquals(10, events.size(), "Expected exact 10 Anthropic SSE frames, got: "
                    + events.stream().map(SseFrame::event).toList());

            // 0: message_start
            assertEquals("message_start", events.get(0).event());
            assertTrue(events.get(0).json().path("message").path("id").asText().startsWith("msg_"));
            assertEquals("assistant", events.get(0).json().path("message").path("role").asText());

            // 1: content_block_start (index=0, thinking)
            assertEquals("content_block_start", events.get(1).event());
            assertEquals(0, events.get(1).json().path("index").asInt());
            assertEquals("thinking", events.get(1).json().path("content_block").path("type").asText());

            // 2: content_block_delta (index=0, thinking_delta)
            assertEquals("content_block_delta", events.get(2).event());
            assertEquals(0, events.get(2).json().path("index").asInt());
            assertEquals("thinking_delta", events.get(2).json().path("delta").path("type").asText());
            assertEquals("Analyzing code...", events.get(2).json().path("delta").path("thinking").asText());

            // 3: content_block_stop (index=0)
            assertEquals("content_block_stop", events.get(3).event());
            assertEquals(0, events.get(3).json().path("index").asInt());

            // 4: content_block_start (index=1, text)
            assertEquals("content_block_start", events.get(4).event());
            assertEquals(1, events.get(4).json().path("index").asInt());
            assertEquals("text", events.get(4).json().path("content_block").path("type").asText());

            // 5: content_block_delta (index=1, text_delta)
            assertEquals("content_block_delta", events.get(5).event());
            assertEquals(1, events.get(5).json().path("index").asInt());
            assertEquals("text_delta", events.get(5).json().path("delta").path("type").asText());
            assertEquals("Hello ", events.get(5).json().path("delta").path("text").asText());

            // 6: content_block_delta (index=1, text_delta)
            assertEquals("content_block_delta", events.get(6).event());
            assertEquals(1, events.get(6).json().path("index").asInt());
            assertEquals("text_delta", events.get(6).json().path("delta").path("type").asText());
            assertEquals("Claude Code!", events.get(6).json().path("delta").path("text").asText());

            // 7: content_block_stop (index=1)
            assertEquals("content_block_stop", events.get(7).event());
            assertEquals(1, events.get(7).json().path("index").asInt());

            // 8: message_delta (stop_reason=end_turn, output_tokens=42)
            assertEquals("message_delta", events.get(8).event());
            assertEquals("end_turn", events.get(8).json().path("delta").path("stop_reason").asText());
            assertEquals(42, events.get(8).json().path("usage").path("output_tokens").asLong());

            // 9: message_stop
            assertEquals("message_stop", events.get(9).event());
            assertEquals("message_stop", events.get(9).json().path("type").asText());
        }

        @Test
        @DisplayName("Malformed JSON on /v1/messages returns 400 Anthropic error JSON")
        void malformedJsonReturns400AnthropicError() throws Exception {
            HttpResponse<String> resp = postJson("/v1/messages",
                    "{broken json",
                    "x-api-key", TEST_API_KEY,
                    "anthropic-version", "2023-06-01");

            assertEquals(400, resp.statusCode());
            JsonNode err = MAPPER.readTree(resp.body());
            assertEquals("error", err.path("type").asText());
            assertEquals("invalid_request_error", err.path("error").path("type").asText());
            assertFalse(err.path("error").path("message").asText().isBlank());
        }
    }

    // =========================================================================
    // 6. Production Hardening Contract Checks
    // =========================================================================

    @Nested
    @DisplayName("Production Hardening Checks")
    class ProductionHardeningContractTests {

        @Test
        @DisplayName("GET /health returns 503 degraded when runner is not ready, and 200 ok when ready")
        void healthReportsDegraded503WhenUnready() throws Exception {
            stubExecutor.ready = false;
            HttpResponse<String> degraded = get("/health");
            assertEquals(503, degraded.statusCode());
            JsonNode degradedJson = MAPPER.readTree(degraded.body());
            assertEquals("degraded", degradedJson.path("status").asText());
            assertFalse(degradedJson.path("ready").asBoolean());

            stubExecutor.ready = true;
            HttpResponse<String> ok = get("/health");
            assertEquals(200, ok.statusCode());
            JsonNode okJson = MAPPER.readTree(ok.body());
            assertEquals("ok", okJson.path("status").asText());
            assertTrue(okJson.path("ready").asBoolean());
        }

        @Test
        @DisplayName("SSE endpoints return HTTP 429 (with Retry-After: 5) and HTTP 503 BEFORE committing 200 headers")
        void sseEndpointsReturn429And503BeforeHeaders() throws Exception {
            // 1. Overloaded -> HTTP 429 with Retry-After: 5 across all 3 SSE adapters
            stubExecutor.forcedAdmission = ApiTurnExecutor.StreamAdmission.rejected(
                    429, "rate_limit_exceeded", "Server busy");

            HttpResponse<String> chat429 = postJson("/v1/chat/completions",
                    "{\"model\":\"mkpro-auto\",\"stream\":true,\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}",
                    "Authorization", "Bearer " + TEST_API_KEY);
            assertEquals(429, chat429.statusCode());
            assertEquals("5", chat429.headers().firstValue("Retry-After").orElse(""));
            assertEquals("rate_limit_error", MAPPER.readTree(chat429.body()).path("error").path("type").asText());

            HttpResponse<String> resp429 = postJson("/v1/responses",
                    "{\"model\":\"gpt-5\",\"stream\":true,\"input\":\"hi\"}",
                    "Authorization", "Bearer " + TEST_API_KEY);
            assertEquals(429, resp429.statusCode());
            assertEquals("5", resp429.headers().firstValue("Retry-After").orElse(""));

            HttpResponse<String> anth429 = postJson("/v1/messages",
                    "{\"model\":\"claude-sonnet-4-5\",\"max_tokens\":128,\"stream\":true,\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}",
                    "x-api-key", TEST_API_KEY);
            assertEquals(429, anth429.statusCode());
            assertEquals("5", anth429.headers().firstValue("Retry-After").orElse(""));
            assertEquals("rate_limit_error", MAPPER.readTree(anth429.body()).path("error").path("type").asText());

            // 2. Unready -> HTTP 503 JSON envelope
            stubExecutor.forcedAdmission = null;
            stubExecutor.ready = false;

            HttpResponse<String> chat503 = postJson("/v1/chat/completions",
                    "{\"model\":\"mkpro-auto\",\"stream\":true,\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}",
                    "Authorization", "Bearer " + TEST_API_KEY);
            assertEquals(503, chat503.statusCode());
            assertTrue(chat503.headers().firstValue("Content-Type").orElse("").contains("application/json"));

            HttpResponse<String> anth503 = postJson("/v1/messages",
                    "{\"model\":\"claude-sonnet-4-5\",\"max_tokens\":128,\"stream\":true,\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}",
                    "x-api-key", TEST_API_KEY);
            assertEquals(503, anth503.statusCode());
            assertEquals("overloaded_error", MAPPER.readTree(anth503.body()).path("error").path("type").asText());
        }

        @Test
        @DisplayName("Path normalization supports /v1/v1/ duplicate prefixes and trailing slashes")
        void pathNormalizationSupportsDuplicateV1AndTrailingSlashes() throws Exception {
            HttpResponse<String> trailingModels = get("/v1/models/", "Authorization", "Bearer " + TEST_API_KEY);
            assertEquals(200, trailingModels.statusCode());
            assertEquals("list", MAPPER.readTree(trailingModels.body()).path("object").asText());

            HttpResponse<String> dupV1Count = postJson("/v1/v1/messages/count_tokens/",
                    "{\"model\":\"claude-sonnet-4-5\",\"messages\":[{\"role\":\"user\",\"content\":\"hello\"}]}",
                    "x-api-key", TEST_API_KEY);
            assertEquals(200, dupV1Count.statusCode());
            assertTrue(MAPPER.readTree(dupV1Count.body()).path("input_tokens").asLong() > 0);

            HttpResponse<String> trailingHealth = get("/health/");
            assertEquals(200, trailingHealth.statusCode());
        }

        @Test
        @DisplayName("CORS preflight exposes Anthropic/OpenAI/Stainless SDK headers")
        void corsPreflightIncludesExpandedSdkHeaders() throws Exception {
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(baseUrl + "/v1/v1/messages"))
                    .method("OPTIONS", HttpRequest.BodyPublishers.noBody())
                    .build();

            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
            assertEquals(204, resp.statusCode());
            String allowHeaders = resp.headers().firstValue("Access-Control-Allow-Headers").orElse("");
            assertTrue(allowHeaders.contains("anthropic-beta"));
            assertTrue(allowHeaders.contains("anthropic-dangerous-direct-browser-access"));
            assertTrue(allowHeaders.contains("OpenAI-Beta"));
            assertTrue(allowHeaders.contains("x-stainless-lang"));
            assertTrue(allowHeaders.contains("x-stainless-retry-count"));
            assertTrue(allowHeaders.contains("x-stainless-timeout"));
        }
    }
}
