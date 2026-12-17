package com.mkpro.ui;

import com.google.adk.events.Event;
import com.google.genai.types.Content;
import com.google.genai.types.Part;
import com.mkpro.core.MkProContext;
import com.mkpro.commands.CommandRegistry;
import org.jline.reader.UserInterruptException;
import org.jline.reader.EndOfFileException;

import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

import static com.mkpro.MkPro.*;

public class TerminalUI {
    private final MkProContext context;
    private final CommandRegistry registry;
    private volatile com.mkpro.knowledge.StreamKnowledgeMonitor streamKnowledgeMonitor;

    private static final DateTimeFormatter PROMPT_TIME_FORMATTER = DateTimeFormatter.ofPattern("HH:mm:ss");

    public TerminalUI(MkProContext context, CommandRegistry registry) {
        this.context = context;
        this.registry = registry;
    }

    public static Content buildUserMessageContent(String line) {
        com.mkpro.agents.AgentManager.currentTurnMediaParts.clear();
        java.util.List<Part> parts = new java.util.ArrayList<>();
        parts.add(Part.fromText(line));
        java.util.List<Part> localMedia = com.mkpro.tools.VisionTool.extractLocalMediaParts(line);
        if (!localMedia.isEmpty()) {
            parts.addAll(localMedia);
            com.mkpro.agents.AgentManager.currentTurnMediaParts.addAll(localMedia);
        }
        return Content.builder().role("user").parts(parts).build();
    }

    public static void start(MkProContext context, CommandRegistry registry) {
        new TerminalUI(context, registry).start();
    }

    public void start() {
        printBanner();

        String[] autoContHolder = {null}; // Set by Maker or Auto-Verify to auto-continue without user input
        int[] selfHealCount = {0};

        while (true) {
            String line = null;
            boolean isAutoContinue = false;
            try {
                // Auto-continue: if Maker or Auto-Verify set a continuation message, use it instead of prompting
                if (autoContHolder[0] != null) {
                    line = autoContHolder[0];
                    autoContHolder[0] = null;
                    isAutoContinue = true;
                    System.out.println(ANSI_PURPLE + "  [Auto-Continue] Running follow-up turn..." + ANSI_RESET);
                } else {
                    selfHealCount[0] = 0;
                    String timestamp = LocalTime.now().format(PROMPT_TIME_FORMATTER);
                    java.nio.file.Path cwdPath = java.nio.file.Paths.get("").toAbsolutePath();
                    String cwd;
                    if (cwdPath.getNameCount() <= 3) {
                        cwd = cwdPath.toString();
                    } else {
                        // Show last 2 segments: .../parent/current
                        cwd = ".../" + cwdPath.getName(cwdPath.getNameCount() - 2) + "/" + cwdPath.getFileName();
                    }
                    String prompt = "\n[" + timestamp + "] " + cwd + "> ";
                    line = context.getLineReader().readLine(prompt);
                }

                if (line == null) break;
                line = line.trim();
                if (line.isEmpty()) continue;

                if (registry.executeCommand(line, context)) {
                    // Command was handled
                } else {
                    // Fallback to Runner
                    if (context.getRunner() != null && context.getCurrentSession() != null) {
                        // Log user input for training data export
                        context.getActionLogger().log("USER", line);

                        if (context.getCentralMemory() != null && line.contains("@")) {
                            line = context.getCentralMemory().resolveNoteMentions(line);
                        }

                        // Fast-route / GeminiDecision evaluation prior to Coordinator turn
                        String routedAgent = null;
                        boolean useDirectSpecialistDispatch = false;
                        if (!isAutoContinue) {
                            if (com.mkpro.events.EditApprovalService.INSTANCE != null) {
                                com.mkpro.events.EditApprovalService.INSTANCE.startNewTurn();
                            }
                            com.mkpro.routing.FastRouteEvaluator.EvaluationResult eval = 
                                com.mkpro.routing.FastRouteEvaluator.evaluate(line, context);
                            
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
                                    com.mkpro.routing.IntentClassifier.TaskCategory category = intentClassifier.classify(line);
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
                        }

                        // Maker: track goal and inject stimulus
                        if (!isAutoContinue && context.getMakerEnabled().get() && context.getMakerLoop() != null) {
                            context.getMakerLoop().onUserInput(line);
                            String stimulus = context.getMakerLoop().generatePreTurnStimulus();
                            if (stimulus != null) {
                                line = line + "\n\n" + stimulus;
                            }
                            // If retrying, inject retry guidance
                            String retryStimulus = context.getMakerLoop().generateRetryStimulus();
                            if (retryStimulus != null) {
                                line = line + "\n\n" + retryStimulus;
                            }
                        }

                        com.google.genai.types.Content message = buildUserMessageContent(line);

                        AtomicBoolean isThinking = new AtomicBoolean(true);
                        AtomicBoolean firstChunkReceived = new AtomicBoolean(false);

                        // Resolve display info — show which agent is processing
                        com.mkpro.models.AgentConfig displayConfig = context.getAgentConfigs().get("Coordinator");
                        String displayAgent = "Coordinator";
                        String displayModel = displayConfig != null ? displayConfig.getModelName() : "llama3";
                        String displayProvider = displayConfig != null ? displayConfig.getProvider().name() : "OLLAMA";
                        
                        if (routedAgent != null) {
                            displayAgent = routedAgent;
                            com.mkpro.models.AgentConfig routedConfig = context.getAgentConfigs().get(displayAgent);
                            if (routedConfig != null) {
                                displayModel = routedConfig.getModelName();
                                displayProvider = routedConfig.getProvider().name();
                            }
                        }
                        String thinkingLabel = displayAgent + "[" + displayModel + "@" + displayProvider + "] ";
                        // Capture for lambda access
                        final String finalDisplayAgent = displayAgent;
                        final String finalDisplayModel = displayModel;

                        // Start spinner daemon thread with color transitions
                        Thread spinnerThread = new Thread(() -> {
                            String[] syms = {"⠋", "⠙", "⠹", "⠸", "⠼", "⠴", "⠦", "⠧", "⠇", "⠏"};
                            // Smooth color transition: blue → orange → white → blue...
                            // Using 256-color ANSI: blue(33), orange shades(214,208,202), white(255)
                            String[] colors = {
                                "\u001b[38;5;33m",  // blue
                                "\u001b[38;5;39m",  // light blue
                                "\u001b[38;5;45m",  // cyan-blue
                                "\u001b[38;5;81m",  // sky
                                "\u001b[38;5;117m", // pale blue
                                "\u001b[38;5;255m", // white
                                "\u001b[38;5;223m", // pale orange
                                "\u001b[38;5;216m", // light orange
                                "\u001b[38;5;214m", // orange
                                "\u001b[38;5;208m", // deep orange
                                "\u001b[38;5;202m", // red-orange
                                "\u001b[38;5;214m", // orange
                                "\u001b[38;5;223m", // pale orange
                                "\u001b[38;5;255m", // white
                                "\u001b[38;5;153m", // ice blue
                                "\u001b[38;5;111m", // medium blue
                            };
                            int spinnerIdx = 0;
                            int colorIdx = 0;
                            try {
                                org.jline.terminal.Terminal terminal = context.getLineReader().getTerminal();
                                while (isThinking.get() && !firstChunkReceived.get()) {
                                    String color = colors[colorIdx % colors.length];
                                    String sym = syms[spinnerIdx % syms.length];
                                    terminal.writer().print("\r" + color + sym + " " + thinkingLabel + ANSI_RESET);
                                    terminal.writer().flush();
                                    spinnerIdx++;
                                    colorIdx++;
                                    Thread.sleep(80);
                                }
                                // Clear the spinner line
                                terminal.writer().print("\r" + " ".repeat(thinkingLabel.length() + 4) + "\r");
                                terminal.writer().flush();
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                            } catch (Exception ignored) {
                                // Fallback to System.out
                                while (isThinking.get() && !firstChunkReceived.get()) {
                                    String color = colors[colorIdx % colors.length];
                                    String sym = syms[spinnerIdx % syms.length];
                                    System.out.print("\r" + color + sym + " " + thinkingLabel + ANSI_RESET);
                                    System.out.flush();
                                    spinnerIdx++;
                                    colorIdx++;
                                    try { Thread.sleep(80); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); break; }
                                }
                                System.out.print("\r" + " ".repeat(thinkingLabel.length() + 4) + "\r");
                                System.out.flush();
                            }
                        });
                        spinnerThread.setDaemon(true);
                        spinnerThread.start();

                        try {
                            final String finalLine = line;
                            long[] tokens = {0, 0, 0};
                            long startTime = System.currentTimeMillis();
                            
                            // Initialize/reset stream knowledge monitor
                            if (context.getKnowledgeScheduler() != null && context.getTopicIndex() != null) {
                                if (streamKnowledgeMonitor == null) {
                                    // Lazily create with LLM callback from MakerLoop
                                    java.util.function.Function<String, String> llmCb = null;
                                    if (context.getMakerLoop() != null) {
                                        // Reuse the Maker's llmCallback approach
                                        final com.mkpro.core.MkProContext ctx = context;
                                        llmCb = prompt -> {
                                            try {
                                                if (ctx.getRunner() == null || ctx.getCurrentSession() == null) return null;
                                                com.mkpro.knowledge.RequestKnowledgeTool.enterSchedulerContext();
                                                try {
                                                    com.google.genai.types.Content msg = com.google.genai.types.Content.fromParts(
                                                        new com.google.genai.types.Part[]{com.google.genai.types.Part.fromText(prompt)});
                                                    StringBuilder resp = new StringBuilder();
                                                    java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
                                                    ctx.getRunner().runAsync(ctx.getCurrentSession().sessionKey(), msg)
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
                                        };
                                    }
                                    streamKnowledgeMonitor = new com.mkpro.knowledge.StreamKnowledgeMonitor(
                                        context.getKnowledgeScheduler(), context.getTopicIndex(), llmCb);
                                } else {
                                    streamKnowledgeMonitor.reset();
                                }
                            }
                            StringBuilder responseBuilder = new StringBuilder();
                            final boolean directSpecialistMode = useDirectSpecialistDispatch && routedAgent != null;
                            final String directTargetAgent = routedAgent;

                            Runnable completeTurnPostProcessing = () -> {
                                boolean turnOk = !responseBuilder.toString().contains("Error executing") && !responseBuilder.toString().contains("FAILED");
                                if (context.getCentralMemory() != null) context.getCentralMemory().completeActiveTurnTasks(turnOk);
                                long duration = System.currentTimeMillis() - startTime;

                                // Web: stream end via event bus
                                if (context.getEventBus() != null) {
                                    context.getEventBus().emit(com.mkpro.events.MkProEvent.streamEnd());
                                }

                                // Stream knowledge monitor: end of stream
                                if (streamKnowledgeMonitor != null) {
                                    streamKnowledgeMonitor.onStreamEnd();
                                }

                                if (!directSpecialistMode) {
                                    // Coordinator turn stats (specialist stats are already saved inside executeSubAgent)
                                    String sessId = context.getCurrentSession() != null ? context.getCurrentSession().id() : "default-session";
                                    com.mkpro.models.AgentConfig coordConfig = context.getAgentConfigs().get("Coordinator");
                                    String providerStr = coordConfig != null ? coordConfig.getProvider().name() : "OLLAMA";
                                    String modelStr = coordConfig != null ? coordConfig.getModelName() : "llama3";

                                    com.mkpro.models.AgentStat stat = new com.mkpro.models.AgentStat(
                                        "Coordinator", providerStr, modelStr, duration, true,
                                        finalLine.length(), responseBuilder.length(),
                                        tokens[0], tokens[1], tokens[2], sessId
                                    );
                                    context.getCentralMemory().saveAgentStat(stat);

                                    if (responseBuilder.length() > 0) {
                                        String loggedResponse = responseBuilder.toString();
                                        String delegatedTo = com.mkpro.agents.AgentManager.lastDelegatedAgent;
                                        if (delegatedTo != null) {
                                            loggedResponse = ">> Delegating to " + delegatedTo + "...\n" + loggedResponse;
                                        }
                                        context.getActionLogger().log("Coordinator", loggedResponse);
                                    }
                                } else {
                                    // Sync directly-dispatched specialist turn into active session history for multi-turn continuity
                                    context.getAgentManager().recordDirectTurnInSession(
                                        context.getCurrentSession(), finalLine, directTargetAgent, responseBuilder.toString());
                                }

                                // Maker: observe turn result
                                if (context.getMakerEnabled().get() && context.getMakerLoop() != null) {
                                    String agentUsed = directSpecialistMode
                                        ? directTargetAgent
                                        : com.mkpro.agents.AgentManager.lastDelegatedAgent;
                                    if (agentUsed == null) agentUsed = "Coordinator";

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
                                    var makerAction = context.getMakerLoop().onTurnComplete(agentUsed, toolsDetected, success, response);

                                    if (!toolsDetected.isEmpty() && context.getMarkovRouter() != null) {
                                        com.mkpro.routing.IntentClassifier.TaskCategory cat = context.getMakerLoop().getCurrentGoal() != null
                                            ? context.getMakerLoop().getCurrentGoal().getCategory()
                                            : com.mkpro.routing.IntentClassifier.TaskCategory.GENERAL;
                                        context.getMarkovRouter().recordToolUsage(agentUsed, cat, toolsDetected);
                                    }

                                    com.mkpro.agents.AgentManager.lastDelegatedAgent = null;

                                    if ((makerAction == com.mkpro.routing.MarkovRouter.MakerAction.CONTINUE
                                        || makerAction == com.mkpro.routing.MarkovRouter.MakerAction.ESCALATE)
                                        && context.getMakerLoop().getCurrentGoal() != null
                                        && context.getMakerLoop().getCurrentGoal().getTurnCount() >= 1) {
                                        autoContHolder[0] = context.getMakerLoop().generateAutoContMessage();
                                    }
                                } else {
                                    com.mkpro.agents.AgentManager.lastDelegatedAgent = null;
                                    com.mkpro.agents.AgentManager.lastToolsUsed.clear();
                                }

                                // Self-Healing Auto-Verify Gate
                                if (context.isAutoVerify() && com.mkpro.events.EditApprovalService.INSTANCE != null) {
                                    java.util.Set<String> modifiedFiles = com.mkpro.events.EditApprovalService.INSTANCE.getCurrentTurnModifiedFiles();
                                    if (!modifiedFiles.isEmpty()) {
                                        com.mkpro.events.EditApprovalService.INSTANCE.clearTurnModifiedFiles();
                                        com.mkpro.events.AutoVerifyGate.VerifyResult verifyRes =
                                            com.mkpro.events.AutoVerifyGate.verifyFiles(context, modifiedFiles, false);
                                        if (verifyRes.ran() && !verifyRes.passed() && selfHealCount[0] < 1) {
                                            selfHealCount[0]++;
                                            System.out.println(ANSI_YELLOW + "  [Auto-Verify] Verification failed — triggering self-healing turn..." + ANSI_RESET);
                                            autoContHolder[0] = com.mkpro.events.AutoVerifyGate.buildSelfHealPrompt(verifyRes);
                                        }
                                    }
                                }
                            };

                            if (directSpecialistMode) {
                                try {
                                    context.getAgentManager().executeDirectDispatch(directTargetAgent, finalLine, text -> {
                                        isThinking.set(false);
                                        spinnerThread.interrupt();
                                        if (firstChunkReceived.compareAndSet(false, true)) {
                                            try {
                                                org.jline.terminal.Terminal terminal = context.getLineReader().getTerminal();
                                                terminal.writer().print("\r" + " ".repeat(20) + "\r");
                                                terminal.writer().flush();
                                            } catch (Exception ignored) {
                                                System.out.print("\r" + " ".repeat(20) + "\r");
                                                System.out.flush();
                                            }
                                            System.out.print(ANSI_LIGHT_ORANGE);
                                            if (context.getEventBus() != null) {
                                                context.getEventBus().emit(com.mkpro.events.MkProEvent.streamStart(finalDisplayAgent, finalDisplayModel));
                                            }
                                        }
                                        responseBuilder.append(text);
                                        System.out.print(text);
                                        System.out.flush();
                                        if (streamKnowledgeMonitor != null) {
                                            streamKnowledgeMonitor.onChunk(text);
                                        }
                                        if (context.getEventBus() != null) {
                                            context.getEventBus().emit(com.mkpro.events.MkProEvent.streamChunk(text));
                                        }
                                    });
                                    System.out.print(ANSI_RESET);
                                    System.out.println();
                                    completeTurnPostProcessing.run();
                                } catch (Exception err) {
                                    com.mkpro.CentralMemory.activeTurnTaskIds.clear();
                                    isThinking.set(false);
                                    spinnerThread.interrupt();
                                    System.err.println(ANSI_RESET + "\n[Error] " + err.getMessage());
                                }
                            } else {
                                context.getRunner().runAsync(context.getCurrentSession().sessionKey(), message)
                                    .blockingSubscribe(event -> {
                                        // Stop spinner upon receiving first response chunk
                                        isThinking.set(false);
                                        spinnerThread.interrupt();

                                        event.content().ifPresent(content -> {
                                            content.parts().ifPresent(parts -> {
                                                for (com.google.genai.types.Part part : parts) {
                                                    part.text().ifPresent(text -> {
                                                        if (firstChunkReceived.compareAndSet(false, true)) {
                                                            // First text chunk, clear spinner completely and set response color
                                                            try {
                                                                org.jline.terminal.Terminal terminal = context.getLineReader().getTerminal();
                                                                terminal.writer().print("\r" + " ".repeat(20) + "\r");
                                                                terminal.writer().flush();
                                                            } catch (Exception ignored) {
                                                                System.out.print("\r" + " ".repeat(20) + "\r");
                                                                System.out.flush();
                                                            }
                                                            System.out.print(ANSI_LIGHT_ORANGE);
                                                            // Web: stream start via event bus
                                                            if (context.getEventBus() != null) {
                                                                context.getEventBus().emit(com.mkpro.events.MkProEvent.streamStart(finalDisplayAgent, finalDisplayModel));
                                                            }
                                                        }
                                                        responseBuilder.append(text);
                                                        System.out.print(text);
                                                        System.out.flush();
                                                        // Stream knowledge monitor: feed chunk
                                                        if (streamKnowledgeMonitor != null) {
                                                            streamKnowledgeMonitor.onChunk(text);
                                                        }
                                                        // Web: stream chunk via event bus
                                                        if (context.getEventBus() != null) {
                                                            context.getEventBus().emit(com.mkpro.events.MkProEvent.streamChunk(text));
                                                        }
                                                    });
                                                }
                                            });
                                        });

                                        // Capture tokens
                                        event.usageMetadata().ifPresent(u -> {
                                            tokens[0] = u.promptTokenCount().orElse(0);
                                            tokens[1] = u.candidatesTokenCount().orElse(0);
                                            tokens[2] = u.totalTokenCount().orElse(0);
                                        });

                                        if (Boolean.FALSE.equals(event.partial().orElse(null))) {
                                            System.out.print(ANSI_RESET);
                                            System.out.println();
                                        }
                                    }, error -> {
                                        com.mkpro.CentralMemory.activeTurnTaskIds.clear();
                                        isThinking.set(false);
                                        spinnerThread.interrupt();
                                        System.err.println(ANSI_RESET + "\n[Error] " + error.getMessage());
                                    }, completeTurnPostProcessing::run);
                            }
                        } finally {
                            com.mkpro.agents.AgentManager.currentTurnMediaParts.clear();
                            isThinking.set(false);
                            spinnerThread.interrupt();
                            System.out.print(ANSI_RESET);
                            System.out.flush();
                        }
                    } else {
                        System.out.println(ANSI_YELLOW + "No runner or session initialized. Input ignored." + ANSI_RESET);
                    }
                }

            } catch (UserInterruptException e) {
                System.out.print(ANSI_RESET);
                System.out.flush();
            } catch (EndOfFileException e) {
                System.out.print(ANSI_RESET);
                System.out.flush();
                break;
            } catch (Exception e) {
                System.err.println(ANSI_RED + "Error: " + e.getMessage() + ANSI_RESET);
                if (context.isVerbose()) {
                    e.printStackTrace();
                }
            }
        }
    }

    private void printBanner() {
        String username = System.getProperty("user.name");
        String date = java.time.format.DateTimeFormatter.ofPattern("EEE MMM dd, yyyy").format(java.time.LocalDate.now());

        String[] logoLines = {
            "  ███╗   ███╗██╗  ██╗██████╗ ██████╗  ██████╗ ",
            "  ████╗ ████║██║ ██╔╝██╔══██╗██╔══██╗██╔═══██╗",
            "  ██╔████╔██║█████╔╝ ██████╔╝██████╔╝██║   ██║",
            "  ██║╚██╔╝██║██╔═██╗ ██╔═══╝ ██╔══██╗██║   ██║",
            "  ██║ ╚═╝ ██║██║  ██╗██║     ██║  ██║██║   ██║",
            "  ██║     ██║██║  ██╗██║     ██║  ██║╚██████╔╝",
            "  ╚═╝     ╚═╝╚═╝  ╚═╝╚═╝     ╚═╝  ╚═╝ ╚═════╝ ",
            "                                              "
        };

        System.out.println("");
        
        // Find the maximum length of the logo lines
        int maxLength = 0;
        for (String line : logoLines) {
            if (line.length() > maxLength) {
                maxLength = line.length();
            }
        }

        // Horizontal reveal animation for the logo
        for (int col = 1; col <= maxLength; col++) {
            // Move cursor up by the number of lines to overwrite them
            if (col > 1) {
                System.out.print("\033[" + logoLines.length + "A");
            }
            
            for (String line : logoLines) {
                int endIdx = Math.min(col, line.length());
                String visiblePart = line.substring(0, endIdx);
                // Print the visible part with color, then clear to the end of the line
                System.out.println(ANSI_LIGHT_PURPLE + ANSI_BOLD + visiblePart + ANSI_RESET + "\033[K");
            }
            
            try {
                Thread.sleep(15); // 15ms per column for a fast horizontal sweep
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        System.out.println();
        
        // Symmetrical REDBUS ASCII block with bright white background (107) and bold bright red text (1;91)
                String[] redBusLines = {
            "                       ██╗██████╗                      ",
            " ██████╗ ██████╗  ███████║██╔══██╗██╗   ██╗███████╗    ",
            " ██╔══██╗██╔═══██╗██╔══██║██████╔╝██║   ██║██╔════╝    ",
            " ██║  ╚═╝███████╔╝██║  ██║██╔══██╗██║   ██║╚██████╗    ",
            " ██║     ██╔════╝ ╚██████║██████╔╝╚██████╔╝╚════██║    ",
            " ╚═╝     ╚██████╗  ╚═════╝╚═════╝  ╚═════╝ ███████╔╝   "
        };
        
        String ANSI_RED_ON_WHITE = "\u001b[1;91;107m";
        for (String line : redBusLines) {
            System.out.println(ANSI_RED_ON_WHITE + line + ANSI_RESET);
        }

        System.out.println(ANSI_WHITE + "  Built by " + ANSI_RED + ANSI_BOLD + "redBus" + ANSI_RESET + ANSI_WHITE + " Engineering " + ANSI_RESET);
        System.out.println();

        // Animate the info text typing effect horizontally (character by character)
        String[] infoLines = {
            ANSI_WHITE + "  Logged in as: " + ANSI_CYAN + username + ANSI_RESET,
            ANSI_WHITE + "  Today's Date: " + ANSI_LIGHT_PURPLE + date + ANSI_RESET,
            "",
            ANSI_WHITE + "  Tips for getting started:" + ANSI_RESET,
            ANSI_WHITE + "  1. Ask questions, edit files, or run commands." + ANSI_RESET,
            ANSI_WHITE + "  2. Be specific for the best results." + ANSI_RESET,
            ANSI_WHITE + "  3. " + ANSI_CYAN + "/help" + ANSI_WHITE + " for more information." + ANSI_RESET
        };

        for (String line : infoLines) {
            if (line.isEmpty()) {
                System.out.println();
                continue;
            }
            
            boolean inAnsi = false;
            for (int i = 0; i < line.length(); i++) {
                char c = line.charAt(i);
                System.out.print(c);
                
                if (c == '\033') {
                    inAnsi = true;
                }
                if (inAnsi && c == 'm') {
                    inAnsi = false;
                }
                
                if (!inAnsi) {
                    System.out.flush();
                    try {
                        Thread.sleep(5); // 5ms per character
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
            }
            System.out.println();
        }
        System.out.println("");
    }

    private void handleMakerLoop() {
        System.out.println(ANSI_PURPLE + "[Maker] Logic active..." + ANSI_RESET);
        context.getMakerEnabled().set(false);
    }
}
