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
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * OpenAI / vLLM Chat Completions protocol adapter ({@code POST /v1/chat/completions}).
 *
 * <p>Supports string and multimodal message content ({@code text}, {@code image_url},
 * {@code input_audio}), {@code tools}, {@code stream}, {@code stream_options.include_usage},
 * {@code reasoning_content} deltas, rolled-up usage, and SSE disconnect cancellation.
 */
public final class OpenAiChatAdapter {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final ApiTurnExecutor executor;
    private final ApiAuthCorsFilter authCorsFilter;
    private volatile ApiGatewayConfig config;

    public OpenAiChatAdapter(ApiTurnExecutor executor,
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

    public void handleChatCompletions(HttpExchange exchange) throws IOException {
        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            authCorsFilter.writeOpenAiError(exchange, 405,
                    "Method not allowed. Use POST.", "invalid_request_error", "method_not_allowed");
            return;
        }

        byte[] body;
        try {
            body = authCorsFilter.readRequestBody(exchange);
        } catch (ApiAuthCorsFilter.PayloadTooLargeException e) {
            authCorsFilter.writeOpenAiError(exchange, 413, e.getMessage(),
                    "invalid_request_error", "payload_too_large");
            return;
        }

        JsonNode reqNode;
        try {
            reqNode = MAPPER.readTree(body);
        } catch (Exception e) {
            authCorsFilter.writeOpenAiError(exchange, 400,
                    "Malformed JSON request body: " + e.getMessage(),
                    "invalid_request_error", "invalid_json");
            return;
        }

        if (reqNode == null || !reqNode.isObject()) {
            authCorsFilter.writeOpenAiError(exchange, 400,
                    "Request body must be a JSON object.",
                    "invalid_request_error", "invalid_request");
            return;
        }

        CanonicalDtos.CanonicalTurnRequest canonical;
        try {
            canonical = parseRequest(reqNode, exchange.getRequestHeaders());
        } catch (IllegalArgumentException e) {
            authCorsFilter.writeOpenAiError(exchange, 400, e.getMessage(),
                    "invalid_request_error", "invalid_request");
            return;
        }

        if (canonical.stream()) {
            handleStreaming(exchange, canonical);
        } else {
            handleBlocking(exchange, canonical);
        }
    }

    private void handleBlocking(HttpExchange exchange, CanonicalDtos.CanonicalTurnRequest canonical) throws IOException {
        ApiTurnExecutor.TurnResult result = executor.executeBlocking(canonical);
        if (result.isError()) {
            int status = result.httpErrorStatus() > 0 ? result.httpErrorStatus() : 500;
            if (status == 429) {
                exchange.getResponseHeaders().set("Retry-After", "5");
            }
            authCorsFilter.writeOpenAiError(exchange, status,
                    result.errorMessage(),
                    ApiAuthCorsFilter.mapOpenAiErrorType(status),
                    result.errorCode() != null ? result.errorCode() : ApiAuthCorsFilter.mapOpenAiErrorCode(status));
            return;
        }

        long created = Instant.now().getEpochSecond();
        String completionId = "chatcmpl-" + UUID.randomUUID().toString().replace("-", "").substring(0, 24);

        ObjectNode root = MAPPER.createObjectNode();
        root.put("id", completionId);
        root.put("object", "chat.completion");
        root.put("created", created);
        root.put("model", canonical.requestedModel());

        ArrayNode choices = root.putArray("choices");
        ObjectNode choice = choices.addObject();
        choice.put("index", 0);
        ObjectNode message = choice.putObject("message");
        message.put("role", "assistant");

        boolean hasToolCalls = result.hasToolCalls();
        if (hasToolCalls) {
            if (result.content() != null && !result.content().isEmpty()) {
                message.put("content", result.content());
            } else {
                message.putNull("content");
            }
            ArrayNode tcArr = message.putArray("tool_calls");
            for (CanonicalDtos.ToolCallYield tc : result.toolCalls()) {
                ObjectNode tcNode = tcArr.addObject();
                tcNode.put("id", tc.id());
                tcNode.put("type", "function");
                ObjectNode fnNode = tcNode.putObject("function");
                fnNode.put("name", tc.name());
                fnNode.put("arguments", tc.argumentsJson() != null ? tc.argumentsJson() : "{}");
            }
        } else {
            message.put("content", result.content() != null ? result.content() : "");
        }
        if (result.reasoningContent() != null && !result.reasoningContent().isBlank()) {
            message.put("reasoning_content", result.reasoningContent());
        }
        choice.putNull("logprobs");
        String finishReason = hasToolCalls
                ? "tool_calls"
                : (result.finishReason() != null ? result.finishReason() : "stop");
        choice.put("finish_reason", finishReason);

        root.set("usage", buildUsageNode(result.usage()));

        authCorsFilter.writeJson(exchange, 200, root.toString());
    }

    private void handleStreaming(HttpExchange exchange, CanonicalDtos.CanonicalTurnRequest canonical) throws IOException {
        try (ApiTurnExecutor.StreamAdmission admission = executor.tryAdmitStream()) {
            if (!admission.isAdmitted()) {
                int status = admission.getErrorStatus();
                if (status == 429) {
                    exchange.getResponseHeaders().set("Retry-After", "5");
                }
                authCorsFilter.writeOpenAiError(exchange, status,
                        admission.getErrorMessage(),
                        ApiAuthCorsFilter.mapOpenAiErrorType(status),
                        admission.getErrorCode() != null
                                ? admission.getErrorCode()
                                : ApiAuthCorsFilter.mapOpenAiErrorCode(status));
                return;
            }

            ApiTurnExecutor.TurnCancellation cancellation = new ApiTurnExecutor.TurnCancellation();
            String completionId = "chatcmpl-" + UUID.randomUUID().toString().replace("-", "").substring(0, 24);
            long created = Instant.now().getEpochSecond();
            String modelId = canonical.requestedModel();

            try (SseStreamWriter sse = new SseStreamWriter(exchange, authCorsFilter, cancellation::cancel)) {
                int heartbeatSec = config != null ? config.getHeartbeatSec() : ApiGatewayConfig.DEFAULT_HEARTBEAT_SEC;
                sse.startHeartbeat(heartbeatSec, false);

                // Emit initial role chunk
                sse.writeData(buildChunkJson(completionId, created, modelId,
                        MAPPER.createObjectNode().put("role", "assistant").put("content", ""),
                        null, null));

                AtomicBoolean terminalSent = new AtomicBoolean(false);
                AtomicBoolean sawToolCall = new AtomicBoolean(false);
                AtomicInteger toolCallIndex = new AtomicInteger(0);

                executor.executeStreaming(canonical, event -> {
                    if (sse.isClosed() || cancellation.isCancelled()) {
                        return;
                    }
                    switch (event.type()) {
                        case REASONING_DELTA -> {
                            if (event.text() != null && !event.text().isEmpty()) {
                                ObjectNode delta = MAPPER.createObjectNode();
                                delta.put("reasoning_content", event.text());
                                sse.writeData(buildChunkJson(completionId, created, modelId, delta, null, null));
                            }
                        }
                        case CONTENT_DELTA -> {
                            if (event.text() != null && !event.text().isEmpty()) {
                                ObjectNode delta = MAPPER.createObjectNode();
                                delta.put("content", event.text());
                                sse.writeData(buildChunkJson(completionId, created, modelId, delta, null, null));
                            }
                        }
                        case TOOL_CALL_YIELD -> {
                            if (event.toolCall() != null) {
                                sawToolCall.set(true);
                                int idx = toolCallIndex.getAndIncrement();
                                CanonicalDtos.ToolCallYield tc = event.toolCall();
                                ObjectNode delta = MAPPER.createObjectNode();
                                ArrayNode tcArr = delta.putArray("tool_calls");
                                ObjectNode tcNode = tcArr.addObject();
                                tcNode.put("index", idx);
                                tcNode.put("id", tc.id());
                                tcNode.put("type", "function");
                                ObjectNode fnNode = tcNode.putObject("function");
                                fnNode.put("name", tc.name());
                                fnNode.put("arguments", tc.argumentsJson() != null ? tc.argumentsJson() : "{}");
                                sse.writeData(buildChunkJson(completionId, created, modelId, delta, null, null));
                            }
                        }
                        case COMPLETED -> {
                            if (terminalSent.compareAndSet(false, true)) {
                                String finishReason = sawToolCall.get()
                                        ? "tool_calls"
                                        : (event.finishReason() != null ? event.finishReason() : "stop");
                                sse.writeData(buildChunkJson(completionId, created, modelId,
                                        MAPPER.createObjectNode(), finishReason, null));
                                if (canonical.includeUsage()) {
                                    sse.writeData(buildUsageChunkJson(completionId, created, modelId, event.usage()));
                                }
                                sse.writeData("[DONE]");
                            }
                        }
                        case ERROR -> {
                            if (terminalSent.compareAndSet(false, true)) {
                                int status = ApiTurnExecutor.mapErrorCodeToHttpStatus(event.errorCode());
                                String errJson = ApiAuthCorsFilter.buildOpenAiErrorJson(
                                        event.errorMessage(),
                                        ApiAuthCorsFilter.mapOpenAiErrorType(status),
                                        event.errorCode() != null ? event.errorCode() : ApiAuthCorsFilter.mapOpenAiErrorCode(status));
                                sse.writeData(errJson);
                                sse.writeData("[DONE]");
                            }
                        }
                        default -> {}
                    }
                }, cancellation);

                if (!sse.isClosed() && terminalSent.compareAndSet(false, true)) {
                    String fallbackReason = sawToolCall.get() ? "tool_calls" : "stop";
                    sse.writeData(buildChunkJson(completionId, created, modelId,
                            MAPPER.createObjectNode(), fallbackReason, null));
                    sse.writeData("[DONE]");
                }
            }
        }
    }

    static CanonicalDtos.CanonicalTurnRequest parseRequest(JsonNode root, Headers headers) {
        String model = root.has("model") && root.get("model").isTextual() && !root.get("model").asText().isBlank()
                ? root.get("model").asText().trim()
                : VirtualModelRouter.MODEL_AUTO;

        JsonNode messagesNode = root.get("messages");
        if (messagesNode == null || !messagesNode.isArray() || messagesNode.isEmpty()) {
            throw new IllegalArgumentException("Field 'messages' must be a non-empty array.");
        }

        StringBuilder systemPromptBuilder = new StringBuilder();
        List<CanonicalDtos.CanonicalMessage> canonicalMessages = new ArrayList<>();

        for (JsonNode msgNode : messagesNode) {
            if (!msgNode.isObject()) continue;
            String role = msgNode.has("role") ? msgNode.get("role").asText("user").trim().toLowerCase(Locale.ROOT) : "user";

            StringBuilder textBuf = new StringBuilder();
            List<CanonicalDtos.MediaBlob> mediaBlobs = new ArrayList<>();
            parseMessageContent(msgNode.get("content"), textBuf, mediaBlobs);

            if ("system".equals(role) || "developer".equals(role)) {
                if (!textBuf.isEmpty()) {
                    if (!systemPromptBuilder.isEmpty()) systemPromptBuilder.append("\n\n");
                    systemPromptBuilder.append(textBuf);
                }
                continue;
            }

            List<CanonicalDtos.ToolCallItem> toolCalls = new ArrayList<>();
            if (msgNode.has("tool_calls") && msgNode.get("tool_calls").isArray()) {
                for (JsonNode tc : msgNode.get("tool_calls")) {
                    String id = tc.path("id").asText("");
                    JsonNode fn = tc.has("function") && tc.get("function").isObject() ? tc.get("function") : tc;
                    String name = fn.path("name").asText("");
                    JsonNode argsNode = fn.get("arguments");
                    String args;
                    if (argsNode == null || argsNode.isNull()) {
                        args = "{}";
                    } else if (argsNode.isTextual()) {
                        args = argsNode.asText("{}");
                    } else {
                        args = argsNode.toString();
                    }
                    if (!name.isEmpty()) {
                        toolCalls.add(new CanonicalDtos.ToolCallItem(id, name, args));
                    }
                }
            } else if (msgNode.has("function_call") && msgNode.get("function_call").isObject()) {
                JsonNode fn = msgNode.get("function_call");
                String name = fn.path("name").asText("");
                JsonNode argsNode = fn.get("arguments");
                String args = (argsNode != null && !argsNode.isNull())
                        ? (argsNode.isTextual() ? argsNode.asText("{}") : argsNode.toString())
                        : "{}";
                if (!name.isEmpty()) {
                    toolCalls.add(new CanonicalDtos.ToolCallItem("", name, args));
                }
            }

            String toolCallId = msgNode.has("tool_call_id") && !msgNode.get("tool_call_id").isNull()
                    ? msgNode.get("tool_call_id").asText() : null;
            String toolName = msgNode.has("name") && !msgNode.get("name").isNull()
                    ? msgNode.get("name").asText() : null;

            canonicalMessages.add(new CanonicalDtos.CanonicalMessage(
                    role, textBuf.toString(), mediaBlobs, toolCalls, toolCallId, toolName));
        }

        List<CanonicalDtos.ClientToolDefinition> tools = new ArrayList<>();
        if (root.has("tools") && root.get("tools").isArray()) {
            for (JsonNode toolNode : root.get("tools")) {
                JsonNode fn = toolNode.has("function") ? toolNode.get("function") : toolNode;
                if (fn != null && fn.has("name")) {
                    String name = fn.path("name").asText("");
                    String desc = fn.path("description").asText("");
                    String params = fn.has("parameters") ? fn.get("parameters").toString() : "{}";
                    if (!name.isEmpty()) {
                        tools.add(new CanonicalDtos.ClientToolDefinition(name, desc, params));
                    }
                }
            }
        }

        boolean stream = root.has("stream") && root.get("stream").asBoolean(false);
        boolean includeUsage = false;
        if (root.has("stream_options") && root.get("stream_options").isObject()) {
            includeUsage = root.get("stream_options").path("include_usage").asBoolean(false);
        }

        Integer maxTokens = null;
        if (root.has("max_completion_tokens") && root.get("max_completion_tokens").isNumber()) {
            maxTokens = root.get("max_completion_tokens").asInt();
        } else if (root.has("max_tokens") && root.get("max_tokens").isNumber()) {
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
                .protocol(CanonicalDtos.Protocol.OPENAI_CHAT)
                .requestId("req-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12))
                .requestedModel(model)
                .systemPrompt(systemPromptBuilder.isEmpty() ? null : systemPromptBuilder.toString())
                .messages(canonicalMessages)
                .tools(tools)
                .stream(stream)
                .includeUsage(includeUsage)
                .maxTokens(maxTokens)
                .temperature(temperature)
                .sessionIdHeader(sessionIdHeader)
                .explicitModeHeader(explicitModeHeader)
                .fastPathHint(fastPathHint)
                .build();
    }

    private static void parseMessageContent(JsonNode contentNode,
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
                    if (!textBuf.isEmpty()) textBuf.append("\n");
                    textBuf.append(part.asText());
                    continue;
                }
                if (!part.isObject()) continue;
                String type = part.path("type").asText("");
                switch (type) {
                    case "text", "input_text" -> {
                        String t = part.path("text").asText("");
                        if (!t.isEmpty()) {
                            if (!textBuf.isEmpty()) textBuf.append("\n");
                            textBuf.append(t);
                        }
                    }
                    case "image_url", "input_image" -> {
                        String url = part.has("image_url")
                                ? (part.get("image_url").isTextual()
                                    ? part.get("image_url").asText()
                                    : part.get("image_url").path("url").asText(""))
                                : part.path("url").asText("");
                        CanonicalDtos.MediaBlob blob = decodeDataUri(url, "image/png");
                        if (blob != null) {
                            mediaBlobs.add(blob);
                        } else if (!url.isBlank()) {
                            if (!textBuf.isEmpty()) textBuf.append("\n");
                            textBuf.append("[Image URL: ").append(url).append("]");
                        }
                    }
                    case "input_audio" -> {
                        JsonNode audio = part.path("input_audio");
                        String b64 = audio.path("data").asText("");
                        String fmt = audio.path("format").asText("wav").toLowerCase(Locale.ROOT);
                        if (!b64.isBlank()) {
                            try {
                                byte[] bytes = Base64.getDecoder().decode(b64.replaceAll("\\s+", ""));
                                String mime = switch (fmt) {
                                    case "mp3", "mpeg" -> "audio/mpeg";
                                    case "ogg" -> "audio/ogg";
                                    case "flac" -> "audio/flac";
                                    case "m4a", "mp4" -> "audio/mp4";
                                    case "webm" -> "audio/webm";
                                    default -> "audio/wav";
                                };
                                mediaBlobs.add(new CanonicalDtos.MediaBlob(mime, bytes));
                            } catch (IllegalArgumentException ignored) {
                            }
                        }
                    }
                    default -> {
                        if (part.has("text") && part.get("text").isTextual()) {
                            if (!textBuf.isEmpty()) textBuf.append("\n");
                            textBuf.append(part.get("text").asText());
                        }
                    }
                }
            }
        }
    }

    public static CanonicalDtos.MediaBlob decodeDataUri(String dataUri, String fallbackMime) {
        if (dataUri == null || !dataUri.startsWith("data:")) {
            return null;
        }
        int commaIdx = dataUri.indexOf(',');
        if (commaIdx <= 5) {
            return null;
        }
        String header = dataUri.substring(5, commaIdx);
        String payload = dataUri.substring(commaIdx + 1);
        String mime = fallbackMime;
        int semiIdx = header.indexOf(';');
        if (semiIdx > 0) {
            mime = header.substring(0, semiIdx).trim();
        } else if (!header.isBlank() && !header.equalsIgnoreCase("base64")) {
            mime = header.trim();
        }
        try {
            byte[] decoded = Base64.getDecoder().decode(payload.replaceAll("\\s+", ""));
            return new CanonicalDtos.MediaBlob(mime, decoded);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static String buildChunkJson(String id, long created, String model,
                                         ObjectNode delta, String finishReason,
                                         CanonicalDtos.UsageRollup usage) {
        ObjectNode root = MAPPER.createObjectNode();
        root.put("id", id);
        root.put("object", "chat.completion.chunk");
        root.put("created", created);
        root.put("model", model);

        ArrayNode choices = root.putArray("choices");
        ObjectNode choice = choices.addObject();
        choice.put("index", 0);
        choice.set("delta", delta);
        choice.putNull("logprobs");
        if (finishReason != null) {
            choice.put("finish_reason", finishReason);
        } else {
            choice.putNull("finish_reason");
        }

        if (usage != null) {
            root.set("usage", buildUsageNode(usage));
        }
        return root.toString();
    }

    private static String buildUsageChunkJson(String id, long created, String model,
                                              CanonicalDtos.UsageRollup usage) {
        ObjectNode root = MAPPER.createObjectNode();
        root.put("id", id);
        root.put("object", "chat.completion.chunk");
        root.put("created", created);
        root.put("model", model);
        root.putArray("choices");
        root.set("usage", buildUsageNode(usage));
        return root.toString();
    }

    private static ObjectNode buildUsageNode(CanonicalDtos.UsageRollup usage) {
        CanonicalDtos.UsageRollup u = usage != null ? usage : CanonicalDtos.UsageRollup.ZERO;
        ObjectNode node = MAPPER.createObjectNode();
        node.put("prompt_tokens", u.promptTokens());
        node.put("completion_tokens", u.completionTokens());
        node.put("total_tokens", u.totalTokens());
        return node;
    }
}
