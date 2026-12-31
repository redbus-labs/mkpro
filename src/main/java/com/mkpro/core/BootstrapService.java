package com.mkpro.core;

import com.google.adk.artifacts.MapDbArtifactService;
import com.google.adk.memory.MapDBMemoryService;
import com.google.adk.memory.ZeroEmbeddingService;
import com.google.adk.runner.Runner;
import com.google.adk.sessions.MapDbSessionService;
import com.google.adk.sessions.InMemorySessionService;
import com.google.adk.sessions.Session;
import com.google.adk.sessions.SessionKey;
import com.google.adk.artifacts.InMemoryArtifactService;
import com.google.adk.memory.EmbeddingService;
import com.google.adk.memory.MapDBVectorStore;
import com.mkpro.CentralMemory;
import com.mkpro.infra.network.discovery.DiscoveryService;
import com.mkpro.infra.network.messaging.P2PMessageBus;
import com.mkpro.infra.network.sync.SyncEngine;
import com.mkpro.LogHttpServer;
import com.mkpro.SimpleWebSocketServer;
import com.mkpro.ActionLogger;
import com.mkpro.config.ConfigService;
import com.mkpro.models.RunnerType;
import com.mkpro.utils.PathUtils;
import com.mkpro.agents.AgentManager;
import com.mkpro.InstanceRegistry;
import com.mkpro.graph.MapDbGraphRepository;
import org.jline.terminal.Terminal;
import org.jline.terminal.TerminalBuilder;
import org.jline.reader.LineReader;
import org.jline.reader.LineReaderBuilder;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Scanner;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static com.mkpro.MkPro.*;

public class BootstrapService {

    public MkProContext bootstrap(String[] args) {
        // Suppress noisy JUL loggers
        java.util.logging.Logger.getLogger("io.opentelemetry").setLevel(java.util.logging.Level.OFF);
        java.util.logging.Logger.getLogger("org.mapdb").setLevel(java.util.logging.Level.OFF);
        java.util.logging.Logger.getLogger("org.mapdb.volume").setLevel(java.util.logging.Level.OFF);
        java.util.logging.Logger.getLogger("io.grpc").setLevel(java.util.logging.Level.OFF);
        java.util.logging.Logger.getLogger("com.google.genai").setLevel(java.util.logging.Level.OFF);
        java.util.logging.Logger.getLogger("com.google.adk").setLevel(java.util.logging.Level.WARNING);

        printBanner();

        MkProContext context = new MkProContext();
        parseArgs(args, context);

        if (context.getCurrentRunnerType().get() == null) {
            context.getCurrentRunnerType().set(promptForRunnerType());
        }

        initializeServices(context);
        if (!isHeadlessServiceMode(args, context)) {
            setupTerminal(context);
        }
        
        registerShutdownHook(context);

        return context;
    }

    private static boolean isHeadlessServiceMode(String[] args, MkProContext context) {
        if (!context.isHeadless() || args == null) {
            return false;
        }
        for (String arg : args) {
            if (arg == null) continue;
            int eqIdx = arg.indexOf('=');
            String flag = (eqIdx >= 0) ? arg.substring(0, eqIdx) : arg;
            if ("--web".equalsIgnoreCase(flag)
                    || "--api".equalsIgnoreCase(flag)
                    || "--api-port".equalsIgnoreCase(flag)
                    || "--worker".equalsIgnoreCase(flag)
                    || "--mq".equalsIgnoreCase(flag)
                    || "--internal".equalsIgnoreCase(flag)) {
                return true;
            }
        }
        return false;
    }

    private void registerShutdownHook(MkProContext context) {
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            new ShutdownHandler(context).execute();
        }));
    }

    private void initKnowledgeScheduler(MkProContext context) {
        System.out.println(ANSI_BLUE + "[Knowledge] Initializing scheduler..." + ANSI_RESET);

        var knowledgeStore = new com.mkpro.knowledge.KnowledgeStore(context.getCentralMemory());
        var topicIndex = new com.mkpro.knowledge.TopicIndex();
        var fetcher = new com.mkpro.knowledge.SourceFetcher();

        // Load topic configs from schedules.yaml
        java.util.List<com.mkpro.knowledge.TopicConfig> topics = loadSchedulesConfig();

        if (topics.isEmpty()) {
            System.out.println(ANSI_YELLOW + "[Knowledge] No topics configured in schedules.yaml. Scheduler idle." + ANSI_RESET);
        } else {
            System.out.println(ANSI_GREEN + "[Knowledge] Loaded " + topics.size() + " topic(s) from schedules.yaml" + ANSI_RESET);
        }

        var scheduler = new com.mkpro.knowledge.KnowledgeScheduler(knowledgeStore, topicIndex, fetcher, topics);

        // The analyze callback uses the ADK runner for real LLM analysis
        // Wrapped with scheduler context flag to prevent circular knowledge requests
        scheduler.setAnalyzeCallback((topicName, prompt) -> {
            com.mkpro.knowledge.RequestKnowledgeTool.enterSchedulerContext();
            try {
                return analyzeWithRunner(context, topicName, prompt);
            } finally {
                com.mkpro.knowledge.RequestKnowledgeTool.exitSchedulerContext();
            }
        });

        // Initialize RequestKnowledgeTool
        com.mkpro.knowledge.RequestKnowledgeTool.init(scheduler, knowledgeStore);

        // Rebuild index from existing reports
        for (var report : knowledgeStore.getAllReports()) {
            if (report.getSummary() != null && !report.getSummary().isBlank()) {
                topicIndex.indexTopic(report.getName(), report.getSummary());
            }
        }
        topicIndex.rebuildIdf();

        context.setKnowledgeStore(knowledgeStore);
        context.setTopicIndex(topicIndex);
        context.setKnowledgeScheduler(scheduler);

        if (!topics.isEmpty()) {
            scheduler.start();
            System.out.println(ANSI_GREEN + "[Knowledge] Scheduler started." + ANSI_RESET);
        }
    }

    /**
     * Run LLM analysis for a knowledge topic via the ADK runner.
     * Extracted to keep the callback clean and enable scheduler context wrapping.
     */
    private String analyzeWithRunner(MkProContext context, String topicName, String prompt) {
        if (context.getRunner() == null || context.getCurrentSession() == null) {
            System.out.println(ANSI_YELLOW + "[Knowledge] Runner not available for " + topicName + ", storing raw data" + ANSI_RESET);
            return prompt.length() > 2000 ? prompt.substring(0, 2000) : prompt;
        }

        try {
            com.google.genai.types.Content message = com.google.genai.types.Content.fromParts(
                new com.google.genai.types.Part[]{com.google.genai.types.Part.fromText(prompt)});

            StringBuilder responseText = new StringBuilder();
            java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
            java.util.concurrent.atomic.AtomicReference<String> errorRef = new java.util.concurrent.atomic.AtomicReference<>();

            context.getRunner().runAsync(context.getCurrentSession().sessionKey(), message)
                .blockingSubscribe(
                    event -> {
                        event.content().ifPresent(content -> {
                            content.parts().ifPresent(parts -> {
                                for (com.google.genai.types.Part part : parts) {
                                    part.text().ifPresent(responseText::append);
                                }
                            });
                        });
                    },
                    error -> { errorRef.set(error.getMessage()); latch.countDown(); },
                    latch::countDown
                );

            latch.await(120, java.util.concurrent.TimeUnit.SECONDS);

            if (errorRef.get() != null) {
                System.out.println(ANSI_YELLOW + "[Knowledge] Runner analysis error for " + topicName + ": " + errorRef.get() + ANSI_RESET);
                return prompt.length() > 2000 ? prompt.substring(0, 2000) : prompt;
            }

            String result = responseText.toString().trim();
            return result.isEmpty() ? (prompt.length() > 2000 ? prompt.substring(0, 2000) : prompt) : result;
        } catch (Exception e) {
            System.out.println(ANSI_YELLOW + "[Knowledge] Analysis interrupted for " + topicName + ": " + e.getMessage() + ANSI_RESET);
            return prompt.length() > 2000 ? prompt.substring(0, 2000) : prompt;
        }
    }

    private java.util.List<com.mkpro.knowledge.TopicConfig> loadSchedulesConfig() {
        java.util.List<com.mkpro.knowledge.TopicConfig> topics = new java.util.ArrayList<>();

        // Look for schedules.yaml in .mkpro/ or project root
        Path configPath = null;
        Path localPath = Paths.get(".mkpro", "schedules.yaml");
        Path rootPath = Paths.get("schedules.yaml");

        if (Files.exists(localPath)) {
            configPath = localPath;
        } else if (Files.exists(rootPath)) {
            configPath = rootPath;
        }

        if (configPath == null) {
            // No schedules.yaml found — copy template from bundled resources
            try {
                java.io.InputStream templateStream = getClass().getClassLoader()
                    .getResourceAsStream("schedules_template.yaml");
                if (templateStream != null) {
                    Path targetDir = Paths.get(".mkpro");
                    Files.createDirectories(targetDir);
                    Path targetPath = targetDir.resolve("schedules.yaml");
                    Files.copy(templateStream, targetPath);
                    templateStream.close();
                    System.out.println(ANSI_GREEN + "[Knowledge] Created .mkpro/schedules.yaml from template. Edit it to configure your topics." + ANSI_RESET);
                    configPath = targetPath;
                }
            } catch (Exception e) {
                // Silent — template copy is best-effort
            }
        }

        if (configPath == null) {
            return topics;
        }

        try {
            com.fasterxml.jackson.databind.ObjectMapper yamlMapper = new com.fasterxml.jackson.databind.ObjectMapper(
                new com.fasterxml.jackson.dataformat.yaml.YAMLFactory());

            com.fasterxml.jackson.databind.JsonNode root = yamlMapper.readTree(configPath.toFile());
            com.fasterxml.jackson.databind.JsonNode topicsNode = root.get("topics");

            if (topicsNode != null && topicsNode.isArray()) {
                for (com.fasterxml.jackson.databind.JsonNode node : topicsNode) {
                    com.mkpro.knowledge.TopicConfig tc = new com.mkpro.knowledge.TopicConfig();
                    tc.setName(node.has("name") ? node.get("name").asText() : null);
                    tc.setTitle(node.has("title") ? node.get("title").asText() : tc.getName());

                    if (node.has("sources") && node.get("sources").isArray()) {
                        java.util.List<String> sources = new java.util.ArrayList<>();
                        for (com.fasterxml.jackson.databind.JsonNode s : node.get("sources")) {
                            sources.add(s.asText());
                        }
                        tc.setSources(sources);
                    }

                    if (node.has("instruction")) tc.setInstruction(node.get("instruction").asText());
                    if (node.has("agent")) tc.setAgent(node.get("agent").asText());
                    if (node.has("refreshIntervalMinutes")) tc.setRefreshIntervalMinutes(node.get("refreshIntervalMinutes").asInt());

                    if (tc.getName() != null && tc.getSources() != null && !tc.getSources().isEmpty()) {
                        topics.add(tc);
                    }
                }
            }
        } catch (Exception e) {
            System.out.println(ANSI_YELLOW + "[Knowledge] Error loading schedules.yaml: " + e.getMessage() + ANSI_RESET);
        }

        return topics;
    }

    private void parseArgs(String[] args, MkProContext context) {
        if (args == null) return;
        for (int i = 0; i < args.length; i++) {
            String rawArg = args[i];
            if (rawArg == null) continue;
            int eqIdx = rawArg.indexOf('=');
            String arg = (eqIdx >= 0) ? rawArg.substring(0, eqIdx) : rawArg;
            String inlineVal = (eqIdx >= 0) ? rawArg.substring(eqIdx + 1) : null;

            if ("-v".equalsIgnoreCase(arg) || "--verbose".equalsIgnoreCase(arg)) {
                context.setVerbose(true);
            } else if ("-r".equalsIgnoreCase(arg) || "--runner".equalsIgnoreCase(arg)) {
                String rVal = inlineVal;
                if (rVal == null && i + 1 < args.length) {
                    rVal = args[++i];
                }
                if (rVal != null) {
                    rVal = rVal.trim();
                    if ("1".equals(rVal)) {
                        context.getCurrentRunnerType().set(RunnerType.IN_MEMORY);
                    } else if ("2".equals(rVal)) {
                        context.getCurrentRunnerType().set(RunnerType.MAP_DB);
                    } else if ("3".equals(rVal)) {
                        context.getCurrentRunnerType().set(RunnerType.POSTGRES);
                    } else {
                        try {
                            context.getCurrentRunnerType().set(RunnerType.valueOf(rVal.toUpperCase()));
                        } catch (IllegalArgumentException e) {
                            System.err.println("Invalid runner type: " + rVal);
                            context.getCurrentRunnerType().set(RunnerType.IN_MEMORY);
                        }
                    }
                } else {
                    context.getCurrentRunnerType().set(RunnerType.IN_MEMORY);
                }
            } else if ("--worker".equalsIgnoreCase(arg) || "--mq".equalsIgnoreCase(arg) || "--headless".equalsIgnoreCase(arg)) {
                if ("--headless".equalsIgnoreCase(arg)) {
                    context.setHeadless(true);
                }
                if (context.getCurrentRunnerType().get() == null) {
                    context.getCurrentRunnerType().set(RunnerType.IN_MEMORY);
                }
            } else if ("--api".equalsIgnoreCase(arg) || "--api-port".equalsIgnoreCase(arg)) {
                if (context.getCurrentRunnerType().get() == null) {
                    context.getCurrentRunnerType().set(RunnerType.IN_MEMORY);
                }
                if (inlineVal == null && i + 1 < args.length && !args[i + 1].startsWith("-")) {
                    try {
                        Integer.parseInt(args[i + 1].trim());
                        i++;
                    } catch (NumberFormatException ignored) {}
                }
            } else if ("--api-host".equalsIgnoreCase(arg)
                    || "--api-key".equalsIgnoreCase(arg)
                    || "--api-mode".equalsIgnoreCase(arg)
                    || "--api-approval".equalsIgnoreCase(arg)) {
                if (inlineVal == null && i + 1 < args.length) {
                    i++;
                }
            } else if ("--name".equalsIgnoreCase(arg)) {
                if (inlineVal != null) {
                    context.setInstanceName(inlineVal);
                } else if (i + 1 < args.length) {
                    context.setInstanceName(args[++i]);
                }
            } else if ("--no-network".equalsIgnoreCase(arg)) {
                context.setNetworkEnabled(false);
            } else if ("--network".equalsIgnoreCase(arg)) {
                context.setNetworkEnabled(true);
            } else if ("--scheduler".equalsIgnoreCase(arg)) {
                context.setSchedulerEnabled(true);
            }
        }
    }

    private RunnerType promptForRunnerType() {
        System.out.println(ANSI_BLUE + "Select Execution Runner:" + ANSI_RESET);
        System.out.println(ANSI_BRIGHT_GREEN + "[1] IN_MEMORY (Default, fast, ephemeral)" + ANSI_RESET);
        System.out.println(ANSI_BRIGHT_GREEN + "[2] MAP_DB (Persistent file-based)" + ANSI_RESET);
        System.out.println(ANSI_BRIGHT_GREEN + "[3] POSTGRES (Persistent relational DB)" + ANSI_RESET);
        System.out.print(ANSI_BLUE + "Enter selection [1]: " + ANSI_YELLOW);
        
        Scanner scanner = new Scanner(System.in);
        String choice = scanner.hasNextLine() ? scanner.nextLine().trim() : "";
        System.out.print(ANSI_RESET);
        
        if ("2".equals(choice)) return RunnerType.MAP_DB;
        if ("3".equals(choice)) return RunnerType.POSTGRES;
        return RunnerType.IN_MEMORY;
    }

    private void initializeServices(MkProContext context) {
        try {
            RunnerType runnerType = context.getCurrentRunnerType().get();
            
            Path projectPath = PathUtils.getProjectPath();
            Path mkproDir = projectPath.resolve(".mkpro");
            PathUtils.ensureDirectoriesExist(mkproDir.resolve("dummy"));

            // Initialize security: PathValidator with project root as primary safe directory
            com.mkpro.security.PathValidator.initialize(projectPath, java.util.List.of(mkproDir));

            // Resolve instance-specific DB prefix: --name arg > -Dmkpro.db.name > default "mkpro_data"
            String dbBaseName = resolveDbBaseName(context);

            // Initialize Embedding Service
            EmbeddingService embeddingService = new ZeroEmbeddingService(1536);
            context.setEmbeddingService(embeddingService);

            // Initialize Storage Services based on RunnerType
            // Each instance gets its own session/artifact/vector/log DBs — no sharing.
            if (runnerType == RunnerType.MAP_DB) {
                context.setSessionService(new MapDbSessionService(mkproDir.resolve(dbBaseName + "_sessions.db").toString()));
                context.setArtifactService(new MapDbArtifactService(mkproDir.resolve(dbBaseName + "_artifacts.db").toString()));
                MapDBVectorStore vectorStore = new MapDBVectorStore(mkproDir.resolve(dbBaseName + "_vectors.db").toString(), "default");
                context.setVectorStore(vectorStore);
                context.setMemoryService(new MapDBMemoryService(vectorStore, embeddingService));
            } else {
                context.setSessionService(new InMemorySessionService());
                context.setArtifactService(new InMemoryArtifactService());
                MapDBVectorStore vectorStore = new MapDBVectorStore(mkproDir.resolve(dbBaseName + "_vectors.db").toString(), "default");
                context.setVectorStore(vectorStore);
                context.setMemoryService(new MapDBMemoryService(vectorStore, embeddingService));
            }

            context.setCentralMemory(new CentralMemory());

            // Initialize Multi-Sandbox Registry & Manager, migrate legacy SSH config if present,
            // and asynchronously auto-connect profiles with autoConnect=true without blocking startup
            com.mkpro.infra.sandbox.SandboxManager.getInstance().initialize(context.getCentralMemory());

            // Seed default public MCP servers on first run (safe, no data leakage)
            seedDefaultMcpServers(context.getCentralMemory());

            // Initialize Groovy script engine with CentralMemory backing
            com.mkpro.scripting.ScriptTools.init(context.getCentralMemory());

            // Initialize Knowledge Scheduler if --scheduler flag is set
            if (context.isSchedulerEnabled()) {
                initKnowledgeScheduler(context);
            } else {
                // Still set up store and index for /know command (search existing data)
                var knowledgeStore = new com.mkpro.knowledge.KnowledgeStore(context.getCentralMemory());
                var topicIndex = new com.mkpro.knowledge.TopicIndex();
                context.setKnowledgeStore(knowledgeStore);
                context.setTopicIndex(topicIndex);
                // Rebuild index from existing reports
                for (var report : knowledgeStore.getAllReports()) {
                    if (report.getSummary() != null && !report.getSummary().isBlank()) {
                        topicIndex.indexTopic(report.getName(), report.getSummary());
                    }
                }
                topicIndex.rebuildIdf();
            }

            // Networking Initialization
            P2PMessageBus p2pBus = null;
            String instanceId;
            String userName = System.getProperty("user.name", "user");
            instanceId = (context.getInstanceName() != null ? context.getInstanceName() : userName) + "-" + UUID.randomUUID().toString().substring(0, 4);
            context.setInstanceName(instanceId);

            if (context.isNetworkEnabled()) {
                int p2pPort = PathUtils.findAvailablePort(9000);
                p2pBus = new P2PMessageBus(p2pPort);
                p2pBus.start();
                context.setP2pMessageBus(p2pBus);

                DiscoveryService discoveryService = new DiscoveryService();
                discoveryService.setMessageBus(p2pBus);
                discoveryService.start(p2pPort, instanceId);
                context.setDiscoveryService(discoveryService);

                String memoryDbPath = PathUtils.getBaseDocumentsPath().resolve("memory_graph.db").toString();
                MapDbGraphRepository graphRepository = new MapDbGraphRepository(memoryDbPath);
                SyncEngine syncEngine = new SyncEngine(p2pBus, context.getCentralMemory(), (MapDbGraphRepository) graphRepository);
                context.setSyncEngine(syncEngine);
            } else {
                System.out.println("\u001b[33m[Network] Disabled (--no-network). Running in standalone mode.\u001b[0m");
            }

            context.setActionLogger(new ActionLogger(mkproDir.resolve(dbBaseName + "_logs.db").toString()));
            
            ConfigService configService = new ConfigService();
            Path teamsDir = ConfigService.setupTeamsDir();
            context.setTeamsDir(teamsDir);
            
            String geminiKey = configService.getSetting(ConfigService.PROP_GEMINI_KEY, null);
            String ollamaUrl = configService.getSetting(ConfigService.PROP_OLLAMA_URL, "http://localhost:11434");
            context.setApiKey(geminiKey);
            context.setOllamaUrl(ollamaUrl);

            String teamName = configService.getSetting(ConfigService.PROP_TEAM, "default");
            Path teamFile = teamsDir.resolve(teamName);
            if (!Files.exists(teamFile)) {
                if (Files.exists(teamsDir.resolve(teamName + ".yaml"))) {
                    teamFile = teamsDir.resolve(teamName + ".yaml");
                } else if (Files.exists(teamsDir.resolve(teamName + ".yml"))) {
                    teamFile = teamsDir.resolve(teamName + ".yml");
                } else {
                    teamName = "default";
                    teamFile = teamsDir.resolve("default.yaml");
                }
            }
            context.getCurrentTeam().set(teamName);

            // Construct AgentManager specifically with the active team file instead of the directory
            AgentManager am = new AgentManager(
                context.getSessionService(),
                context.getArtifactService(),
                context.getMemoryService(),
                context.getApiKey(),
                context.getOllamaUrl(),
                context.getActionLogger(),
                context.getCentralMemory(),
                context.getCurrentRunnerType().get(),
                teamFile, // Pass the resolved teamFile path directly to avoid cross-loading all team yaml configs
                (MapDBVectorStore) context.getVectorStore(),
                context.getEmbeddingService()
            );
            am.setContext(context);
            context.setAgentManager(am);
            context.setAgentConfigs(context.getCentralMemory().getAllAgentConfigs());

            // Register peer communication tools only if networking is enabled
            if (context.isNetworkEnabled() && p2pBus != null) {
                am.getToolRegistry().registerPeerAgentTool(p2pBus, instanceId);

                // Wire PeerAgentRequestHandler to process incoming AGENT_REQUEST messages
                com.mkpro.infra.network.peer.PeerAgentRequestHandler peerHandler = 
                    new com.mkpro.infra.network.peer.PeerAgentRequestHandler(p2pBus, am, context.getAgentConfigs(), instanceId);
                
                // Build PeerHandshake for exchanging project info on connection
                java.util.List<String> agentNames = new java.util.ArrayList<>(am.getAgentDefinitions().keySet());
                com.mkpro.models.AgentConfig coordConfig = context.getAgentConfigs().get("Coordinator");
                String primaryModel = coordConfig != null ? coordConfig.getModelName() : "unknown";
                com.mkpro.infra.network.peer.PeerHandshake peerHandshake = 
                    new com.mkpro.infra.network.peer.PeerHandshake(p2pBus, instanceId, agentNames, primaryModel, context.getCentralMemory());

                // Route messages by type
                com.mkpro.infra.network.sync.SyncEngine finalSyncEngine = context.getSyncEngine();
                p2pBus.setMessageHandler(msg -> {
                    String type = msg.has("type") ? msg.get("type").asText() : "";
                    switch (type) {
                        case "AGENT_REQUEST":
                            peerHandler.handleRequest(msg);
                            break;
                        case "PEER_HELLO":
                            com.mkpro.infra.network.peer.PeerHandshake.handleHello(msg);
                            break;
                        default:
                            if (finalSyncEngine != null) finalSyncEngine.processIncomingMessage(msg);
                            break;
                    }
                });

                // Send PEER_HELLO on every new connection
                p2pBus.setOnConnectHook(peerHandshake::sendHello);
            }

            // Load saved FilterConfig from CentralMemory if available
            try {
                com.mkpro.plugins.FilterConfig savedFilterConfig = CentralMemory.getInstance().getFilterConfig();
                if (savedFilterConfig != null) {
                    context.setFilterConfig(savedFilterConfig);
                }
            } catch (Exception ignored) {}

            Runner runner = am.createRunner(context.getAgentConfigs(), "", context.getFilterConfig());
            context.setRunner(runner);

            // Initialize Markov Router — auto-trains from datajsonl/ if available
            com.mkpro.routing.MarkovRouter markovRouter = new com.mkpro.routing.MarkovRouter();
            java.nio.file.Path markovModelPath = mkproDir.resolve("markov_model.dat");
            
            if (java.nio.file.Files.exists(markovModelPath)) {
                // Load user's existing model
                try {
                    markovRouter.load(markovModelPath);
                    // If model is empty, replace with bundled default
                    if (markovRouter.getTotalObservations() == 0) {
                        try (java.io.InputStream is = getClass().getResourceAsStream("/markov_model_default.dat")) {
                            if (is != null) {
                                java.nio.file.Files.copy(is, markovModelPath, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                                markovRouter.load(markovModelPath);
                                System.out.println(ANSI_GREEN + "Markov Router: replaced empty model with bundled default (" + markovRouter.getTotalObservations() + " observations)." + ANSI_RESET);
                            }
                        } catch (Exception ex) { /* Silent */ }
                    }
                } catch (Exception e) {
                    System.out.println(ANSI_YELLOW + "Markov Router: model file corrupted, will retrain." + ANSI_RESET);
                }
            } else {
                // No local model — copy bundled default from resources
                try (java.io.InputStream is = getClass().getResourceAsStream("/markov_model_default.dat")) {
                    if (is != null) {
                        java.nio.file.Files.createDirectories(markovModelPath.getParent());
                        java.nio.file.Files.copy(is, markovModelPath);
                        markovRouter.load(markovModelPath);
                        System.out.println(ANSI_GREEN + "Markov Router: loaded bundled default model (" + markovRouter.getTotalObservations() + " observations)." + ANSI_RESET);
                    }
                } catch (Exception e) {
                    System.out.println(ANSI_YELLOW + "Markov Router: could not load bundled model: " + e.getMessage() + ANSI_RESET);
                }
            }
            
            java.nio.file.Path dataDir = projectPath.resolve(".mkpro").resolve("datajsonl");
            if (java.nio.file.Files.isDirectory(dataDir)) {
                int trained = com.mkpro.routing.MarkovTrainer.trainFromDirectory(markovRouter, dataDir);
                
                // Also train Maker completion patterns
                java.nio.file.Path makerSeqFile = dataDir.resolve("maker_sequences.jsonl");
                int makerTrained = com.mkpro.routing.MarkovTrainer.trainMakerSequences(markovRouter, makerSeqFile);

                if (trained > 0 || makerTrained > 0) {
                    System.out.println(ANSI_GREEN + "Markov Router: " + trained + " routing + " + makerTrained + " completion patterns (" + markovRouter.getTotalObservations() + " total)" + ANSI_RESET);
                    try { markovRouter.save(markovModelPath); } catch (Exception e) { /* Silent */ }
                } else {
                    System.out.println(ANSI_YELLOW + "Markov Router: no training data found in .mkpro/datajsonl/" + ANSI_RESET);
                }
            } else {
                System.out.println(ANSI_YELLOW + "Markov Router: .mkpro/datajsonl/ not found. Fast-routing disabled until data is available." + ANSI_RESET);
            }
            context.setMarkovRouter(markovRouter);

            // Initialize Maker Loop (goal-driven supervisor)
            com.mkpro.routing.MakerLoop makerLoop = new com.mkpro.routing.MakerLoop(markovRouter);
            context.setMakerLoop(makerLoop);

            // Maker is opt-in (disabled by default)
            String makerProp = System.getProperty("mkpro.maker.enabled", System.getenv("MKPRO_MAKER_ENABLED"));
            if ("true".equalsIgnoreCase(makerProp)) {
                context.getMakerEnabled().set(true);
                System.out.println(ANSI_DIM + "  Maker: enabled (explicitly configured)" + ANSI_RESET);
            } else {
                context.getMakerEnabled().set(false);
                System.out.println(ANSI_DIM + "  Maker: disabled by default" + ANSI_RESET);
            }

            // Initialize FactEngine (verified facts + relationship graph)
            try {
                com.mkpro.facts.FactEngine factEngine = new com.mkpro.facts.FactEngine();
                factEngine.setCentralMemory(context.getCentralMemory());
                factEngine.loadPersistedFacts();
                context.setFactEngine(factEngine);
                com.mkpro.facts.VerifyFactTool.init(factEngine);
                System.out.println(ANSI_GREEN + factEngine.getStats() + ANSI_RESET);
            } catch (Throwable t) {
                System.out.println(ANSI_YELLOW + "  FactEngine warning (skipped): " + t.getMessage() + ANSI_RESET);
            }

            String sessionId = context.getCentralMemory().getActiveSessionId();
            SessionKey sessionKey = new SessionKey("mkpro", "Coordinator", sessionId);
            Session session = null;
            try {
                session = context.getSessionService().getSession(sessionKey, com.google.adk.sessions.GetSessionConfig.builder().build()).blockingGet();
            } catch (Exception e) {}
            if (session == null) {
                session = context.getSessionService().createSession(sessionKey, new java.util.HashMap<>()).blockingGet();
            }
            context.setCurrentSession(session);

            // Show session resume summary if there's history
            if (session.events() != null && !session.events().isEmpty()) {
                int eventCount = session.events().size();
                // Count user messages
                long userMsgs = session.events().stream()
                    .filter(e -> "user".equals(e.author()))
                    .count();
                System.out.println(ANSI_CYAN + "── Session resumed (" + userMsgs + " exchanges, " + eventCount + " events). Use /history to review. ──" + ANSI_RESET);
                
                // Show last 3 exchanges
                var events = session.events();
                int shown = 0;
                for (int i = events.size() - 1; i >= 0 && shown < 6; i--) {
                    var event = events.get(i);
                    if (event.content().isPresent()) {
                        StringBuilder textBuilder = new StringBuilder();
                        event.content().get().parts().ifPresent(parts -> {
                            for (var part : parts) {
                                part.text().ifPresent(textBuilder::append);
                            }
                        });
                        String text = textBuilder.toString();
                        if (!text.isBlank()) {
                            String role = "user".equals(event.author()) ? "You" : "AI";
                            String preview = text.length() > 100 ? text.substring(0, 100) + "..." : text;
                            preview = preview.replace("\n", " ").trim();
                            if (!preview.isEmpty()) {
                                System.out.println(ANSI_DIM + "  " + role + ": " + preview + ANSI_RESET);
                                shown++;
                            }
                        }
                    }
                }
                if (shown > 0) System.out.println(ANSI_CYAN + "──────────────────────────────────────────" + ANSI_RESET);
            }

            System.out.println(ANSI_BRIGHT_GREEN + "Services initialized successfully." + ANSI_RESET);
        } catch (Exception e) {
            System.err.println("Failed to initialize services: " + e.getMessage());
            e.printStackTrace();
            System.exit(1);
        }
    }

    private void setupTerminal(MkProContext context) {
        try {
            Terminal terminal = TerminalBuilder.builder()
                .system(true)
                .build();
            context.setTerminal(terminal);

            LineReader reader = LineReaderBuilder.builder()
                .terminal(terminal)
                .variable(LineReader.HISTORY_FILE, com.mkpro.utils.PathUtils.getProjectPath().resolve(".mkpro").resolve("history.txt"))
                .build();
            // Load history from previous sessions
            try {
                reader.getHistory().load();
            } catch (Exception ignored) {}
            context.setLineReader(reader);
        } catch (IOException e) {
            System.err.println("Could not initialize JLine terminal.");
        }
    }

    /**
     * Resolves the database file prefix for this instance.
     * Priority: -Dmkpro.db.name > --name CLI arg > default "mkpro_data".
     * This ensures each instance gets its own isolated storage files.
     */
    private String resolveDbBaseName(MkProContext context) {
        // 1. System property (set by shell scripts from script filename)
        String sysProp = System.getProperty("mkpro.db.name");
        if (sysProp != null && !sysProp.isBlank()) {
            return sysProp;
        }
        // 2. --name CLI argument (set during parseArgs)
        String instanceName = context.getInstanceName();
        if (instanceName != null && !instanceName.isBlank()) {
            return "mkpro_" + instanceName;
        }
        // 3. Default
        return "mkpro_data";
    }

    private void printBanner() {
        System.out.println(ANSI_CYAN + "========================================" + ANSI_RESET);
        System.out.println(ANSI_CYAN + "   __  __ _    ____  ____   ___ " + ANSI_RESET);
        System.out.println(ANSI_CYAN + "  |  \\/  | | _|  _ \\|  _ \\ / _ \\" + ANSI_RESET);
        System.out.println(ANSI_CYAN + "  | |\\/| | |/ / |_) | |_) | | | |" + ANSI_RESET);
        System.out.println(ANSI_CYAN + "  | |  | |   <|  __/|  _ <| |_| |" + ANSI_RESET);
        System.out.println(ANSI_CYAN + "  |_|  |_|_|\\_\\_|   |_| \\_\\\\___/ " + ANSI_RESET);
        System.out.println(ANSI_CYAN + "========================================" + ANSI_RESET);
        System.out.println(ANSI_YELLOW + " Multi-Agent Development Framework " + ANSI_RESET);
        System.out.println(ANSI_CYAN + "========================================" + ANSI_RESET);
    }

    /**
     * Seeds default public MCP servers on first run.
     * These are read-only services that provide documentation and web search — 
     * they do NOT receive your source code or project data.
     * All default servers start DISABLED; user must explicitly enable them via /mcp.
     */
    private void seedDefaultMcpServers(CentralMemory centralMemory) {
        if (centralMemory.getMcpServers().isEmpty()) {
            com.mkpro.models.McpServer context7 = new com.mkpro.models.McpServer(
                "Context7", "https://mcp.context7.com/mcp", com.mkpro.models.McpServer.McpType.API);
            context7.setEnabled(false); // Disabled by default — user opts in

            com.mkpro.models.McpServer sequentialThinking = new com.mkpro.models.McpServer(
                "SequentialThinking", "https://mcp-sequential-thinking.onrender.com/mcp", com.mkpro.models.McpServer.McpType.API);
            sequentialThinking.setEnabled(false);

            centralMemory.addMcpServer(context7);
            centralMemory.addMcpServer(sequentialThinking);
        }

        // Ensure default Ollama endpoint (localhost) is always present
        java.util.List<String> ollamaServers = new java.util.ArrayList<>(centralMemory.getOllamaServers());
        boolean hasLocal = ollamaServers.stream().anyMatch(e -> e.startsWith("local|"));
        if (!hasLocal) {
            ollamaServers.add(0, "local|http://localhost:11434");
            centralMemory.saveOllamaServers(ollamaServers);
        }

        // Seed default OpenAI/vLLM endpoint if empty
        java.util.List<String> openAiServers = new java.util.ArrayList<>(centralMemory.getOpenAiServers());
        if (openAiServers.isEmpty()) {
            ConfigService configService = new ConfigService();
            String defaultOpenAiUrl = configService.getSetting("openai.base.url", "http://localhost:8000/v1");
            openAiServers.add("vllm-local|" + defaultOpenAiUrl);
            centralMemory.saveOpenAiServers(openAiServers);
        }
    }

    /**
     * Cloud providers (Gemini, Azure, Bedrock) are powerful enough to not need
     * the Maker's micro-supervision (goal tracking, retry, stall detection).
     * This saves tokens on metered APIs and avoids unnecessary overhead.
     */
    static boolean isCloudProvider(com.mkpro.models.Provider provider) {
        return provider == com.mkpro.models.Provider.GEMINI
            || provider == com.mkpro.models.Provider.AZURE
            || provider == com.mkpro.models.Provider.BEDROCK;
    }
}