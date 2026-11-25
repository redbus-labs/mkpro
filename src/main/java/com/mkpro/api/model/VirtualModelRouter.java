package com.mkpro.api.model;

import com.mkpro.agents.AgentManager;
import com.mkpro.api.ApiGatewayConfig;
import com.mkpro.core.MkProContext;
import com.mkpro.models.AgentConfig;
import com.mkpro.models.AgentDefinition;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Resolves virtual model IDs (e.g. {@code mkpro-auto}, {@code mkpro-coder}, vendor aliases)
 * into {@link RouteDecision}s and generates the dynamic model catalog for {@code GET /v1/models}.
 */
public final class VirtualModelRouter {

    public static final String MODEL_AUTO = "mkpro-auto";
    public static final String MODEL_AUTO_PASSTHROUGH = "mkpro-auto:passthrough";
    public static final int DEFAULT_MAX_MODEL_LEN = 128_000;

    private static final long BOOT_EPOCH_SEC = Instant.now().getEpochSecond();

    private static final Set<String> COORDINATOR_ALIASES = Set.of(
            "mkpro",
            "mkpro-auto",
            "mkpro/coordinator",
            "mkpro-coordinator",
            "coordinator",
            "default"
    );

    private static final List<String> UTILITY_PROMPT_MARKERS = List.of(
            "generate a concise title",
            "generate a short title",
            "title for this conversation",
            "summarize this conversation in 3",
            "summarize this conversation in a few words",
            "is_new_topic",
            "new_topic",
            "classify the following",
            "output only json",
            "return only a title",
            "give a 3-5 word title",
            "create a brief title",
            "respond with a single word",
            "reply with only"
    );

    private static final List<String> CODING_TASK_MARKERS = List.of(
            "refactor", "implement", "fix the bug", "write a test", "run mvn",
            "run tests", "edit ", "modify ", "create file", "delete file",
            "search codebase", "git diff", "git commit", "stacktrace", "compile",
            "deploy", "dockerfile", "kubernetes", "sql query", "ssh "
    );

    public record VirtualModelInfo(
            String id,
            String ownedBy,
            long created,
            int maxModelLen,
            String description
    ) {}

    /**
     * Dynamically enumerates all virtual models exposed by {@code GET /v1/models}:
     * {@code mkpro-auto}, {@code mkpro-auto:passthrough}, {@code mkpro-<agent>} for all
     * loaded agents, plus configured underlying provider model IDs.
     */
    public List<VirtualModelInfo> listModels(MkProContext context) {
        Map<String, VirtualModelInfo> models = new LinkedHashMap<>();
        int defaultMaxLen = DEFAULT_MAX_MODEL_LEN;

        models.put(MODEL_AUTO, new VirtualModelInfo(
                MODEL_AUTO, "mkpro", BOOT_EPOCH_SEC, defaultMaxLen,
                "mkPro Coordinator multi-agent orchestrator (autonomous mode)"));
        models.put(MODEL_AUTO_PASSTHROUGH, new VirtualModelInfo(
                MODEL_AUTO_PASSTHROUGH, "mkpro", BOOT_EPOCH_SEC, defaultMaxLen,
                "mkPro Coordinator in hybrid client-tool passthrough mode"));

        if (context != null) {
            AgentManager am = context.getAgentManager();
            if (am != null && am.getAgentDefinitions() != null) {
                for (AgentDefinition def : am.getAgentDefinitions().values()) {
                    if (def == null || def.getName() == null || def.getName().isBlank()) {
                        continue;
                    }
                    if ("Coordinator".equalsIgnoreCase(def.getName())) {
                        continue;
                    }
                    String virtualId = toVirtualAgentModelId(def.getName());
                    models.putIfAbsent(virtualId, new VirtualModelInfo(
                            virtualId,
                            "mkpro",
                            BOOT_EPOCH_SEC,
                            defaultMaxLen,
                            def.getDescription() != null ? def.getDescription() : ("mkPro specialist agent: " + def.getName())
                    ));
                }
            }

            Map<String, AgentConfig> configs = context.getAgentConfigs();
            if (configs != null) {
                for (AgentConfig cfg : configs.values()) {
                    if (cfg != null && cfg.getModelName() != null && !cfg.getModelName().isBlank()) {
                        String underlyingId = cfg.getModelName().trim();
                        models.putIfAbsent(underlyingId, new VirtualModelInfo(
                                underlyingId,
                                cfg.getProvider() != null ? cfg.getProvider().name().toLowerCase(Locale.ROOT) : "mkpro",
                                BOOT_EPOCH_SEC,
                                defaultMaxLen,
                                "Configured underlying model (" + cfg + ")"
                        ));
                    }
                }
            }
        }

        return new ArrayList<>(models.values());
    }

    /**
     * Looks up a single model by ID (supporting aliases and vendor model IDs).
     */
    public Optional<VirtualModelInfo> findModel(MkProContext context, String modelId) {
        if (modelId == null || modelId.isBlank()) {
            return Optional.empty();
        }
        String trimmed = modelId.trim();
        for (VirtualModelInfo info : listModels(context)) {
            if (info.id().equalsIgnoreCase(trimmed)) {
                return Optional.of(info);
            }
        }

        String lower = trimmed.toLowerCase(Locale.ROOT);
        if (COORDINATOR_ALIASES.contains(lower)) {
            return Optional.of(new VirtualModelInfo(
                    trimmed, "mkpro", BOOT_EPOCH_SEC, DEFAULT_MAX_MODEL_LEN,
                    "Alias for mkpro-auto Coordinator"));
        }
        if (lower.endsWith(":passthrough")) {
            return Optional.of(new VirtualModelInfo(
                    trimmed, "mkpro", BOOT_EPOCH_SEC, DEFAULT_MAX_MODEL_LEN,
                    "Passthrough mode alias"));
        }
        if (isVendorAlias(lower)) {
            return Optional.of(new VirtualModelInfo(
                    trimmed, "mkpro", BOOT_EPOCH_SEC, DEFAULT_MAX_MODEL_LEN,
                    "Vendor-compatible alias routed through mkPro"));
        }

        String specialist = matchSpecialistAgent(trimmed, context);
        if (specialist != null) {
            return Optional.of(new VirtualModelInfo(
                    trimmed, "mkpro", BOOT_EPOCH_SEC, DEFAULT_MAX_MODEL_LEN,
                    "mkPro specialist agent: " + specialist));
        }
        return Optional.empty();
    }

    /**
     * Computes the {@link RouteDecision} for an incoming canonical turn request.
     */
    public RouteDecision route(CanonicalDtos.CanonicalTurnRequest request,
                               MkProContext context,
                               ApiGatewayConfig config) {
        String rawModel = (request != null && request.requestedModel() != null && !request.requestedModel().isBlank())
                ? request.requestedModel().trim()
                : MODEL_AUTO;

        // 1. Resolve execution mode (AUTONOMOUS vs HYBRID_PASSTHROUGH)
        ApiGatewayConfig.GatewayMode mode = config != null
                ? config.getDefaultMode()
                : ApiGatewayConfig.GatewayMode.AUTONOMOUS;

        String baseModel = rawModel;
        if (baseModel.toLowerCase(Locale.ROOT).endsWith(":passthrough")) {
            mode = ApiGatewayConfig.GatewayMode.HYBRID_PASSTHROUGH;
            baseModel = baseModel.substring(0, baseModel.length() - ":passthrough".length()).trim();
            if (baseModel.isEmpty()) {
                baseModel = MODEL_AUTO;
            }
        }
        if (request != null && request.explicitModeHeader() != null && !request.explicitModeHeader().isBlank()) {
            mode = ApiGatewayConfig.GatewayMode.parse(request.explicitModeHeader(), mode);
        }

        String normalizedLower = baseModel.toLowerCase(Locale.ROOT);
        boolean hasClientTools = request != null && request.tools() != null && !request.tools().isEmpty();

        // 2. Check explicit specialist targeting first (mkpro-<agent>)
        if (!COORDINATOR_ALIASES.contains(normalizedLower)) {
            String specialist = matchSpecialistAgent(baseModel, context);
            if (specialist != null) {
                if (mode == ApiGatewayConfig.GatewayMode.HYBRID_PASSTHROUGH && hasClientTools) {
                    return new RouteDecision(
                            RouteDecision.TargetKind.HYBRID_PASSTHROUGH,
                            specialist,
                            mode,
                            rawModel,
                            "Hybrid passthrough specialist -> " + specialist
                    );
                }
                return new RouteDecision(
                        RouteDecision.TargetKind.SPECIALIST,
                        specialist,
                        mode,
                        rawModel,
                        "Matched specialist virtual model -> " + specialist
                );
            }
        }

        // 3. Deterministic FAST_UTILITY detection
        String fastReason = detectFastUtilityReason(request, normalizedLower);
        if (fastReason != null) {
            return new RouteDecision(
                    RouteDecision.TargetKind.FAST_UTILITY,
                    "FastUtility",
                    mode,
                    rawModel,
                    fastReason
            );
        }

        // 4. Hybrid passthrough with client tools -> HYBRID_PASSTHROUGH target
        if (mode == ApiGatewayConfig.GatewayMode.HYBRID_PASSTHROUGH && hasClientTools) {
            return new RouteDecision(
                    RouteDecision.TargetKind.HYBRID_PASSTHROUGH,
                    "Coordinator",
                    mode,
                    rawModel,
                    "Hybrid client-tool passthrough mode (" + request.tools().size() + " client tools)"
            );
        }

        // 5. Coordinator aliases, vendor aliases, underlying configured models, or default fallback
        if (COORDINATOR_ALIASES.contains(normalizedLower)) {
            return new RouteDecision(
                    RouteDecision.TargetKind.COORDINATOR,
                    "Coordinator",
                    mode,
                    rawModel,
                    "Coordinator alias: " + baseModel
            );
        }

        if (isVendorAlias(normalizedLower)) {
            return new RouteDecision(
                    RouteDecision.TargetKind.COORDINATOR,
                    "Coordinator",
                    mode,
                    rawModel,
                    "Vendor alias routed to Coordinator: " + baseModel
            );
        }

        return new RouteDecision(
                RouteDecision.TargetKind.COORDINATOR,
                "Coordinator",
                mode,
                rawModel,
                "Default Coordinator route for model: " + baseModel
        );
    }

    /**
     * Converts an AgentDefinition name (e.g. {@code Coder}, {@code SecurityAuditor}, {@code SysAdmin})
     * into its canonical virtual model ID (e.g. {@code mkpro-coder}, {@code mkpro-security-auditor}).
     */
    public static String toVirtualAgentModelId(String agentName) {
        if (agentName == null || agentName.isBlank()) {
            return MODEL_AUTO;
        }
        String kebab = agentName.trim()
                .replaceAll("([a-z0-9])([A-Z])", "$1-$2")
                .replace('_', '-')
                .replace(' ', '-')
                .toLowerCase(Locale.ROOT);
        if ("sys-admin".equals(kebab)) {
            kebab = "sysadmin";
        }
        return kebab.startsWith("mkpro-") ? kebab : "mkpro-" + kebab;
    }

    private static String matchSpecialistAgent(String modelId, MkProContext context) {
        if (modelId == null || context == null || context.getAgentManager() == null) {
            return null;
        }
        Map<String, AgentDefinition> defs = context.getAgentManager().getAgentDefinitions();
        if (defs == null || defs.isEmpty()) {
            return null;
        }

        String lower = modelId.trim().toLowerCase(Locale.ROOT);
        String candidate;
        if (lower.startsWith("mkpro-")) {
            candidate = lower.substring("mkpro-".length());
        } else if (lower.startsWith("mkpro/")) {
            candidate = lower.substring("mkpro/".length());
        } else {
            return null;
        }

        if (candidate.isEmpty() || "auto".equals(candidate) || "coordinator".equals(candidate)) {
            return null;
        }

        String compactCandidate = compactKey(candidate);
        for (String agentName : defs.keySet()) {
            if ("Coordinator".equalsIgnoreCase(agentName)) {
                continue;
            }
            if (agentName.equalsIgnoreCase(candidate)
                    || compactKey(agentName).equals(compactCandidate)
                    || toVirtualAgentModelId(agentName).equalsIgnoreCase(lower)) {
                return agentName;
            }
        }
        return null;
    }

    private static String compactKey(String s) {
        return s.toLowerCase(Locale.ROOT).replace("-", "").replace("_", "").replace(" ", "");
    }

    private static boolean isVendorAlias(String lowerModel) {
        return lowerModel.startsWith("gpt-")
                || lowerModel.startsWith("o1")
                || lowerModel.startsWith("o3")
                || lowerModel.startsWith("o4")
                || lowerModel.startsWith("codex-")
                || lowerModel.startsWith("claude-sonnet-")
                || lowerModel.startsWith("claude-opus-")
                || lowerModel.startsWith("claude-haiku-")
                || lowerModel.startsWith("claude-3-")
                || lowerModel.startsWith("claude-4-")
                || lowerModel.startsWith("gemini-");
    }

    private static String detectFastUtilityReason(CanonicalDtos.CanonicalTurnRequest request, String lowerModel) {
        if (request == null) {
            return null;
        }

        // Explicit header override
        if (Boolean.TRUE.equals(request.fastPathHint())) {
            return "Explicit X-MkPro-Fast-Path: true header";
        }
        if (Boolean.FALSE.equals(request.fastPathHint())) {
            return null;
        }

        boolean hasTools = request.tools() != null && !request.tools().isEmpty();
        boolean hasMedia = request.messages().stream().anyMatch(m -> !m.mediaBlobs().isEmpty());
        if (hasMedia) {
            return null;
        }

        String lastUserText = extractLastUserText(request.messages());
        String sysPrompt = request.systemPrompt() != null ? request.systemPrompt() : "";
        String combinedLower = (sysPrompt + "\n" + lastUserText).toLowerCase(Locale.ROOT);

        // Rule A: Claude title/classification/utility prompts (e.g. Claude Code / Cursor background calls)
        boolean looksLikeUtilityPrompt = false;
        for (String marker : UTILITY_PROMPT_MARKERS) {
            if (combinedLower.contains(marker)) {
                looksLikeUtilityPrompt = true;
                break;
            }
        }
        if (looksLikeUtilityPrompt && (!hasTools || (request.maxTokens() != null && request.maxTokens() <= 256))) {
            return "Detected title/classification utility prompt";
        }

        // Rule B: Short bounded non-coding prompt with maxTokens <= 128 and no tools
        if (!hasTools
                && request.maxTokens() != null
                && request.maxTokens() <= 128
                && lastUserText.length() <= 400
                && !looksLikeCodingTask(lastUserText.toLowerCase(Locale.ROOT))) {
            return "Short non-coding request with maxTokens=" + request.maxTokens() + " and no tools";
        }

        // Rule C: claude-haiku-* short non-tool utility calls with small maxTokens
        if (!hasTools
                && lowerModel.startsWith("claude-haiku-")
                && request.maxTokens() != null
                && request.maxTokens() <= 256
                && lastUserText.length() <= 300
                && !looksLikeCodingTask(lastUserText.toLowerCase(Locale.ROOT))) {
            return "Haiku lightweight utility request";
        }

        return null;
    }

    private static String extractLastUserText(List<CanonicalDtos.CanonicalMessage> messages) {
        if (messages == null || messages.isEmpty()) {
            return "";
        }
        for (int i = messages.size() - 1; i >= 0; i--) {
            CanonicalDtos.CanonicalMessage msg = messages.get(i);
            if ("user".equalsIgnoreCase(msg.role()) && msg.text() != null && !msg.text().isBlank()) {
                return msg.text().trim();
            }
        }
        return "";
    }

    private static boolean looksLikeCodingTask(String lowerText) {
        for (String marker : CODING_TASK_MARKERS) {
            if (lowerText.contains(marker)) {
                return true;
            }
        }
        return false;
    }
}
