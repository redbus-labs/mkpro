package com.mkpro.api.protocol;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.mkpro.api.ApiGatewayConfig;
import com.mkpro.api.engine.ApiTurnExecutor;
import com.mkpro.api.model.CanonicalDtos;
import com.mkpro.api.model.VirtualModelRouter;
import com.mkpro.api.security.ApiAuthCorsFilter;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Phase 3 — Native Anthropic Messages API protocol adapter ({@code POST /v1/messages}
 * and {@code POST /v1/messages/count_tokens}), designed for Claude Code and Anthropic SDK clients.
 *
 * <p>Implements:
 * <ul>
 *   <li>Anthropic Messages request parsing ({@code system}, {@code messages} with {@code text},
 *       {@code image}, {@code thinking}, {@code tool_use}, {@code tool_result} blocks, and
 *       {@code tools} with {@code input_schema})</li>
 *   <li>Fast zero-LLM-call local token estimation on {@code POST /v1/messages/count_tokens}</li>
 *   <li>Exact Anthropic Messages blocking JSON responses</li>
 *   <li>Strict Anthropic SSE block state machine ({@code message_start}, {@code content_block_start},
 *       {@code content_block_delta}, {@code content_block_stop}, {@code message_delta},
 *       {@code message_stop}, {@code ping} heartbeats, and {@code error})</li>
 * </ul>
 */
public final class AnthropicMessagesAdapter {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final int DEFAULT_IMAGE_TILE_TOKENS = 1600;
    private static final int MIN_IMAGE_TOKENS = 512;
    private static final int MAX_IMAGE_TOKENS = 2048;

    private final ApiTurnExecutor executor;
    private final ApiAuthCorsFilter authCorsFilter;
    private volatile ApiGatewayConfig config;

    public AnthropicMessagesAdapter(ApiTurnExecutor executor,
                                    ApiAuthCorsFilter authCorsFilter,
                                    ApiGatewayConfig config) {
        this.executor = executor;
        this.authCorsFilter = authCorsFilter;
        this.config = config;
    }

    public void updateConfig(ApiGatewayConfig config) {
        if (config != null) {
            this.config = config;
        }
    }

    /**
     * Dispatches {@code /v1/messages} and {@code /v1/messages/count_tokens}.
     */
    public void handle(HttpExchange exchange, String path) throws IOException {
        if ("/v1/messages/count_tokens".equals(path)) {
            handleCountTokens(exchange);
        } else {
            handleMessages(exchange);
        }
    }

    /**
     * {@code POST /v1/messages/count_tokens} — fast local token estimator over {@code system},
     * {@code messages}, {@code tools}, and image tile budget with zero LLM calls.
     */
    public void handleCountTokens(HttpExchange exchange) throws IOException {
        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            authCorsFilter.writeAnthropicError(exchange, 405,
                    "Method not allowed. Use POST.", "invalid_request_error");
            return;
        }

        byte[] body;
        try {
            body = authCorsFilter.readRequestBody(exchange);
        } catch (ApiAuthCorsFilter.PayloadTooLargeException e) {
            authCorsFilter.writeAnthropicError(exchange, 413, e.getMessage(), "invalid_request_error");
            return;
        }

        JsonNode reqNode;
        try {
            reqNode = MAPPER.readTree(body);
        } catch (Exception e) {
            authCorsFilter.writeAnthropicError(exchange, 400,
                    "Malformed JSON request body: " + e.getMessage(), "invalid_request_error");
            return;
        }

        if (reqNode == null || !reqNode.isObject()) {
            authCorsFilter.writeAnthropicError(exchange, 400,
                    "Request body must be a JSON object.", "invalid_request_error");
            return;
        }

        long estimated = estimateInputTokens(reqNode);
        ObjectNode resp = MAPPER.createObjectNode();
        resp.put("input_tokens", estimated);
        authCorsFilter.writeJson(exchange, 200, resp.toString());
    }

    /**
     * {@code POST /v1/messages} — executes an Anthropic Messages turn (blocking or SSE streaming).
     */
    public void handleMessages(HttpExchange exchange) throws IOException {
        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            authCorsFilter.writeAnthropicError(exchange, 405,
                    "Method not allowed. Use POST.", "invalid_request_error");
            return;
        }

        byte[] body;
        try {
            body = authCorsFilter.readRequestBody(exchange);
        } catch (ApiAuthCorsFilter.PayloadTooLargeException e) {
            authCorsFilter.writeAnthropicError(exchange, 413, e.getMessage(), "invalid_request_error");
            return;
        }

        JsonNode reqNode;
        try {
            reqNode = MAPPER.readTree(body);
        } catch (Exception e) {
            authCorsFilter.writeAnthropicError(exchange, 400,
                    "Malformed JSON request body: " + e.getMessage(), "invalid_request_error");
            return;
        }

        if (reqNode == null || !reqNode.isObject()) {
            authCorsFilter.writeAnthropicError(exchange, 400,
                    "Request body must be a JSON object.", "invalid_request_error");
            return;
        }

        long estimatedInputTokens = estimateInputTokens(reqNode);

        CanonicalDtos.CanonicalTurnRequest canonical;
        try {
            canonical = parseRequest(reqNode, exchange.getRequestHeaders());
        } catch (IllegalArgumentException e) {
            authCorsFilter.writeAnthropicError(exchange, 400, e.getMessage(), "invalid_request_error");
            return;
        }

        if (canonical.stream()) {
            handleStreaming(exchange, canonical, estimatedInputTokens);
        } else {
            handleBlocking(exchange, canonical, estimatedInputTokens);
        }
    }

    private void handleBlocking(HttpExchange exchange,
                                CanonicalDtos.CanonicalTurnRequest canonical,
                                long estimatedInputTokens) throws IOException {
        ApiTurnExecutor.TurnResult result = executor.executeBlocking(canonical);
        if (result.isError()) {
            int status = result.httpErrorStatus() > 0 ? result.httpErrorStatus() : 500;
            if (status == 429) {
                exchange.getResponseHeaders().set("Retry-After", "5");
            }
            authCorsFilter.writeAnthropicError(exchange, status,
                    result.errorMessage(),
                    ApiAuthCorsFilter.mapAnthropicErrorType(status));
            return;
        }

        String msgId = "msg_" + shortUuid();
        ObjectNode root = MAPPER.createObjectNode();
        root.put("id", msgId);
        root.put("type", "message");
        root.put("role", "assistant");
        root.put("model", canonical.requestedModel());

        ArrayNode content = root.putArray("content");
        if (result.reasoningContent() != null && !result.reasoningContent().isBlank()) {
            ObjectNode thinkingBlock = content.addObject();
            thinkingBlock.put("type", "thinking");
            thinkingBlock.put("thinking", result.reasoningContent());
        }

        boolean hasToolCalls = result.hasToolCalls();
        boolean hasText = result.content() != null && !result.content().isEmpty();
        if (hasText || !hasToolCalls) {
            ObjectNode textBlock = content.addObject();
            textBlock.put("type", "text");
            textBlock.put("text", result.content() != null ? result.content() : "");
        }

        if (hasToolCalls) {
            for (CanonicalDtos.ToolCallYield tc : result.toolCalls()) {
                ObjectNode toolBlock = content.addObject();
                toolBlock.put("type", "tool_use");
                toolBlock.put("id", tc.id());
                toolBlock.put("name", tc.name());
                toolBlock.set("input", parseToolInputObject(tc.argumentsJson()));
            }
        }

        String stopReason = hasToolCalls ? "tool_use" : mapStopReason(result.finishReason());
        root.put("stop_reason", stopReason);
        root.putNull("stop_sequence");

        CanonicalDtos.UsageRollup u = result.usage() != null ? result.usage() : CanonicalDtos.UsageRollup.ZERO;
        long inputTokens = u.promptTokens() > 0 ? u.promptTokens() : estimatedInputTokens;
        long outputTokens = u.completionTokens();
        ObjectNode usage = root.putObject("usage");
        usage.put("input_tokens", inputTokens);
        usage.put("output_tokens", outputTokens);

        authCorsFilter.writeJson(exchange, 200, root.toString());
    }

    private void handleStreaming(HttpExchange exchange,
                                 CanonicalDtos.CanonicalTurnRequest canonical,
                                 long estimatedInputTokens) throws IOException {
        try (ApiTurnExecutor.StreamAdmission admission = executor.tryAdmitStream()) {
            if (!admission.isAdmitted()) {
                int status = admission.getErrorStatus();
                if (status == 429) {
                    exchange.getResponseHeaders().set("Retry-After", "5");
                }
                authCorsFilter.writeAnthropicError(exchange, status,
                        admission.getErrorMessage(),
                        ApiAuthCorsFilter.mapAnthropicErrorType(status));
                return;
            }

            ApiTurnExecutor.TurnCancellation cancellation = new ApiTurnExecutor.TurnCancellation();
            String msgId = "msg_" + shortUuid();
            String modelId = canonical.requestedModel();

            try (SseStreamWriter sse = new SseStreamWriter(exchange, authCorsFilter, cancellation::cancel)) {
                int heartbeatSec = config != null ? config.getHeartbeatSec() : ApiGatewayConfig.DEFAULT_HEARTBEAT_SEC;
                sse.startHeartbeat(heartbeatSec, true); // Anthropic `event: ping` heartbeats

                AnthropicStreamStateMachine state = new AnthropicStreamStateMachine(
                        msgId, modelId, estimatedInputTokens, sse);
                state.emitMessageStart();

                AtomicBoolean terminalSent = new AtomicBoolean(false);

                executor.executeStreaming(canonical, event -> {
                    if (sse.isClosed() || cancellation.isCancelled()) {
                        return;
                    }
                    switch (event.type()) {
                        case REASONING_DELTA -> {
                            if (event.text() != null && !event.text().isEmpty()) {
                                state.onThinkingDelta(event.text());
                            }
                        }
                        case CONTENT_DELTA -> {
                            if (event.text() != null && !event.text().isEmpty()) {
                                state.onTextDelta(event.text());
                            }
                        }
                        case TOOL_CALL_YIELD -> {
                            if (event.toolCall() != null) {
                                state.onToolUseYield(event.toolCall());
                            }
                        }
                        case COMPLETED -> {
                            if (terminalSent.compareAndSet(false, true)) {
                                long outTokens = event.usage() != null ? event.usage().completionTokens() : 0L;
                                state.onCompleted(event.finishReason(), outTokens);
                            }
                        }
                        case ERROR -> {
                            if (terminalSent.compareAndSet(false, true)) {
                                int status = ApiTurnExecutor.mapErrorCodeToHttpStatus(event.errorCode());
                                String errType = ApiAuthCorsFilter.mapAnthropicErrorType(status);
                                String errMsg = event.errorMessage() != null ? event.errorMessage() : "Internal error";
                                state.onError(errType, errMsg);
                            }
                        }
                        default -> {}
                    }
                }, cancellation);

                if (!sse.isClosed() && terminalSent.compareAndSet(false, true)) {
                    state.onCompleted("stop", 0L);
                }
            }
        }
    }

    static CanonicalDtos.CanonicalTurnRequest parseRequest(JsonNode root, Headers headers) {
        String model = root.has("model") && root.get("model").isTextual() && !root.get("model").asText().isBlank()
                ? root.get("model").asText().trim()
                : VirtualModelRouter.MODEL_AUTO;

        String systemPrompt = extractSystemPrompt(root.get("system"));

        JsonNode messagesNode = root.get("messages");
        if (messagesNode == null || !messagesNode.isArray() || messagesNode.isEmpty()) {
            throw new IllegalArgumentException("Field 'messages' must be a non-empty array.");
        }

        List<CanonicalDtos.CanonicalMessage> canonicalMessages = new ArrayList<>();

        for (JsonNode msgNode : messagesNode) {
            if (!msgNode.isObject()) continue;
            String role = msgNode.has("role") && msgNode.get("role").isTextual()
                    ? msgNode.get("role").asText("user").trim().toLowerCase(Locale.ROOT)
                    : "user";

            JsonNode contentNode = msgNode.get("content");
            if (contentNode == null || contentNode.isNull()) {
                continue;
            }
            if (contentNode.isTextual()) {
                canonicalMessages.add(CanonicalDtos.CanonicalMessage.ofText(role, contentNode.asText()));
                continue;
            }
            if (!contentNode.isArray()) {
                continue;
            }

            StringBuilder textBuf = new StringBuilder();
            List<CanonicalDtos.MediaBlob> mediaBlobs = new ArrayList<>();
            List<CanonicalDtos.ToolCallItem> toolCalls = new ArrayList<>();
            List<CanonicalDtos.CanonicalMessage> toolResultMessages = new ArrayList<>();

            for (JsonNode block : contentNode) {
                if (block.isTextual()) {
                    appendLine(textBuf, block.asText());
                    continue;
                }
                if (!block.isObject()) continue;
                String blockType = block.path("type").asText("").trim().toLowerCase(Locale.ROOT);
                switch (blockType) {
                    case "text" -> appendLine(textBuf, block.path("text").asText(""));
                    case "thinking", "redacted_thinking" -> {
                        // Client-echoed thinking blocks do not need to be re-sent as prompt text
                    }
                    case "image" -> {
                        CanonicalDtos.MediaBlob blob = parseAnthropicImageBlock(block, textBuf);
                        if (blob != null) {
                            mediaBlobs.add(blob);
                        }
                    }
                    case "tool_use" -> {
                        String id = block.path("id").asText("");
                        String name = block.path("name").asText("");
                        JsonNode inputNode = block.get("input");
                        String inputJson = (inputNode != null && !inputNode.isNull())
                                ? (inputNode.isTextual() ? inputNode.asText("{}") : inputNode.toString())
                                : "{}";
                        if (!name.isEmpty()) {
                            toolCalls.add(new CanonicalDtos.ToolCallItem(id, name, inputJson));
                        }
                    }
                    case "tool_result" -> {
                        String toolUseId = block.path("tool_use_id").asText("");
                        boolean isError = block.path("is_error").asBoolean(false);
                        StringBuilder trText = new StringBuilder();
                        List<CanonicalDtos.MediaBlob> trMedia = new ArrayList<>();
                        extractToolResultContent(block.get("content"), trText, trMedia);
                        String resultStr = trText.toString();
                        if (isError && !resultStr.startsWith("[ERROR]")) {
                            resultStr = "[ERROR] " + resultStr;
                        }
                        toolResultMessages.add(new CanonicalDtos.CanonicalMessage(
                                "tool",
                                resultStr,
                                trMedia,
                                Collections.emptyList(),
                                toolUseId.isEmpty() ? null : toolUseId,
                                null
                        ));
                    }
                    default -> {
                        if (block.has("text") && block.get("text").isTextual()) {
                            appendLine(textBuf, block.get("text").asText());
                        }
                    }
                }
            }

            // Emit tool_result blocks cleanly as canonical role="tool" messages
            canonicalMessages.addAll(toolResultMessages);

            if (!textBuf.isEmpty() || !mediaBlobs.isEmpty() || !toolCalls.isEmpty()) {
                canonicalMessages.add(new CanonicalDtos.CanonicalMessage(
                        role,
                        textBuf.toString(),
                        mediaBlobs,
                        toolCalls,
                        null,
                        null
                ));
            }
        }

        if (canonicalMessages.isEmpty()) {
            throw new IllegalArgumentException("Field 'messages' did not contain any actionable content.");
        }

        List<CanonicalDtos.ClientToolDefinition> tools = new ArrayList<>();
        if (root.has("tools") && root.get("tools").isArray()) {
            for (JsonNode toolNode : root.get("tools")) {
                if (!toolNode.isObject()) continue;
                if (ComputerUseProtocolBridge.isComputerTool(toolNode)) {
                    CanonicalDtos.ClientToolDefinition computerDef = ComputerUseProtocolBridge.toClientToolDefinition(toolNode);
                    if (computerDef != null) {
                        tools.add(computerDef);
                    }
                    continue;
                }
                String name = toolNode.path("name").asText("").trim();
                if (name.isEmpty()) {
                    continue;
                }
                String desc = toolNode.path("description").asText("");
                JsonNode schemaNode = toolNode.has("input_schema")
                        ? toolNode.get("input_schema")
                        : toolNode.get("parameters");
                String schemaJson = (schemaNode != null && !schemaNode.isNull()) ? schemaNode.toString() : "{}";
                tools.add(new CanonicalDtos.ClientToolDefinition(name, desc, schemaJson));
            }
        }

        boolean stream = root.has("stream") && root.get("stream").asBoolean(false);

        Integer maxTokens = null;
        if (root.has("max_tokens") && root.get("max_tokens").isNumber()) {
            maxTokens = root.get("max_tokens").asInt();
        }

        Double temperature = null;
        if (root.has("temperature") && root.get("temperature").isNumber()) {
            temperature = root.get("temperature").asDouble();
        }

        String sessionIdHeader = headers != null ? headers.getFirst("X-MkPro-Session-Id") : null;
        String explicitModeHeader = headers != null ? headers.getFirst("X-MkPro-Mode") : null;
        Boolean fastPathHint = null;
        if (headers != null) {
            String fp = headers.getFirst("X-MkPro-Fast-Path");
            if (fp != null && !fp.isBlank()) {
                fastPathHint = Boolean.parseBoolean(fp.trim());
            }
        }

        return CanonicalDtos.CanonicalTurnRequest.builder()
                .protocol(CanonicalDtos.Protocol.ANTHROPIC_MESSAGES)
                .requestId("req-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12))
                .requestedModel(model)
                .systemPrompt(systemPrompt)
                .messages(canonicalMessages)
                .tools(tools)
                .stream(stream)
                .includeUsage(true)
                .maxTokens(maxTokens)
                .temperature(temperature)
                .sessionIdHeader(sessionIdHeader)
                .explicitModeHeader(explicitModeHeader)
                .fastPathHint(fastPathHint)
                .build();
    }

    /**
     * Fast deterministic local token count estimator for {@code POST /v1/messages/count_tokens}
     * and initial {@code message_start} usage — covers {@code system}, {@code messages},
     * {@code tools}, and base64/URL image tile budgets with zero LLM calls.
     */
    public static long estimateInputTokens(JsonNode root) {
        if (root == null || !root.isObject()) {
            return 0L;
        }
        long total = 0L;

        // 1. System prompt
        String systemPrompt = extractSystemPrompt(root.get("system"));
        if (systemPrompt != null && !systemPrompt.isEmpty()) {
            total += ModelsAndHealthAdapter.estimateTokens(systemPrompt).size() + 4L;
        }

        // 2. Tools definitions
        if (root.has("tools") && root.get("tools").isArray()) {
            for (JsonNode tool : root.get("tools")) {
                if (!tool.isObject()) continue;
                total += 20L; // tool schema framing overhead
                total += countTextTokens(tool.path("name").asText(""));
                total += countTextTokens(tool.path("description").asText(""));
                JsonNode schema = tool.has("input_schema") ? tool.get("input_schema") : tool.get("parameters");
                if (schema != null && !schema.isNull()) {
                    total += countTextTokens(schema.toString());
                }
            }
        }

        // 3. Messages + image tile budget
        if (root.has("messages") && root.get("messages").isArray()) {
            for (JsonNode msg : root.get("messages")) {
                if (!msg.isObject()) continue;
                total += 4L; // message role framing overhead
                total += estimateContentNodeTokens(msg.get("content"));
            }
        }

        return Math.max(0L, total);
    }

    private static long estimateContentNodeTokens(JsonNode contentNode) {
        if (contentNode == null || contentNode.isNull()) {
            return 0L;
        }
        if (contentNode.isTextual()) {
            return countTextTokens(contentNode.asText());
        }
        if (!contentNode.isArray()) {
            return countTextTokens(contentNode.toString());
        }

        long tokens = 0L;
        for (JsonNode block : contentNode) {
            if (block.isTextual()) {
                tokens += countTextTokens(block.asText());
                continue;
            }
            if (!block.isObject()) continue;
            String type = block.path("type").asText("").toLowerCase(Locale.ROOT);
            switch (type) {
                case "text" -> tokens += countTextTokens(block.path("text").asText(""));
                case "thinking" -> tokens += countTextTokens(block.path("thinking").asText(""));
                case "image" -> tokens += estimateImageTileBudget(block);
                case "tool_use" -> {
                    tokens += 12L;
                    tokens += countTextTokens(block.path("name").asText(""));
                    JsonNode input = block.get("input");
                    if (input != null && !input.isNull()) {
                        tokens += countTextTokens(input.toString());
                    }
                }
                case "tool_result" -> {
                    tokens += 8L;
                    tokens += estimateContentNodeTokens(block.get("content"));
                }
                default -> tokens += countTextTokens(block.toString());
            }
        }
        return tokens;
    }

    private static long estimateImageTileBudget(JsonNode imageBlock) {
        JsonNode source = imageBlock.path("source");
        if (source.isObject() && "base64".equalsIgnoreCase(source.path("type").asText(""))) {
            String data = source.path("data").asText("");
            if (!data.isBlank()) {
                // Estimate image tile tokens from encoded payload size (~750 bytes -> ~1 tile scale),
                // clamped within Anthropic's typical 512..2048 token vision budget.
                long approxBytes = (data.length() * 3L) / 4L;
                long scaled = approxBytes / 128L;
                return Math.max(MIN_IMAGE_TOKENS, Math.min(MAX_IMAGE_TOKENS, scaled));
            }
        }
        return DEFAULT_IMAGE_TILE_TOKENS;
    }

    private static long countTextTokens(String text) {
        if (text == null || text.isEmpty()) {
            return 0L;
        }
        return ModelsAndHealthAdapter.estimateTokens(text).size();
    }

    private static String extractSystemPrompt(JsonNode systemNode) {
        if (systemNode == null || systemNode.isNull()) {
            return null;
        }
        if (systemNode.isTextual()) {
            String s = systemNode.asText();
            return s.isBlank() ? null : s;
        }
        if (systemNode.isArray()) {
            StringBuilder sb = new StringBuilder();
            for (JsonNode block : systemNode) {
                if (block.isTextual()) {
                    appendParagraph(sb, block.asText());
                } else if (block.isObject() && block.has("text") && block.get("text").isTextual()) {
                    appendParagraph(sb, block.get("text").asText());
                }
            }
            return sb.isEmpty() ? null : sb.toString();
        }
        return null;
    }

    private static CanonicalDtos.MediaBlob parseAnthropicImageBlock(JsonNode block, StringBuilder fallbackText) {
        JsonNode source = block.path("source");
        if (!source.isObject()) {
            return null;
        }
        String srcType = source.path("type").asText("").trim().toLowerCase(Locale.ROOT);
        if ("base64".equals(srcType)) {
            String mediaType = source.path("media_type").asText("image/png");
            String b64 = source.path("data").asText("");
            if (!b64.isBlank()) {
                try {
                    byte[] bytes = Base64.getDecoder().decode(b64.replaceAll("\\s+", ""));
                    return new CanonicalDtos.MediaBlob(mediaType, bytes);
                } catch (IllegalArgumentException ignored) {
                    return null;
                }
            }
        } else if ("url".equals(srcType)) {
            String url = source.path("url").asText("");
            if (!url.isBlank()) {
                CanonicalDtos.MediaBlob dataUriBlob = OpenAiChatAdapter.decodeDataUri(url, "image/png");
                if (dataUriBlob != null) {
                    return dataUriBlob;
                }
                appendLine(fallbackText, "[Image URL: " + url + "]");
            }
        }
        return null;
    }

    private static void extractToolResultContent(JsonNode contentNode,
                                                 StringBuilder textBuf,
                                                 List<CanonicalDtos.MediaBlob> mediaBlobs) {
        if (contentNode == null || contentNode.isNull()) {
            return;
        }
        if (contentNode.isTextual()) {
            textBuf.append(contentNode.asText());
            return;
        }
        if (contentNode.isArray()) {
            for (JsonNode part : contentNode) {
                if (part.isTextual()) {
                    appendLine(textBuf, part.asText());
                } else if (part.isObject()) {
                    String type = part.path("type").asText("").toLowerCase(Locale.ROOT);
                    if ("image".equals(type)) {
                        CanonicalDtos.MediaBlob blob = parseAnthropicImageBlock(part, textBuf);
                        if (blob != null) {
                            mediaBlobs.add(blob);
                        }
                    } else if (part.has("text") && part.get("text").isTextual()) {
                        appendLine(textBuf, part.get("text").asText());
                    } else {
                        appendLine(textBuf, part.toString());
                    }
                }
            }
            return;
        }
        textBuf.append(contentNode.toString());
    }

    private static ObjectNode parseToolInputObject(String argumentsJson) {
        if (argumentsJson == null || argumentsJson.isBlank()) {
            return MAPPER.createObjectNode();
        }
        try {
            JsonNode parsed = MAPPER.readTree(argumentsJson);
            if (parsed != null && parsed.isObject()) {
                return (ObjectNode) parsed;
            }
        } catch (Exception ignored) {
        }
        return MAPPER.createObjectNode();
    }

    private static String mapStopReason(String finishReason) {
        if (finishReason == null || finishReason.isBlank()) {
            return "end_turn";
        }
        return switch (finishReason.trim().toLowerCase(Locale.ROOT)) {
            case "tool_calls", "tool_use" -> "tool_use";
            case "length", "max_tokens" -> "max_tokens";
            default -> "end_turn";
        };
    }

    private static void appendLine(StringBuilder sb, String text) {
        if (text == null || text.isEmpty()) return;
        if (!sb.isEmpty()) sb.append("\n");
        sb.append(text);
    }

    private static void appendParagraph(StringBuilder sb, String text) {
        if (text == null || text.isEmpty()) return;
        if (!sb.isEmpty()) sb.append("\n\n");
        sb.append(text);
    }

    private static String shortUuid() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 24);
    }

    /**
     * Strict Anthropic Messages SSE block state machine.
     *
     * <p>Guarantees monotonically increasing {@code blockIndex} ({@code 0, 1, 2, ...}) and
     * strictly emits {@code content_block_stop} for any open block before starting a new block
     * type or emitting {@code message_delta} / {@code message_stop}.
     */
    private static final class AnthropicStreamStateMachine {

        private enum BlockKind {
            NONE,
            THINKING,
            TEXT
        }

        private final String messageId;
        private final String modelId;
        private final long estimatedInputTokens;
        private final SseStreamWriter sse;

        private BlockKind currentBlock = BlockKind.NONE;
        private int nextBlockIndex = 0;
        private int activeBlockIndex = -1;
        private boolean sawToolUse = false;

        AnthropicStreamStateMachine(String messageId,
                                    String modelId,
                                    long estimatedInputTokens,
                                    SseStreamWriter sse) {
            this.messageId = messageId;
            this.modelId = modelId;
            this.estimatedInputTokens = Math.max(0L, estimatedInputTokens);
            this.sse = sse;
        }

        synchronized void emitMessageStart() {
            ObjectNode root = MAPPER.createObjectNode();
            root.put("type", "message_start");
            ObjectNode msg = root.putObject("message");
            msg.put("id", messageId);
            msg.put("type", "message");
            msg.put("role", "assistant");
            msg.putArray("content");
            msg.put("model", modelId);
            msg.putNull("stop_reason");
            msg.putNull("stop_sequence");
            ObjectNode usage = msg.putObject("usage");
            usage.put("input_tokens", estimatedInputTokens);
            usage.put("output_tokens", 0);

            sse.writeNamedEvent("message_start", root.toString());
        }

        synchronized void onThinkingDelta(String text) {
            ensureOpenBlock(BlockKind.THINKING);
            ObjectNode evt = MAPPER.createObjectNode();
            evt.put("type", "content_block_delta");
            evt.put("index", activeBlockIndex);
            ObjectNode delta = evt.putObject("delta");
            delta.put("type", "thinking_delta");
            delta.put("thinking", text);
            sse.writeNamedEvent("content_block_delta", evt.toString());
        }

        synchronized void onTextDelta(String text) {
            ensureOpenBlock(BlockKind.TEXT);
            ObjectNode evt = MAPPER.createObjectNode();
            evt.put("type", "content_block_delta");
            evt.put("index", activeBlockIndex);
            ObjectNode delta = evt.putObject("delta");
            delta.put("type", "text_delta");
            delta.put("text", text);
            sse.writeNamedEvent("content_block_delta", evt.toString());
        }

        synchronized void onToolUseYield(CanonicalDtos.ToolCallYield tc) {
            closeActiveBlockIfOpen();
            sawToolUse = true;

            int idx = nextBlockIndex++;
            ObjectNode startEvt = MAPPER.createObjectNode();
            startEvt.put("type", "content_block_start");
            startEvt.put("index", idx);
            ObjectNode contentBlock = startEvt.putObject("content_block");
            contentBlock.put("type", "tool_use");
            contentBlock.put("id", tc.id());
            contentBlock.put("name", tc.name());
            contentBlock.putObject("input");
            sse.writeNamedEvent("content_block_start", startEvt.toString());

            String partialJson = (tc.argumentsJson() != null && !tc.argumentsJson().isBlank())
                    ? tc.argumentsJson()
                    : "{}";
            ObjectNode deltaEvt = MAPPER.createObjectNode();
            deltaEvt.put("type", "content_block_delta");
            deltaEvt.put("index", idx);
            ObjectNode delta = deltaEvt.putObject("delta");
            delta.put("type", "input_json_delta");
            delta.put("partial_json", partialJson);
            sse.writeNamedEvent("content_block_delta", deltaEvt.toString());

            emitContentBlockStop(idx);
        }

        synchronized void onCompleted(String finishReason, long outputTokens) {
            closeActiveBlockIfOpen();

            String stopReason = sawToolUse ? "tool_use" : mapStopReason(finishReason);

            ObjectNode msgDelta = MAPPER.createObjectNode();
            msgDelta.put("type", "message_delta");
            ObjectNode delta = msgDelta.putObject("delta");
            delta.put("stop_reason", stopReason);
            delta.putNull("stop_sequence");
            ObjectNode usage = msgDelta.putObject("usage");
            usage.put("output_tokens", Math.max(0L, outputTokens));
            sse.writeNamedEvent("message_delta", msgDelta.toString());

            ObjectNode msgStop = MAPPER.createObjectNode();
            msgStop.put("type", "message_stop");
            sse.writeNamedEvent("message_stop", msgStop.toString());
        }

        synchronized void onError(String errorType, String errorMessage) {
            closeActiveBlockIfOpen();
            String errJson = ApiAuthCorsFilter.buildAnthropicErrorJson(errorMessage, errorType);
            sse.writeNamedEvent("error", errJson);
        }

        private void ensureOpenBlock(BlockKind desired) {
            if (currentBlock == desired) {
                return;
            }
            closeActiveBlockIfOpen();
            activeBlockIndex = nextBlockIndex++;
            currentBlock = desired;

            ObjectNode startEvt = MAPPER.createObjectNode();
            startEvt.put("type", "content_block_start");
            startEvt.put("index", activeBlockIndex);
            ObjectNode block = startEvt.putObject("content_block");
            if (desired == BlockKind.THINKING) {
                block.put("type", "thinking");
                block.put("thinking", "");
            } else {
                block.put("type", "text");
                block.put("text", "");
            }
            sse.writeNamedEvent("content_block_start", startEvt.toString());
        }

        private void closeActiveBlockIfOpen() {
            if (currentBlock != BlockKind.NONE && activeBlockIndex >= 0) {
                emitContentBlockStop(activeBlockIndex);
                currentBlock = BlockKind.NONE;
                activeBlockIndex = -1;
            }
        }

        private void emitContentBlockStop(int index) {
            ObjectNode stopEvt = MAPPER.createObjectNode();
            stopEvt.put("type", "content_block_stop");
            stopEvt.put("index", index);
            sse.writeNamedEvent("content_block_stop", stopEvt.toString());
        }
    }
}
