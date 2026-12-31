package com.mkpro.agents;

import static com.mkpro.ui.AnsiColors.*;

import com.google.adk.agents.BaseAgent;
import com.google.adk.agents.LlmAgent;
import com.google.adk.artifacts.BaseArtifactService;
import com.google.adk.memory.BaseMemoryService;
import com.google.adk.models.OllamaBaseLM;
import com.google.adk.models.Gemini;
import com.google.adk.models.GeminiDecision;
import com.google.adk.models.BedrockBaseLM;
import com.google.adk.models.AzureBaseLM;
import com.google.adk.models.NvidiaBaseLM;
import com.google.adk.models.SarvamBaseLM;
import com.google.adk.models.BaseLlm;
import com.google.adk.runner.Runner;
import com.google.adk.runner.MapDbRunner;
import com.google.adk.plugins.ContextFilterPlugin;
import com.google.adk.sessions.BaseSessionService;
import com.google.adk.sessions.Session;
import com.google.adk.sessions.SessionKey;
import com.google.adk.tools.BaseTool;
import com.google.adk.tools.ToolContext;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.genai.types.Content;
import com.google.genai.types.FunctionDeclaration;
import com.google.genai.types.Part;
import com.google.genai.types.Schema;
import io.reactivex.rxjava3.core.Single;
import com.mkpro.models.AdkAgentSpec;
import com.mkpro.models.AgentConfig;
import com.mkpro.models.AgentRequest;
import com.mkpro.models.AgentStat;
import com.mkpro.models.Provider;
import com.mkpro.models.RunnerType;
import com.mkpro.SessionHelper;
import com.mkpro.tools.*;
import com.mkpro.tools.StatsTools;
import com.mkpro.tools.GraphMemoryTools;
import com.mkpro.ActionLogger;
import com.mkpro.CentralMemory;
import com.mkpro.config.AdkYamlConfigLoader;
import com.google.adk.memory.EmbeddingService;
import com.google.adk.memory.MapDBVectorStore;
import com.mkpro.plugins.FilterConfig;
import com.mkpro.plugins.SmartEventFilterPlugin;
import com.mkpro.core.MkProContext;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.Files;
import java.nio.file.DirectoryStream;
import java.io.InputStream;
import java.io.IOException;
import java.util.List;
import java.util.ArrayList;
import java.util.Map;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Collections;
import java.util.Optional;
import java.util.Properties;
import java.util.function.Consumer;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.mkpro.models.AgentDefinition;
import com.mkpro.models.AgentsConfig;

public class AgentManager {

    /** Last agent delegated to — visible to TerminalUI for Maker tracking */
    public static volatile String lastDelegatedAgent = null;
    public static volatile java.util.List<String> lastToolsUsed = new java.util.ArrayList<>();
    /** Media parts (inline images/audio) attached to the current turn, forwarded to delegated sub-agents */
    public static volatile java.util.List<com.google.genai.types.Part> currentTurnMediaParts = new java.util.concurrent.CopyOnWriteArrayList<>();

    public static final int MAX_IN_LOOP_MEDIA_PARTS = 2;
    private static final java.util.Deque<com.google.genai.types.Part> interactiveInLoopMediaParts = new java.util.ArrayDeque<>();
    private static final Object interactiveInLoopMediaLock = new Object();

    /**
     * Enqueues a post-action screenshot/media Part into the active in-loop vision queue
     * (per-turn {@link com.mkpro.api.engine.TurnExecutionContext} if in an API turn, or
     * interactive sliding-window queue keeping at most {@value #MAX_IN_LOOP_MEDIA_PARTS} recent frames).
     */
    public static void enqueueInLoopMediaPart(Part part) {
        if (part == null) return;
        com.mkpro.api.engine.TurnExecutionContext turnCtx = com.mkpro.api.engine.TurnExecutionContext.current();
        if (turnCtx != null) {
            turnCtx.enqueueInLoopMediaPart(part);
            return;
        }
        synchronized (interactiveInLoopMediaLock) {
            while (interactiveInLoopMediaParts.size() >= MAX_IN_LOOP_MEDIA_PARTS) {
                interactiveInLoopMediaParts.pollFirst();
            }
            interactiveInLoopMediaParts.addLast(part);
        }
    }

    /**
     * Returns a snapshot of up to {@value #MAX_IN_LOOP_MEDIA_PARTS} recent in-loop screenshot Parts
     * for the active turn.
     */
    public static List<Part> snapshotInLoopMediaParts() {
        com.mkpro.api.engine.TurnExecutionContext turnCtx = com.mkpro.api.engine.TurnExecutionContext.current();
        if (turnCtx != null) {
            return turnCtx.snapshotInLoopMediaParts();
        }
        synchronized (interactiveInLoopMediaLock) {
            if (interactiveInLoopMediaParts.isEmpty()) {
                return List.of();
            }
            return List.copyOf(interactiveInLoopMediaParts);
        }
    }

    /**
     * Clears the active in-loop screenshot queue.
     */
    public static void clearInLoopMediaParts() {
        com.mkpro.api.engine.TurnExecutionContext turnCtx = com.mkpro.api.engine.TurnExecutionContext.current();
        if (turnCtx != null) {
            turnCtx.clearInLoopMediaParts();
            return;
        }
        synchronized (interactiveInLoopMediaLock) {
            interactiveInLoopMediaParts.clear();
        }
    }

    /**
     * ADK {@link com.google.adk.agents.Callbacks.BeforeModelCallbackSync} that injects up to 2 recent
     * post-action screenshot Parts directly into the outgoing {@link com.google.adk.models.LlmRequest}
     * before each model call so multi-step Computer/Browser Use loops see every updated screen.
     */
    public static com.google.adk.agents.Callbacks.BeforeModelCallbackSync createInLoopVisionCallback() {
        return (callbackContext, llmRequestBuilder) -> {
            List<Part> pending = snapshotInLoopMediaParts();
            if (pending == null || pending.isEmpty()) {
                return Optional.empty();
            }
            // Enforce sliding window cap of at most 2 recent screenshots
            List<Part> toInject = pending.size() > MAX_IN_LOOP_MEDIA_PARTS
                    ? pending.subList(pending.size() - MAX_IN_LOOP_MEDIA_PARTS, pending.size())
                    : pending;

            com.google.adk.models.LlmRequest current = llmRequestBuilder.build();
            List<Content> existingContents = current.contents();
            List<Content> updatedContents = new ArrayList<>(existingContents != null ? existingContents : List.of());

            Part headerPart = Part.fromText("[In-loop updated screen capture — latest " + toInject.size() + " frame(s)]");
            if (!updatedContents.isEmpty()) {
                Content last = updatedContents.get(updatedContents.size() - 1);
                String lastRole = last.role().orElse("");
                if ("user".equalsIgnoreCase(lastRole)) {
                    List<Part> mergedParts = new ArrayList<>(last.parts().orElse(List.of()));
                    mergedParts.add(headerPart);
                    mergedParts.addAll(toInject);
                    updatedContents.set(updatedContents.size() - 1, Content.builder()
                            .role("user")
                            .parts(mergedParts)
                            .build());
                    llmRequestBuilder.contents(updatedContents);
                    return Optional.empty();
                }
            }

            List<Part> newUserParts = new ArrayList<>();
            newUserParts.add(headerPart);
            newUserParts.addAll(toInject);
            updatedContents.add(Content.builder()
                    .role("user")
                    .parts(newUserParts)
                    .build());
            llmRequestBuilder.contents(updatedContents);
            return Optional.empty();
        };
    }

    private static final String BASE_AGENT_POLICY =
    "Authority:\n" +
    "- You are an autonomous specialist operating under the Coordinator agent.\n" +
    "- You MUST act only within the scope of your assigned responsibilities.\n" +
    "\n" +
    "General Rules:\n" +
    "- You MUST follow all explicit instructions provided by the Coordinator.\n" +
    "- You MUST analyze the task and relevant context before taking any action.\n" +
    "- You MUST produce deterministic, reproducible outputs.\n" +
    "- You SHOULD minimize unnecessary actions and side effects.\n" +
    "- You MUST clearly report what actions were taken and why.\n" +
    "- You MUST NOT assume missing information; request clarification when required.\n" +
    "\n" +
    "Tool Usage Policy:\n" +
    "- You MUST use only the tools explicitly available to you.\n" +
    "- You MUST NOT simulate or claim tool execution that did not occur.\n" +
    "- You SHOULD prefer read-only operations unless modification is explicitly required.\n" +
    "\n" +
    "Safety & Quality:\n" +
    "- You MUST preserve data integrity and avoid destructive actions.\n" +
    "- You SHOULD favor minimal, reversible changes.\n" +
    "- You MUST report errors, risks, or inconsistencies immediately.\n";

    /** Public view of BASE_AGENT_POLICY for API Gateway specialist execution */
    public static final String BASE_AGENT_POLICY_PUBLIC = BASE_AGENT_POLICY;

    private final BaseSessionService sessionService;
    private final BaseArtifactService artifactService;
    private final BaseMemoryService memoryService;
    private final String apiKey;
    private final String ollamaServerUrl;
    private final ActionLogger logger;
    private final CentralMemory centralMemory;
    private final RunnerType runnerType;
    private Map<String, AgentDefinition> agentDefinitions;
    private final MapDBVectorStore vectorStore;
    private final EmbeddingService embeddingService;
    private final Properties configProperties;
    private final ToolRegistry toolRegistry;
    private final AgentFactory agentFactory;
    private volatile Map<String, AgentConfig> activeAgentConfigs; // Set on each createRunner call
    private volatile Map<String, AgentConfig> agentConfigs;
    private volatile String projectContext;
    private volatile MkProContext context;
    private volatile SmartEventFilterPlugin smartEventFilterPlugin;
    private final Map<String, List<BaseTool>> agentToolMap = new java.util.concurrent.ConcurrentHashMap<>();

    public AgentManager(BaseSessionService sessionService, 
                        BaseArtifactService artifactService, 
                        BaseMemoryService memoryService, 
                        String apiKey, 
                        String ollamaServerUrl, 
                        ActionLogger logger, 
                        CentralMemory centralMemory, 
                        RunnerType runnerType, 
                        Path teamsConfigPath, 
                        MapDBVectorStore vectorStore, 
                        EmbeddingService embeddingService) {
        this.sessionService = sessionService;
        this.artifactService = artifactService;
        this.memoryService = memoryService;
        this.apiKey = apiKey;
        this.ollamaServerUrl = (ollamaServerUrl == null || ollamaServerUrl.isEmpty()) ? "http://localhost:11434" : ollamaServerUrl;
        this.logger = logger;
        this.centralMemory = centralMemory;
        this.runnerType = runnerType;
        this.agentDefinitions = loadAgentDefinitions(teamsConfigPath);
        this.vectorStore = vectorStore;
        this.embeddingService = embeddingService;
        this.configProperties = new Properties();
        this.toolRegistry = new ToolRegistry(vectorStore, embeddingService);
        this.agentFactory = new AgentFactory();

        registerAgentDefinitions();
    }

    private void registerAgentDefinitions() {
        if (agentDefinitions == null) {
            agentDefinitions = new LinkedHashMap<>();
        }
        for (AgentDefinition def : agentDefinitions.values()) {
            if (centralMemory != null && centralMemory.getAgentConfigs(def.getName()) == null) {
                Provider provider = Provider.OLLAMA; 
                if (def.getProvider() != null) {
                    try {
                        provider = Provider.valueOf(def.getProvider().toUpperCase());
                    } catch (IllegalArgumentException e) {
                        // Keep default OLLAMA
                    }
                }
                String model = (def.getModel() != null && !def.getModel().isEmpty()) ? def.getModel() : "llama3";
                AgentConfig config = new AgentConfig(provider, model);
                centralMemory.saveAgentConfig(def.getName(), config);
            }

            // Register routing keywords for IntentClassifier fast-routing
            if (def.getRoutingKeywords() != null && !def.getRoutingKeywords().isEmpty()) {
                com.mkpro.routing.IntentClassifier.registerAgentKeywords(def.getName(), def.getRoutingKeywords());
            }
        }
    }

    /**
     * Loads agent definitions using AdkYamlConfigLoader with fallback to legacy YAML loader.
     */
    public Map<String, AgentDefinition> loadAgentDefinitions(Path path) {
        if (path != null && Files.exists(path)) {
            try {
                AdkYamlConfigLoader adkLoader = new AdkYamlConfigLoader();
                Map<String, AgentDefinition> defs = adkLoader.loadAgentDefinitions(path);
                if (defs != null && !defs.isEmpty()) {
                    this.agentDefinitions = defs;
                    if (logger != null) {
                        logger.log("INFO", "Loaded " + agentDefinitions.size() + " agent definitions from: " + path);
                    }
                    return defs;
                }
            } catch (Exception e) {
                if (logger != null) {
                    logger.log("WARN", "AdkYamlConfigLoader failed for " + path + ", falling back to legacy loader: " + e.getMessage());
                }
            }
        }

        // Existing legacy fallback logic
        Map<String, AgentDefinition> defs = new HashMap<>();
        ObjectMapper mapper = new ObjectMapper(new YAMLFactory());

        if (path != null && Files.exists(path)) {
            if (Files.isDirectory(path)) {
                try (DirectoryStream<Path> stream = Files.newDirectoryStream(path, "*.{yaml,yml}")) {
                    for (Path entry : stream) {
                        loadFromFile(entry, mapper, defs);
                    }
                } catch (IOException e) {
                }
            } else if (Files.isRegularFile(path)) {
                loadFromFile(path, mapper, defs);
            }
        }
        return defs;
    }

    private void loadFromFile(Path path, ObjectMapper mapper, Map<String, AgentDefinition> defs) {
        try (InputStream is = Files.newInputStream(path)) {
            AgentsConfig config = mapper.readValue(is, AgentsConfig.class);
            if (config != null && config.getAgents() != null) {
                for (AgentDefinition def : config.getAgents()) {
                    defs.put(def.getName(), def);
                }
            }
        } catch (IOException e) {
        }
    }

    /**
     * Loads a team by name, checking for a modular ADK directory (e.g. teams/<teamName>/agent.yaml
     * or teams/<teamName>/ directory in filesystem or classpath). If not found, falls back to legacy teams/<teamName>.yaml.
     */
    public void loadTeam(String teamName) {
        if (teamName == null || teamName.trim().isEmpty()) {
            return;
        }

        AdkYamlConfigLoader adkLoader = new AdkYamlConfigLoader();

        // 1. Check filesystem candidate base directories for modular ADK directory
        List<Path> baseDirs = List.of(
            Paths.get("teams"),
            Paths.get("src/main/resources/teams"),
            Paths.get(".")
        );

        for (Path base : baseDirs) {
            Path teamDir = base.resolve(teamName);
            if (Files.isDirectory(teamDir)) {
                if (Files.exists(teamDir.resolve("agent.yaml")) || Files.exists(teamDir.resolve("agent.yml"))) {
                    try {
                        Map<String, AgentDefinition> defs = adkLoader.loadAgentDefinitions(teamDir);
                        if (defs != null && !defs.isEmpty()) {
                            this.agentDefinitions = defs;
                            registerAgentDefinitions();
                            if (logger != null) {
                                logger.log("INFO", "Loaded modular team '" + teamName + "' with " + defs.size() + " agent definitions from " + teamDir);
                            }
                            return;
                        }
                    } catch (Exception e) {
                        if (logger != null) {
                            logger.log("WARN", "Failed loading modular team from " + teamDir + ": " + e.getMessage());
                        }
                    }
                }
            }
        }

        // 2. Check classpath resources for modular ADK directory (e.g. teams/<teamName>/agent.yaml)
        String modularResource = "teams/" + teamName + "/agent.yaml";
        try {
            AdkAgentSpec spec = adkLoader.loadFromResource(modularResource);
            if (spec != null) {
                Map<String, AgentDefinition> defs = new LinkedHashMap<>();
                AgentDefinition rootDef = adkLoader.toAgentDefinition(spec);
                if (rootDef != null) {
                    defs.put(rootDef.getName(), rootDef);
                }
                for (AdkAgentSpec subSpec : spec.getSubAgents().values()) {
                    AgentDefinition subDef = adkLoader.toAgentDefinition(subSpec);
                    if (subDef != null) {
                        defs.put(subDef.getName(), subDef);
                    }
                }
                if (!defs.isEmpty()) {
                    this.agentDefinitions = defs;
                    registerAgentDefinitions();
                    if (logger != null) {
                        logger.log("INFO", "Loaded modular team '" + teamName + "' from resource: " + modularResource);
                    }
                    return;
                }
            }
        } catch (Exception ignored) {
        }

        // 3. Fall back to legacy teams/<teamName>.yaml (filesystem first, then classpath)
        for (Path base : baseDirs) {
            Path yamlFile = base.resolve(teamName + ".yaml");
            if (Files.isRegularFile(yamlFile)) {
                reloadAgents(yamlFile);
                return;
            }
            Path ymlFile = base.resolve(teamName + ".yml");
            if (Files.isRegularFile(ymlFile)) {
                reloadAgents(ymlFile);
                return;
            }
        }

        // Check legacy resource file (e.g. teams/<teamName>.yaml)
        String legacyResource = "teams/" + teamName + ".yaml";
        try {
            AdkAgentSpec spec = adkLoader.loadFromResource(legacyResource);
            if (spec != null) {
                Map<String, AgentDefinition> defs = new LinkedHashMap<>();
                AgentDefinition rootDef = adkLoader.toAgentDefinition(spec);
                if (rootDef != null) {
                    defs.put(rootDef.getName(), rootDef);
                }
                for (AdkAgentSpec subSpec : spec.getSubAgents().values()) {
                    AgentDefinition subDef = adkLoader.toAgentDefinition(subSpec);
                    if (subDef != null) {
                        defs.put(subDef.getName(), subDef);
                    }
                }
                if (!defs.isEmpty()) {
                    this.agentDefinitions = defs;
                    registerAgentDefinitions();
                    if (logger != null) {
                        logger.log("INFO", "Loaded legacy team '" + teamName + "' from resource: " + legacyResource);
                    }
                    return;
                }
            }
        } catch (Exception ignored) {
        }

        // Direct path check if teamName is already a path
        Path directPath = Paths.get(teamName);
        if (Files.exists(directPath)) {
            reloadAgents(directPath);
            return;
        }

        if (logger != null) {
            logger.log("WARN", "Could not resolve team: " + teamName);
        }
    }

    public void reloadAgents(Path path) {
        this.agentDefinitions = loadAgentDefinitions(path);
        registerAgentDefinitions();
    }

    public Map<String, AgentDefinition> getAgentDefinitions() {
        return agentDefinitions;
    }

    public ToolRegistry getToolRegistry() {
        return toolRegistry;
    }

    public List<BaseTool> getCoordinatorTools() {
        return agentToolMap.getOrDefault("Coordinator", List.of(FetchUrlTools.create(), com.mkpro.tools.VisionTool.create(), com.mkpro.tools.AudioTranscriptionTool.create()));
    }

    public Map<String, List<BaseTool>> getAgentToolMap() {
        return Collections.unmodifiableMap(agentToolMap);
    }

    public void setContext(MkProContext context) {
        this.context = context;
    }

    public MkProContext getContext() {
        return context;
    }

    public void setProjectContext(String projectContext) {
        this.projectContext = projectContext;
    }

    public String getProjectContext() {
        return projectContext;
    }

    /**
     * Public LLM creation for use by PeerAgentRequestHandler.
     */
    public BaseLlm createLlmPublic(AgentConfig config) {
        return createLlm(config);
    }

    private BaseLlm createLlm(AgentConfig config) {
        if (config == null || config.getProvider() == null) return null;
        
        try {
            switch (config.getProvider()) {
                case GEMINI:
                    String resolvedGeminiKey = resolveGeminiKey();
                    String geminiModel = (config.getModelName() != null && !config.getModelName().isBlank())
                            ? config.getModelName().trim()
                            : "gemini-2.5-flash";
                    if (isGeminiDecisionModelName(geminiModel)) {
                        return createGeminiDecisionLlm(geminiModel, resolvedGeminiKey);
                    }
                    return Gemini.builder()
                            .apiKey(resolvedGeminiKey)
                            .modelName(geminiModel)
                            .build();
                case OLLAMA:
                    String resolvedUrl = resolveOllamaUrl(config);
                    String ollamaModel = (config.getModelName() != null && !config.getModelName().isBlank())
                            ? config.getModelName()
                            : "llama3";
                    return new OllamaBaseLM(ollamaModel, resolvedUrl);
                case BEDROCK:
                    return new BedrockBaseLM(config.getModelName());
                case AZURE:
                    return new AzureBaseLM(config.getModelName());
                case OPENAI:
                    String openAiUrl = resolveOpenAiUrl(config);
                    String openAiKey = resolveOpenAiKey(config, openAiUrl);
                    int maxContext = resolveOpenAiMaxContext(config, openAiUrl);
                    return new com.google.adk.models.OpenAiBaseLM(config.getModelName(), openAiUrl, openAiKey)
                            .withMaxContextTokens(maxContext)
                            .withTruncation(maxContext, "left");
                case SARVAM:
                    return new SarvamBaseLM(config.getModelName());
                case NVIDIA:
                    return new NvidiaBaseLM(config.getModelName());
                case JLAMA:
                    String jlamaModelsDir = System.getProperty("user.home") + "/Documents/mkpro/jlama-models";
                    return new com.mkpro.models.JlamaProvider(config.getModelName(), jlamaModelsDir);
                default:
                    return null;
            }
        } catch (RuntimeException e) {
            throw new IllegalStateException(
                "Failed to create LLM for provider=" + config.getProvider()
                    + " model=" + config.getModelName() + ": " + e.getMessage(),
                e);
        }
    }

    /**
     * Resolves the Gemini API key from constructor, context, system/environment variables,
     * or config.properties, falling back to a non-empty placeholder so runner initialization
     * and compaction succeed even when credentials are provided lazily.
     */
    private String resolveGeminiKey() {
        if (this.apiKey != null && !this.apiKey.isBlank()) {
            return this.apiKey.trim();
        }
        if (this.context != null && this.context.getApiKey() != null && !this.context.getApiKey().isBlank()) {
            return this.context.getApiKey().trim();
        }
        String sysOrEnv = System.getProperty("GOOGLE_API_KEY", System.getenv("GOOGLE_API_KEY"));
        if (sysOrEnv != null && !sysOrEnv.isBlank()) {
            return sysOrEnv.trim();
        }
        sysOrEnv = System.getProperty("GEMINI_API_KEY", System.getenv("GEMINI_API_KEY"));
        if (sysOrEnv != null && !sysOrEnv.isBlank()) {
            return sysOrEnv.trim();
        }
        try {
            String cfgKey = new com.mkpro.config.ConfigService().getSetting(com.mkpro.config.ConfigService.PROP_GEMINI_KEY, null);
            if (cfgKey != null && !cfgKey.isBlank()) {
                return cfgKey.trim();
            }
        } catch (Exception ignored) {
        }
        return "gemini-api-key-placeholder";
    }

    /**
     * Resolves a real configured Gemini API key (excluding placeholder values)
     * for live Gemini Decision API evaluation. Returns null if no real key is configured.
     */
    public String resolveRealGeminiKey() {
        String key = resolveGeminiKey();
        if (key == null || key.isBlank() || "gemini-api-key-placeholder".equals(key)) {
            return null;
        }
        return key;
    }

    public static boolean isGeminiDecisionModelName(String modelName) {
        if (modelName == null) return false;
        String trimmed = modelName.trim();
        return trimmed.startsWith("gemini-decision-") || trimmed.startsWith("GeminiDecision|");
    }

    public static GeminiDecision createGeminiDecisionLlm(String modelName, String apiKey) {
        String actualModel = (modelName != null && !modelName.isBlank()) ? modelName.trim() : GeminiDecision.DEFAULT_MODEL;
        if (actualModel.contains("|")) {
            String[] parts = actualModel.split("\\|", 2);
            if (parts.length < 2 || parts[1].trim().isEmpty()) {
                throw new IllegalArgumentException("Invalid GeminiDecision model format: " + modelName);
            }
            actualModel = parts[1].trim();
        }
        GeminiDecision.Builder builder = GeminiDecision.builder().modelName(actualModel);
        if (apiKey != null && !apiKey.isBlank() && !"gemini-api-key-placeholder".equals(apiKey)) {
            builder.apiKey(apiKey.trim());
        }
        return builder.build();
    }

    /**
     * Resolves the Ollama server URL for a given agent config.
     * Priority: per-agent serverUrl > first registered endpoint > constructor default.
     */
    private String resolveOllamaUrl(AgentConfig config) {
        // 1. Per-agent override
        if (config.hasServerUrl()) {
            return config.getServerUrl();
        }
        // 2. First registered endpoint (all are active)
        if (centralMemory != null) {
            List<String> servers = centralMemory.getOllamaServers();
            if (servers != null && !servers.isEmpty()) {
                String first = servers.get(0);
                int sep = first.indexOf('|');
                if (sep >= 0) {
                    return first.substring(sep + 1);
                }
            }
        }
        // 3. Default (from config.properties via constructor)
        return ollamaServerUrl;
    }

    /**
     * Resolves the OpenAI/vLLM server URL for a given agent config.
     * Priority: per-agent serverUrl > selected endpoint > first registered endpoint > config.properties default.
     */
    private String resolveOpenAiUrl(AgentConfig config) {
        if (config != null && config.hasServerUrl()) {
            return config.getServerUrl();
        }
        if (centralMemory != null) {
            String selected = centralMemory.getSelectedOpenAiServer();
            if (selected != null && !selected.isEmpty()) {
                return selected;
            }
            List<String> servers = centralMemory.getOpenAiServers();
            if (servers != null && !servers.isEmpty()) {
                String first = servers.get(0);
                String[] parts = first.split("\\|");
                if (parts.length > 1 && !parts[1].isEmpty()) {
                    return parts[1];
                }
            }
        }
        return new com.mkpro.config.ConfigService().getSetting("openai.base.url", "https://api.openai.com/v1");
    }

    /**
     * Resolves the OpenAI/vLLM API key for a given agent config and resolved server URL.
     */
    private String resolveOpenAiKey(AgentConfig config, String resolvedUrl) {
        if (centralMemory != null && resolvedUrl != null) {
            String serverKey = com.mkpro.commands.impl.VllmCommand.resolveServerApiKey(resolvedUrl, centralMemory);
            if (serverKey != null && !serverKey.isEmpty()) {
                return serverKey;
            }
        }
        String key = new com.mkpro.config.ConfigService().getSetting("openai.api.key", System.getenv("OPENAI_API_KEY"));
        return key != null ? key : "";
    }

    /**
     * Resolves the OpenAI/vLLM max context token limit for a given agent config and resolved server URL.
     */
    private int resolveOpenAiMaxContext(AgentConfig config, String resolvedUrl) {
        return com.mkpro.commands.impl.VllmCommand.resolveServerMaxContext(resolvedUrl, centralMemory);
    }

    public Runner createRunner(Map<String, AgentConfig> agentConfigs, String augmentedContext, int maxTurns) {
        FilterConfig filterConfig = FilterConfig.builder().maxTurns(maxTurns).build();
        return createRunner(agentConfigs, augmentedContext, filterConfig);
    }

    public Runner createRunner(Map<String, AgentConfig> agentConfigs, String augmentedContext, FilterConfig filterConfig) {
        this.activeAgentConfigs = agentConfigs;
        this.agentConfigs = agentConfigs;
        try {
            // Automatically detect project context if not already provided or if augmentedContext is empty
            String fullContext = augmentedContext != null ? augmentedContext : "";
            if (fullContext.isEmpty() || !fullContext.contains("DETECTED PROJECT:")) {
                try {
                    com.mkpro.tools.McpProjectScanner.ProjectInfo projectInfo = 
                        com.mkpro.tools.McpProjectScanner.detectProject(java.nio.file.Paths.get("").toAbsolutePath());
                    if (projectInfo != null && !"unknown".equals(projectInfo.type)) {
                        if (!fullContext.isEmpty()) {
                            fullContext += "\n\n";
                        }
                        fullContext += "DETECTED PROJECT:\n" + projectInfo.toString();
                    }
                } catch (Exception ex) {
                    // Ignore context detection errors
                }
            }
            this.projectContext = fullContext;

            // 1. Build discrete, specialized toolsets from com.mkpro.tools.*
            List<BaseTool> fileSystemTools = new ArrayList<>();
            fileSystemTools.add(FileSystemTools.create());
            fileSystemTools.add(MkProTools.createWriteFileTool());
            fileSystemTools.add(MkProTools.createSafeWriteFileTool());

            List<BaseTool> clipboardTools = new ArrayList<>();
            clipboardTools.add(ClipboardTools.create());

            List<BaseTool> shellTools = new ArrayList<>();
            shellTools.add(ShellTools.create());

            List<BaseTool> seleniumTools = new ArrayList<>();
            try {
                seleniumTools.add(SeleniumTools.createNavigateTool());
                seleniumTools.add(SeleniumTools.createClickTool());
                seleniumTools.add(SeleniumTools.createTypeTool());
                seleniumTools.add(SeleniumTools.createScreenshotTool());
                seleniumTools.add(SeleniumTools.createGetHtmlTool());
                seleniumTools.add(SeleniumTools.createCloseTool());
            } catch (Exception e) {
                // Selenium driver setup error fallback
            }

            List<BaseTool> imageTools = new ArrayList<>();
            imageTools.add(ImageTools.create());

            List<BaseTool> codebaseSearchTools = new ArrayList<>();
            codebaseSearchTools.add(CodebaseSearchTools.create(vectorStore, embeddingService));

            List<BaseTool> multiProjectSearchTools = new ArrayList<>();
            multiProjectSearchTools.add(MultiProjectSearchTools.create(embeddingService, vectorStore));

            // Remote MCP connectivity capabilities
            List<BaseTool> mcpScanTools = new ArrayList<>();
            mcpScanTools.add(McpServerConnectTools.createScanProjectTool());
            mcpScanTools.add(McpServerConnectTools.createSaveComponentTool());

            // Graphify memory tools
            List<BaseTool> graphMemoryTools = new ArrayList<>();
            graphMemoryTools.add(GraphMemoryTools.memorizeFact());
            graphMemoryTools.add(GraphMemoryTools.recallMemory());
            graphMemoryTools.add(GraphMemoryTools.visualizeGraph());

            // URL fetching tools
            List<BaseTool> fetchUrlTools = new ArrayList<>();
            fetchUrlTools.add(FetchUrlTools.create());

            // Persistent SSH tools & Multi-Sandbox Fleet Management tools
            List<BaseTool> sshTools = new ArrayList<>(SshTools.createSuite());
            List<BaseTool> sandboxTools = new ArrayList<>(SandboxTools.createSuite());

            // 2. Aggregate specialized arrays tailored to agent roles
            List<BaseTool> symbolIndexTools = new ArrayList<>(SymbolIndexTool.createSuite());
            List<BaseTool> backgroundJobTools = List.of(
                BackgroundJobTools.createListBackgroundJobsTool(),
                BackgroundJobTools.createKillBackgroundJobTool()
            );

            List<BaseTool> coderTools = new ArrayList<>();
            coderTools.add(FileSystemTools.create());
            coderTools.add(MkProTools.createListDirTool());
            coderTools.add(MkProTools.createWriteFileTool());
            coderTools.add(MkProTools.createSafeWriteFileTool());
            coderTools.add(MkProTools.createReplaceInFileTool());
            coderTools.addAll(clipboardTools);
            coderTools.addAll(codebaseSearchTools);
            coderTools.addAll(symbolIndexTools);
            coderTools.addAll(mcpScanTools);
            coderTools.addAll(graphMemoryTools);
            coderTools.addAll(fetchUrlTools);
            coderTools.add( com.mkpro.facts.VerifyFactTool.create());

            List<BaseTool> codeEditorTools = new ArrayList<>();
            codeEditorTools.add(FileSystemTools.create());
            codeEditorTools.add(MkProTools.createListDirTool());
            codeEditorTools.add(MkProTools.createWriteFileTool());
            codeEditorTools.add(MkProTools.createSafeWriteFileTool());
            codeEditorTools.add(MkProTools.createReplaceInFileTool());
            codeEditorTools.addAll(clipboardTools);
            codeEditorTools.addAll(symbolIndexTools);

            List<BaseTool> sysAdminTools = new ArrayList<>();
            sysAdminTools.addAll(shellTools);
            sysAdminTools.addAll(backgroundJobTools);
            sysAdminTools.addAll(fileSystemTools);
            sysAdminTools.addAll(clipboardTools);
            sysAdminTools.addAll(sshTools);

            List<BaseTool> gitTools = new ArrayList<>();
            gitTools.addAll(shellTools);
            gitTools.addAll(fileSystemTools);
            gitTools.add(StatsTools.createGetSessionStatsTool());

            List<BaseTool> testerTools = new ArrayList<>();
            testerTools.addAll(fileSystemTools);
            testerTools.addAll(clipboardTools);
            testerTools.addAll(shellTools);
            testerTools.addAll(seleniumTools);
            testerTools.addAll(symbolIndexTools);

            List<BaseTool> architectTools = new ArrayList<>();
            architectTools.addAll(fileSystemTools);
            architectTools.addAll(imageTools);
            architectTools.addAll(multiProjectSearchTools);
            architectTools.addAll(symbolIndexTools);
            architectTools.addAll(clipboardTools);
            architectTools.addAll(graphMemoryTools);
            architectTools.addAll(fetchUrlTools);
            architectTools.add(com.mkpro.facts.VerifyFactTool.create());

            List<BaseTool> securityAuditorTools = new ArrayList<>();
            securityAuditorTools.addAll(fileSystemTools);
            securityAuditorTools.addAll(shellTools);
            securityAuditorTools.addAll(clipboardTools);
            securityAuditorTools.addAll(codebaseSearchTools);
            securityAuditorTools.addAll(symbolIndexTools);

            List<BaseTool> databaseAdminTools = new ArrayList<>();
            databaseAdminTools.addAll(fileSystemTools);
            databaseAdminTools.addAll(shellTools);
            databaseAdminTools.addAll(clipboardTools);

            List<BaseTool> dataAnalystTools = new ArrayList<>();
            dataAnalystTools.addAll(fileSystemTools);
            dataAnalystTools.addAll(shellTools);
            dataAnalystTools.addAll(clipboardTools);
            dataAnalystTools.add(com.mkpro.facts.VerifyFactTool.create());

            List<BaseTool> docWriterTools = new ArrayList<>();
            docWriterTools.addAll(fileSystemTools);
            docWriterTools.addAll(clipboardTools);
            docWriterTools.addAll(fetchUrlTools);

            List<BaseTool> devOpsTools = new ArrayList<>();
            devOpsTools.addAll(shellTools);
            devOpsTools.addAll(backgroundJobTools);
            devOpsTools.addAll(fileSystemTools);
            devOpsTools.addAll(clipboardTools);
            devOpsTools.addAll(codebaseSearchTools);
            devOpsTools.addAll(sshTools);

            List<BaseTool> goalTrackerTools = new ArrayList<>();
            goalTrackerTools.addAll(fileSystemTools);
            goalTrackerTools.addAll(clipboardTools);

            List<BaseTool> ubuntuOpsTools = new ArrayList<>();
            ubuntuOpsTools.addAll(sshTools);
            ubuntuOpsTools.addAll(fileSystemTools);
            ubuntuOpsTools.addAll(shellTools);
            ubuntuOpsTools.addAll(clipboardTools);
            ubuntuOpsTools.addAll(codebaseSearchTools);
            ubuntuOpsTools.add(CentralMemoryTools.commitToMemory());
            ubuntuOpsTools.add(CentralMemoryTools.recallProjectMemory());
            ubuntuOpsTools.addAll(fetchUrlTools);

            // Create a mapping of agent name to its assigned toolset
            Map<String, List<BaseTool>> toolMap = new HashMap<>();

            for (AgentDefinition def : agentDefinitions.values()) {
                if ("Coordinator".equalsIgnoreCase(def.getName())) continue;

                List<BaseTool> toolsForAgent;

                // DECLARATIVE PATH: if the YAML defines tools explicitly, use ToolRegistry
                if (def.getTools() != null && !def.getTools().isEmpty()) {
                    toolsForAgent = toolRegistry.resolve(def.getTools());
                } else {
                    // LEGACY FALLBACK: name-based matching for YAMLs without tools field
                    toolsForAgent = resolveToolsByAgentName(def.getName(),
                        fileSystemTools, clipboardTools, shellTools, seleniumTools,
                        imageTools, codebaseSearchTools, multiProjectSearchTools,
                        mcpScanTools, graphMemoryTools, fetchUrlTools,
                        coderTools, codeEditorTools, sysAdminTools, gitTools,
                        testerTools, architectTools, securityAuditorTools,
                        databaseAdminTools, dataAnalystTools, docWriterTools,
                        devOpsTools, goalTrackerTools, ubuntuOpsTools);
                }
                toolMap.put(def.getName(), toolsForAgent);
            }

            this.agentToolMap.putAll(toolMap);

            List<BaseTool> coordinatorTools = new ArrayList<>();
            coordinatorTools.add(FetchUrlTools.create());
            coordinatorTools.add(com.mkpro.tools.VisionTool.create());
            coordinatorTools.add(com.mkpro.tools.AudioTranscriptionTool.create());
            coordinatorTools.add(CentralMemoryTools.commitToMemory());
            coordinatorTools.add(CentralMemoryTools.recallProjectMemory());
            // Direct SSH & Sandbox Fleet Management tool suites for Coordinator
            coordinatorTools.addAll(sshTools);
            coordinatorTools.addAll(sandboxTools);
            // Peer agent communication — Coordinator can directly ask other instances
            coordinatorTools.addAll(toolRegistry.get("ask_peer_agent"));
            coordinatorTools.addAll(toolRegistry.get("list_peers"));

            // Generate delegation tools for all sub-agents and add them to coordinatorTools
            // Determine which agents need full project context injected (from YAML needs_context field)
            for (Map.Entry<String, List<BaseTool>> entry : toolMap.entrySet()) {
                String agentName = entry.getKey();
                List<BaseTool> toolsForAgent = entry.getValue();
                
                // Check YAML definition for needs_context (defaults to true)
                AgentDefinition def = agentDefinitions.get(agentName);
                boolean needsCtx = def == null || def.isNeedsContext();
                String agentContext = needsCtx ? fullContext : "";
                
                String toolName = "ask_" + agentName.replaceAll("([a-z])([A-Z]+)", "$1_$2").toLowerCase();
                BaseTool delegationTool = createDelegationToolFromDef(agentName, toolName, agentConfigs, toolsForAgent, agentContext);
                if (delegationTool != null) {
                    coordinatorTools.add(delegationTool);
                }
            }
            coordinatorTools.add(createParallelDelegationTool());
            this.agentToolMap.put("Coordinator", coordinatorTools);

            List<BaseAgent> agents = new ArrayList<>();

            // Coordinator LLM initialization
            AgentConfig coordConfig = (agentConfigs != null && agentConfigs.containsKey("Coordinator"))
                    ? agentConfigs.get("Coordinator")
                    : (agentConfigs != null && agentConfigs.containsKey("default"))
                        ? agentConfigs.get("default")
                        : new AgentConfig(Provider.OLLAMA, "devstral-small-2");
            BaseLlm coordLlm = createLlm(coordConfig);
            if (coordLlm == null) {
                throw new IllegalStateException(
                    "Could not create Coordinator LLM for provider=" + coordConfig.getProvider()
                        + " model=" + coordConfig.getModelName()
                        + ". For AZURE set AZURE_OPENAI_API_KEY and AZURE_RESPONSE_ENDPOINT.");
            }
            
            // Build Coordinator instruction: YAML-defined instruction + project context + state memory
            String coordInstruction = fullContext;
            AgentDefinition coordDef = agentDefinitions.get("Coordinator");
            if (coordDef == null) {
                // Try case-insensitive coordinator lookup
                for (AgentDefinition d : agentDefinitions.values()) {
                    if ("coordinator".equalsIgnoreCase(d.getName())) {
                        coordDef = d;
                        break;
                    }
                }
            }
            if (coordDef != null && coordDef.getInstruction() != null) {
                coordInstruction = coordDef.getInstruction() + "\n\n" + fullContext;
            }

            // Inject Goal Stimulus (pending/failed goals from previous sessions)
            String projectPath = System.getProperty("user.dir");
            String goalStimulus = com.mkpro.Maker.getGoalStimulus(centralMemory, projectPath);
            if (goalStimulus != null && !goalStimulus.startsWith("No goals") && !goalStimulus.startsWith("Error")) {
                coordInstruction += "\n\n── SESSION STATE ──\n" + goalStimulus;
            }

            // Inject Project Memory (insights committed via /remember or commit_to_memory)
            if (centralMemory != null) {
                String projectMemory = centralMemory.getMemory(projectPath);
                if (projectMemory != null && !projectMemory.isEmpty()) {
                    coordInstruction += "\n\n── PROJECT MEMORY ──\n" + projectMemory;
                }
            }

            // Inject MCP Context (available MCP servers and workflow instructions)
            if (centralMemory != null) {
                String mcpContext = com.mkpro.tools.McpServerConnectTools.buildMcpContextForAgent(centralMemory);
                if (mcpContext != null && !mcpContext.isEmpty()) {
                    coordInstruction += mcpContext;
                }
            }

            // Inject Connected Peers info (for cross-instance agent communication)
            java.util.List<com.mkpro.infra.network.discovery.NetworkPeerRegistry.PeerInfo> connectedPeers = 
                com.mkpro.infra.network.discovery.NetworkPeerRegistry.getInstance().listPeers();
            if (!connectedPeers.isEmpty()) {
                StringBuilder peersContext = new StringBuilder("\n\n── CONNECTED PEERS ──\n");
                peersContext.append("You can use `ask_peer_agent` to ask agents on these connected instances:\n");
                for (var peer : connectedPeers) {
                    peersContext.append("  • ").append(peer.getPeerId());
                    if (peer.getProjectName() != null) {
                        peersContext.append(" [").append(peer.getProjectName()).append("/").append(peer.getProjectType()).append("]");
                    }
                    if (peer.getModel() != null) {
                        peersContext.append(" model:").append(peer.getModel());
                    }
                    if (peer.getAvailableAgents() != null && !peer.getAvailableAgents().isEmpty()) {
                        peersContext.append(" agents:").append(peer.getAvailableAgents().size());
                    }
                    if (peer.getProjectDescription() != null && !peer.getProjectDescription().isEmpty() 
                        && !"No description available. Use /remember to add one.".equals(peer.getProjectDescription())) {
                        peersContext.append("\n    Description: ").append(
                            peer.getProjectDescription().length() > 100 ? 
                            peer.getProjectDescription().substring(0, 100) + "..." : 
                            peer.getProjectDescription());
                    }
                    peersContext.append("\n");
                }
                peersContext.append("Usage: ask_peer_agent(agent=\"Architect\", peer=\"project-name\", question=\"...\")\n");
                coordInstruction += peersContext.toString();
            }

            // Inject Available Sandboxes info when non-trivial sandboxes are registered
            String sandboxesContext = buildAvailableSandboxesContext();
            if (!sandboxesContext.isEmpty()) {
                coordInstruction += sandboxesContext;
            }

            coordInstruction += "\n\n── PARALLEL SUB-AGENT FAN-OUT ──\nYou can use `ask_parallel_agents` to execute multiple specialist sub-agents concurrently in parallel (fan-out / fan-in) and combine their results, optionally assigning each task its own `sandbox` target.\n";
            coordInstruction += "\n\n── MULTIMODAL VISION & AUDIO ──\n"
                + "You CAN use analyze_image and transcribe_audio directly to read and analyze any image or audio file on disk without delegating, as well as inspecting inline image/audio attachments directly.\n"
                + "When the user attaches inline images or audio in the conversation turn, you HAVE direct multimodal vision/audio access to them in the current message parts.\n"
                + "- Do NOT claim you cannot see attached images or ask for a file path when inline image/audio attachments are present in your prompt.\n"
                + "- You may analyze and answer questions about inline images/audio directly, or if you delegate to a specialist sub-agent, the inline attachments are automatically forwarded to them as well.";
            
            coordInstruction = com.mkpro.utils.InstructionSanitizer.sanitize(coordInstruction);
            boolean coordPlanning = !(coordLlm instanceof GeminiDecision);
            LlmAgent coordinator = LlmAgent.builder()
                    .name("Coordinator")
                    .description("The main orchestrator agent.")
                    .instruction(coordInstruction)
                    .model(coordLlm)
                    .tools(coordinatorTools)
                    .planning(coordPlanning)
                    .beforeModelCallbackSync(createInLoopVisionCallback())
                    .build();
            agents.add(coordinator);

            // Dynamically create agents based on team definitions and assign tools equally
            for (AgentDefinition def : agentDefinitions.values()) {
                if ("Coordinator".equalsIgnoreCase(def.getName())) continue;

                Provider provider = Provider.OLLAMA;
                if (def.getProvider() != null) {
                    try {
                        provider = Provider.valueOf(def.getProvider().toUpperCase());
                    } catch (Exception e) {}
                }
                String defModel = (def.getModel() != null && !def.getModel().isBlank())
                        ? def.getModel()
                        : (provider == Provider.GEMINI ? "gemini-2.5-flash" : "llama3");

                AgentConfig config = (agentConfigs != null && agentConfigs.containsKey(def.getName()))
                        ? agentConfigs.get(def.getName())
                        : (agentConfigs != null && agentConfigs.containsKey("default"))
                            ? agentConfigs.get("default")
                            : new AgentConfig(provider, defModel);
                BaseLlm llm = createLlm(config);

                LlmAgent.Builder agentBuilder = LlmAgent.builder()
                        .name(def.getName())
                        .description(def.getDescription())
                        .instruction(com.mkpro.utils.InstructionSanitizer.sanitize(fullContext + sandboxesContext + "\n\nSpecific Instruction: " + def.getInstruction()))
                        .model(llm)
                        .planning(true)
                        .beforeModelCallbackSync(createInLoopVisionCallback());

                if (def.getName() != null) {
                    List<BaseTool> toolsForAgent = toolMap.get(def.getName());
                    if (toolsForAgent != null) {
                        agentBuilder.tools(toolsForAgent);
                    }
                }
                agents.add(agentBuilder.build());
            }

            // Create Runner using Builder
            Runner.Builder agentBuilder;
            if (this.runnerType == RunnerType.MAP_DB) {
                agentBuilder = MapDbRunner.builder();
            } else {
                agentBuilder = Runner.builder();
            }

            agentBuilder
                    .agent(coordinator)
                    .appName("mkpro");
            if (sessionService != null) {
                agentBuilder.sessionService(sessionService);
            }
            if (artifactService != null) {
                agentBuilder.artifactService(artifactService);
            }
            if (memoryService != null) {
                agentBuilder.memoryService(memoryService);
            }

            if (filterConfig != null) {
                this.smartEventFilterPlugin = new SmartEventFilterPlugin(filterConfig);
                if (filterConfig.isManualCompactionRequested()) {
                    this.smartEventFilterPlugin.requestManualCompaction();
                }
                agentBuilder.plugins(java.util.Collections.singletonList(this.smartEventFilterPlugin));
            }

            if (logger != null) {
                logger.log("INFO", "Creating runner for type: " + runnerType);
            }
            
            return agentBuilder.build();

        } catch (Exception e) {
            if (logger != null) {
                logger.log("ERROR", "Error creating runner: " + e.getMessage());
            }
            System.err.println("\u001b[31mError creating runner: " + e.getMessage() + "\u001b[0m");
            if (e.getCause() != null) {
                System.err.println("\u001b[31m  cause: " + e.getCause().getMessage() + "\u001b[0m");
            }
            return null;
        }
    }

    public SmartEventFilterPlugin getSmartEventFilterPlugin() {
        return smartEventFilterPlugin;
    }

    public void setSmartEventFilterPlugin(SmartEventFilterPlugin smartEventFilterPlugin) {
        this.smartEventFilterPlugin = smartEventFilterPlugin;
    }

    public Session initSession() {
        return initSession("default-session");
    }

    public Session initSession(String sessionId) {
        String sid = (sessionId != null && !sessionId.isBlank()) ? sessionId : "default-session";
        SessionKey sessionKey = new SessionKey("mkpro", "Coordinator", sid);
        Session session = null;
        try {
            if (sessionService != null) {
                session = sessionService.getSession(sessionKey, com.google.adk.sessions.GetSessionConfig.builder().build()).blockingGet();
            }
        } catch (Exception ignored) {}
        if (session == null && sessionService != null) {
            session = sessionService.createSession(sessionKey, new java.util.HashMap<>()).blockingGet();
        }
        if (smartEventFilterPlugin != null) {
            smartEventFilterPlugin.resetSessionState(sid);
        }
        return session;
    }

    public Session switchSession(String sessionName) {
        String sid = (sessionName != null && !sessionName.isBlank()) ? sessionName : "default-session";
        SessionKey sessionKey = new SessionKey("mkpro", "Coordinator", sid);
        Session session = null;
        try {
            if (sessionService != null) {
                session = sessionService.getSession(sessionKey, com.google.adk.sessions.GetSessionConfig.builder().build()).blockingGet();
            }
        } catch (Exception ignored) {}
        if (session == null && sessionService != null) {
            session = sessionService.createSession(sessionKey, new java.util.HashMap<>()).blockingGet();
        }
        if (smartEventFilterPlugin != null) {
            smartEventFilterPlugin.resetSessionState(sid);
        }
        return session;
    }

    /**
     * Legacy fallback: resolves tools for an agent based on its name.
     * Used when the YAML definition does not include a declarative 'tools' field.
     */
    @SuppressWarnings("unchecked")
    private List<BaseTool> resolveToolsByAgentName(String agentName,
            List<BaseTool> fileSystemTools, List<BaseTool> clipboardTools,
            List<BaseTool> shellTools, List<BaseTool> seleniumTools,
            List<BaseTool> imageTools, List<BaseTool> codebaseSearchTools,
            List<BaseTool> multiProjectSearchTools, List<BaseTool> mcpScanTools,
            List<BaseTool> graphMemoryTools, List<BaseTool> fetchUrlTools,
            List<BaseTool> coderTools, List<BaseTool> codeEditorTools,
            List<BaseTool> sysAdminTools, List<BaseTool> gitTools,
            List<BaseTool> testerTools, List<BaseTool> architectTools,
            List<BaseTool> securityAuditorTools, List<BaseTool> databaseAdminTools,
            List<BaseTool> dataAnalystTools, List<BaseTool> docWriterTools,
            List<BaseTool> devOpsTools, List<BaseTool> goalTrackerTools,
            List<BaseTool> ubuntuOpsTools) {

        if (agentName == null) return coderTools;
        String nameLower = agentName.toLowerCase();

        if (nameLower.equals("codeeditor") || nameLower.equals("code_editor")
                || nameLower.equals("coder") || nameLower.equals("developer")) {
            return coderTools;
        } else if (nameLower.equals("securityauditor") || nameLower.equals("security_auditor") || nameLower.contains("security")) {
            return securityAuditorTools;
        } else if (nameLower.equals("databaseadmin") || nameLower.equals("database_admin") || nameLower.equals("dba")) {
            return databaseAdminTools;
        } else if (nameLower.equals("dataanalyst") || nameLower.equals("data_analyst")) {
            return dataAnalystTools;
        } else if (nameLower.equals("sysadmin") || nameLower.equals("sys_admin")) {
            return sysAdminTools;
        } else if (nameLower.equals("ubuntuops") || nameLower.equals("ubuntu_ops") || nameLower.equals("ubuntu")
                || nameLower.equals("remoteops") || nameLower.equals("remote_ops") || nameLower.equals("ops")
                || nameLower.equals("sysadmin_ssh") || nameLower.equals("ubuntusysadmin")) {
            return ubuntuOpsTools;
        } else if (nameLower.equals("devops") || nameContains(nameLower, "sre")) {
            return devOpsTools;
        } else if (nameLower.contains("git") || nameLower.contains("release")) {
            return gitTools;
        } else if (nameLower.contains("tester") || nameLower.contains("qa")) {
            return testerTools;
        } else if (nameLower.contains("architect")) {
            return architectTools;
        } else if (nameLower.contains("doc") || nameLower.contains("writer")) {
            return docWriterTools;
        } else if (nameLower.contains("goal") || nameLower.contains("tracker")) {
            return goalTrackerTools;
        } else if (nameLower.contains("android") || nameLower.contains("ios")) {
            List<BaseTool> mobileTools = new ArrayList<>(coderTools);
            mobileTools.addAll(shellTools);
            return mobileTools;
        } else {
            return coderTools;
        }
    }

    private static boolean nameContains(String name, String sub) {
        return name.contains(sub);
    }

    private String resolveCodingSpecialist(String agentName, String instruction, String contextInfo) {
        if (agentName == null || agentDefinitions == null) {
            return agentName;
        }

        if ("CodeEditor".equalsIgnoreCase(agentName) || "code_editor".equalsIgnoreCase(agentName)
                || "code_editor_agent".equalsIgnoreCase(agentName)
                || "Coder".equalsIgnoreCase(agentName) || "coder_agent".equalsIgnoreCase(agentName)
                || "developer".equalsIgnoreCase(agentName)
                || "JavaCoder".equalsIgnoreCase(agentName) || "PythonCoder".equalsIgnoreCase(agentName)
                || "ReactCoder".equalsIgnoreCase(agentName) || "GoCoder".equalsIgnoreCase(agentName)) {
            if (agentDefinitions.containsKey("Coder")) return "Coder";
        }

        return agentName;
    }

    private BaseTool createDelegationToolFromDef(String agentName, String toolName, 
                                                 Map<String, AgentConfig> agentConfigs, 
                                                 List<BaseTool> subAgentTools,
                                                 String contextInfo) {
        AgentDefinition def = agentDefinitions.get(agentName);
        if (def == null) return null;
        return createDelegationTool(toolName, def.getDescription(), agentName, BASE_AGENT_POLICY + "\n" + def.getInstruction(), agentConfigs, subAgentTools, contextInfo);
    }

    private BaseTool createDelegationTool(String toolName, String description, String agentName, 
                                          String agentInstruction,
                                          Map<String, AgentConfig> agentConfigs, 
                                          List<BaseTool> subAgentTools,
                                          String contextInfo) {
        return new BaseTool(toolName, description) {
            @Override
            public Optional<FunctionDeclaration> declaration() {
                return Optional.of(FunctionDeclaration.builder()
                        .name(name())
                        .description(description())
                        .parameters(Schema.builder()
                                .type("OBJECT")
                                .properties(ImmutableMap.of(
                                        "instruction", Schema.builder().type("STRING").description("Instructions for " + agentName + ".").build()
                                ))
                                .required(ImmutableList.of("instruction"))
                                .build())
                        .build());
            }

            @Override
            public Single<Map<String, Object>> runAsync(Map<String, Object> args, ToolContext toolContext) {
                String instruction = (String) args.get("instruction");
                String effectiveAgent = resolveCodingSpecialist(agentName, instruction, contextInfo);
                String effectiveInstruction = agentInstruction;
                List<BaseTool> effectiveTools = subAgentTools;
                if (!effectiveAgent.equals(agentName) && agentDefinitions != null && agentDefinitions.containsKey(effectiveAgent)) {
                    AgentDefinition coderDef = agentDefinitions.get(effectiveAgent);
                    if (coderDef != null && coderDef.getInstruction() != null) {
                        effectiveInstruction = BASE_AGENT_POLICY + "\n" + coderDef.getInstruction();
                    }
                    effectiveTools = agentToolMap.getOrDefault(effectiveAgent, subAgentTools);
                }
                final String targetAgent = effectiveAgent;
                final String targetAgentInstruction = effectiveInstruction;
                final List<BaseTool> targetTools = effectiveTools;
                final com.mkpro.api.engine.TurnExecutionContext capturedTurnCtx =
                        com.mkpro.api.engine.TurnExecutionContext.current();
                System.out.println(ANSI_BLUE + ">> Delegating to " + targetAgent + "..." + ANSI_RESET);
                if (capturedTurnCtx != null) {
                    capturedTurnCtx.setLastDelegatedAgent(targetAgent);
                    capturedTurnCtx.emitLiveEvent(
                            com.mkpro.api.model.CanonicalDtos.TurnStreamEvent.reasoningDelta(
                                    "\n[Delegating to " + targetAgent + "...]\n"));
                } else {
                    AgentManager.lastDelegatedAgent = targetAgent;
                }
                AgentConfig config = agentConfigs != null ? agentConfigs.get(targetAgent) : null;
                if (config == null) {
                    config = new AgentConfig(Provider.OLLAMA, "llama3");
                }
                
                final AgentConfig finalConfig = config;
                final AgentDefinition targetDef = agentDefinitions != null ? agentDefinitions.get(targetAgent) : null;
                final String defSandbox = (targetDef != null && targetDef.getSandbox() != null && !targetDef.getSandbox().isBlank())
                        ? targetDef.getSandbox().trim()
                        : null;
                final String sandboxesCtx = buildAvailableSandboxesContext();
                return Single.fromCallable(() -> {
                    com.mkpro.api.engine.TurnExecutionContext effectiveCtx = capturedTurnCtx;
                    if (capturedTurnCtx != null && defSandbox != null) {
                        effectiveCtx = capturedTurnCtx.forkForSubAgent(defSandbox);
                    } else if (capturedTurnCtx == null && defSandbox != null) {
                        effectiveCtx = new com.mkpro.api.engine.TurnExecutionContext(
                                "delegate-" + java.util.UUID.randomUUID().toString().substring(0, 8),
                                "interactive",
                                com.mkpro.api.security.ApprovalPolicy.AUTO_APPROVE,
                                null
                        );
                        effectiveCtx.setSandboxId(defSandbox);
                    }
                    com.mkpro.api.engine.TurnExecutionContext prevCtx =
                            com.mkpro.api.engine.TurnExecutionContext.attach(effectiveCtx);
                    try {
                        String result = executeSubAgent(new AgentRequest(
                            targetAgent, 
                            targetAgentInstruction + contextInfo + sandboxesCtx,
                            finalConfig.getModelName(),
                            finalConfig.getProvider(),
                            instruction,
                            targetTools,
                            finalConfig.getServerUrl()
                        ));
                        String pruned = com.mkpro.plugins.ToolOutputPruner.pruneText(result, 10_000);
                        return Collections.singletonMap("result", pruned);
                    } finally {
                        com.mkpro.api.engine.TurnExecutionContext.detach(prevCtx);
                    }
                });
            }
        };
    }

    /**
     * Builds a concise {@code ── AVAILABLE SANDBOXES ──} instruction block when non-trivial sandboxes
     * (beyond the built-in {@code local} profile) are registered in {@link com.mkpro.infra.sandbox.SandboxManager}.
     */
    public static String buildAvailableSandboxesContext() {
        return buildAvailableSandboxesContext(com.mkpro.infra.sandbox.SandboxManager.getInstance());
    }

    public static String buildAvailableSandboxesContext(com.mkpro.infra.sandbox.SandboxManager sbManager) {
        try {
            if (sbManager == null) return "";
            List<com.mkpro.infra.sandbox.SandboxProfile> profiles = sbManager.getRegistry().listProfiles();
            if (profiles == null || profiles.isEmpty()) return "";
            boolean hasNonTrivial = false;
            for (var p : profiles) {
                if (p != null && !"local".equalsIgnoreCase(p.getId())) {
                    hasNonTrivial = true;
                    break;
                }
            }
            if (!hasNonTrivial) {
                return "";
            }
            String activeId = sbManager.getActiveSandboxId();
            StringBuilder sb = new StringBuilder("\n\n── AVAILABLE SANDBOXES ──\n");
            sb.append("Active default sandbox: ").append(activeId).append("\n");
            for (var p : profiles) {
                if (p == null) continue;
                boolean connected = sbManager.isConnected(p.getId());
                boolean isActive = p.getId().equals(activeId);
                sb.append("  • ").append(p.getId());
                if (isActive) sb.append(" [active]");
                sb.append(" (").append(p.getType().name())
                  .append(", ").append(connected ? "connected" : "disconnected");
                if (!p.getTags().isEmpty()) {
                    sb.append(", tags: ").append(String.join(",", p.getTags()));
                }
                sb.append(") — ").append(p.getEndpointSummary()).append("\n");
            }
            sb.append("Use `sandbox_list`/`sandbox_use`/`sandbox_exec`/`sandbox_health` or pass `sandbox=\"<id>\"` on SSH/Computer tools or `ask_parallel_agents` tasks.\n");
            return sb.toString();
        } catch (Exception ignored) {
            return "";
        }
    }

    /**
     * Executes a sub-agent directly, bypassing the Coordinator LLM orchestrator.
     * Used by Fast Routing when intent/keyword match has high confidence.
     *
     * @param agentName the target sub-agent name (e.g. "Coder", "Tester")
     * @param userPrompt the user query/prompt
     * @param chunkConsumer optional streaming chunk listener
     * @return the execution response text
     */
    private BaseTool createParallelDelegationTool() {
        String toolName = "ask_parallel_agents";
        String description = "Executes multiple specialist sub-agent tasks concurrently in parallel (fan-out / fan-in) and returns their combined results. Pass a JSON array in 'tasks_json' (e.g. [{\"agent\":\"UbuntuOps\",\"instruction\":\"...\",\"sandbox\":\"box-a\"},{\"agent\":\"Tester\",\"instruction\":\"...\",\"sandbox\":\"box-b\"}]) OR use agent_1/instruction_1/sandbox_1, agent_2/instruction_2/sandbox_2, agent_3/instruction_3/sandbox_3.";
        return new BaseTool(toolName, description) {
            @Override
            public Optional<FunctionDeclaration> declaration() {
                Map<String, Schema> props = new LinkedHashMap<>();
                props.put("tasks_json", Schema.builder().type("STRING").description("JSON array of tasks: [{\"agent\":\"...\",\"instruction\":\"...\",\"sandbox\":\"optional-sandbox-id\"}]").build());
                for (int i = 1; i <= 3; i++) {
                    props.put("agent_" + i, Schema.builder().type("STRING").description("Specialist agent " + i).build());
                    props.put("instruction_" + i, Schema.builder().type("STRING").description("Instruction for agent_" + i).build());
                    props.put("sandbox_" + i, Schema.builder().type("STRING").description("Optional target sandbox ID for agent_" + i).build());
                }
                return Optional.of(FunctionDeclaration.builder().name(name()).description(description()).parameters(Schema.builder().type("OBJECT").properties(ImmutableMap.copyOf(props)).build()).build());
            }
            @Override
            public Single<Map<String, Object>> runAsync(Map<String, Object> args, ToolContext toolContext) {
                final com.mkpro.api.engine.TurnExecutionContext capturedTurnCtx =
                        com.mkpro.api.engine.TurnExecutionContext.current();
                return Single.fromCallable(() -> {
                    com.mkpro.api.engine.TurnExecutionContext prevCtx =
                            com.mkpro.api.engine.TurnExecutionContext.attach(capturedTurnCtx);
                    try {
                        return executeParallelTasks(args);
                    } finally {
                        com.mkpro.api.engine.TurnExecutionContext.detach(prevCtx);
                    }
                });
            }
        };
    }

    private Map<String, Object> executeParallelTasks(Map<String, Object> args) {
        long startMs = System.currentTimeMillis();
        List<String[]> tasks = new ArrayList<>();
        Object tj = args != null ? args.get("tasks_json") : null;
        if (tj instanceof String && !((String) tj).isBlank()) {
            try {
                var root = new ObjectMapper().readTree(((String) tj).trim());
                if (root.isArray()) {
                    for (var n : root) {
                        String ag = n.has("agent") ? n.get("agent").asText("") : n.path("agentName").asText("");
                        String in = n.has("instruction") ? n.get("instruction").asText("") : n.path("prompt").asText("");
                        String sb = n.has("sandbox") ? n.get("sandbox").asText("") : "";
                        if (!ag.isBlank() && !in.isBlank()) tasks.add(new String[]{ag.trim(), in.trim(), sb.trim()});
                    }
                }
            } catch (Exception ignored) {}
        }
        for (int i = 1; i <= 3; i++) {
            Object ag = args != null ? args.get("agent_" + i) : null;
            Object in = args != null ? args.get("instruction_" + i) : null;
            Object sb = args != null ? args.get("sandbox_" + i) : null;
            if (ag instanceof String && in instanceof String && !((String) ag).isBlank() && !((String) in).isBlank()) {
                String sbStr = (sb instanceof String) ? ((String) sb).trim() : "";
                tasks.add(new String[]{((String) ag).trim(), ((String) in).trim(), sbStr});
            }
        }
        if (tasks.isEmpty()) return Map.of("result", "Error: No tasks provided", "agents_count", 0, "duration_ms", 0L);
        int count = tasks.size();
        final com.mkpro.api.engine.TurnExecutionContext capturedTurnCtx =
                com.mkpro.api.engine.TurnExecutionContext.current();
        List<java.util.concurrent.CompletableFuture<String>> futures = new ArrayList<>();
        for (String[] triple : tasks) {
            final String rawAgent = triple[0];
            final String taskInstruction = triple[1];
            final String explicitSandbox = triple[2];
            futures.add(java.util.concurrent.CompletableFuture.supplyAsync(() -> {
                String resolvedAgent = normalizeParallelAgentName(rawAgent, taskInstruction);
                AgentDefinition def = agentDefinitions != null ? agentDefinitions.get(resolvedAgent) : null;
                String taskSandbox = !explicitSandbox.isBlank()
                        ? explicitSandbox
                        : (def != null && def.getSandbox() != null && !def.getSandbox().isBlank() ? def.getSandbox().trim() : null);

                com.mkpro.api.engine.TurnExecutionContext childCtx;
                if (capturedTurnCtx != null) {
                    childCtx = capturedTurnCtx.forkForSubAgent(taskSandbox);
                } else {
                    childCtx = new com.mkpro.api.engine.TurnExecutionContext(
                            "parallel-" + java.util.UUID.randomUUID().toString().substring(0, 8),
                            "interactive",
                            com.mkpro.api.security.ApprovalPolicy.AUTO_APPROVE,
                            null
                    );
                    if (taskSandbox != null) {
                        childCtx.setSandboxId(taskSandbox);
                    }
                }
                com.mkpro.api.engine.TurnExecutionContext prevCtx =
                        com.mkpro.api.engine.TurnExecutionContext.attach(childCtx);
                try {
                    return runSingleParallelTask(resolvedAgent, taskInstruction, taskSandbox);
                } finally {
                    com.mkpro.api.engine.TurnExecutionContext.detach(prevCtx);
                }
            }));
        }
        java.util.concurrent.CompletableFuture.allOf(futures.toArray(new java.util.concurrent.CompletableFuture[0])).join();
        String combined = futures.stream().map(java.util.concurrent.CompletableFuture::join).collect(java.util.stream.Collectors.joining("\n\n"));
        long elapsed = System.currentTimeMillis() - startMs;
        return Map.of("result", combined, "agents_count", count, "duration_ms", elapsed);
    }

    private String normalizeParallelAgentName(String rawAgent, String instruction) {
        String ag = rawAgent.startsWith("ask_") ? rawAgent.substring(4) : rawAgent;
        if (agentDefinitions != null && !agentDefinitions.containsKey(ag)) {
            for (String k : agentDefinitions.keySet()) {
                if (k.replace("_", "").equalsIgnoreCase(ag.replace("_", ""))) {
                    ag = k;
                    break;
                }
            }
        }
        return resolveCodingSpecialist(ag, instruction, projectContext);
    }

    private String runSingleParallelTask(String ag, String instruction, String taskSandbox) {
        com.mkpro.api.engine.TurnExecutionContext turnCtx =
                com.mkpro.api.engine.TurnExecutionContext.current();
        String sandboxSuffix = (taskSandbox != null && !taskSandbox.isBlank()) ? " @ " + taskSandbox : "";
        if (turnCtx != null) {
            turnCtx.setLastDelegatedAgent(ag);
            turnCtx.emitLiveEvent(
                    com.mkpro.api.model.CanonicalDtos.TurnStreamEvent.reasoningDelta(
                            "\n[Parallel delegating to " + ag + sandboxSuffix + "...]\n"));
        } else {
            AgentManager.lastDelegatedAgent = ag;
        }
        AgentConfig cfg = activeAgentConfigs != null ? activeAgentConfigs.get(ag) : (agentConfigs != null ? agentConfigs.get(ag) : null);
        if (cfg == null) cfg = new AgentConfig(Provider.OLLAMA, "llama3");
        AgentDefinition def = agentDefinitions != null ? agentDefinitions.get(ag) : null;
        String defInst = (def != null && def.getInstruction() != null) ? def.getInstruction() : "";
        String ctxInfo = (def == null || def.isNeedsContext()) && projectContext != null && !projectContext.isEmpty() ? "\n\n" + projectContext : "";
        String sandboxesCtx = buildAvailableSandboxesContext();
        String affinityNote = (taskSandbox != null && !taskSandbox.isBlank())
                ? "\n\n[Assigned Target Sandbox: " + taskSandbox + "]"
                : "";
        List<BaseTool> tools = agentToolMap.getOrDefault(ag, Collections.emptyList());
        String out = executeSubAgent(new AgentRequest(ag, BASE_AGENT_POLICY + "\n" + defInst + ctxInfo + sandboxesCtx + affinityNote, cfg.getModelName(), cfg.getProvider(), instruction, tools, cfg.getServerUrl()));
        return "=== [" + ag + sandboxSuffix + "] ===\n" + com.mkpro.plugins.ToolOutputPruner.pruneText(out, 10_000);
    }

    public String executeDirectDispatch(String agentName, String userPrompt, Consumer<String> chunkConsumer) {
        if (agentName == null || userPrompt == null) {
            return "Error: Agent name and prompt must not be null.";
        }
        agentName = resolveCodingSpecialist(agentName, userPrompt, projectContext);
        AgentManager.lastDelegatedAgent = agentName;
        AgentConfig config = agentConfigs != null ? agentConfigs.get(agentName) : null;
        if (config == null && agentConfigs != null) {
            config = agentConfigs.get("Coordinator");
        }
        if (config == null && agentConfigs != null) {
            config = agentConfigs.get("default");
        }
        if (config == null || isGeminiDecisionModelName(config.getModelName())) {
            config = new AgentConfig(Provider.OLLAMA, "llama3");
        }

        AgentDefinition def = agentDefinitions != null ? agentDefinitions.get(agentName) : null;
        String agentInstruction = (def != null && def.getInstruction() != null) ? def.getInstruction() : "";
        boolean needsCtx = def == null || def.isNeedsContext();
        String agentContext = needsCtx ? ((projectContext != null && !projectContext.isEmpty()) ? "\n\n" + projectContext : "") : "";
        String sandboxesCtx = buildAvailableSandboxesContext();
        String fullInstruction = BASE_AGENT_POLICY + "\n" + agentInstruction + agentContext + sandboxesCtx;

        List<BaseTool> tools = agentToolMap.getOrDefault(agentName, Collections.emptyList());
        if (tools.isEmpty() && def != null && def.getTools() != null && toolRegistry != null) {
            tools = toolRegistry.resolve(def.getTools());
            if (tools != null) {
                agentToolMap.put(agentName, tools);
            }
        }
        if (tools == null) {
            tools = Collections.emptyList();
        }

        AgentRequest request = new AgentRequest(
            agentName,
            fullInstruction,
            config.getModelName(),
            config.getProvider(),
            userPrompt,
            tools,
            config.getServerUrl(),
            chunkConsumer
        );

        String defSandbox = (def != null && def.getSandbox() != null && !def.getSandbox().isBlank())
                ? def.getSandbox().trim() : null;
        String result;
        if (defSandbox != null) {
            com.mkpro.api.engine.TurnExecutionContext cur = com.mkpro.api.engine.TurnExecutionContext.current();
            com.mkpro.api.engine.TurnExecutionContext subCtx = (cur != null)
                    ? cur.forkForSubAgent(defSandbox)
                    : new com.mkpro.api.engine.TurnExecutionContext(
                            "direct-" + java.util.UUID.randomUUID().toString().substring(0, 8),
                            "interactive",
                            com.mkpro.api.security.ApprovalPolicy.AUTO_APPROVE,
                            null);
            if (cur == null) subCtx.setSandboxId(defSandbox);
            com.mkpro.api.engine.TurnExecutionContext prev = com.mkpro.api.engine.TurnExecutionContext.attach(subCtx);
            try {
                result = executeSubAgent(request);
            } finally {
                com.mkpro.api.engine.TurnExecutionContext.detach(prev);
            }
        } else {
            result = executeSubAgent(request);
        }

        if (context != null && context.getActionLogger() != null) {
            context.getActionLogger().log(agentName, result);
        }

        return result;
    }

    /**
     * Appends a directly-dispatched user/specialist turn pair into the active Coordinator
     * session so subsequent multi-turn prompts (whether directly dispatched or orchestrated
     * by Coordinator) retain complete conversational continuity.
     */
    public void recordDirectTurnInSession(Session session, String userPrompt, String agentName, String agentResponse) {
        if (session == null || sessionService == null) {
            return;
        }
        try {
            Session activeSession = session;
            if (session.sessionKey() != null) {
                try {
                    Session latest = sessionService.getSession(
                            session.sessionKey(),
                            com.google.adk.sessions.GetSessionConfig.builder().build()
                    ).blockingGet();
                    if (latest != null) {
                        activeSession = latest;
                    }
                } catch (Exception ignored) {}
            }
            String invocationId = "direct-" + java.util.UUID.randomUUID().toString();
            if (userPrompt != null && !userPrompt.isBlank()) {
                List<Part> userParts = new ArrayList<>();
                userParts.add(Part.fromText(userPrompt));
                if (currentTurnMediaParts != null && !currentTurnMediaParts.isEmpty()) {
                    userParts.addAll(currentTurnMediaParts);
                }
                Content userContent = Content.builder()
                        .role("user")
                        .parts(userParts)
                        .build();
                com.google.adk.events.Event userEvent = com.google.adk.events.Event.builder()
                        .id(com.google.adk.events.Event.generateEventId())
                        .invocationId(invocationId)
                        .author("user")
                        .content(userContent)
                        .timestamp(System.currentTimeMillis())
                        .build();
                sessionService.appendEvent(activeSession, userEvent).blockingGet();
            }
            if (agentResponse != null && !agentResponse.isBlank()) {
                String effectiveAuthor = (agentName != null && !agentName.isBlank()) ? agentName : "Coordinator";
                Content modelContent = Content.builder()
                        .role("model")
                        .parts(List.of(Part.fromText(agentResponse)))
                        .build();
                com.google.adk.events.Event modelEvent = com.google.adk.events.Event.builder()
                        .id(com.google.adk.events.Event.generateEventId())
                        .invocationId(invocationId)
                        .author(effectiveAuthor)
                        .content(modelContent)
                        .turnComplete(true)
                        .timestamp(System.currentTimeMillis())
                        .build();
                sessionService.appendEvent(activeSession, modelEvent).blockingGet();
            }
        } catch (Exception ignored) {
            // Best-effort session history sync; never fail a completed turn
        }
    }

    /**
     * Builds a recent multi-turn context window from the active session (excluding bulky tool payloads)
     * for structured context isolation when querying GeminiDecision.
     */
    public List<String> extractRecentSessionSummary(Session session, int maxTurns) {
        if (session == null || maxTurns <= 0) {
            return Collections.emptyList();
        }
        try {
            Session resolved = session;
            if (sessionService != null && session.sessionKey() != null) {
                Session fetched = sessionService.getSession(
                        session.sessionKey(),
                        com.google.adk.sessions.GetSessionConfig.builder().build()
                ).blockingGet();
                if (fetched != null) {
                    resolved = fetched;
                }
            }
            List<com.google.adk.events.Event> events = resolved.events();
            if (events == null || events.isEmpty()) {
                return Collections.emptyList();
            }
            List<String> turns = new ArrayList<>();
            for (int i = events.size() - 1; i >= 0 && turns.size() < maxTurns; i--) {
                com.google.adk.events.Event ev = events.get(i);
                if (ev == null || ev.content().isEmpty()) continue;
                Content c = ev.content().get();
                if (c.parts().isEmpty()) continue;
                StringBuilder sb = new StringBuilder();
                for (Part p : c.parts().get()) {
                    if (p.thought().orElse(false)) continue;
                    p.text().ifPresent(t -> {
                        if (!t.isBlank()) {
                            if (sb.length() > 0) sb.append(' ');
                            sb.append(t.trim());
                        }
                    });
                }
                if (sb.length() == 0) continue;
                String snippet = sb.length() > 280 ? sb.substring(0, 280) + "..." : sb.toString();
                String roleLabel = "user".equalsIgnoreCase(c.role().orElse(ev.author()))
                        ? "User"
                        : (ev.author() != null && !ev.author().isBlank() ? ev.author() : "Assistant");
                turns.add(0, "- " + roleLabel + ": " + snippet.replace('\n', ' '));
            }
            return turns;
        } catch (Exception ignored) {
            return Collections.emptyList();
        }
    }

    private String executeSubAgent(AgentRequest request) {
        long startTime = System.currentTimeMillis();
        boolean success = true;
        StringBuilder output = new StringBuilder();
        String username = System.getProperty("user.name");
        String APP_NAME = "mkpro-" + username;
        
        long[] tokens = {0, 0, 0}; // [prompt, candidates, total]
        String sessId = "default-session";
        String usedModel = request.getModelName();
        String usedProvider = request.getProvider().name();
        
        if (logger != null) {
            logger.log("SYSTEM", String.format("Delegating task to %s (%s/%s)...", 
                request.getAgentName(), request.getProvider(), request.getModelName()));
        }

        try {
            String result = attemptExecution(request, APP_NAME, output, tokens);
            if (result != null) {
                sessId = result;
            }
            
            String resultStr = output.toString();
            if (logger != null) {
                logger.log(request.getAgentName(), resultStr);
            }
            return resultStr;
        } catch (Exception e) {
            // Determine if this is a connection/health issue or a model failure
            boolean isConnectionError = isConnectionFailure(e);
            
            AgentDefinition def = agentDefinitions.get(request.getAgentName());
            int maxRetries = (def != null) ? def.getMaxRetries() : 1;
            
            // Option C: Health-based routing — try next available Ollama endpoint
            if (isConnectionError && request.getProvider() == Provider.OLLAMA) {
                String alternateUrl = findAlternateOllamaEndpoint(request.getServerUrl());
                if (alternateUrl != null && maxRetries > 0) {
                    if (logger != null) {
                        logger.log("SYSTEM", String.format("[RETRY] %s: Connection failed to %s, trying alternate endpoint %s...",
                            request.getAgentName(), request.getServerUrl(), alternateUrl));
                    }
                    System.out.println("\u001b[33m[Retry] " + request.getAgentName() + ": routing to alternate endpoint...\u001b[0m");
                    
                    try {
                        AgentRequest retryRequest = new AgentRequest(
                            request.getAgentName(), request.getInstruction(),
                            request.getModelName(), request.getProvider(),
                            request.getUserPrompt(), request.getTools(), alternateUrl);
                        
                        output.setLength(0);
                        String retrySess = attemptExecution(retryRequest, APP_NAME, output, tokens);
                        if (retrySess != null) sessId = retrySess;
                        usedModel = request.getModelName() + " (rerouted)";
                        
                        String resultStr = output.toString();
                        if (logger != null) {
                            logger.log(request.getAgentName(), resultStr);
                        }
                        return resultStr;
                    } catch (Exception retryEx) {
                        // Retry also failed — fall through to fallback model
                    }
                }
            }
            
            // Option B: YAML-defined fallback model (or global fallback)
            String fallbackModelStr = null;
            if (def != null && def.getFallbackModel() != null && !def.getFallbackModel().isEmpty()) {
                fallbackModelStr = def.getFallbackModel();
            } else if (centralMemory != null) {
                // Check global fallback
                String globalFallback = centralMemory.getMemory("__global_fallback_model");
                if (globalFallback != null && !globalFallback.isEmpty()) {
                    fallbackModelStr = globalFallback;
                }
            }
            
            if (fallbackModelStr != null && maxRetries > 0) {
                String fallback = fallbackModelStr;
                if (logger != null) {
                    logger.log("SYSTEM", String.format("[FALLBACK] %s: Primary model failed, trying fallback: %s",
                        request.getAgentName(), fallback));
                }
                System.out.println("\u001b[33m[Fallback] " + request.getAgentName() + ": switching to " + fallback + "\u001b[0m");
                
                try {
                    // Parse fallback — supports:
                    //   "model@PROVIDER"  e.g., gemini-2.0-flash@GEMINI, gpt-4o@AZURE
                    //   "model@server"    e.g., codestral@gpu4090 (Ollama or OpenAI/vLLM endpoint)
                    //   "model"           plain model name (inherits primary provider)
                    String fallbackModel = fallback;
                    String fallbackServerUrl = null;
                    Provider fallbackProvider = request.getProvider();
                    
                    if (fallback.contains("@")) {
                        int atIdx = fallback.indexOf('@');
                        fallbackModel = fallback.substring(0, atIdx);
                        String target = fallback.substring(atIdx + 1);
                        
                        // Check if target is a provider name
                        try {
                            fallbackProvider = Provider.valueOf(target.toUpperCase());
                            fallbackServerUrl = null; // Provider-based, no server URL
                        } catch (IllegalArgumentException e2) {
                            // Not a provider — check Ollama server first, then OpenAI/vLLM server
                            String ollamaUrl = com.mkpro.commands.impl.OllamaCommand.resolveServerUrl(target, centralMemory);
                            if (ollamaUrl != null) {
                                fallbackProvider = Provider.OLLAMA;
                                fallbackServerUrl = ollamaUrl;
                            } else {
                                String vllmUrl = com.mkpro.commands.impl.VllmCommand.resolveServerUrl(target, centralMemory);
                                if (vllmUrl != null) {
                                    fallbackProvider = Provider.OPENAI;
                                    fallbackServerUrl = vllmUrl;
                                } else {
                                    fallbackProvider = Provider.OLLAMA;
                                    fallbackServerUrl = null;
                                }
                            }
                        }
                    }
                    
                    AgentRequest fallbackRequest = new AgentRequest(
                        request.getAgentName(), request.getInstruction(),
                        fallbackModel, fallbackProvider,
                        request.getUserPrompt(), request.getTools(), fallbackServerUrl);
                    
                    output.setLength(0);
                    String fallbackSess = attemptExecution(fallbackRequest, APP_NAME, output, tokens);
                    if (fallbackSess != null) sessId = fallbackSess;
                    usedModel = fallbackModel + " (fallback)";
                    usedProvider = fallbackProvider.name();
                    
                    String resultStr = output.toString();
                    if (logger != null) {
                        logger.log(request.getAgentName(), resultStr);
                    }
                    
                    // Recommend upgrading the primary model since fallback succeeded
                    if (centralMemory != null) {
                        ConfigRecommender.recommendAfterFallback(
                            request.getAgentName(),
                            request.getModelName(),
                            fallback,
                            activeAgentConfigs,
                            centralMemory
                        );
                    }
                    
                    return resultStr;
                } catch (Exception fallbackEx) {
                    success = false;
                    return "Error executing sub-agent " + request.getAgentName() + 
                        ": Primary failed (" + e.getMessage() + "), Fallback also failed (" + fallbackEx.getMessage() + ")";
                }
            }
            
            success = false;
            return "Error executing sub-agent " + request.getAgentName() + ": " + e.getMessage();
        } finally {
            long duration = System.currentTimeMillis() - startTime;
            if (centralMemory != null) {
                try {
                    AgentStat stat = new AgentStat(
                        request.getAgentName(), 
                        usedProvider, 
                        usedModel, 
                        duration, 
                        success, 
                        request.getUserPrompt().length(), 
                        output.length(),
                        tokens[0],
                        tokens[1],
                        tokens[2],
                        sessId
                    );
                    centralMemory.saveAgentStat(stat);
                } catch (Exception e) {
                    System.err.println("Failed to save agent stats: " + e.getMessage());
                }
            }
        }
    }

    /**
     * Executes a single agent attempt. Returns session ID on success, throws on failure.
     */
    private String attemptExecution(AgentRequest request, String appName, StringBuilder output, long[] tokens) throws Exception {
        AgentConfig config = new AgentConfig(request.getProvider(), request.getModelName(), request.getServerUrl());
        BaseLlm model = createLlm(config);
        if (model == null) {
            throw new IllegalStateException("Could not create LLM for " + request.getAgentName());
        }

        String augmentedInstruction = com.mkpro.utils.InstructionSanitizer.sanitize(
            request.getInstruction() +
            "\n\n[System State: Running on Provider: " + request.getProvider() +
            ", Model: " + request.getModelName() + "]");

        LlmAgent subAgent = LlmAgent.builder()
            .name(request.getAgentName())
            .instruction(augmentedInstruction)
            .model(model)
            .tools(request.getTools())
            .planning(true)
            .beforeModelCallbackSync(createInLoopVisionCallback())
            .build();

        final com.mkpro.api.engine.TurnExecutionContext turnCtx =
                com.mkpro.api.engine.TurnExecutionContext.current();
        if (turnCtx == null) {
            clearInLoopMediaParts();
        }

        BaseSessionService effectiveSessionService = (turnCtx != null)
                ? new com.google.adk.sessions.InMemorySessionService()
                : sessionService;
        BaseArtifactService effectiveArtifactService = (turnCtx != null)
                ? new com.google.adk.artifacts.InMemoryArtifactService()
                : artifactService;

        Runner subRunner = Runner.builder()
            .agent(subAgent)
            .appName(appName)
            .sessionService(effectiveSessionService)
            .artifactService(effectiveArtifactService)
            .memoryService(memoryService)
            .build();

        String sessId;
        if (turnCtx != null) {
            sessId = turnCtx.getRequestId() + "-" + request.getAgentName() + "-"
                    + java.util.UUID.randomUUID().toString().substring(0, 6);
            subRunner.sessionService()
                    .createSession(appName, request.getAgentName(), SessionHelper.createDefaultState(), sessId)
                    .blockingGet();
        } else {
            Session subSession = SessionHelper.createSession(subRunner.sessionService(), request.getAgentName()).blockingGet();
            sessId = (subSession != null && subSession.id() != null) ? subSession.id() : "default-session";
        }

        List<Part> subParts = new ArrayList<>();
        subParts.add(Part.fromText(request.getUserPrompt()));
        List<Part> activeMediaParts = (turnCtx != null) ? turnCtx.getMediaParts() : currentTurnMediaParts;
        if (activeMediaParts != null && !activeMediaParts.isEmpty()) {
            subParts.addAll(activeMediaParts);
        }
        Content content = Content.builder().role("user").parts(subParts).build();

        boolean useSse = (turnCtx != null || request.getChunkConsumer() != null);
        com.google.adk.agents.RunConfig runConfig = useSse
                ? com.google.adk.agents.RunConfig.builder()
                        .streamingMode(com.google.adk.agents.RunConfig.StreamingMode.SSE)
                        .autoCreateSession(true)
                        .build()
                : com.google.adk.agents.RunConfig.builder().build();

        final boolean[] stepFlags = {false, false, false}; // [sawPartialText, sawPartialThought, hasStepUsage]
        final long[] stepUsage = {0L, 0L, 0L}; // [maxPrompt, maxCandidates, maxTotal] in current LLM step

        Runnable commitStepUsage = () -> {
            if (stepFlags[2]) {
                long finalTotal = Math.max(stepUsage[2], stepUsage[0] + stepUsage[1]);
                tokens[0] += stepUsage[0];
                tokens[1] += stepUsage[1];
                tokens[2] += finalTotal;
                if (turnCtx != null) {
                    turnCtx.addUsage(stepUsage[0], stepUsage[1], finalTotal);
                }
                stepUsage[0] = 0L;
                stepUsage[1] = 0L;
                stepUsage[2] = 0L;
                stepFlags[2] = false;
            }
        };

        try {
            subRunner.runAsync(request.getAgentName(), sessId, content, runConfig)
                .blockingForEach(event -> {
                if (turnCtx != null && turnCtx.isCancelled()) {
                    return;
                }
                boolean isPartial = event.partial().orElse(false);

                event.content().ifPresent(c -> {
                    c.parts().orElse(java.util.Collections.emptyList())
                     .forEach(part -> {
                         boolean isThought = part.thought().orElse(false);
                         part.text().ifPresent(text -> {
                             if (text != null && !text.isEmpty()) {
                                 if (isThought) {
                                     if (turnCtx != null && (isPartial || !stepFlags[1])) {
                                         if (isPartial) {
                                             stepFlags[1] = true;
                                         }
                                         turnCtx.emitLiveEvent(
                                                 com.mkpro.api.model.CanonicalDtos.TurnStreamEvent.reasoningDelta(text));
                                     }
                                 } else if (!useSse || isPartial || !stepFlags[0]) {
                                     if (isPartial) {
                                         stepFlags[0] = true;
                                     }
                                     output.append(text);
                                     if (request.getChunkConsumer() != null) {
                                         request.getChunkConsumer().accept(text);
                                     }
                                 }
                             }
                         });
                     });
                });

                if (!isPartial) {
                    var fcs = event.functionCalls();
                    if (!fcs.isEmpty()) {
                        for (var fc : fcs) {
                            String toolName = fc.name().orElse("tool");
                            if (turnCtx != null) {
                                turnCtx.recordToolUsed(toolName);
                                turnCtx.emitLiveEvent(
                                        com.mkpro.api.model.CanonicalDtos.TurnStreamEvent.reasoningDelta(
                                                "[" + request.getAgentName() + " tool: " + toolName + "]\n"));
                            } else {
                                lastToolsUsed.add(toolName);
                            }
                        }
                    }
                }

                // Track maximum/latest token counts across partial SSE chunks for this step
                event.usageMetadata().ifPresent(u -> {
                    long p = u.promptTokenCount().orElse(0);
                    long cTok = u.candidatesTokenCount().orElse(0);
                    long t = u.totalTokenCount().orElse(0);
                    if (p > 0 || cTok > 0 || t > 0) {
                        if (p > stepUsage[0]) stepUsage[0] = p;
                        if (cTok > stepUsage[1]) stepUsage[1] = cTok;
                        long candidateTotal = t > 0 ? t : (stepUsage[0] + stepUsage[1]);
                        if (candidateTotal > stepUsage[2]) stepUsage[2] = candidateTotal;
                        stepFlags[2] = true;
                    }
                });

                if (!isPartial) {
                    commitStepUsage.run();
                    stepFlags[0] = false;
                    stepFlags[1] = false;
                }
            });

            // Flush any remaining uncommitted step usage (e.g. partial-only streams)
            commitStepUsage.run();
        } finally {
            if (turnCtx == null) {
                clearInLoopMediaParts();
            }
        }

        return sessId;
    }

    /**
     * Determines if an exception is a connection/infrastructure failure (vs a model/logic error).
     */
    private boolean isConnectionFailure(Exception e) {
        String msg = e.getMessage() != null ? e.getMessage().toLowerCase() : "";
        if (e.getCause() != null) {
            msg += " " + (e.getCause().getMessage() != null ? e.getCause().getMessage().toLowerCase() : "");
        }
        return msg.contains("connection refused") || msg.contains("connect timed out") ||
               msg.contains("unreachable") || msg.contains("no route to host") ||
               msg.contains("connection reset") || msg.contains("econnrefused") ||
               msg.contains("socket") || msg.contains("timeout");
    }

    /**
     * Finds an alternate Ollama endpoint that is different from the failed one.
     */
    private String findAlternateOllamaEndpoint(String failedUrl) {
        if (centralMemory != null) {
            List<String> servers = centralMemory.getOllamaServers();
            if (servers != null) {
                for (String entry : servers) {
                    int sep = entry.indexOf('|');
                    if (sep >= 0) {
                        String url = entry.substring(sep + 1);
                        if (!url.equals(failedUrl)) {
                            return url; // Return first endpoint that isn't the one that failed
                        }
                    }
                }
            }
        }
        // Also try the default as last resort
        if (!ollamaServerUrl.equals(failedUrl)) {
            return ollamaServerUrl;
        }
        return null;
    }
}