package com.mkpro.api.engine;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.adk.tools.BaseTool;
import com.google.adk.tools.ToolContext;
import com.google.genai.types.FunctionDeclaration;
import com.google.genai.types.Schema;
import com.mkpro.api.model.CanonicalDtos;
import io.reactivex.rxjava3.core.Single;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Phase 4 — Hybrid Client-Tool Pass-Through bridge.
 *
 * <p>Converts client-declared JSON Schema tools ({@link CanonicalDtos.ClientToolDefinition}) into
 * ADK {@link BaseTool} proxy instances. When the model invokes one or more client proxy tools,
 * the proxy records the {@link CanonicalDtos.ToolCallYield} into the per-turn {@link YieldState},
 * streams a {@link CanonicalDtos.TurnStreamEvent.Type#TOOL_CALL_YIELD} event to the active sink,
 * marks ADK {@code skipSummarization=true} and {@code endOfAgent=true} to prevent further LLM loop
 * iterations, and returns a clean sentinel map so {@link ApiTurnExecutor} terminates cleanly with
 * yielded tool calls rather than hallucinating tool results.
 */
public final class ClientYieldToolBridge {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final int MAX_SCHEMA_DEPTH = 16;

    private ClientYieldToolBridge() {}

    /**
     * Per-turn state attached to {@link TurnExecutionContext#setClientYieldState(Object)}
     * tracking yielded client tool calls and registered client tool names.
     */
    public static final class YieldState {
        private final CanonicalDtos.Protocol protocol;
        private final Set<String> clientToolNames;
        private final List<CanonicalDtos.ToolCallYield> yieldedCalls = new CopyOnWriteArrayList<>();
        private final AtomicBoolean yielded = new AtomicBoolean(false);

        public YieldState(CanonicalDtos.Protocol protocol) {
            this(protocol, Collections.emptySet());
        }

        public YieldState(CanonicalDtos.Protocol protocol, Set<String> clientToolNames) {
            this.protocol = protocol != null ? protocol : CanonicalDtos.Protocol.OPENAI_CHAT;
            this.clientToolNames = clientToolNames != null
                    ? Collections.unmodifiableSet(new LinkedHashSet<>(clientToolNames))
                    : Collections.emptySet();
        }

        public CanonicalDtos.Protocol getProtocol() {
            return protocol;
        }

        public Set<String> getClientToolNames() {
            return clientToolNames;
        }

        public boolean isClientTool(String toolName) {
            return toolName != null && clientToolNames.contains(toolName);
        }

        public boolean hasYieldedCalls() {
            return yielded.get() || !yieldedCalls.isEmpty();
        }

        public List<CanonicalDtos.ToolCallYield> getYieldedCalls() {
            return List.copyOf(yieldedCalls);
        }

        /**
         * Generates a protocol-matched call ID ({@code toolu_<uuid>} for Anthropic,
         * {@code call_<uuid>} for OpenAI Chat &amp; Responses).
         */
        public String nextCallId() {
            String shortUuid = UUID.randomUUID().toString().replace("-", "").substring(0, 24);
            return protocol == CanonicalDtos.Protocol.ANTHROPIC_MESSAGES
                    ? "toolu_" + shortUuid
                    : "call_" + shortUuid;
        }

        /**
         * Records a client tool invocation into this turn's yield state.
         */
        public CanonicalDtos.ToolCallYield recordYield(String toolName, String argsJson) {
            String id = nextCallId();
            String safeName = toolName != null ? toolName : "tool";
            String normalizedArgs = (argsJson != null && !argsJson.isBlank()) ? argsJson : "{}";
            CanonicalDtos.ToolCallYield yield = new CanonicalDtos.ToolCallYield(id, safeName, normalizedArgs);
            yieldedCalls.add(yield);
            yielded.set(true);
            return yield;
        }
    }

    /**
     * Safely retrieves the active {@link YieldState} from a {@link TurnExecutionContext}, or null.
     */
    public static YieldState getYieldState(TurnExecutionContext ctx) {
        if (ctx == null) {
            return null;
        }
        Object state = ctx.getClientYieldState();
        return (state instanceof YieldState ys) ? ys : null;
    }

    /**
     * Creates ADK {@link BaseTool} proxy instances for all client-declared tool definitions,
     * attaches a fresh {@link YieldState} to {@code turnCtx}, and returns the proxy tool list.
     */
    public static List<BaseTool> createProxyToolsAndAttach(List<CanonicalDtos.ClientToolDefinition> definitions,
                                                           CanonicalDtos.Protocol protocol,
                                                           TurnExecutionContext turnCtx) {
        Set<String> names = new LinkedHashSet<>();
        if (definitions != null) {
            for (CanonicalDtos.ClientToolDefinition def : definitions) {
                if (def != null && def.name() != null && !def.name().isBlank()) {
                    names.add(def.name().trim());
                }
            }
        }
        YieldState yieldState = new YieldState(protocol, names);
        if (turnCtx != null) {
            turnCtx.setClientYieldState(yieldState);
        }
        return buildProxyTools(definitions, yieldState, turnCtx);
    }

    /**
     * Builds ADK {@link BaseTool} proxy instances wired to the provided {@link YieldState}.
     */
    public static List<BaseTool> buildProxyTools(List<CanonicalDtos.ClientToolDefinition> definitions,
                                                 YieldState yieldState,
                                                 TurnExecutionContext turnCtx) {
        if (definitions == null || definitions.isEmpty()) {
            return Collections.emptyList();
        }
        List<BaseTool> proxies = new ArrayList<>(definitions.size());
        Set<String> seenNames = new LinkedHashSet<>();

        for (CanonicalDtos.ClientToolDefinition def : definitions) {
            if (def == null || def.name() == null || def.name().isBlank()) {
                continue;
            }
            String toolName = def.name().trim();
            if (!seenNames.add(toolName)) {
                continue;
            }
            String toolDesc = def.description() != null ? def.description() : "";
            Schema paramSchema = jsonSchemaToGenAiParametersSchema(def.parametersJson());
            proxies.add(new ClientProxyTool(toolName, toolDesc, paramSchema, yieldState, turnCtx));
        }
        return proxies;
    }

    /**
     * Converts a JSON Schema string into a top-level GenAI {@link Schema} suitable for
     * {@link FunctionDeclaration.Builder#parameters(Schema)}. Guaranteed to return a valid
     * {@code OBJECT} schema even when the input JSON is null, empty, or malformed.
     */
    public static Schema jsonSchemaToGenAiParametersSchema(String parametersJson) {
        if (parametersJson == null || parametersJson.isBlank()) {
            return emptyObjectSchema();
        }
        try {
            JsonNode root = MAPPER.readTree(parametersJson);
            if (root == null || !root.isObject()) {
                return emptyObjectSchema();
            }
            Schema converted = convertSchemaNode(root, 0, true);
            return converted != null ? converted : emptyObjectSchema();
        } catch (Exception e) {
            return emptyObjectSchema();
        }
    }

    /**
     * Recursively converts a JSON Schema {@link JsonNode} into a GenAI {@link Schema},
     * safely handling {@code type} (string or union array), {@code description}, {@code properties},
     * {@code required}, {@code items}, {@code enum}, {@code const}, {@code nullable},
     * {@code additionalProperties} (ignored/stripped for Gemini compatibility), and
     * {@code anyOf}/{@code oneOf}/{@code allOf}.
     */
    public static Schema convertSchemaNode(JsonNode node, int depth, boolean forceObjectRoot) {
        if (node == null || !node.isObject() || depth > MAX_SCHEMA_DEPTH) {
            return forceObjectRoot ? emptyObjectSchema() : Schema.builder().type("STRING").build();
        }

        // Unwrap anyOf / oneOf / allOf when top-level type is omitted
        JsonNode effectiveNode = node;
        boolean nullable = node.has("nullable") && node.get("nullable").asBoolean(false);
        List<JsonNode> allOfBranches = Collections.emptyList();

        if (node.has("allOf") && node.get("allOf").isArray() && !node.get("allOf").isEmpty()) {
            List<JsonNode> branches = new ArrayList<>();
            for (JsonNode b : node.get("allOf")) {
                if (b != null && b.isObject()) {
                    branches.add(b);
                }
            }
            if (!branches.isEmpty()) {
                allOfBranches = branches;
                if (!node.has("type") && !node.has("properties")) {
                    effectiveNode = branches.get(0);
                }
            }
        } else if (!node.has("type") && !node.has("properties") && !node.has("enum")) {
            JsonNode union = node.has("anyOf") ? node.get("anyOf") : node.get("oneOf");
            if (union != null && union.isArray() && !union.isEmpty()) {
                JsonNode chosen = null;
                for (JsonNode branch : union) {
                    if (branch.isObject() && "null".equalsIgnoreCase(branch.path("type").asText(""))) {
                        nullable = true;
                    } else if (chosen == null && branch.isObject()) {
                        chosen = branch;
                    }
                }
                if (chosen != null) {
                    effectiveNode = chosen;
                }
            }
        }

        Schema.Builder builder = Schema.builder();

        // Description (prefer outer node description if present, never null)
        String desc = extractText(node, "description");
        if (desc == null && effectiveNode != node) {
            desc = extractText(effectiveNode, "description");
        }
        if (desc == null && !allOfBranches.isEmpty()) {
            for (JsonNode b : allOfBranches) {
                desc = extractText(b, "description");
                if (desc != null && !desc.isEmpty()) break;
            }
        }
        if (desc != null && !desc.isEmpty()) {
            builder.description(desc);
        }

        // Resolve type (supporting string or JSON Schema array like ["string", "null"])
        String resolvedType = null;
        JsonNode typeNode = effectiveNode.get("type");
        if (typeNode != null) {
            if (typeNode.isTextual()) {
                String raw = typeNode.asText().trim();
                if ("null".equalsIgnoreCase(raw)) {
                    nullable = true;
                } else {
                    resolvedType = normalizeGenAiType(raw);
                }
            } else if (typeNode.isArray()) {
                for (JsonNode t : typeNode) {
                    if (t.isTextual()) {
                        String raw = t.asText().trim();
                        if ("null".equalsIgnoreCase(raw)) {
                            nullable = true;
                        } else if (resolvedType == null) {
                            resolvedType = normalizeGenAiType(raw);
                        }
                    }
                }
            }
        }

        // Enum / const values
        List<String> enumValues = new ArrayList<>();
        JsonNode enumNode = effectiveNode.get("enum");
        if (enumNode != null && enumNode.isArray()) {
            for (JsonNode ev : enumNode) {
                if (ev == null || ev.isNull()) {
                    nullable = true;
                } else {
                    String s = ev.isTextual() ? ev.asText() : ev.toString();
                    if (s != null) {
                        enumValues.add(s);
                    }
                }
            }
        }
        JsonNode constNode = effectiveNode.get("const");
        if (constNode != null && !constNode.isNull()) {
            if (resolvedType == null) {
                if (constNode.isIntegralNumber()) resolvedType = "INTEGER";
                else if (constNode.isNumber()) resolvedType = "NUMBER";
                else if (constNode.isBoolean()) resolvedType = "BOOLEAN";
                else resolvedType = "STRING";
            }
            if ("STRING".equals(resolvedType) && enumValues.isEmpty()) {
                enumValues.add(constNode.isTextual() ? constNode.asText() : constNode.toString());
            }
        }

        boolean hasAllOfProperties = allOfBranches.stream().anyMatch(b -> b.has("properties") && b.get("properties").isObject());

        // Infer type if absent; never emit Gemini-invalid "NULL" as schema type
        if (resolvedType == null || "NULL".equals(resolvedType)) {
            if (forceObjectRoot || effectiveNode.has("properties") || hasAllOfProperties) {
                resolvedType = "OBJECT";
            } else if (effectiveNode.has("items")) {
                resolvedType = "ARRAY";
            } else {
                resolvedType = "STRING";
            }
        }
        if (forceObjectRoot && !"OBJECT".equals(resolvedType)) {
            resolvedType = "OBJECT";
        }

        builder.type(resolvedType);

        if (nullable && !forceObjectRoot) {
            builder.nullable(true);
        }

        if (!enumValues.isEmpty() && "STRING".equals(resolvedType)) {
            builder.enum_(enumValues);
        }

        // Properties & required (for OBJECT schemas)
        // Note: Gemini rejects OBJECT schemas with an empty properties: {} map or dangling required keys,
        // and rejects JSON Schema's `additionalProperties`. Omit `properties` when empty.
        if ("OBJECT".equals(resolvedType)) {
            Map<String, Schema> propsMap = new LinkedHashMap<>();
            List<JsonNode> propertySources = new ArrayList<>();
            if (node.has("properties") && node.get("properties").isObject()) {
                propertySources.add(node.get("properties"));
            }
            if (effectiveNode != node && effectiveNode.has("properties") && effectiveNode.get("properties").isObject()) {
                propertySources.add(effectiveNode.get("properties"));
            }
            for (JsonNode b : allOfBranches) {
                if (b.has("properties") && b.get("properties").isObject()) {
                    propertySources.add(b.get("properties"));
                }
            }

            for (JsonNode propsNode : propertySources) {
                Iterator<Map.Entry<String, JsonNode>> fields = propsNode.fields();
                while (fields.hasNext()) {
                    Map.Entry<String, JsonNode> entry = fields.next();
                    String propName = entry.getKey();
                    JsonNode propSchemaNode = entry.getValue();
                    if (propName != null && !propName.isBlank()) {
                        try {
                            propsMap.put(propName, convertSchemaNode(propSchemaNode, depth + 1, false));
                        } catch (Exception ignored) {
                            propsMap.put(propName, Schema.builder().type("STRING").build());
                        }
                    }
                }
            }

            if (!propsMap.isEmpty()) {
                builder.properties(propsMap);

                Set<String> requiredSet = new LinkedHashSet<>();
                List<JsonNode> reqSources = new ArrayList<>();
                if (node.has("required") && node.get("required").isArray()) reqSources.add(node.get("required"));
                if (effectiveNode != node && effectiveNode.has("required") && effectiveNode.get("required").isArray()) {
                    reqSources.add(effectiveNode.get("required"));
                }
                for (JsonNode b : allOfBranches) {
                    if (b.has("required") && b.get("required").isArray()) reqSources.add(b.get("required"));
                }

                for (JsonNode reqNode : reqSources) {
                    for (JsonNode r : reqNode) {
                        if (r != null && r.isTextual()) {
                            String reqName = r.asText();
                            if (!reqName.isBlank() && propsMap.containsKey(reqName)) {
                                requiredSet.add(reqName);
                            }
                        }
                    }
                }
                if (!requiredSet.isEmpty()) {
                    builder.required(new ArrayList<>(requiredSet));
                }
            }
        }

        // Items (for ARRAY schemas)
        if ("ARRAY".equals(resolvedType)) {
            JsonNode itemsNode = effectiveNode.get("items");
            Schema itemSchema;
            if (itemsNode != null && itemsNode.isObject()) {
                itemSchema = convertSchemaNode(itemsNode, depth + 1, false);
            } else if (itemsNode != null && itemsNode.isArray() && !itemsNode.isEmpty() && itemsNode.get(0).isObject()) {
                itemSchema = convertSchemaNode(itemsNode.get(0), depth + 1, false);
            } else {
                itemSchema = Schema.builder().type("STRING").build();
            }
            builder.items(itemSchema);
        }

        return builder.build();
    }

    private static Schema emptyObjectSchema() {
        // Omit empty properties map for Gemini GenAI compatibility
        return Schema.builder()
                .type("OBJECT")
                .build();
    }

    private static String extractText(JsonNode node, String field) {
        if (node != null && node.has(field) && node.get(field).isTextual()) {
            return node.get(field).asText();
        }
        return null;
    }

    private static String normalizeGenAiType(String rawType) {
        if (rawType == null || rawType.isBlank()) {
            return null;
        }
        return switch (rawType.trim().toLowerCase(Locale.ROOT)) {
            case "object" -> "OBJECT";
            case "string" -> "STRING";
            case "integer", "int" -> "INTEGER";
            case "number", "float", "double" -> "NUMBER";
            case "boolean", "bool" -> "BOOLEAN";
            case "array" -> "ARRAY";
            case "null" -> "NULL";
            default -> "STRING";
        };
    }

    /**
     * ADK {@link BaseTool} proxy that intercepts model calls to client-owned tools,
     * emits {@link CanonicalDtos.TurnStreamEvent.Type#TOOL_CALL_YIELD}, and terminates
     * the agent loop cleanly via ADK {@code skipSummarization} + {@code endOfAgent}.
     */
    private static final class ClientProxyTool extends BaseTool {

        private final Schema parametersSchema;
        private final YieldState yieldState;
        private final TurnExecutionContext turnCtx;

        ClientProxyTool(String name,
                        String description,
                        Schema parametersSchema,
                        YieldState yieldState,
                        TurnExecutionContext turnCtx) {
            super(name, description != null ? description : "");
            this.parametersSchema = parametersSchema != null ? parametersSchema : emptyObjectSchema();
            this.yieldState = yieldState;
            this.turnCtx = turnCtx;
        }

        @Override
        public Optional<FunctionDeclaration> declaration() {
            return Optional.of(FunctionDeclaration.builder()
                    .name(name())
                    .description(description())
                    .parameters(parametersSchema)
                    .build());
        }

        @Override
        public Single<Map<String, Object>> runAsync(Map<String, Object> args, ToolContext toolContext) {
            return Single.fromCallable(() -> {
                String argsJson;
                try {
                    argsJson = MAPPER.writeValueAsString(args != null ? args : Collections.emptyMap());
                } catch (Exception e) {
                    argsJson = "{}";
                }

                CanonicalDtos.ToolCallYield yielded = yieldState.recordYield(name(), argsJson);

                TurnExecutionContext activeCtx = turnCtx != null ? turnCtx : TurnExecutionContext.current();
                if (activeCtx != null) {
                    activeCtx.recordToolUsed(name());
                    activeCtx.emitLiveEvent(CanonicalDtos.TurnStreamEvent.toolCallYield(yielded));
                }

                // Instruct ADK BaseLlmFlow to finish after collecting all tool calls in this step
                // without running another LLM summarization/hallucination round-trip.
                if (toolContext != null && toolContext.actions() != null) {
                    toolContext.actions().setSkipSummarization(true);
                    toolContext.actions().setEndOfAgent(true);
                }

                Map<String, Object> sentinel = new LinkedHashMap<>();
                sentinel.put("__mkpro_client_yield", Boolean.TRUE);
                sentinel.put("status", "yielded_to_client");
                sentinel.put("tool_call_id", yielded.id());
                sentinel.put("tool_name", yielded.name());
                return sentinel;
            });
        }
    }
}
