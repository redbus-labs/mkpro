package com.mkpro.api.protocol;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.mkpro.api.ApiGatewayConfig;
import com.mkpro.api.engine.ApiTurnExecutor;
import com.mkpro.api.engine.ResponseStateStore;
import com.mkpro.api.model.CanonicalDtos;
import com.mkpro.api.model.VirtualModelRouter;
import com.mkpro.api.security.ApiAuthCorsFilter;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;

import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Phase 3 — Native OpenAI Responses API protocol adapter ({@code POST /v1/responses}
 * and {@code GET /v1/responses/{id}}), designed for OpenAI Codex CLI and Responses SDK clients.
 *
 * <p>Supports string or structured item-array {@code input} ({@code message}, {@code function_call},
 * {@code function_call_output}), multimodal content parts ({@code input_text}, {@code output_text},
 * {@code input_image}, {@code input_audio}), Responses and Chat tool declarations,
 * {@code previous_response_id} chaining via {@link ResponseStateStore}, and typed SSE streaming.
 */
public final class OpenAiResponsesAdapter {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final ApiTurnExecutor executor;
    private final ResponseStateStore responseStateStore;
    private final ApiAuthCorsFilter authCorsFilter;
    private volatile ApiGatewayConfig config;

    public OpenAiResponsesAdapter(ApiTurnExecutor executor,
                                  ResponseStateStore responseStateStore,
                                  ApiAuthCorsFilter authCorsFilter,
                                  ApiGatewayConfig config) {
        this.executor = executor;
        this.responseStateStore = responseStateStore != null ? responseStateStore : new ResponseStateStore();
        this.authCorsFilter = authCorsFilter;
        this.config = config;
    }

    public void updateConfig(ApiGatewayConfig config) {
        if (config != null) {
            this.config = config;
        }
    }

    /**
     * Dispatches {@code /v1/responses} and {@code /v1/responses/{id}}.
     */
    public void handle(HttpExchange exchange, String path) throws IOException {
        if ("/v1/responses".equals(path)) {
            handleCreateResponse(exchange);
            return;
        }
        if (path != null && path.startsWith("/v1/responses/")) {
            String rawId = path.substring("/v1/responses/".length());
            int slashIdx = rawId.indexOf('/');
            if (slashIdx >= 0) {
                rawId = rawId.substring(0, slashIdx);
            }
            handleGetResponse(exchange, rawId);
            return;
        }
        authCorsFilter.writeOpenAiError(exchange, 404,
                "Unknown Responses endpoint: " + path,
                "not_found_error", "not_found");
    }

    /**
     * {@code GET /v1/responses/{id}} — retrieves a previously stored response snapshot.
     */
    public void handleGetResponse(HttpExchange exchange, String rawId) throws IOException {
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            authCorsFilter.writeOpenAiError(exchange, 405,
                    "Method not allowed. Use GET.", "invalid_request_error", "method_not_allowed");
            return;
        }

        String responseId = URLDecoder.decode(rawId != null ? rawId : "", StandardCharsets.UTF_8).trim();
        Optional<ResponseStateStore.ResponseRecord> found = responseStateStore.get(responseId);
        if (found.isEmpty()) {
            authCorsFilter.writeOpenAiError(exchange, 404,
                    "Response '" + responseId + "' not found.",
                    "not_found_error", "not_found");
            return;
        }

        ResponseStateStore.ResponseRecord rec = found.get();
        List<CanonicalDtos.ToolCallYield> storedToolCalls = extractTrailingAssistantToolCalls(rec.transcriptSnapshot());
        ObjectNode responseNode = buildResponseObject(
                rec.responseId(),
                rec.createdAtMs() / 1000L,
                "completed",
                rec.model(),
                null,
                null,
                "msg_" + shortUuid(),
                rec.outputText(),
                storedToolCalls,
                rec.usage(),
                null,
                null
        );
        authCorsFilter.writeJson(exchange, 200, responseNode.toString());
    }

    /**
     * {@code POST /v1/responses} — creates a response (blocking JSON or typed SSE stream).
     */
    public void handleCreateResponse(HttpExchange exchange) throws IOException {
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
            canonical = parseRequest(reqNode, exchange.getRequestHeaders(), responseStateStore);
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

        String responseId = "resp_" + shortUuid();
        long createdAtMs = System.currentTimeMillis();
        long createdAtSec = createdAtMs / 1000L;

        String reasoningItemId = (result.reasoningContent() != null && !result.reasoningContent().isBlank())
                ? "rs_" + shortUuid() : null;
        String messageItemId = "msg_" + shortUuid();

        ObjectNode root = buildResponseObject(
                responseId,
                createdAtSec,
                "completed",
                canonical.requestedModel(),
                reasoningItemId,
                result.reasoningContent(),
                messageItemId,
                result.content(),
                result.toolCalls(),
                result.usage(),
                null,
                null
        );

        saveResponseSnapshot(responseId, result.sessionId(), canonical.requestedModel(),
                canonical.messages(), result.content(), result.toolCalls(), result.usage(), createdAtMs);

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
            String responseId = "resp_" + shortUuid();
            long createdAtMs = System.currentTimeMillis();
            long createdAtSec = createdAtMs / 1000L;
            String modelId = canonical.requestedModel();
            AtomicReference<String> sessionIdRef = new AtomicReference<>("");

            try (SseStreamWriter sse = new SseStreamWriter(exchange, authCorsFilter, cancellation::cancel)) {
                int heartbeatSec = config != null ? config.getHeartbeatSec() : ApiGatewayConfig.DEFAULT_HEARTBEAT_SEC;
                sse.startHeartbeat(heartbeatSec, false);

                StreamingState state = new StreamingState(responseId, createdAtSec, modelId, sse);
                state.emitResponseCreated();
                state.emitResponseInProgress();

                AtomicBoolean terminalSent = new AtomicBoolean(false);

                executor.executeStreaming(canonical, event -> {
                    if (sse.isClosed() || cancellation.isCancelled()) {
                        return;
                    }
                    switch (event.type()) {
                        case REASONING_DELTA -> {
                            if (event.text() != null && !event.text().isEmpty()) {
                                state.onReasoningDelta(event.text());
                            }
                        }
                        case CONTENT_DELTA -> {
                            if (event.text() != null && !event.text().isEmpty()) {
                                state.onContentDelta(event.text());
                            }
                        }
                        case TOOL_CALL_YIELD -> {
                            if (event.toolCall() != null) {
                                state.onToolCallYield(event.toolCall());
                            }
                        }
                        case COMPLETED -> {
                            if (terminalSent.compareAndSet(false, true)) {
                                CanonicalDtos.UsageRollup usage = event.usage() != null
                                        ? event.usage()
                                        : CanonicalDtos.UsageRollup.ZERO;
                                state.onCompleted(usage);
                                saveResponseSnapshot(responseId, sessionIdRef.get(), modelId,
                                        canonical.messages(), state.getAllContentText(),
                                        state.getToolCalls(), usage, createdAtMs);
                            }
                        }
                        case ERROR -> {
                            if (terminalSent.compareAndSet(false, true)) {
                                state.onError(
                                        event.errorCode() != null ? event.errorCode() : "internal_error",
                                        event.errorMessage() != null ? event.errorMessage() : "Unknown error");
                            }
                        }
                        default -> {}
                    }
                }, cancellation, sessionIdRef);

                if (!sse.isClosed() && terminalSent.compareAndSet(false, true)) {
                    state.onCompleted(CanonicalDtos.UsageRollup.ZERO);
                    saveResponseSnapshot(responseId, sessionIdRef.get(), modelId,
                            canonical.messages(), state.getAllContentText(),
                            state.getToolCalls(), CanonicalDtos.UsageRollup.ZERO, createdAtMs);
                }
            }
        }
    }

    private void saveResponseSnapshot(String responseId,
                                      String sessionId,
                                      String model,
                                      List<CanonicalDtos.CanonicalMessage> incomingMessages,
                                      String assistantText,
                                      List<CanonicalDtos.ToolCallYield> toolCalls,
                                      CanonicalDtos.UsageRollup usage,
                                      long createdAtMs) {
        List<CanonicalDtos.CanonicalMessage> transcript = new ArrayList<>(incomingMessages);
        boolean hasText = assistantText != null && !assistantText.isEmpty();
        boolean hasTools = toolCalls != null && !toolCalls.isEmpty();
        if (hasText || hasTools) {
            List<CanonicalDtos.ToolCallItem> items = new ArrayList<>();
            if (hasTools) {
                for (CanonicalDtos.ToolCallYield tc : toolCalls) {
                    items.add(new CanonicalDtos.ToolCallItem(tc.id(), tc.name(), tc.argumentsJson()));
                }
            }
            transcript.add(new CanonicalDtos.CanonicalMessage(
                    "assistant", hasText ? assistantText : "",
                    Collections.emptyList(), items, null, null));
        }
        responseStateStore.put(new ResponseStateStore.ResponseRecord(
                responseId,
                sessionId != null ? sessionId : "",
                model,
                assistantText != null ? assistantText : "",
                transcript,
                usage != null ? usage : CanonicalDtos.UsageRollup.ZERO,
                createdAtMs
        ));
    }

    static CanonicalDtos.CanonicalTurnRequest parseRequest(JsonNode root,
                                                           Headers headers,
                                                           ResponseStateStore store) {
        String model = root.has("model") && root.get("model").isTextual() && !root.get("model").asText().isBlank()
                ? root.get("model").asText().trim()
                : VirtualModelRouter.MODEL_AUTO;

        StringBuilder systemPromptBuilder = new StringBuilder();
        if (root.has("instructions") && root.get("instructions").isTextual()
                && !root.get("instructions").asText().isBlank()) {
            systemPromptBuilder.append(root.get("instructions").asText().trim());
        }

        JsonNode inputNode = root.get("input");
        if (inputNode == null || inputNode.isNull()) {
            throw new IllegalArgumentException("Field 'input' is required.");
        }

        List<CanonicalDtos.CanonicalMessage> parsedMessages = new ArrayList<>();
        if (inputNode.isTextual()) {
            parsedMessages.add(CanonicalDtos.CanonicalMessage.ofText("user", inputNode.asText()));
        } else if (inputNode.isArray()) {
            if (inputNode.isEmpty()) {
                throw new IllegalArgumentException("Field 'input' array must not be empty.");
            }
            for (JsonNode item : inputNode) {
                if (item.isTextual()) {
                    parsedMessages.add(CanonicalDtos.CanonicalMessage.ofText("user", item.asText()));
                    continue;
                }
                if (!item.isObject()) {
                    continue;
                }
                String type = item.path("type").asText("").trim().toLowerCase(Locale.ROOT);
                switch (type) {
                    case "function_call" -> {
                        String callId = item.path("call_id").asText(item.path("id").asText(""));
                        String name = item.path("name").asText("");
                        JsonNode argsNode = item.get("arguments");
                        String args = (argsNode == null || argsNode.isNull())
                                ? "{}"
                                : (argsNode.isTextual() ? argsNode.asText("{}") : argsNode.toString());
                        if (!name.isEmpty()) {
                            parsedMessages.add(new CanonicalDtos.CanonicalMessage(
                                    "assistant",
                                    "",
                                    Collections.emptyList(),
                                    List.of(new CanonicalDtos.ToolCallItem(callId, name, args)),
                                    null,
                                    null
                            ));
                        }
                    }
                    case "function_call_output" -> {
                        String callId = item.path("call_id").asText("");
                        String outputText = extractFunctionCallOutput(item.get("output"));
                        parsedMessages.add(new CanonicalDtos.CanonicalMessage(
                                "tool",
                                outputText,
                                Collections.emptyList(),
                                Collections.emptyList(),
                                callId.isEmpty() ? null : callId,
                                null
                        ));
                    }
                    case "computer_call" -> {
                        String callId = item.path("call_id").asText(item.path("id").asText(""));
                        JsonNode actionNode = item.get("action");
                        String args = (actionNode != null && !actionNode.isNull()) ? actionNode.toString() : "{}";
                        parsedMessages.add(new CanonicalDtos.CanonicalMessage(
                                "assistant",
                                "",
                                Collections.emptyList(),
                                List.of(new CanonicalDtos.ToolCallItem(callId, ComputerUseProtocolBridge.OPENAI_COMPUTER_USE_PREVIEW, args)),
                                null,
                                null
                        ));
                    }
                    case "computer_call_output" -> {
                        String callId = item.path("call_id").asText("");
                        StringBuilder outText = new StringBuilder();
                        List<CanonicalDtos.MediaBlob> outMedia = new ArrayList<>();
                        extractComputerCallOutput(item.get("output"), outText, outMedia);
                        parsedMessages.add(new CanonicalDtos.CanonicalMessage(
                                "tool",
                                outText.toString(),
                                outMedia,
                                Collections.emptyList(),
                                callId.isEmpty() ? null : callId,
                                ComputerUseProtocolBridge.OPENAI_COMPUTER_USE_PREVIEW
                        ));
                    }
                    case "reasoning" -> {
                        // Client-echoed reasoning items are skipped
                    }
                    default -> {
                        // "message" or role-bearing input item
                        String role = item.has("role") && item.get("role").isTextual()
                                ? item.get("role").asText("user").trim().toLowerCase(Locale.ROOT)
                                : "user";
                        StringBuilder textBuf = new StringBuilder();
                        List<CanonicalDtos.MediaBlob> mediaBlobs = new ArrayList<>();
                        parseResponsesContent(item.get("content"), textBuf, mediaBlobs);

                        if ("system".equals(role) || "developer".equals(role)) {
                            if (!textBuf.isEmpty()) {
                                if (!systemPromptBuilder.isEmpty()) systemPromptBuilder.append("\n\n");
                                systemPromptBuilder.append(textBuf);
                            }
                        } else if (!textBuf.isEmpty() || !mediaBlobs.isEmpty()) {
                            parsedMessages.add(new CanonicalDtos.CanonicalMessage(
                                    role, textBuf.toString(), mediaBlobs,
                                    Collections.emptyList(), null, null));
                        }
                    }
                }
            }
        } else {
            throw new IllegalArgumentException("Field 'input' must be a string or an array of input items.");
        }

        if (parsedMessages.isEmpty()) {
            throw new IllegalArgumentException("Field 'input' did not contain any actionable messages or tool outputs.");
        }

        // Integrate previous_response_id transcript history if available
        String previousResponseId = root.has("previous_response_id") && root.get("previous_response_id").isTextual()
                && !root.get("previous_response_id").asText().isBlank()
                ? root.get("previous_response_id").asText().trim()
                : null;

        List<CanonicalDtos.CanonicalMessage> finalMessages = parsedMessages;
        if (previousResponseId != null && store != null) {
            Optional<ResponseStateStore.ResponseRecord> prevRec = store.get(previousResponseId);
            if (prevRec.isPresent() && !prevRec.get().transcriptSnapshot().isEmpty()) {
                List<CanonicalDtos.CanonicalMessage> prevSnap = prevRec.get().transcriptSnapshot();
                boolean alreadyIncludesHistory = parsedMessages.size() >= prevSnap.size()
                        && parsedMessages.get(0).role().equalsIgnoreCase(prevSnap.get(0).role())
                        && parsedMessages.get(0).text().equals(prevSnap.get(0).text());
                if (!alreadyIncludesHistory) {
                    List<CanonicalDtos.CanonicalMessage> combined = new ArrayList<>(prevSnap);
                    combined.addAll(parsedMessages);
                    finalMessages = combined;
                }
            }
        }

        // Parse tools: native Responses format {type:"function", name, description, parameters},
        // OpenAI Computer Use {type:"computer_use_preview", ...},
        // AND nested Chat Completions fallback {type:"function", function:{name, description, parameters}}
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
                JsonNode fn = (toolNode.has("function") && toolNode.get("function").isObject())
                        ? toolNode.get("function")
                        : toolNode;
                String name = fn.path("name").asText("").trim();
                if (name.isEmpty()) {
                    continue;
                }
                String desc = fn.path("description").asText("");
                JsonNode paramsNode = fn.has("parameters") ? fn.get("parameters") : fn.get("input_schema");
                String paramsJson = (paramsNode != null && !paramsNode.isNull()) ? paramsNode.toString() : "{}";
                tools.add(new CanonicalDtos.ClientToolDefinition(name, desc, paramsJson));
            }
        }

        boolean stream = root.has("stream") && root.get("stream").asBoolean(false);

        Integer maxTokens = null;
        if (root.has("max_output_tokens") && root.get("max_output_tokens").isNumber()) {
            maxTokens = root.get("max_output_tokens").asInt();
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
                .protocol(CanonicalDtos.Protocol.OPENAI_RESPONSES)
                .requestId("req-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12))
                .requestedModel(model)
                .systemPrompt(systemPromptBuilder.isEmpty() ? null : systemPromptBuilder.toString())
                .messages(finalMessages)
                .tools(tools)
                .stream(stream)
                .includeUsage(true)
                .maxTokens(maxTokens)
                .temperature(temperature)
                .sessionIdHeader(sessionIdHeader)
                .previousResponseId(previousResponseId)
                .explicitModeHeader(explicitModeHeader)
                .fastPathHint(fastPathHint)
                .build();
    }

    private static void extractComputerCallOutput(JsonNode outputNode,
                                                  StringBuilder textBuf,
                                                  List<CanonicalDtos.MediaBlob> mediaBlobs) {
        if (outputNode == null || outputNode.isNull()) {
            return;
        }
        if (outputNode.isTextual()) {
            textBuf.append(outputNode.asText());
            return;
        }
        if (outputNode.isObject()) {
            String imageUrl = "";
            if (outputNode.has("image_url")) {
                JsonNode iu = outputNode.get("image_url");
                imageUrl = iu.isTextual() ? iu.asText("") : iu.path("url").asText("");
            } else if (outputNode.has("url")) {
                imageUrl = outputNode.path("url").asText("");
            }
            if (!imageUrl.isBlank()) {
                CanonicalDtos.MediaBlob blob = OpenAiChatAdapter.decodeDataUri(imageUrl, "image/png");
                if (blob != null) {
                    mediaBlobs.add(blob);
                } else {
                    if (!textBuf.isEmpty()) textBuf.append("\n");
                    textBuf.append("[Computer Screenshot URL: ").append(imageUrl).append("]");
                }
            }
            if (outputNode.has("text") && outputNode.get("text").isTextual()) {
                if (!textBuf.isEmpty()) textBuf.append("\n");
                textBuf.append(outputNode.get("text").asText());
            }
            return;
        }
        if (outputNode.isArray()) {
            for (JsonNode part : outputNode) {
                extractComputerCallOutput(part, textBuf, mediaBlobs);
            }
        }
    }

    private static String extractFunctionCallOutput(JsonNode outputNode) {
        if (outputNode == null || outputNode.isNull()) {
            return "";
        }
        if (outputNode.isTextual()) {
            return outputNode.asText();
        }
        if (outputNode.isArray()) {
            StringBuilder sb = new StringBuilder();
            for (JsonNode part : outputNode) {
                if (part.isTextual()) {
                    if (!sb.isEmpty()) sb.append("\n");
                    sb.append(part.asText());
                } else if (part.isObject() && part.has("text") && part.get("text").isTextual()) {
                    if (!sb.isEmpty()) sb.append("\n");
                    sb.append(part.get("text").asText());
                } else {
                    if (!sb.isEmpty()) sb.append("\n");
                    sb.append(part.toString());
                }
            }
            return sb.toString();
        }
        return outputNode.toString();
    }

    private static void parseResponsesContent(JsonNode contentNode,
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
                String type = part.path("type").asText("").trim().toLowerCase(Locale.ROOT);
                switch (type) {
                    case "input_text", "output_text", "text" -> {
                        String t = part.path("text").asText("");
                        if (!t.isEmpty()) {
                            if (!textBuf.isEmpty()) textBuf.append("\n");
                            textBuf.append(t);
                        }
                    }
                    case "input_image", "image_url" -> {
                        String url;
                        if (part.has("image_url")) {
                            url = part.get("image_url").isTextual()
                                    ? part.get("image_url").asText()
                                    : part.get("image_url").path("url").asText("");
                        } else {
                            url = part.path("url").asText("");
                        }
                        CanonicalDtos.MediaBlob blob = OpenAiChatAdapter.decodeDataUri(url, "image/png");
                        if (blob != null) {
                            mediaBlobs.add(blob);
                        } else if (!url.isBlank()) {
                            if (!textBuf.isEmpty()) textBuf.append("\n");
                            textBuf.append("[Image URL: ").append(url).append("]");
                        }
                    }
                    case "input_audio" -> {
                        JsonNode audio = part.has("input_audio") && part.get("input_audio").isObject()
                                ? part.get("input_audio")
                                : part;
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

    private static List<CanonicalDtos.ToolCallYield> extractTrailingAssistantToolCalls(
            List<CanonicalDtos.CanonicalMessage> transcript) {
        if (transcript == null || transcript.isEmpty()) {
            return Collections.emptyList();
        }
        CanonicalDtos.CanonicalMessage last = transcript.get(transcript.size() - 1);
        if (!"assistant".equalsIgnoreCase(last.role()) || last.toolCalls().isEmpty()) {
            return Collections.emptyList();
        }
        List<CanonicalDtos.ToolCallYield> calls = new ArrayList<>();
        for (CanonicalDtos.ToolCallItem tc : last.toolCalls()) {
            calls.add(new CanonicalDtos.ToolCallYield(tc.id(), tc.name(), tc.argumentsJson()));
        }
        return calls;
    }

    private static ObjectNode buildResponseObject(String responseId,
                                                  long createdAtSec,
                                                  String status,
                                                  String model,
                                                  String reasoningItemId,
                                                  String reasoningText,
                                                  String messageItemId,
                                                  String contentText,
                                                  List<CanonicalDtos.ToolCallYield> toolCalls,
                                                  CanonicalDtos.UsageRollup usage,
                                                  String errorCode,
                                                  String errorMessage) {
        ObjectNode root = MAPPER.createObjectNode();
        root.put("id", responseId);
        root.put("object", "response");
        root.put("created_at", createdAtSec);
        root.put("status", status);
        root.put("model", model);

        if (errorMessage != null && !errorMessage.isBlank()) {
            ObjectNode err = root.putObject("error");
            err.put("code", errorCode != null ? errorCode : "server_error");
            err.put("message", errorMessage);
        } else {
            root.putNull("error");
        }

        ArrayNode output = root.putArray("output");
        if (reasoningText != null && !reasoningText.isBlank()) {
            output.add(buildReasoningItem(
                    reasoningItemId != null ? reasoningItemId : ("rs_" + shortUuid()),
                    "completed",
                    reasoningText
            ));
        }

        boolean hasToolCalls = toolCalls != null && !toolCalls.isEmpty();
        boolean hasText = contentText != null && !contentText.isEmpty();
        if ("completed".equals(status) && (hasText || !hasToolCalls)) {
            output.add(buildMessageItem(
                    messageItemId != null ? messageItemId : ("msg_" + shortUuid()),
                    "completed",
                    contentText != null ? contentText : ""
            ));
        }

        if (hasToolCalls) {
            for (CanonicalDtos.ToolCallYield tc : toolCalls) {
                if (ComputerUseProtocolBridge.isOpenAiComputerToolName(tc.name())) {
                    output.add(buildComputerCallItem(
                            "cu_" + shortUuid(),
                            "completed",
                            tc.id(),
                            tc.argumentsJson()
                    ));
                } else {
                    output.add(buildFunctionCallItem(
                            "fc_" + shortUuid(),
                            "completed",
                            tc.id(),
                            tc.name(),
                            tc.argumentsJson() != null ? tc.argumentsJson() : "{}"
                    ));
                }
            }
        }

        root.put("output_text", contentText != null ? contentText : "");
        root.set("usage", buildUsageNode(usage));
        return root;
    }

    private static ObjectNode buildReasoningItem(String id, String status, String summaryText) {
        ObjectNode item = MAPPER.createObjectNode();
        item.put("id", id);
        item.put("type", "reasoning");
        item.put("status", status);
        ArrayNode summary = item.putArray("summary");
        if (summaryText != null && !summaryText.isEmpty()) {
            ObjectNode part = summary.addObject();
            part.put("type", "summary_text");
            part.put("text", summaryText);
        }
        return item;
    }

    private static ObjectNode buildMessageItem(String id, String status, String text) {
        ObjectNode item = MAPPER.createObjectNode();
        item.put("id", id);
        item.put("type", "message");
        item.put("status", status);
        item.put("role", "assistant");
        ArrayNode content = item.putArray("content");
        if (text != null) {
            content.add(buildOutputTextPart(text));
        }
        return item;
    }

    private static ObjectNode buildOutputTextPart(String text) {
        ObjectNode part = MAPPER.createObjectNode();
        part.put("type", "output_text");
        part.put("text", text != null ? text : "");
        part.putArray("annotations");
        return part;
    }

    private static ObjectNode buildFunctionCallItem(String itemId,
                                                    String status,
                                                    String callId,
                                                    String name,
                                                    String arguments) {
        ObjectNode item = MAPPER.createObjectNode();
        item.put("id", itemId);
        item.put("type", "function_call");
        item.put("status", status);
        item.put("call_id", callId);
        item.put("name", name);
        item.put("arguments", arguments != null ? arguments : "{}");
        return item;
    }

    private static ObjectNode buildComputerCallItem(String itemId,
                                                    String status,
                                                    String callId,
                                                    String argumentsJson) {
        ObjectNode item = MAPPER.createObjectNode();
        item.put("id", itemId);
        item.put("type", "computer_call");
        item.put("call_id", callId);
        item.set("action", ComputerUseProtocolBridge.buildOpenAiComputerCallAction(argumentsJson));
        item.putArray("pending_safety_checks");
        item.put("status", status);
        return item;
    }

    private static ObjectNode buildUsageNode(CanonicalDtos.UsageRollup usage) {
        CanonicalDtos.UsageRollup u = usage != null ? usage : CanonicalDtos.UsageRollup.ZERO;
        ObjectNode node = MAPPER.createObjectNode();
        node.put("input_tokens", u.promptTokens());
        node.put("output_tokens", u.completionTokens());
        node.put("total_tokens", u.totalTokens());
        return node;
    }

    private static String shortUuid() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 24);
    }

    /**
     * Stateful SSE emitter enforcing strict OpenAI Responses API event ordering across
     * reasoning items, message output_text items, and function_call items.
     */
    private static final class StreamingState {
        private final String responseId;
        private final long createdAtSec;
        private final String modelId;
        private final SseStreamWriter sse;
        private final AtomicInteger seq = new AtomicInteger(0);
        private final ArrayNode completedOutputItems = MAPPER.createArrayNode();
        private final StringBuilder allContent = new StringBuilder();
        private final List<CanonicalDtos.ToolCallYield> toolCalls = new ArrayList<>();

        private int nextOutputIndex = 0;

        private boolean reasoningOpen = false;
        private String activeReasoningItemId;
        private int activeReasoningOutputIndex = -1;
        private StringBuilder activeReasoningBuf;

        private boolean messageOpen = false;
        private String activeMessageItemId;
        private int activeMessageOutputIndex = -1;
        private StringBuilder activeMessageBuf;

        StreamingState(String responseId, long createdAtSec, String modelId, SseStreamWriter sse) {
            this.responseId = responseId;
            this.createdAtSec = createdAtSec;
            this.modelId = modelId;
            this.sse = sse;
        }

        String getAllContentText() {
            return allContent.toString();
        }

        List<CanonicalDtos.ToolCallYield> getToolCalls() {
            return List.copyOf(toolCalls);
        }

        synchronized void emitResponseCreated() {
            ObjectNode evt = MAPPER.createObjectNode();
            evt.put("type", "response.created");
            evt.put("sequence_number", seq.getAndIncrement());
            evt.set("response", buildSkeletonResponse("in_progress", null, null, null));
            sse.writeNamedEvent("response.created", evt.toString());
        }

        synchronized void emitResponseInProgress() {
            ObjectNode evt = MAPPER.createObjectNode();
            evt.put("type", "response.in_progress");
            evt.put("sequence_number", seq.getAndIncrement());
            evt.set("response", buildSkeletonResponse("in_progress", null, null, null));
            sse.writeNamedEvent("response.in_progress", evt.toString());
        }

        synchronized void onReasoningDelta(String delta) {
            if (messageOpen) {
                closeMessageItem();
            }
            if (!reasoningOpen) {
                activeReasoningItemId = "rs_" + shortUuid();
                activeReasoningOutputIndex = nextOutputIndex++;
                activeReasoningBuf = new StringBuilder();
                reasoningOpen = true;

                ObjectNode added = MAPPER.createObjectNode();
                added.put("type", "response.output_item.added");
                added.put("sequence_number", seq.getAndIncrement());
                added.put("output_index", activeReasoningOutputIndex);
                added.set("item", buildReasoningItem(activeReasoningItemId, "in_progress", null));
                sse.writeNamedEvent("response.output_item.added", added.toString());
            }
            activeReasoningBuf.append(delta);

            ObjectNode deltaEvt = MAPPER.createObjectNode();
            deltaEvt.put("type", "response.reasoning_summary_text.delta");
            deltaEvt.put("sequence_number", seq.getAndIncrement());
            deltaEvt.put("item_id", activeReasoningItemId);
            deltaEvt.put("output_index", activeReasoningOutputIndex);
            deltaEvt.put("summary_index", 0);
            deltaEvt.put("delta", delta);
            sse.writeNamedEvent("response.reasoning_summary_text.delta", deltaEvt.toString());
        }

        synchronized void onContentDelta(String delta) {
            if (reasoningOpen) {
                closeReasoningItem();
            }
            if (!messageOpen) {
                activeMessageItemId = "msg_" + shortUuid();
                activeMessageOutputIndex = nextOutputIndex++;
                activeMessageBuf = new StringBuilder();
                messageOpen = true;

                ObjectNode itemSkeleton = MAPPER.createObjectNode();
                itemSkeleton.put("id", activeMessageItemId);
                itemSkeleton.put("type", "message");
                itemSkeleton.put("status", "in_progress");
                itemSkeleton.put("role", "assistant");
                itemSkeleton.putArray("content");

                ObjectNode added = MAPPER.createObjectNode();
                added.put("type", "response.output_item.added");
                added.put("sequence_number", seq.getAndIncrement());
                added.put("output_index", activeMessageOutputIndex);
                added.set("item", itemSkeleton);
                sse.writeNamedEvent("response.output_item.added", added.toString());

                ObjectNode partAdded = MAPPER.createObjectNode();
                partAdded.put("type", "response.content_part.added");
                partAdded.put("sequence_number", seq.getAndIncrement());
                partAdded.put("item_id", activeMessageItemId);
                partAdded.put("output_index", activeMessageOutputIndex);
                partAdded.put("content_index", 0);
                partAdded.set("part", buildOutputTextPart(""));
                sse.writeNamedEvent("response.content_part.added", partAdded.toString());
            }
            activeMessageBuf.append(delta);
            allContent.append(delta);

            ObjectNode deltaEvt = MAPPER.createObjectNode();
            deltaEvt.put("type", "response.output_text.delta");
            deltaEvt.put("sequence_number", seq.getAndIncrement());
            deltaEvt.put("item_id", activeMessageItemId);
            deltaEvt.put("output_index", activeMessageOutputIndex);
            deltaEvt.put("content_index", 0);
            deltaEvt.put("delta", delta);
            sse.writeNamedEvent("response.output_text.delta", deltaEvt.toString());
        }

        synchronized void onToolCallYield(CanonicalDtos.ToolCallYield tc) {
            if (reasoningOpen) {
                closeReasoningItem();
            }
            if (messageOpen) {
                closeMessageItem();
            }
            toolCalls.add(tc);

            int outputIdx = nextOutputIndex++;
            String args = tc.argumentsJson() != null ? tc.argumentsJson() : "{}";

            if (ComputerUseProtocolBridge.isOpenAiComputerToolName(tc.name())) {
                String cuItemId = "cu_" + shortUuid();

                ObjectNode added = MAPPER.createObjectNode();
                added.put("type", "response.output_item.added");
                added.put("sequence_number", seq.getAndIncrement());
                added.put("output_index", outputIdx);
                added.set("item", buildComputerCallItem(cuItemId, "in_progress", tc.id(), args));
                sse.writeNamedEvent("response.output_item.added", added.toString());

                ObjectNode completedCu = buildComputerCallItem(cuItemId, "completed", tc.id(), args);
                completedOutputItems.add(completedCu);

                ObjectNode itemDone = MAPPER.createObjectNode();
                itemDone.put("type", "response.output_item.done");
                itemDone.put("sequence_number", seq.getAndIncrement());
                itemDone.put("output_index", outputIdx);
                itemDone.set("item", completedCu);
                sse.writeNamedEvent("response.output_item.done", itemDone.toString());
                return;
            }

            String fcItemId = "fc_" + shortUuid();

            ObjectNode added = MAPPER.createObjectNode();
            added.put("type", "response.output_item.added");
            added.put("sequence_number", seq.getAndIncrement());
            added.put("output_index", outputIdx);
            added.set("item", buildFunctionCallItem(fcItemId, "in_progress", tc.id(), tc.name(), ""));
            sse.writeNamedEvent("response.output_item.added", added.toString());

            ObjectNode argsDelta = MAPPER.createObjectNode();
            argsDelta.put("type", "response.function_call_arguments.delta");
            argsDelta.put("sequence_number", seq.getAndIncrement());
            argsDelta.put("item_id", fcItemId);
            argsDelta.put("output_index", outputIdx);
            argsDelta.put("delta", args);
            sse.writeNamedEvent("response.function_call_arguments.delta", argsDelta.toString());

            ObjectNode argsDone = MAPPER.createObjectNode();
            argsDone.put("type", "response.function_call_arguments.done");
            argsDone.put("sequence_number", seq.getAndIncrement());
            argsDone.put("item_id", fcItemId);
            argsDone.put("output_index", outputIdx);
            argsDone.put("name", tc.name());
            argsDone.put("arguments", args);
            sse.writeNamedEvent("response.function_call_arguments.done", argsDone.toString());

            ObjectNode completedFc = buildFunctionCallItem(fcItemId, "completed", tc.id(), tc.name(), args);
            completedOutputItems.add(completedFc);

            ObjectNode itemDone = MAPPER.createObjectNode();
            itemDone.put("type", "response.output_item.done");
            itemDone.put("sequence_number", seq.getAndIncrement());
            itemDone.put("output_index", outputIdx);
            itemDone.set("item", completedFc);
            sse.writeNamedEvent("response.output_item.done", itemDone.toString());
        }

        synchronized void onCompleted(CanonicalDtos.UsageRollup usage) {
            if (reasoningOpen) {
                closeReasoningItem();
            }
            if (messageOpen) {
                closeMessageItem();
            }

            ObjectNode completedResponse = buildSkeletonResponse("completed", usage, null, null);
            completedResponse.set("output", completedOutputItems.deepCopy());
            completedResponse.put("output_text", allContent.toString());

            ObjectNode evt = MAPPER.createObjectNode();
            evt.put("type", "response.completed");
            evt.put("sequence_number", seq.getAndIncrement());
            evt.set("response", completedResponse);
            sse.writeNamedEvent("response.completed", evt.toString());
        }

        synchronized void onError(String errorCode, String errorMessage) {
            if (reasoningOpen) {
                closeReasoningItem();
            }
            if (messageOpen) {
                closeMessageItem();
            }

            ObjectNode failedResponse = buildSkeletonResponse("failed", null, errorCode, errorMessage);
            failedResponse.set("output", completedOutputItems.deepCopy());
            failedResponse.put("output_text", allContent.toString());

            ObjectNode evt = MAPPER.createObjectNode();
            evt.put("type", "response.failed");
            evt.put("sequence_number", seq.getAndIncrement());
            evt.set("response", failedResponse);
            sse.writeNamedEvent("response.failed", evt.toString());
        }

        private void closeReasoningItem() {
            String fullReasoning = activeReasoningBuf != null ? activeReasoningBuf.toString() : "";

            ObjectNode textDone = MAPPER.createObjectNode();
            textDone.put("type", "response.reasoning_summary_text.done");
            textDone.put("sequence_number", seq.getAndIncrement());
            textDone.put("item_id", activeReasoningItemId);
            textDone.put("output_index", activeReasoningOutputIndex);
            textDone.put("summary_index", 0);
            textDone.put("text", fullReasoning);
            sse.writeNamedEvent("response.reasoning_summary_text.done", textDone.toString());

            ObjectNode completedItem = buildReasoningItem(activeReasoningItemId, "completed", fullReasoning);
            completedOutputItems.add(completedItem);

            ObjectNode itemDone = MAPPER.createObjectNode();
            itemDone.put("type", "response.output_item.done");
            itemDone.put("sequence_number", seq.getAndIncrement());
            itemDone.put("output_index", activeReasoningOutputIndex);
            itemDone.set("item", completedItem);
            sse.writeNamedEvent("response.output_item.done", itemDone.toString());

            reasoningOpen = false;
            activeReasoningItemId = null;
            activeReasoningOutputIndex = -1;
            activeReasoningBuf = null;
        }

        private void closeMessageItem() {
            String fullText = activeMessageBuf != null ? activeMessageBuf.toString() : "";

            ObjectNode textDone = MAPPER.createObjectNode();
            textDone.put("type", "response.output_text.done");
            textDone.put("sequence_number", seq.getAndIncrement());
            textDone.put("item_id", activeMessageItemId);
            textDone.put("output_index", activeMessageOutputIndex);
            textDone.put("content_index", 0);
            textDone.put("text", fullText);
            sse.writeNamedEvent("response.output_text.done", textDone.toString());

            ObjectNode partDone = MAPPER.createObjectNode();
            partDone.put("type", "response.content_part.done");
            partDone.put("sequence_number", seq.getAndIncrement());
            partDone.put("item_id", activeMessageItemId);
            partDone.put("output_index", activeMessageOutputIndex);
            partDone.put("content_index", 0);
            partDone.set("part", buildOutputTextPart(fullText));
            sse.writeNamedEvent("response.content_part.done", partDone.toString());

            ObjectNode completedItem = buildMessageItem(activeMessageItemId, "completed", fullText);
            completedOutputItems.add(completedItem);

            ObjectNode itemDone = MAPPER.createObjectNode();
            itemDone.put("type", "response.output_item.done");
            itemDone.put("sequence_number", seq.getAndIncrement());
            itemDone.put("output_index", activeMessageOutputIndex);
            itemDone.set("item", completedItem);
            sse.writeNamedEvent("response.output_item.done", itemDone.toString());

            messageOpen = false;
            activeMessageItemId = null;
            activeMessageOutputIndex = -1;
            activeMessageBuf = null;
        }

        private ObjectNode buildSkeletonResponse(String status,
                                                 CanonicalDtos.UsageRollup usage,
                                                 String errorCode,
                                                 String errorMessage) {
            ObjectNode resp = MAPPER.createObjectNode();
            resp.put("id", responseId);
            resp.put("object", "response");
            resp.put("created_at", createdAtSec);
            resp.put("status", status);
            resp.put("model", modelId);
            if (errorMessage != null && !errorMessage.isBlank()) {
                ObjectNode err = resp.putObject("error");
                err.put("code", errorCode != null ? errorCode : "server_error");
                err.put("message", errorMessage);
            } else {
                resp.putNull("error");
            }
            resp.putArray("output");
            resp.put("output_text", "");
            if (usage != null) {
                resp.set("usage", buildUsageNode(usage));
            } else {
                resp.putNull("usage");
            }
            return resp;
        }
    }
}
