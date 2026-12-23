package com.mkpro.api.protocol;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.mkpro.api.ApiGatewayConfig;
import com.mkpro.api.engine.ApiTurnExecutor;
import com.mkpro.api.model.VirtualModelRouter;
import com.mkpro.api.security.ApiAuthCorsFilter;
import com.mkpro.core.MkProContext;
import com.sun.net.httpserver.HttpExchange;

import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Handles OpenAI/vLLM discovery, health, and tokenization endpoints:
 * <ul>
 *   <li>{@code GET /v1/models}</li>
 *   <li>{@code GET /v1/models/{id}}</li>
 *   <li>{@code GET /health}</li>
 *   <li>{@code POST /tokenize}</li>
 * </ul>
 */
public final class ModelsAndHealthAdapter {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Pattern TOKEN_CHUNK_PATTERN = Pattern.compile("\\w+|[^\\w\\s]+|\\s+");
    private static final int DEFAULT_CODEX_CONTEXT_WINDOW = 250_000;

    private final MkProContext context;
    private final VirtualModelRouter router;
    private final ApiTurnExecutor executor;
    private final ApiAuthCorsFilter authCorsFilter;
    private volatile ApiGatewayConfig config;

    public ModelsAndHealthAdapter(MkProContext context,
                                  VirtualModelRouter router,
                                  ApiTurnExecutor executor,
                                  ApiAuthCorsFilter authCorsFilter,
                                  ApiGatewayConfig config) {
        this.context = context;
        this.router = router;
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
     * {@code GET /v1/models} — returns OpenAI/vLLM compatible model list, or the
     * Codex Desktop / Codex CLI {@code ModelsResponse} catalog when {@code client_version=}
     * is present in the query string.
     */
    public void handleListModels(HttpExchange exchange) throws IOException {
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            authCorsFilter.writeOpenAiError(exchange, 405, "Method not allowed. Use GET.", "invalid_request_error", "method_not_allowed");
            return;
        }

        List<VirtualModelRouter.VirtualModelInfo> models = router.listModels(context);
        String query = exchange.getRequestURI() != null ? exchange.getRequestURI().getQuery() : null;
        if (hasQueryParam(query, "client_version")) {
            authCorsFilter.writeJson(exchange, 200, buildCodexModelsResponse(models).toString());
            return;
        }

        ObjectNode root = MAPPER.createObjectNode();
        root.put("object", "list");
        ArrayNode data = root.putArray("data");
        for (VirtualModelRouter.VirtualModelInfo info : models) {
            data.add(toModelObjectNode(info));
        }

        authCorsFilter.writeJson(exchange, 200, root.toString());
    }

    /**
     * {@code GET /v1/models/{id}} — returns a single model entry or OpenAI 404.
     */
    public void handleGetModel(HttpExchange exchange, String rawId) throws IOException {
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            authCorsFilter.writeOpenAiError(exchange, 405, "Method not allowed. Use GET.", "invalid_request_error", "method_not_allowed");
            return;
        }

        String modelId = URLDecoder.decode(rawId, StandardCharsets.UTF_8);
        Optional<VirtualModelRouter.VirtualModelInfo> found = router.findModel(context, modelId);
        if (found.isEmpty()) {
            authCorsFilter.writeOpenAiError(exchange, 404,
                    "The model '" + modelId + "' does not exist.",
                    "not_found_error", "model_not_found");
            return;
        }

        authCorsFilter.writeJson(exchange, 200, toModelObjectNode(found.get()).toString());
    }

    /**
     * {@code GET /health} — liveness &amp; readiness probe.
     * Returns HTTP 200 {@code {"status":"ok","ready":true,...}} when the runner is initialized,
     * and HTTP 503 {@code {"status":"degraded","ready":false,...}} when {@code context.getRunner() == null}.
     */
    public void handleHealth(HttpExchange exchange) throws IOException {
        boolean ready = (executor != null)
                ? executor.isReady()
                : (context != null && context.getRunner() != null);
        List<VirtualModelRouter.VirtualModelInfo> models = router.listModels(context);
        ObjectNode root = MAPPER.createObjectNode();
        root.put("status", ready ? "ok" : "degraded");
        root.put("ready", ready);
        root.put("models", models.size());
        root.put("active_turns", executor != null ? executor.getActiveTurns() : 0);
        root.put("max_concurrent_turns", executor != null ? executor.getMaxConcurrentTurns() : 0);
        if (config != null) {
            root.put("mode", config.getDefaultMode().name().toLowerCase());
            root.put("approval_policy", config.getApprovalPolicy().name().toLowerCase());
        }
        authCorsFilter.writeJson(exchange, ready ? 200 : 503, root.toString());
    }

    /**
     * {@code POST /tokenize} — fast local token count + synthetic token IDs for vLLM compatibility.
     */
    public void handleTokenize(HttpExchange exchange) throws IOException {
        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            authCorsFilter.writeOpenAiError(exchange, 405, "Method not allowed. Use POST.", "invalid_request_error", "method_not_allowed");
            return;
        }

        byte[] body;
        try {
            body = authCorsFilter.readRequestBody(exchange);
        } catch (ApiAuthCorsFilter.PayloadTooLargeException e) {
            authCorsFilter.writeOpenAiError(exchange, 413, e.getMessage(), "invalid_request_error", "payload_too_large");
            return;
        }

        JsonNode req;
        try {
            req = MAPPER.readTree(body);
        } catch (Exception e) {
            authCorsFilter.writeOpenAiError(exchange, 400, "Invalid JSON body: " + e.getMessage(),
                    "invalid_request_error", "invalid_json");
            return;
        }

        StringBuilder textToTokenize = new StringBuilder();
        if (req.has("prompt") && req.get("prompt").isTextual()) {
            textToTokenize.append(req.get("prompt").asText());
        } else if (req.has("messages") && req.get("messages").isArray()) {
            for (JsonNode msg : req.get("messages")) {
                if (msg.has("role")) {
                    textToTokenize.append(msg.get("role").asText()).append(": ");
                }
                JsonNode content = msg.get("content");
                if (content != null) {
                    if (content.isTextual()) {
                        textToTokenize.append(content.asText()).append("\n");
                    } else if (content.isArray()) {
                        for (JsonNode part : content) {
                            if (part.has("text") && part.get("text").isTextual()) {
                                textToTokenize.append(part.get("text").asText()).append(" ");
                            }
                        }
                        textToTokenize.append("\n");
                    }
                }
            }
        }

        List<Integer> tokens = estimateTokens(textToTokenize.toString());
        ObjectNode resp = MAPPER.createObjectNode();
        resp.put("count", tokens.size());
        resp.put("max_model_len", VirtualModelRouter.DEFAULT_MAX_MODEL_LEN);
        ArrayNode tokensArr = resp.putArray("tokens");
        for (int tok : tokens) {
            tokensArr.add(tok);
        }

        authCorsFilter.writeJson(exchange, 200, resp.toString());
    }

    /**
     * Fast deterministic local BPE-like token estimator (subword chunking ~4 chars/token).
     */
    public static List<Integer> estimateTokens(String text) {
        List<Integer> ids = new ArrayList<>();
        if (text == null || text.isEmpty()) {
            return ids;
        }
        Matcher m = TOKEN_CHUNK_PATTERN.matcher(text);
        while (m.find()) {
            String chunk = m.group();
            if (chunk.length() <= 4) {
                ids.add((chunk.hashCode() & 0x7fffffff) % 100_000 + 1);
            } else {
                for (int i = 0; i < chunk.length(); i += 4) {
                    String sub = chunk.substring(i, Math.min(chunk.length(), i + 4));
                    ids.add((sub.hashCode() & 0x7fffffff) % 100_000 + 1);
                }
            }
        }
        return ids;
    }

    private static ObjectNode toModelObjectNode(VirtualModelRouter.VirtualModelInfo info) {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("id", info.id());
        node.put("object", "model");
        node.put("created", info.created());
        node.put("owned_by", info.ownedBy());
        node.put("root", info.id());
        node.putNull("parent");
        node.put("max_model_len", info.maxModelLen());
        node.putArray("permission");
        return node;
    }

    private record CodexModelEntry(VirtualModelRouter.VirtualModelInfo info, int priority, String visibility) {}

    private static boolean hasQueryParam(String query, String paramName) {
        if (query == null || query.isEmpty()) {
            return false;
        }
        String prefix = paramName + "=";
        for (String part : query.split("&")) {
            if (part.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    private static ObjectNode buildCodexModelsResponse(List<VirtualModelRouter.VirtualModelInfo> models) {
        List<CodexModelEntry> entries = new ArrayList<>(models.size());
        List<VirtualModelRouter.VirtualModelInfo> hiddenModels = new ArrayList<>();
        int nextSpecialistPriority = 4;

        for (VirtualModelRouter.VirtualModelInfo info : models) {
            String lower = info.id().toLowerCase(Locale.ROOT);
            boolean isMkPro = lower.startsWith("mkpro-") || "mkpro".equals(lower);
            if (!isMkPro) {
                hiddenModels.add(info);
                continue;
            }
            int priority = switch (lower) {
                case VirtualModelRouter.MODEL_AUTO -> 0;
                case VirtualModelRouter.MODEL_AUTO_PASSTHROUGH -> 1;
                case "mkpro-coder" -> 2;
                case "mkpro-architect" -> 3;
                default -> nextSpecialistPriority++;
            };
            entries.add(new CodexModelEntry(info, priority, "list"));
        }
        for (VirtualModelRouter.VirtualModelInfo info : hiddenModels) {
            entries.add(new CodexModelEntry(info, nextSpecialistPriority++, "hide"));
        }

        entries.sort(Comparator.comparingInt(CodexModelEntry::priority));

        ObjectNode root = MAPPER.createObjectNode();
        ArrayNode modelsArr = root.putArray("models");
        for (CodexModelEntry entry : entries) {
            modelsArr.add(toCodexModelNode(entry.info(), entry.priority(), entry.visibility()));
        }
        return root;
    }

    private static ObjectNode toCodexModelNode(VirtualModelRouter.VirtualModelInfo info,
                                               int priority,
                                               String visibility) {
        ObjectNode node = MAPPER.createObjectNode();
        String displayName = toDisplayName(info.id());
        String baseInstructions = toCodexBaseInstructions(info.id(), displayName);
        node.put("slug", info.id());
        node.put("display_name", displayName);
        node.put("description", toCodexDescription(info));
        node.put("base_instructions", baseInstructions);
        ObjectNode modelMessages = node.putObject("model_messages");
        modelMessages.put("instructions_template", baseInstructions);
        node.put("default_reasoning_level", "medium");

        ArrayNode reasoningLevels = node.putArray("supported_reasoning_levels");
        reasoningLevels.add(reasoningLevel("low", "Fast responses with lighter reasoning"));
        reasoningLevels.add(reasoningLevel("medium", "Balances speed and reasoning depth for everyday tasks"));
        reasoningLevels.add(reasoningLevel("high", "Greater reasoning depth for complex problems"));

        node.put("shell_type", "unified_exec");
        node.put("visibility", visibility);
        node.put("supported_in_api", true);
        node.put("priority", priority);
        node.putArray("additional_speed_tiers");
        node.putArray("service_tiers");
        node.putNull("availability_nux");
        node.putNull("upgrade");
        node.put("default_reasoning_summary", "auto");
        node.put("support_verbosity", true);
        node.put("default_verbosity", "low");

        ObjectNode truncationPolicy = node.putObject("truncation_policy");
        truncationPolicy.put("mode", "tokens");
        truncationPolicy.put("limit", 10000);

        node.put("supports_image_detail_original", true);
        node.put("context_window", info.maxModelLen() > 0 ? info.maxModelLen() : DEFAULT_CODEX_CONTEXT_WINDOW);
        node.put("effective_context_window_percent", 95);
        node.putArray("experimental_supported_tools");

        ArrayNode inputModalities = node.putArray("input_modalities");
        inputModalities.add("text");
        inputModalities.add("image");

        node.put("supports_search_tool", false);
        node.put("supports_reasoning_effort_updates", false);
        return node;
    }

    private static ObjectNode reasoningLevel(String effort, String description) {
        ObjectNode level = MAPPER.createObjectNode();
        level.put("effort", effort);
        level.put("description", description);
        return level;
    }

    private static String toDisplayName(String id) {
        if (id == null || id.isBlank()) {
            return "mkPro";
        }
        String lower = id.toLowerCase(Locale.ROOT);
        if (VirtualModelRouter.MODEL_AUTO.equals(lower)) {
            return "mkPro Auto";
        }
        if (VirtualModelRouter.MODEL_AUTO_PASSTHROUGH.equals(lower)) {
            return "mkPro Auto (Passthrough)";
        }
        if (!lower.startsWith("mkpro-")) {
            return id;
        }
        boolean passthrough = lower.endsWith(":passthrough");
        String body = passthrough
                ? id.substring("mkpro-".length(), id.length() - ":passthrough".length())
                : id.substring("mkpro-".length());
        StringBuilder sb = new StringBuilder("mkPro");
        for (String part : body.split("[-_\\s]+")) {
            if (part.isEmpty()) {
                continue;
            }
            sb.append(' ');
            String partLower = part.toLowerCase(Locale.ROOT);
            if ("sysadmin".equals(partLower)) {
                sb.append("SysAdmin");
            } else if ("devops".equals(partLower)) {
                sb.append("DevOps");
            } else if ("qa".equals(partLower) || "ui".equals(partLower) || "ux".equals(partLower)) {
                sb.append(partLower.toUpperCase(Locale.ROOT));
            } else {
                sb.append(Character.toUpperCase(partLower.charAt(0)));
                if (partLower.length() > 1) {
                    sb.append(partLower.substring(1));
                }
            }
        }
        if (passthrough) {
            sb.append(" (Passthrough)");
        }
        return sb.toString();
    }

    private static String toCodexDescription(VirtualModelRouter.VirtualModelInfo info) {
        if (VirtualModelRouter.MODEL_AUTO.equalsIgnoreCase(info.id())) {
            return "mkPro autonomous multi-agent coordinator (handles planning, coding, tools, and verification internally).";
        }
        if (info.description() != null && !info.description().isBlank()) {
            return info.description().trim();
        }
        return "mkPro model: " + info.id();
    }

    private static String toCodexBaseInstructions(String id, String displayName) {
        String lower = id == null ? "" : id.toLowerCase(Locale.ROOT);
        if (VirtualModelRouter.MODEL_AUTO.equals(lower)) {
            return "You are mkPro, an autonomous multi-agent software engineering system. Coordinate specialists, inspect files, run tools, and verify changes to solve the user's task directly.";
        }
        if (lower.endsWith(":passthrough")) {
            return "You are mkPro running in hybrid tool-passthrough mode. Plan carefully and emit client tool calls when local workspace tools are required.";
        }
        return "You are mkPro's " + displayName + " specialist agent.";
    }
}
