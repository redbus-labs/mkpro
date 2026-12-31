package com.mkpro;

import com.mkpro.core.MkProContext;
import com.mkpro.core.BootstrapService;
import com.mkpro.ui.TerminalUI;
import com.mkpro.commands.CommandRegistry;
import com.mkpro.commands.impl.*;

public class MkPro {
    // ANSI Color Constants — delegated to central AnsiColors class
    public static final String ANSI_RESET = com.mkpro.ui.AnsiColors.RESET;
    public static final String ANSI_BRIGHT_GREEN = com.mkpro.ui.AnsiColors.BRIGHT_GREEN;
    public static final String ANSI_LIGHT_ORANGE = com.mkpro.ui.AnsiColors.LIGHT_ORANGE;
    public static final String ANSI_YELLOW = com.mkpro.ui.AnsiColors.YELLOW;
    public static final String ANSI_BLUE = com.mkpro.ui.AnsiColors.BLUE;
    public static final String ANSI_GREEN = com.mkpro.ui.AnsiColors.GREEN;
    public static final String ANSI_RED = com.mkpro.ui.AnsiColors.RED;
    public static final String ANSI_CYAN = com.mkpro.ui.AnsiColors.CYAN;
    public static final String ANSI_DIM = com.mkpro.ui.AnsiColors.DIM;
    public static final String ANSI_PURPLE = com.mkpro.ui.AnsiColors.PURPLE;
    public static final String ANSI_LIGHT_PURPLE = com.mkpro.ui.AnsiColors.LIGHT_PURPLE;
    public static final String ANSI_WHITE = com.mkpro.ui.AnsiColors.WHITE;
    public static final String ANSI_BRIGHT_MAGENTA = com.mkpro.ui.AnsiColors.BRIGHT_MAGENTA;
    public static final String ANSI_BOLD = com.mkpro.ui.AnsiColors.BOLD;

    public static final Object STDOUT_CAPTURE_LOCK = new Object();

    public static void main(String[] args) {
        try {
            // Suppress noisy JUL loggers FIRST — before any library class loading
            java.util.logging.LogManager.getLogManager().reset();
            java.util.logging.Logger rootLogger = java.util.logging.Logger.getLogger("");
            rootLogger.setLevel(java.util.logging.Level.WARNING);
            for (java.util.logging.Handler h : rootLogger.getHandlers()) {
                h.setLevel(java.util.logging.Level.WARNING);
            }
            
            // Filter MapDB's direct stderr writes
            java.io.PrintStream originalErr = System.err;
            System.setErr(new java.io.PrintStream(originalErr) {
                @Override
                public void println(String x) {
                    if (x != null && (x.contains("Registry lock error") || x.contains("ClosedChannelException"))) {
                        return; // Suppress
                    }
                    super.println(x);
                }
            });

            // 1. Bootstrap the application context
            BootstrapService bootstrapService = new BootstrapService();
            MkProContext context = bootstrapService.bootstrap(args);

            // 2. Initialize Command Registry early so WebChatServer & RestApiHandler have full command access
            CommandRegistry registry = new CommandRegistry();
            registerCommands(registry);
            webRegistry = registry;

            // 2a. Parse API Gateway configuration from CLI flags + environment variables
            boolean headlessMode = hasHeadlessFlag(args) || context.isHeadless();
            boolean standaloneApiRequested = com.mkpro.api.ApiGatewayConfig.hasStandaloneApiFlag(args);
            com.mkpro.api.ApiGatewayConfig parsedApiConfig =
                    com.mkpro.api.ApiGatewayConfig.fromCliArgs(args, !standaloneApiRequested);
            context.setApiGatewayConfig(parsedApiConfig);

            // 2b. Initialize Event Bus & EditApprovalService BEFORE starting Web UI or API Gateway servers
            com.mkpro.events.MkProEventBus eventBus = new com.mkpro.events.MkProEventBus();
            com.mkpro.events.MkProEventBus.INSTANCE = eventBus;
            if (!headlessMode) {
                eventBus.register(new com.mkpro.events.TerminalSink());
            }
            context.setEventBus(eventBus);

            com.mkpro.events.EditApprovalService approvalService = new com.mkpro.events.EditApprovalService();
            com.mkpro.events.EditApprovalService.INSTANCE = approvalService;

            // Wire event bus to MakerLoop early before accepting server traffic
            if (context.getMakerLoop() != null) {
                context.getMakerLoop().setEventBus(eventBus);
                // Set model save path for periodic saves
                java.nio.file.Path modelPath = com.mkpro.utils.PathUtils.getProjectPath().resolve(".mkpro").resolve("markov_model.dat");
                context.getMakerLoop().setModelSavePath(modelPath);
                // Wire FactEngine for pre-turn injection and post-turn validation
                if (context.getFactEngine() != null) {
                    context.getMakerLoop().setFactEngine(context.getFactEngine());
                }
                // Wire knowledge components for proactive gap detection
                if (context.getKnowledgeScheduler() != null) {
                    context.getMakerLoop().setKnowledgeComponents(
                        context.getKnowledgeScheduler(),
                        context.getKnowledgeStore(),
                        context.getTopicIndex());
                    // LLM callback: use runner to ask LLM for topic suggestions
                    final com.mkpro.core.MkProContext ctx2 = context;
                    context.getMakerLoop().setLlmCallback(prompt -> {
                        try {
                            if (ctx2.getRunner() == null || ctx2.getCurrentSession() == null) return null;
                            com.mkpro.knowledge.RequestKnowledgeTool.enterSchedulerContext();
                            try {
                                com.google.genai.types.Content msg = com.google.genai.types.Content.fromParts(
                                    new com.google.genai.types.Part[]{com.google.genai.types.Part.fromText(prompt)});
                                StringBuilder resp = new StringBuilder();
                                java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
                                ctx2.getRunner().runAsync(ctx2.getCurrentSession().sessionKey(), msg)
                                    .blockingSubscribe(
                                        event -> event.content().ifPresent(c -> c.parts().ifPresent(parts -> {
                                            for (com.google.genai.types.Part part : parts) {
                                                part.text().ifPresent(resp::append);
                                            }
                                        })),
                                        error -> latch.countDown(),
                                        latch::countDown
                                    );
                                latch.await(30, java.util.concurrent.TimeUnit.SECONDS);
                                return resp.toString().trim().isEmpty() ? null : resp.toString().trim();
                            } finally {
                                com.mkpro.knowledge.RequestKnowledgeTool.exitSchedulerContext();
                            }
                        } catch (Exception e) { return null; }
                    });
                }
            }

            // 3. Start web server if --web flag is present
            int webPort = getWebPort(args);
            if (webPort > 0) {
                com.mkpro.web.WebChatServer webServer = new com.mkpro.web.WebChatServer(webPort);
                webServer.setCentralMemory(context.getCentralMemory());
                webServer.setContext(context);
                webServer.setCommandRegistry(registry);
                if (context.getKnowledgeStore() != null && context.getTopicIndex() != null) {
                    webServer.setKnowledgeComponents(context.getKnowledgeStore(), context.getTopicIndex());
                }
                webServer.start();
                context.setWebChatServer(webServer);
                eventBus.register(new com.mkpro.events.WebSocketSink(webServer));
            }

            // 3b. Start standalone OpenAI/vLLM & Anthropic API Gateway if --api / --api-port is present
            if (standaloneApiRequested) {
                com.mkpro.api.ApiGatewayServer apiServer =
                        new com.mkpro.api.ApiGatewayServer(context, parsedApiConfig);
                apiServer.start();
                context.setApiGatewayServer(apiServer);
            }

            // Wire command registry to web server for /api/command endpoint
            if (context.getWebChatServer() != null) {
                context.getWebChatServer().setCommandRegistry(registry);
            }
            
            // 4. Wire web input handler (web messages processed directly via runner in background thread)
            if (context.getWebChatServer() != null) {
                final com.mkpro.core.MkProContext ctx = context;
                context.getWebChatServer().setInputHandler(new com.mkpro.web.WebChatServer.WebInputHandler() {
                    @Override
                    public void onWebInput(String text) {
                        new Thread(() -> processWebInput(ctx, text), "web-input").start();
                    }
                    @Override
                    public void onWebInputWithImages(String text, java.util.List<com.mkpro.web.WebChatServer.ImageAttachment> images) {
                        new Thread(() -> processWebInputWithImages(ctx, text, images), "web-input").start();
                    }
                });
            }

            // 4b. Start RabbitMQ worker if --worker flag is present
            if (hasWorkerFlag(args)) {
                registry.executeCommand(hasInternalFlag(args) ? "/mq on internal" : "/mq on", context);
            }

            // 5. Restore user preferences from previous session (skipped in --headless service mode)
            if (!headlessMode) {
                restoreSessionPreferences(context, args, registry);
            }

            // 6. Start the UI Loop (or keep alive on CountDownLatch if --headless with --worker, --web, or --api)
            boolean hasHeadlessServer = hasWorkerFlag(args)
                    || context.getWebChatServer() != null
                    || context.getApiGatewayServer() != null;
            if (headlessMode && hasHeadlessServer) {
                System.out.println(ANSI_GREEN + "[Headless] Running in headless service mode. Press Ctrl+C to stop." + ANSI_RESET);
                new java.util.concurrent.CountDownLatch(1).await();
            } else {
                TerminalUI ui = new TerminalUI(context, registry);
                ui.start();
            }
        } catch (Exception e) {
            System.err.println("\n" + ANSI_RED + "FATAL ERROR during startup:" + ANSI_RESET);
            System.err.println(ANSI_YELLOW + e.getMessage() + ANSI_RESET);
            
            // In case of a wrapped exception, print the root cause if it's different
            if (e.getCause() != null && !e.getCause().getMessage().equals(e.getMessage())) {
                System.err.println(ANSI_RED + "Reason: " + ANSI_RESET + e.getCause().getMessage());
            }
            
            System.exit(1);
        }
    }

    private static void registerCommands(CommandRegistry registry) {
        registry.register(new StatusCommand());
        registry.register(new StatsCommand());
        registry.register(new McpCommand());
        registry.register(new IndexCommand());
        registry.register(new TeamCommand());
        registry.register(new RunnerCommand());
        registry.register(new ConfigCommand());
        registry.register(new ModelCommand());
        registry.register(new RememberCommand());
        registry.register(new ExportRunnerCommand());
        registry.register(new ExportTrainingDataCommand());
        registry.register(new TrainCommand());
        registry.register(new VisualizeCommand());
        registry.register(new NetworkCommand());
        registry.register(new MqCommand());
        registry.register(new OllamaCommand());
        VllmCommand vllmCommand = new VllmCommand();
        registry.register(vllmCommand);
        // Alias
        registry.register(new com.mkpro.commands.Command() {
            public void execute(String[] args, com.mkpro.core.MkProContext context) throws Exception { vllmCommand.execute(args, context); }
            public String getName() { return "openai"; }
            public String getDescription() { return "Alias for /vllm"; }
        });
        registry.register(new HistoryCommand());
        registry.register(new SessionCommand());
        registry.register(new KnowledgeCommand());
        registry.register(new WebCommand());
        registry.register(new ApiServerCommand());
        registry.register(new SchedulerCommand());
        registry.register(new FactsCommand());
        registry.register(new JlamaCommand());
        registry.register(new CaptureCommand());
        registry.register(new CompactCommand());
        registry.register(new SshCommand());
        registry.register(new SandboxCommand());
        registry.register(new ComputerCommand());
        registry.register(new VerifyCommand());
        registry.register(new ExecCommand());
        registry.register(new HelpCommand(registry));
        registry.register(new ExitCommand());
        // /quit is an alias for /exit
        registry.register(new com.mkpro.commands.Command() {
            public void execute(String[] args, com.mkpro.core.MkProContext context) throws Exception { System.out.println("\u001b[33mGoodbye!\u001b[0m"); System.exit(0); }
            public String getName() { return "quit"; }
            public String getDescription() { return "Exit the application."; }
        });
        // Add others like ResetCommand, SummarizeCommand, etc.
    }

    /**
     * Process a /command from web and send results back.
     * Captures System.out during command execution and broadcasts to web.
     */
    private static void processWebCommand(com.mkpro.core.MkProContext context, String text, com.mkpro.web.WebChatServer web) {
        try {
            // Capture ALL output: System.out + terminal writer
            java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream();
            java.io.PrintStream captureStream = new java.io.PrintStream(baos, true, "UTF-8");
            java.io.PrintStream originalOut = System.out;
            
            // Redirect System.out
            System.setOut(captureStream);

            // Temporarily replace terminal with one that writes to our capture buffer
            org.jline.terminal.Terminal origTerminal = context.getTerminal();
            org.jline.terminal.Terminal captureTerminal = null;
            try {
                captureTerminal = org.jline.terminal.TerminalBuilder.builder()
                    .streams(new java.io.ByteArrayInputStream(new byte[0]), baos)
                    .dumb(true)
                    .build();
                context.setTerminal(captureTerminal);
            } catch (Exception e) {
                // If terminal creation fails, proceed with just System.out capture
            }

            try {
                if (webRegistry == null) {
                    webRegistry = new CommandRegistry();
                    registerCommands(webRegistry);
                }
                boolean handled = webRegistry.executeCommand(text, context);
                if (!handled) {
                    System.out.println("Unknown command: " + text);
                }
                // Flush the capture terminal writer
                if (captureTerminal != null) {
                    captureTerminal.writer().flush();
                }
            } finally {
                System.setOut(originalOut);
                context.setTerminal(origTerminal);
                if (captureTerminal != null) {
                    try { captureTerminal.close(); } catch (Exception ignored) {}
                }
            }
            
            String output = baos.toString("UTF-8");
            if (!output.isEmpty()) {
                // Strip ANSI codes for web display
                String clean = output.replaceAll("\u001b\\[[0-9;]*m", "");
                if (context.getEventBus() != null) {
                    context.getEventBus().emit(com.mkpro.events.MkProEvent.streamStart("System", "command"));
                    context.getEventBus().emit(com.mkpro.events.MkProEvent.streamChunk("```\n" + clean + "```"));
                    context.getEventBus().emit(com.mkpro.events.MkProEvent.streamEnd());
                }
            }
            
            // Also print to terminal
            originalOut.print(ANSI_CYAN + "[Web] " + ANSI_RESET + text + "\n");
            originalOut.print(output);
        } catch (Exception e) {
            if (context.getEventBus() != null) {
                context.getEventBus().emit(com.mkpro.events.MkProEvent.streamStart("System", "error"));
                context.getEventBus().emit(com.mkpro.events.MkProEvent.streamChunk("Error: " + e.getMessage()));
                context.getEventBus().emit(com.mkpro.events.MkProEvent.streamEnd());
            }
        }
    }

    /**
     * Restore user preferences from previous session (web, scheduler).
     * Only activates if not already started via command-line flags.
     */
    private static void restoreSessionPreferences(com.mkpro.core.MkProContext context, String[] args, CommandRegistry registry) {
        try {
            // Restore /web if user had it on and not already started via --web flag (per project)
            if (context.getWebChatServer() == null) {
                String webPref = context.getCentralMemory().getMemory(com.mkpro.CentralMemory.getCurrentProjectKeyPrefix() + "pref:web");
                if (webPref != null && !webPref.isEmpty() && !"off".equals(webPref)) {
                    try {
                        int port = Integer.parseInt(webPref);
                        System.out.println(ANSI_DIM + "  Restoring /web on port " + port + " (from previous session)" + ANSI_RESET);
                        registry.executeCommand("/web on " + port, context);
                    } catch (NumberFormatException e) {
                        // Invalid port stored, skip
                    }
                }
            }

            // Restore /scheduler if user had it on and not already started via --scheduler flag
            if (context.getKnowledgeScheduler() == null && !context.isSchedulerEnabled()) {
                String schedPref = context.getCentralMemory().getMemory("pref:scheduler");
                if ("on".equals(schedPref)) {
                    System.out.println(ANSI_DIM + "  Restoring /scheduler on (from previous session)" + ANSI_RESET);
                    registry.executeCommand("/scheduler on", context);
                }
            }
        } catch (Exception e) {
            // Silent — preference restore should never block startup
        }
    }

    private static boolean hasWorkerFlag(String[] args) {
        if (args == null) return false;
        for (String arg : args) {
            if ("--worker".equalsIgnoreCase(arg) || "--mq".equalsIgnoreCase(arg) || "--internal".equalsIgnoreCase(arg)) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasInternalFlag(String[] args) {
        if (args == null) return false;
        for (String arg : args) {
            if ("--internal".equalsIgnoreCase(arg)) return true;
        }
        return false;
    }

    private static boolean hasHeadlessFlag(String[] args) {
        if (args == null) return false;
        for (String arg : args) {
            if ("--headless".equalsIgnoreCase(arg)) {
                return true;
            }
        }
        return false;
    }

    private static int getWebPort(String[] args) {
        if (args == null) return -1;
        for (int i = 0; i < args.length; i++) {
            String arg = args[i];
            if (arg == null) continue;
            if ("--web".equalsIgnoreCase(arg)) {
                // Check if next arg is a port number
                if (i + 1 < args.length) {
                    try {
                        return Integer.parseInt(args[i + 1].trim());
                    } catch (NumberFormatException e) {
                        // Not a number, use default
                    }
                }
                return 8080; // Default port
            } else if (arg.toLowerCase().startsWith("--web=")) {
                String rawPort = arg.substring("--web=".length()).trim();
                try {
                    return Integer.parseInt(rawPort);
                } catch (NumberFormatException e) {
                    return 8080;
                }
            }
        }
        return -1; // Not enabled
    }

    /**
     * Process a web input message through the runner directly.
     * Runs in a background thread — streams response back to web clients via WebChatServer.
     */
    private static CommandRegistry webRegistry;
    
    /**
     * Public accessor for processWebInput — used by /web command to wire input handler.
     */
    public static void processWebInputPublic(com.mkpro.core.MkProContext context, String text) {
        processWebInput(context, text);
    }

    public static void processWebInputWithImagesPublic(com.mkpro.core.MkProContext context, String text,
                                                         java.util.List<com.mkpro.web.WebChatServer.ImageAttachment> images) {
        processWebInputWithImages(context, text, images);
    }

    /**
     * Process web input that includes image attachments (multimodal).
     * Builds a Content with both text and inline image parts for vision-capable models.
     */
    private static void processWebInputWithImages(com.mkpro.core.MkProContext context, String text,
                                                   java.util.List<com.mkpro.web.WebChatServer.ImageAttachment> images) {
        try {
            if (context.getRunner() == null || context.getCurrentSession() == null) return;

            System.out.println(ANSI_CYAN + "[Web] " + ANSI_RESET + text + " [+" + images.size() + " image(s)]");

            // Build multimodal parts: text + images
            java.util.List<com.google.genai.types.Part> parts = new java.util.ArrayList<>();
            parts.add(com.google.genai.types.Part.fromText(text));

            com.mkpro.agents.AgentManager.currentTurnMediaParts.clear();
            for (com.mkpro.web.WebChatServer.ImageAttachment img : images) {
                com.google.genai.types.Part imagePart = com.google.genai.types.Part.builder()
                    .inlineData(com.google.genai.types.Blob.builder()
                        .mimeType(img.mimeType())
                        .data(img.data())
                        .build())
                    .build();
                parts.add(imagePart);
                com.mkpro.agents.AgentManager.currentTurnMediaParts.add(imagePart);
            }

            // Fast-route / GeminiDecision evaluation prior to Coordinator turn
            String line = text;
            if (context.getCentralMemory() != null && line.contains("@")) {
                line = context.getCentralMemory().resolveNoteMentions(line);
            }
            com.mkpro.routing.FastRouteEvaluator.EvaluationResult imgEval =
                com.mkpro.routing.FastRouteEvaluator.evaluate(line, context);

            StringBuilder responseBuilder = new StringBuilder();
            java.util.concurrent.atomic.AtomicBoolean firstChunk = new java.util.concurrent.atomic.AtomicBoolean(false);

            if (imgEval.shouldDirectDispatch && imgEval.targetAgent != null && context.getAgentManager() != null) {
                String targetAgent = imgEval.targetAgent;
                if (context.getEventBus() != null) {
                    String catLabel = imgEval.evaluatedByDecisionModel && imgEval.category != null
                        ? (imgEval.category.name() + " via gemini-decision-1")
                        : (imgEval.category != null ? imgEval.category.name() : "GENERAL");
                    context.getEventBus().emit(com.mkpro.events.MkProEvent.routing(
                        targetAgent, String.valueOf((int)(imgEval.confidence * 100)), catLabel));
                }
                com.mkpro.models.AgentConfig targetCfg = context.getAgentConfigs().get(targetAgent);
                if (targetCfg == null) targetCfg = context.getAgentConfigs().get("Coordinator");
                final String directModel = targetCfg != null ? targetCfg.getModelName() : "llama3";
                try {
                    context.getAgentManager().executeDirectDispatch(targetAgent, line, t -> {
                        if (firstChunk.compareAndSet(false, true) && context.getEventBus() != null) {
                            context.getEventBus().emit(com.mkpro.events.MkProEvent.streamStart(targetAgent, directModel));
                        }
                        responseBuilder.append(t);
                        if (context.getEventBus() != null) {
                            context.getEventBus().emit(com.mkpro.events.MkProEvent.streamChunk(t));
                        }
                    });
                    context.getAgentManager().recordDirectTurnInSession(
                        context.getCurrentSession(), line, targetAgent, responseBuilder.toString());
                } finally {
                    com.mkpro.agents.AgentManager.currentTurnMediaParts.clear();
                    if (context.getEventBus() != null) {
                        context.getEventBus().emit(com.mkpro.events.MkProEvent.streamEnd());
                    }
                }
                return;
            }

            parts.set(0, com.google.genai.types.Part.fromText(line));
            com.google.genai.types.Content message = com.google.genai.types.Content.builder()
                .role("user")
                .parts(parts)
                .build();

            // Get agent info for display
            com.mkpro.models.AgentConfig coordConfig = context.getAgentConfigs().get("Coordinator");
            String model = coordConfig != null ? coordConfig.getModelName() : "llama3";
            String agent = "Coordinator";

            context.getRunner().runAsync(context.getCurrentSession().sessionKey(), message)
                .blockingSubscribe(event -> {
                    event.content().ifPresent(content -> {
                        content.parts().ifPresent(ps -> {
                            for (com.google.genai.types.Part part : ps) {
                                part.text().ifPresent(t -> {
                                    if (firstChunk.compareAndSet(false, true)) {
                                        String delegated = com.mkpro.agents.AgentManager.lastDelegatedAgent;
                                        if (context.getEventBus() != null) {
                                            context.getEventBus().emit(com.mkpro.events.MkProEvent.streamStart(
                                                delegated != null ? delegated : agent, model));
                                        }
                                    }
                                    responseBuilder.append(t);
                                    if (context.getEventBus() != null) {
                                        context.getEventBus().emit(com.mkpro.events.MkProEvent.streamChunk(t));
                                    }
                                });
                            }
                        });
                    });
                }, error -> {
                    com.mkpro.agents.AgentManager.currentTurnMediaParts.clear();
                    if (context.getEventBus() != null) {
                        context.getEventBus().emit(com.mkpro.events.MkProEvent.streamChunk("\n\n[Error: " + error.getMessage() + "]"));
                        context.getEventBus().emit(com.mkpro.events.MkProEvent.streamEnd());
                    }
                }, () -> {
                    com.mkpro.agents.AgentManager.currentTurnMediaParts.clear();
                    if (context.getEventBus() != null) {
                        context.getEventBus().emit(com.mkpro.events.MkProEvent.streamEnd());
                    }
                });
        } catch (Exception e) {
            com.mkpro.agents.AgentManager.currentTurnMediaParts.clear();
            System.err.println("[Web] Error processing image input: " + e.getMessage());
        }
    }

    /**
     * Get (or lazily create) the web command registry.
     */
    public static CommandRegistry getWebRegistry() {
        if (webRegistry == null) {
            webRegistry = new CommandRegistry();
            registerCommands(webRegistry);
        }
        return webRegistry;
    }

    private static void processWebInput(com.mkpro.core.MkProContext context, String text) {
        try {
            com.mkpro.web.WebChatServer web = context.getWebChatServer();
            
            // Log
            System.out.println(ANSI_CYAN + "[Web] " + ANSI_RESET + text);

            // Handle commands (starts with /)
            if (text.startsWith("/")) {
                processWebCommand(context, text, web);
                return;
            }

            if (context.getRunner() == null || context.getCurrentSession() == null) return;

            // Log with sender identity
            String sender = context.getWebChatServer() != null ? context.getWebChatServer().getLastWebSender() : "web";
            context.getActionLogger().log("USER@" + sender, text);

            // Fast-route / GeminiDecision evaluation prior to Coordinator turn (same as TerminalUI)
            String line = text;
            if (context.getCentralMemory() != null && line.contains("@")) {
                line = context.getCentralMemory().resolveNoteMentions(line);
            }
            com.mkpro.routing.FastRouteEvaluator.EvaluationResult eval =
                com.mkpro.routing.FastRouteEvaluator.evaluate(line, context);

            boolean useDirectSpecialistDispatch = false;
            String routedAgent = null;

            if (eval.shouldDirectDispatch && eval.targetAgent != null) {
                String targetAgent = eval.targetAgent;
                routedAgent = targetAgent;
                useDirectSpecialistDispatch = (context.getAgentManager() != null);
                if (context.getEventBus() != null) {
                    if ("direct_keyword_match".equals(eval.reason)) {
                        context.getEventBus().emit(com.mkpro.events.MkProEvent.routingKeywords(targetAgent));
                    } else if (eval.category != null) {
                        String catLabel = eval.evaluatedByDecisionModel
                            ? (eval.category.name() + " via gemini-decision-1")
                            : eval.category.name();
                        context.getEventBus().emit(com.mkpro.events.MkProEvent.routing(
                            targetAgent, String.valueOf((int)(eval.confidence * 100)), catLabel));
                    }
                }
                if (context.getMarkovRouter() != null && eval.category != null) {
                    context.getMarkovRouter().recordTransition(eval.category, null, targetAgent);
                }
                if (!useDirectSpecialistDispatch) {
                    String guidance = eval.formatRoutingGuidance();
                    if (guidance != null) {
                        line = line + "\n\n" + guidance;
                    }
                }
            } else {
                if (eval.evaluatedByDecisionModel) {
                    if (context.getEventBus() != null) {
                        context.getEventBus().emit(com.mkpro.events.MkProEvent.routingBelow(
                            "Coordinator", String.valueOf((int)(eval.confidence * 100))));
                    }
                } else if (context.getMarkovRouter() != null && context.getMarkovRouter().getTotalObservations() > 20) {
                    com.mkpro.routing.IntentClassifier intentClassifier = new com.mkpro.routing.IntentClassifier();
                    intentClassifier.setLearnedPatterns(context.getMarkovRouter().getLearnedPatterns());
                    double intentConfidence = intentClassifier.classifyWithConfidence(line);
                    if (context.getEventBus() != null) {
                        context.getEventBus().emit(com.mkpro.events.MkProEvent.routingBelow(
                            "Coordinator", String.valueOf((int)(intentConfidence * 100))));
                    }
                } else if (context.getMarkovRouter() != null) {
                    if (context.getEventBus() != null) {
                        context.getEventBus().emit(com.mkpro.events.MkProEvent.routingInactive(
                            String.valueOf(context.getMarkovRouter().getTotalObservations())));
                    }
                }
            }

            // Maker: track goal
            if (context.getMakerEnabled() != null && context.getMakerEnabled().get() && context.getMakerLoop() != null) {
                context.getMakerLoop().onUserInput(text);
            }

            // Create message (use routed line, not original text)
            com.google.genai.types.Content message = com.google.genai.types.Content.fromParts(
                new com.google.genai.types.Part[]{com.google.genai.types.Part.fromText(line)});

            // Get agent info for display
            com.mkpro.models.AgentConfig coordConfig = context.getAgentConfigs().get("Coordinator");
            String model = coordConfig != null ? coordConfig.getModelName() : "llama3";
            String agent = "Coordinator";
            if (useDirectSpecialistDispatch && routedAgent != null) {
                agent = routedAgent;
                com.mkpro.models.AgentConfig routedCfg = context.getAgentConfigs().get(routedAgent);
                if (routedCfg != null && routedCfg.getModelName() != null) {
                    model = routedCfg.getModelName();
                }
            }
            final String displayAgent = agent;
            final String displayModel = model;
            final String finalLine = line;
            final boolean directMode = useDirectSpecialistDispatch && routedAgent != null;
            final String directTarget = routedAgent;

            StringBuilder responseBuilder = new StringBuilder();
            java.util.concurrent.atomic.AtomicBoolean firstChunk = new java.util.concurrent.atomic.AtomicBoolean(false);

            // Stream knowledge monitor for web path
            final com.mkpro.knowledge.StreamKnowledgeMonitor webStreamMonitor;
            if (context.getKnowledgeScheduler() != null && context.getTopicIndex() != null) {
                webStreamMonitor = new com.mkpro.knowledge.StreamKnowledgeMonitor(
                    context.getKnowledgeScheduler(), context.getTopicIndex(), null); // No LLM callback for web (avoid runner contention)
            } else {
                webStreamMonitor = null;
            }

            Runnable completeWebPostProcessing = () -> {
                boolean turnOk = !responseBuilder.toString().contains("Error executing") && !responseBuilder.toString().contains("FAILED");
                if (context.getCentralMemory() != null) context.getCentralMemory().completeActiveTurnTasks(turnOk);
                if (context.getEventBus() != null) {
                    context.getEventBus().emit(com.mkpro.events.MkProEvent.streamEnd());
                }

                // Stream knowledge monitor: end
                if (webStreamMonitor != null) webStreamMonitor.onStreamEnd();

                if (directMode) {
                    context.getAgentManager().recordDirectTurnInSession(
                        context.getCurrentSession(), finalLine, directTarget, responseBuilder.toString());
                }

                // Log response
                if (responseBuilder.length() > 0) {
                    String delegated = directMode ? directTarget : com.mkpro.agents.AgentManager.lastDelegatedAgent;
                    if (!directMode) {
                        String loggedResponse = responseBuilder.toString();
                        if (delegated != null) {
                            loggedResponse = ">> Delegating to " + delegated + "...\n" + loggedResponse;
                        }
                        context.getActionLogger().log("Coordinator", loggedResponse);
                    }

                    // Maker: observe turn result + record tool usage
                    if (context.getMakerEnabled() != null && context.getMakerEnabled().get() && context.getMakerLoop() != null) {
                        String agentUsed = delegated != null ? delegated : "Coordinator";
                        String response = responseBuilder.toString();
                        java.util.List<String> toolsDetected = new java.util.ArrayList<>(com.mkpro.agents.AgentManager.lastToolsUsed);
                        com.mkpro.agents.AgentManager.lastToolsUsed.clear();
                        if (toolsDetected.isEmpty()) {
                            if (response.contains("[Shell]") || response.contains("run_shell")) toolsDetected.add("shell");
                            if (response.contains("file_write") || response.contains("Saved") || response.contains("saved")) toolsDetected.add("file_write");
                            if (response.contains("file_read") || response.contains("[VectorSearch]")) toolsDetected.add("file_read");
                            if (response.contains("[FetchURL]")) toolsDetected.add("fetch_url");
                            if (response.contains("[Memory]")) toolsDetected.add("central_memory");
                            if (response.contains("[Index]")) toolsDetected.add("index_codebase");
                        }

                        boolean success = !response.contains("Error executing") && !response.contains("FAILED");
                        context.getMakerLoop().onTurnComplete(agentUsed, toolsDetected, success, response);

                        // Layer 2: record agent→tool transitions
                        if (!toolsDetected.isEmpty() && context.getMarkovRouter() != null) {
                            com.mkpro.routing.IntentClassifier.TaskCategory cat = context.getMakerLoop().getCurrentGoal() != null
                                ? context.getMakerLoop().getCurrentGoal().getCategory()
                                : com.mkpro.routing.IntentClassifier.TaskCategory.GENERAL;
                            context.getMarkovRouter().recordToolUsage(agentUsed, cat, toolsDetected);
                        }
                    }

                    com.mkpro.agents.AgentManager.lastDelegatedAgent = null;
                    com.mkpro.agents.AgentManager.lastToolsUsed.clear();
                }
            };

            if (directMode) {
                try {
                    context.getAgentManager().executeDirectDispatch(directTarget, finalLine, t -> {
                        if (firstChunk.compareAndSet(false, true)) {
                            if (context.getEventBus() != null) {
                                context.getEventBus().emit(com.mkpro.events.MkProEvent.streamStart(displayAgent, displayModel));
                            }
                        }
                        responseBuilder.append(t);
                        if (webStreamMonitor != null) webStreamMonitor.onChunk(t);
                        if (context.getEventBus() != null) {
                            context.getEventBus().emit(com.mkpro.events.MkProEvent.streamChunk(t));
                        }
                    });
                    completeWebPostProcessing.run();
                } catch (Exception err) {
                    com.mkpro.CentralMemory.activeTurnTaskIds.clear();
                    if (context.getEventBus() != null) {
                        context.getEventBus().emit(com.mkpro.events.MkProEvent.streamChunk("\n\n[Error: " + err.getMessage() + "]"));
                        context.getEventBus().emit(com.mkpro.events.MkProEvent.streamEnd());
                    }
                }
            } else {
                context.getRunner().runAsync(context.getCurrentSession().sessionKey(), message)
                    .blockingSubscribe(event -> {
                        event.content().ifPresent(content -> {
                            content.parts().ifPresent(parts -> {
                                for (com.google.genai.types.Part part : parts) {
                                    part.text().ifPresent(t -> {
                                        if (firstChunk.compareAndSet(false, true)) {
                                            // Check if delegation happened
                                            String delegated = com.mkpro.agents.AgentManager.lastDelegatedAgent;
                                            if (context.getEventBus() != null) {
                                                context.getEventBus().emit(com.mkpro.events.MkProEvent.streamStart(
                                                    delegated != null ? delegated : displayAgent, displayModel));
                                            }
                                        }
                                        responseBuilder.append(t);
                                        if (webStreamMonitor != null) webStreamMonitor.onChunk(t);
                                        if (context.getEventBus() != null) {
                                            context.getEventBus().emit(com.mkpro.events.MkProEvent.streamChunk(t));
                                        }
                                    });
                                }
                            });
                        });
                    }, error -> {
                        com.mkpro.CentralMemory.activeTurnTaskIds.clear();
                        if (context.getEventBus() != null) {
                            context.getEventBus().emit(com.mkpro.events.MkProEvent.streamChunk("\n\n[Error: " + error.getMessage() + "]"));
                            context.getEventBus().emit(com.mkpro.events.MkProEvent.streamEnd());
                        }
                    }, completeWebPostProcessing::run);
            }
        } catch (Exception e) {
            com.mkpro.CentralMemory.activeTurnTaskIds.clear();
            if (context.getWebChatServer() != null) {
                context.getWebChatServer().broadcastStreamChunk("\n\n[Error: " + e.getMessage() + "]");
                context.getWebChatServer().broadcastStreamEnd();
            }
        }
    }
}