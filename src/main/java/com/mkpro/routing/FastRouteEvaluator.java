package com.mkpro.routing;

import com.google.adk.models.GeminiDecision;
import com.google.adk.models.decision.DecisionCriterion;
import com.google.adk.models.decision.DecisionResponse;
import com.google.adk.models.decision.DecisionResult;
import com.google.adk.models.decision.IDecisionModel;
import com.google.genai.types.Content;
import com.google.genai.types.GenerateContentResponseUsageMetadata;
import com.google.genai.types.Part;
import com.mkpro.agents.AgentManager;
import com.mkpro.core.MkProContext;
import com.mkpro.models.AgentDefinition;
import com.mkpro.models.AgentStat;
import com.mkpro.routing.IntentClassifier.TaskCategory;
import com.mkpro.routing.MarkovRouter.RoutingDecision;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Evaluates incoming user turns to decide whether to bypass the generative Coordinator LLM
 * and dispatch directly to a single specialist agent (0 output tokens, ~350 ms via GeminiDecision),
 * or fall through to the generative Coordinator for multi-step / multi-agent orchestration.
 *
 * <p>Evaluation Priority:
 * <ol>
 *   <li>Compound / multi-step guardrail (requires Coordinator planning).</li>
 *   <li>Explicit agent keyword / {@code @agent} directive.</li>
 *   <li><b>Tier-1 Gemini Decision Router ({@code gemini-decision-1})</b> when a valid Gemini API key
 *       is configured (evaluates {@code execution_mode} + {@code target_specialist} concurrently in a
 *       single forward pass with strictly 0 output tokens).</li>
 *   <li>Local {@link MarkovRouter} + {@link IntentClassifier} fallback when offline or running local-only.</li>
 * </ol>
 */
public class FastRouteEvaluator {

    public static final double CONFIDENCE_THRESHOLD = 0.65;
    public static final double DECISION_MODEL_CONFIDENCE_THRESHOLD = 0.72;
    public static final int MIN_OBSERVATIONS = 20;

    public static final String MODE_DIRECT_SPECIALIST = "DIRECT_SPECIALIST";
    public static final String MODE_COORDINATOR_ORCHESTRATION = "COORDINATOR_ORCHESTRATION";

    private static final Pattern MOBILE_KEYWORDS_PATTERN = Pattern.compile(
        "(?i).*\\b(android|apk|adb|logcat|jetpack|ios|xcode|swift|cocoapods|objective-c)\\b.*"
    );

    /** Optional test/override hook for injecting a custom or mock IDecisionModel. */
    private static volatile IDecisionModel customDecisionModelOverride = null;
    private static volatile String cachedDecisionApiKey = null;
    private static volatile IDecisionModel cachedDecisionModel = null;

    public static void setDecisionModelOverride(IDecisionModel decisionModel) {
        customDecisionModelOverride = decisionModel;
    }

    public static class EvaluationResult {
        public final boolean shouldDirectDispatch;
        public final String targetAgent;
        public final double confidence;
        public final TaskCategory category;
        public final String reason;
        public final boolean evaluatedByDecisionModel;

        public EvaluationResult(boolean shouldDirectDispatch, String targetAgent, double confidence, TaskCategory category, String reason) {
            this(shouldDirectDispatch, targetAgent, confidence, category, reason, false);
        }

        public EvaluationResult(boolean shouldDirectDispatch, String targetAgent, double confidence,
                                TaskCategory category, String reason, boolean evaluatedByDecisionModel) {
            this.shouldDirectDispatch = shouldDirectDispatch;
            this.targetAgent = targetAgent;
            this.confidence = confidence;
            this.category = category;
            this.reason = reason;
            this.evaluatedByDecisionModel = evaluatedByDecisionModel;
        }

        public static EvaluationResult noDispatch(String reason) {
            return new EvaluationResult(false, null, 0.0, TaskCategory.GENERAL, reason, false);
        }

        public static EvaluationResult noDispatchFromDecisionModel(String reason, double confidence) {
            return new EvaluationResult(false, "Coordinator", confidence, TaskCategory.GENERAL, reason, true);
        }

        public String formatRoutingGuidance() {
            if (!shouldDirectDispatch || targetAgent == null) {
                return null;
            }
            int pct = (int) Math.round(confidence * 100);
            String catName = category != null ? category.name() : "GENERAL";

            // Normalize "CodeEditor" to "Coder" for tool suffix
            String agentName = "CodeEditor".equalsIgnoreCase(targetAgent) ? "Coder" : targetAgent;
            String toolSuffix = agentName.replaceAll("([a-z])([A-Z])", "$1_$2").toLowerCase();

            return String.format(
                "[Routing Guidance: Recommended specialist agent is '%s' (category: %s, confidence: %d%%, reason: %s). " +
                "Please coordinate and delegate to `ask_%s` as appropriate.]",
                agentName, catName, pct, reason, toolSuffix
            );
        }
    }

    private static String normalizeTargetAgent(String agent, String input) {
        if (agent == null) {
            return null;
        }
        if ("CodeEditor".equalsIgnoreCase(agent)) {
            return "Coder";
        }
        if ("AndroidDev".equalsIgnoreCase(agent) || "IosDev".equalsIgnoreCase(agent)) {
            if (input == null || !MOBILE_KEYWORDS_PATTERN.matcher(input).matches()) {
                return "Coder";
            }
        }
        return agent;
    }

    public static TaskCategory mapAgentToCategory(String agentName, IntentClassifier fallbackClassifier, String input) {
        if (agentName != null) {
            switch (agentName.toLowerCase(Locale.ROOT)) {
                case "coder":
                case "codeeditor":
                    return TaskCategory.CODING;
                case "tester":
                    return TaskCategory.TESTING;
                case "devops":
                    return TaskCategory.DEVOPS;
                case "gitagent":
                    return TaskCategory.GIT;
                case "docwriter":
                    return TaskCategory.DOCS;
                case "securityauditor":
                    return TaskCategory.SECURITY;
                case "architect":
                    return TaskCategory.ARCHITECTURE;
                case "databaseadmin":
                    return TaskCategory.DATABASE;
                case "sysadmin":
                case "ubuntuops":
                    return TaskCategory.SYSADMIN;
                case "dataanalyst":
                    return TaskCategory.DATA;
                case "androiddev":
                    return TaskCategory.ANDROID;
                case "iosdev":
                    return TaskCategory.IOS;
                case "goaltracker":
                    return TaskCategory.GOALS;
                case "productmanager":
                    return TaskCategory.PRODUCT;
                default:
                    break;
            }
        }
        return fallbackClassifier != null && input != null ? fallbackClassifier.classify(input) : TaskCategory.GENERAL;
    }

    /**
     * Evaluates whether an incoming user prompt qualifies for direct specialist dispatch
     * (bypassing the generative Coordinator LLM) or requires full Coordinator orchestration.
     */
    public static EvaluationResult evaluate(String input, MkProContext context) {
        if (input == null || input.trim().isEmpty() || context == null) {
            return EvaluationResult.noDispatch("empty input or null context");
        }

        String trimmed = input.trim();
        String lower = trimmed.toLowerCase(Locale.ROOT);

        // Guardrail 1: Compound / multi-step planning instructions require Coordinator planning
        if (lower.contains(" then ") || lower.contains(" and then ") || lower.contains(" after that ")
                || lower.contains(" and also ") || lower.contains(" step 1 ")
                || lower.matches("(?i).*\\bfirst\\b.*\\bthen\\b.*")) {
            return EvaluationResult.noDispatch("compound or multi-step query requires coordinator planning");
        }

        MarkovRouter router = context.getMarkovRouter();
        IntentClassifier classifier = new IntentClassifier();
        if (router != null && router.getLearnedPatterns() != null) {
            classifier.setLearnedPatterns(router.getLearnedPatterns());
        }

        // Guardrail 2: Explicit @agent directive (e.g., "@coder", "@tester") routes immediately at 0 ms
        if (trimmed.startsWith("@")) {
            String directMentionAgent = classifier.classifyToAgent(trimmed);
            if (directMentionAgent != null && !"Coordinator".equalsIgnoreCase(directMentionAgent)) {
                directMentionAgent = normalizeTargetAgent(directMentionAgent, trimmed);
                TaskCategory cat = mapAgentToCategory(directMentionAgent, classifier, trimmed);
                return new EvaluationResult(true, directMentionAgent, 1.0, cat, "direct_keyword_match", false);
            }
        }

        // Tier-1: Gemini Decision Model (gemini-decision-1) — Single forward pass, ~350 ms, 0 output tokens
        if (isDecisionRouterEnabled()) {
            IDecisionModel decisionModel = resolveDecisionModel(context);
            if (decisionModel != null) {
                EvaluationResult decisionResult = evaluateWithDecisionModel(decisionModel, trimmed, context, classifier);
                if (decisionResult != null) {
                    return decisionResult;
                }
            }
        }

        // Tier-2 Fallback: Local MarkovRouter + IntentClassifier (offline / non-Gemini environments)
        if (router == null || router.getTotalObservations() <= MIN_OBSERVATIONS) {
            return EvaluationResult.noDispatch("insufficient markov observations (<= 20)");
        }

        // Direct YAML agent keyword match
        String directAgent = classifier.classifyToAgent(trimmed);
        if (directAgent != null && !"Coordinator".equalsIgnoreCase(directAgent)) {
            directAgent = normalizeTargetAgent(directAgent, trimmed);
            TaskCategory cat = classifier.classify(trimmed);
            return new EvaluationResult(true, directAgent, 1.0, cat, "direct_keyword_match", false);
        }

        // Intent category & confidence evaluation
        TaskCategory category = classifier.classify(trimmed);
        double intentConfidence = classifier.classifyWithConfidence(trimmed);

        if (intentConfidence >= CONFIDENCE_THRESHOLD && category != TaskCategory.GENERAL) {
            RoutingDecision decision = router.route(category, null);
            if (decision != null && decision.shouldRoute
                    && !"Coordinator".equalsIgnoreCase(decision.agent)
                    && decision.confidence >= CONFIDENCE_THRESHOLD) {

                String agent = normalizeTargetAgent(decision.agent, trimmed);
                return new EvaluationResult(true, agent, decision.confidence, category, "markov_high_confidence", false);
            }
        }

        return EvaluationResult.noDispatch("confidence below threshold or general task");
    }

    private static boolean isDecisionRouterEnabled() {
        String prop = System.getProperty("mkpro.decision.router.enabled",
                System.getenv("MKPRO_DECISION_ROUTER_ENABLED"));
        return prop == null || !"false".equalsIgnoreCase(prop.trim());
    }

    private static IDecisionModel resolveDecisionModel(MkProContext context) {
        if (customDecisionModelOverride != null) {
            return customDecisionModelOverride;
        }
        String apiKey = resolveRealGeminiApiKey(context);
        if (apiKey == null) {
            return null;
        }
        if (cachedDecisionModel != null && apiKey.equals(cachedDecisionApiKey)) {
            return cachedDecisionModel;
        }
        synchronized (FastRouteEvaluator.class) {
            if (cachedDecisionModel != null && apiKey.equals(cachedDecisionApiKey)) {
                return cachedDecisionModel;
            }
            String modelName = System.getProperty("mkpro.decision.model",
                    System.getenv().getOrDefault("MKPRO_DECISION_MODEL", GeminiDecision.DEFAULT_MODEL));
            cachedDecisionModel = AgentManager.createGeminiDecisionLlm(modelName, apiKey);
            cachedDecisionApiKey = apiKey;
            return cachedDecisionModel;
        }
    }

    private static String resolveRealGeminiApiKey(MkProContext context) {
        if (context != null && context.getAgentManager() != null) {
            String key = context.getAgentManager().resolveRealGeminiKey();
            if (key != null) {
                return key;
            }
        }
        if (context != null && context.getApiKey() != null && !context.getApiKey().isBlank()
                && !"gemini-api-key-placeholder".equals(context.getApiKey().trim())) {
            return context.getApiKey().trim();
        }
        String envKey = System.getProperty("GOOGLE_API_KEY", System.getenv("GOOGLE_API_KEY"));
        if (envKey != null && !envKey.isBlank()) {
            return envKey.trim();
        }
        envKey = System.getProperty("GEMINI_API_KEY", System.getenv("GEMINI_API_KEY"));
        if (envKey != null && !envKey.isBlank()) {
            return envKey.trim();
        }
        return null;
    }

    private static EvaluationResult evaluateWithDecisionModel(IDecisionModel decisionModel,
                                                              String trimmedInput,
                                                              MkProContext context,
                                                              IntentClassifier classifier) {
        Map<String, String> specialistChoices = buildSpecialistChoices(context);
        if (specialistChoices.size() < 2) {
            return null;
        }

        long startMs = System.currentTimeMillis();
        try {
            Map<String, String> modeChoices = new LinkedHashMap<>();
            modeChoices.put(MODE_DIRECT_SPECIALIST,
                "A task within a SINGLE domain where ONE specialist agent can complete the request (even if that " +
                "specialist creates multiple related files in its own domain, such as DevOps writing both a Dockerfile " +
                "and Kubernetes manifest, or Coder reading/explaining/editing source files, or Tester writing/running tests).");
            modeChoices.put(MODE_COORDINATOR_ORCHESTRATION,
                "A cross-domain multi-agent workflow that explicitly requires TWO OR MORE DIFFERENT specialist roles " +
                "working together (e.g., Architect + SecurityAuditor + Tester), cross-peer instance queries, " +
                "casual greetings/chitchat, or vague requests with no identifiable engineering domain.");

            DecisionCriterion modeCriterion = DecisionCriterion.builder()
                .name("execution_mode")
                .type("choice")
                .instructions("Determine whether the Current User Request should be handled directly by a single " +
                              "specialist agent or requires multi-agent Coordinator orchestration.")
                .choices(modeChoices)
                .build();

            DecisionCriterion specialistCriterion = DecisionCriterion.builder()
                .name("target_specialist")
                .type("choice")
                .instructions("Select the single best specialist agent for the Current User Request.")
                .choices(specialistChoices)
                .build();

            List<Content> decisionInputs = buildStructuredDecisionInput(trimmedInput, context);
            DecisionResponse response = decisionModel.decideWithUsage(
                decisionInputs,
                List.of(modeCriterion, specialistCriterion)
            );
            long durationMs = System.currentTimeMillis() - startMs;

            recordDecisionTelemetry(context, response, trimmedInput.length(), durationMs);

            if (response == null) {
                return null;
            }

            Optional<DecisionResult> modeResOpt = response.getResult("execution_mode");
            Optional<DecisionResult> specResOpt = response.getResult("target_specialist");
            if (specResOpt.isEmpty()) {
                return null;
            }

            String selectedMode = modeResOpt.map(DecisionResult::getDecision).orElse(MODE_DIRECT_SPECIALIST);
            double modeConf = modeResOpt.map(r -> r.getConfidence() != null ? r.getConfidence() : r.getProbability()).orElse(1.0);

            DecisionResult specRes = specResOpt.get();
            String selectedAgent = specRes.getDecision();
            double specConf = specRes.getConfidence() != null ? specRes.getConfidence() : specRes.getProbability();

            if (MODE_COORDINATOR_ORCHESTRATION.equalsIgnoreCase(selectedMode)) {
                return EvaluationResult.noDispatchFromDecisionModel(
                    "gemini_decision_coordinator_orchestration", modeConf);
            }

            if (selectedAgent == null || selectedAgent.isBlank() || "Coordinator".equalsIgnoreCase(selectedAgent)) {
                return EvaluationResult.noDispatchFromDecisionModel("gemini_decision_selected_coordinator", specConf);
            }

            if (specConf < DECISION_MODEL_CONFIDENCE_THRESHOLD) {
                return EvaluationResult.noDispatchFromDecisionModel("gemini_decision_below_threshold", specConf);
            }

            String normalizedAgent = normalizeTargetAgent(selectedAgent, trimmedInput);
            TaskCategory category = mapAgentToCategory(normalizedAgent, classifier, trimmedInput);
            return new EvaluationResult(true, normalizedAgent, specConf, category, "gemini_decision_model", true);
        } catch (Exception e) {
            // Gracefully fall back to local MarkovRouter on network errors, invalid API key, or timeouts
            return null;
        }
    }

    private static List<Content> buildStructuredDecisionInput(String currentRequest, MkProContext context) {
        StringBuilder sb = new StringBuilder();
        sb.append("Current User Request: ").append(currentRequest);

        if (context != null && context.getAgentManager() != null) {
            String projCtx = context.getAgentManager().getProjectContext();
            if (projCtx != null && !projCtx.isBlank()) {
                String compactProj = projCtx.length() > 400 ? projCtx.substring(0, 400) : projCtx;
                sb.append("\n\nActive Project Context:\n").append(compactProj.trim());
            }
            if (context.getCurrentSession() != null) {
                List<String> recentTurns = context.getAgentManager()
                        .extractRecentSessionSummary(context.getCurrentSession(), 4);
                if (!recentTurns.isEmpty()) {
                    sb.append("\n\nPrevious Conversation Turns:\n");
                    for (String t : recentTurns) {
                        sb.append(t).append("\n");
                    }
                }
            }
        }

        List<Part> parts = new ArrayList<>();
        parts.add(Part.fromText(sb.toString()));
        if (!AgentManager.currentTurnMediaParts.isEmpty()) {
            parts.addAll(AgentManager.currentTurnMediaParts);
        }

        return List.of(Content.builder().role("user").parts(parts).build());
    }

    private static Map<String, String> buildSpecialistChoices(MkProContext context) {
        Map<String, String> choices = new LinkedHashMap<>();
        if (context != null && context.getAgentManager() != null
                && context.getAgentManager().getAgentDefinitions() != null
                && !context.getAgentManager().getAgentDefinitions().isEmpty()) {
            for (Map.Entry<String, AgentDefinition> entry : context.getAgentManager().getAgentDefinitions().entrySet()) {
                String name = entry.getKey();
                if (name == null || "Coordinator".equalsIgnoreCase(name) || "CodeEditor".equalsIgnoreCase(name)) {
                    continue;
                }
                String rubric = knownDecisionRubric(name);
                if (rubric == null) {
                    AgentDefinition def = entry.getValue();
                    rubric = (def != null && def.getDescription() != null && !def.getDescription().isBlank())
                            ? def.getDescription().trim()
                            : ("Specialist engineering agent: " + name);
                }
                choices.put(name, rubric);
            }
        }
        if (choices.isEmpty()) {
            for (String std : List.of("Coder", "Tester", "Architect", "SysAdmin", "UbuntuOps", "GitAgent",
                    "DocWriter", "SecurityAuditor", "DatabaseAdmin", "DevOps", "DataAnalyst",
                    "AndroidDev", "IosDev", "ProductManager", "GoalTracker")) {
                choices.put(std, defaultSpecialistCriteria(std));
            }
        }
        return choices;
    }

    private static String knownDecisionRubric(String agentName) {
        return switch (agentName) {
            case "Coder" -> "Reading, explaining, analyzing, writing, modifying, refactoring, and debugging specific source code files, classes, methods, or implementation logic.";
            case "Tester" -> "Writing unit/integration tests (JUnit/pytest/Jest), running test suites, QA assertions, and Selenium browser E2E testing.";
            case "Architect" -> "High-level system architecture design, multi-module coupling/cohesion reviews, design pattern blueprints, and Graph Memory system diagrams (not single-file code reading or edits).";
            case "SysAdmin" -> "Executing local shell/OS commands, checking local processes/ports/disk, and running Maven/Gradle/npm build commands (never git or code edits).";
            case "UbuntuOps" -> "Remote Ubuntu/Linux server administration, persistent SSH sessions, remote systemd/logs diagnostics, sandbox VMs, and SFTP transfers.";
            case "GitAgent" -> "Git version control operations: git status, git diff, git log, branches, staging files, semantic commits, and pushing.";
            case "DocWriter" -> "Authoring and updating documentation files (README.md, AGENTS.md, release notes, Markdown guides, and Javadocs).";
            case "SecurityAuditor" -> "Security vulnerability scanning, OWASP reviews, SQLi/XSS/CSRF checks, dependency CVE audits, and leaked secret detection.";
            case "DatabaseAdmin" -> "SQL queries, database schema design, SQL/Flyway/Liquibase migration scripts, indexing, and query optimization.";
            case "DevOps" -> "Containerization and cloud infrastructure: Dockerfiles, docker-compose, Kubernetes manifests, Helm charts, Terraform, and CI/CD pipelines.";
            case "DataAnalyst" -> "Analyzing CSV/JSON/tabular datasets, statistical calculations, and data processing scripts (pandas/numpy/Groovy).";
            case "AndroidDev" -> "Android mobile engineering: Kotlin/Java Android apps, Jetpack Compose, AndroidManifest.xml, Gradle Android SDK, ADB, and Logcat.";
            case "IosDev" -> "iOS mobile engineering: Swift/Objective-C apps, SwiftUI, UIKit, Xcode project files, CocoaPods, and Swift Package Manager.";
            case "ProductManager" -> "Product management specifications: PRDs, INVEST user stories, acceptance criteria, roadmaps, and RICE/MoSCoW prioritization.";
            case "GoalTracker" -> "Managing session TODO lists, reading/updating goals.yaml, and tracking project goal completion status.";
            default -> null;
        };
    }

    private static String defaultSpecialistCriteria(String agentName) {
        String rubric = knownDecisionRubric(agentName);
        return rubric != null ? rubric : ("Specialist engineering agent: " + agentName);
    }

    private static void recordDecisionTelemetry(MkProContext context, DecisionResponse response,
                                                int inputLength, long durationMs) {
        if (context == null || context.getCentralMemory() == null) {
            return;
        }
        try {
            long promptTok = 0L;
            long candTok = 0L; // Strictly 0 output tokens for GeminiDecision
            long totalTok = 0L;
            if (response != null && response.getUsageMetadata().isPresent()) {
                GenerateContentResponseUsageMetadata u = response.getUsageMetadata().get();
                promptTok = u.promptTokenCount().orElse(0);
                candTok = u.candidatesTokenCount().orElse(0);
                totalTok = u.totalTokenCount().orElse((int) (promptTok + candTok));
            }
            String sessId = context.getCurrentSession() != null && context.getCurrentSession().id() != null
                    ? context.getCurrentSession().id()
                    : "default-session";
            AgentStat stat = new AgentStat(
                "DecisionRouter",
                "GEMINI",
                GeminiDecision.DEFAULT_MODEL,
                durationMs,
                response != null,
                inputLength,
                0,
                promptTok,
                candTok,
                totalTok,
                sessId
            );
            context.getCentralMemory().saveAgentStat(stat);
        } catch (Exception ignored) {
        }
    }
}
