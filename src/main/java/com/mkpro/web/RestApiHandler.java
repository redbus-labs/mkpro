package com.mkpro.web;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.mkpro.models.AgentConfig;
import com.mkpro.models.Provider;
import com.mkpro.models.notes.TaskItem;
import com.mkpro.models.notes.NoteItem;
import com.mkpro.config.ModelRegistry;
import com.mkpro.commands.impl.OllamaCommand;
import com.mkpro.commands.impl.VllmCommand;
import com.mkpro.security.PathValidator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import com.sun.net.httpserver.HttpExchange;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

/**
 * Handles all REST API routes for the mkpro web server.
 * Extracted from WebChatServer to separate concerns.
 */
class RestApiHandler {

    private static final Logger logger = LoggerFactory.getLogger(RestApiHandler.class);
    private static final ObjectMapper mapper = new ObjectMapper();

    private static final Set<String> EXCLUDED_DIRS = Set.of(
        "target", ".git", "node_modules", ".mkpro", "build", "out", ".idea", ".vscode", ".gradle", ".cache"
    );

    private final com.mkpro.core.MkProContext mkproContext;
    private final com.mkpro.knowledge.KnowledgeStore knowledgeStore;
    private final com.mkpro.knowledge.TopicIndex topicIndex;
    private final com.mkpro.commands.CommandRegistry commandRegistry;
    private final com.mkpro.CentralMemory centralMemory;
    private final WebChatServer webChatServer;

    RestApiHandler(com.mkpro.core.MkProContext mkproContext,
                   com.mkpro.knowledge.KnowledgeStore knowledgeStore,
                   com.mkpro.knowledge.TopicIndex topicIndex,
                   com.mkpro.commands.CommandRegistry commandRegistry,
                   com.mkpro.CentralMemory centralMemory,
                   WebChatServer webChatServer) {
        this.mkproContext = mkproContext;
        this.knowledgeStore = knowledgeStore;
        this.topicIndex = topicIndex;
        this.commandRegistry = commandRegistry;
        this.centralMemory = centralMemory;
        this.webChatServer = webChatServer;
    }

    /**
     * Handle an API route. Returns true if the path was handled, false otherwise.
     */
    boolean handle(HttpExchange exchange, String path) throws IOException {
        switch (path) {
            case "/api/db":
                serveDbApi(exchange); return true;
            case "/api/knowledge":
                serveKnowledgeApi(exchange); return true;
            case "/api/knowledge/topics":
                handleKnowledgeTopicsApi(exchange); return true;
            case "/api/chat":
                handleChatApi(exchange); return true;
            case "/api/chat/stream":
                handleChatStreamApi(exchange); return true;
            case "/api/command":
                handleCommandApi(exchange); return true;
            case "/api/status":
                handleStatusApi(exchange); return true;
            case "/api/telemetry":
                serveTelemetry(exchange); return true;
            case "/api/agents":
                handleAgentsApi(exchange); return true;
            case "/api/edit/approve":
                handleEditApproveApi(exchange); return true;
            case "/api/edit/reject":
                handleEditRejectApi(exchange); return true;
            case "/api/edit/pending":
                handleEditPendingApi(exchange); return true;
            case "/api/edit/turn-summary":
                handleEditTurnSummaryApi(exchange); return true;
            case "/api/edit/revert":
                handleEditRevertApi(exchange); return true;
            case "/api/edit/revert-turn":
                handleEditRevertTurnApi(exchange); return true;
            case "/api/verify":
                handleVerifyApi(exchange); return true;
            case "/api/git/branch":
                handleGitBranchApi(exchange); return true;
            case "/api/git/switch":
                handleGitSwitchApi(exchange); return true;
            case "/api/models":
                handleModelsApi(exchange); return true;
            case "/api/teams":
                handleTeamsApi(exchange); return true;
            case "/api/goals":
                handleGoalsApi(exchange); return true;
            case "/api/sessions": handleSessionsApi(exchange); return true; case "/api/sessions/switch": handleSessionSwitchApi(exchange); return true; case "/api/sessions/rename": handleSessionRenameApi(exchange); return true; case "/api/sessions/delete": handleSessionDeleteApi(exchange); return true; case "/api/sessions/new":
                handleNewSessionApi(exchange); return true;
            case "/api/ssh/connect":
                handleSshConnectApi(exchange); return true;
            case "/api/ssh/disconnect":
                handleSshDisconnectApi(exchange); return true;
            case "/api/ssh/status":
                handleSshStatusApi(exchange); return true;
            case "/api/sandboxes":
                handleSandboxesApi(exchange, path); return true;
            case "/api/computer/status":
            case "/api/computer/init":
            case "/api/computer/screenshot":
            case "/api/computer/action":
            case "/api/computer/stop":
            case "/api/computer/resume":
            case "/api/computer/control":
            case "/api/computer/windows":
            case "/api/computer/inspect":
            case "/api/computer/macros":
            case "/api/computer/approve":
            case "/api/computer/reject":
                handleComputerApi(exchange, path, exchange.getRequestMethod()); return true;
            case "/api/tasks":
                handleTasksApi(exchange); return true;
            case "/api/notes":
                handleNotesApi(exchange); return true;
            case "/api/config/state":
                handleConfigStateApi(exchange); return true;
            case "/api/config/server-models":
                handleConfigServerModelsApi(exchange); return true;
            case "/api/config/agent":
                handleConfigAgentApi(exchange); return true;
            case "/api/config/reset":
                handleConfigResetApi(exchange); return true;
            case "/api/config/servers":
                handleConfigServersApi(exchange); return true;
            case "/api/mq/status":
                handleMqStatusApi(exchange); return true;
            case "/api/mq/control":
                handleMqControlApi(exchange); return true;
            case "/api/mq/send":
                handleMqSendApi(exchange); return true;
            case "/api/mq/results":
                handleMqResultsApi(exchange); return true;
            case "/api/mq/schedules":
                handleMqSchedules(exchange); return true;
            default:
                // Prefix-based routes
                if (path.startsWith("/api/db/")) {
                    serveDbApi(exchange); return true;
                } else if (path.startsWith("/api/tasks/")) {
                    handleTasksWithIdApi(exchange, path); return true;
                } else if (path.startsWith("/api/notes/")) {
                    handleNotesWithIdApi(exchange, path); return true;
                } else if (path.startsWith("/api/knowledge/search")) {
                    serveKnowledgeSearchApi(exchange); return true;
                } else if (path.startsWith("/api/files")) {
                    serveFilesApi(exchange); return true;
                } else if (path.equals("/api/file") || path.startsWith("/api/file-content")) {
                    serveFileContentApi(exchange); return true;
                } else if (path.startsWith("/api/file-raw")) {
                    serveFileRawApi(exchange); return true;
                } else if (path.startsWith("/api/history")) {
                    handleHistoryApi(exchange); return true;
                } else if (path.startsWith("/api/sandboxes/")) {
                    handleSandboxesApi(exchange, path); return true;
                } else if (path.startsWith("/api/computer")) {
                    handleComputerApi(exchange, path, exchange.getRequestMethod()); return true;
                }
                return false;
        }
    }

    // ========================================================================
    // JSON response helpers
    // ========================================================================

    private void sendJsonResponse(HttpExchange exchange, int code, Object data) throws IOException {
        String json = mapper.writeValueAsString(data);
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=UTF-8");
        exchange.getResponseHeaders().set("Access-Control-Allow-Origin", "*");
        exchange.sendResponseHeaders(code, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) { os.write(bytes); }
    }

    private void sendJsonError(HttpExchange exchange, int code, String message) throws IOException {
        sendJsonResponse(exchange, code, Map.of("error", message != null ? message : "Unknown error"));
    }

    // ========================================================================
    // Git helpers
    // ========================================================================

    private static String getGitBranch() {
        try {
            Process p = new ProcessBuilder("git", "rev-parse", "--abbrev-ref", "HEAD").start();
            try (java.io.BufferedReader br = new java.io.BufferedReader(new java.io.InputStreamReader(p.getInputStream()))) {
                String branch = br.readLine();
                p.waitFor(3, TimeUnit.SECONDS);
                return branch != null ? branch.trim() : "unknown";
            }
        } catch (Exception e) {
            return "unknown";
        }
    }

    /**
     * Parse a log entry like "[2026-07-22T12:00:00.123] USER: hello world"
     * into {role, text, timestamp}.
     */
    private Map<String, String> parseLogEntry(String entry) {
        if (entry == null || entry.length() < 5) return null;

        try {
            int closeBracket = entry.indexOf(']');
            if (closeBracket < 0) return null;

            String timestamp = entry.substring(1, closeBracket);
            String rest = entry.substring(closeBracket + 2);

            int colonIdx = rest.indexOf(':');
            if (colonIdx < 0) return null;

            String role = rest.substring(0, colonIdx).trim();
            String text = rest.substring(colonIdx + 1).trim();

            if (text.isEmpty()) return null;

            Map<String, String> msg = new LinkedHashMap<>();
            msg.put("role", role);
            msg.put("text", text);
            msg.put("timestamp", timestamp);
            return msg;
        } catch (Exception e) {
            return null;
        }
    }


    // ========================================================================
    // Chat API handlers
    // ========================================================================

    /**
     * POST /api/chat — Synchronous chat. Send message, get full response.
     */
    private void handleChatApi(HttpExchange exchange) throws IOException {
        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            exchange.sendResponseHeaders(405, -1);
            exchange.close();
            return;
        }

        if (mkproContext == null || mkproContext.getRunner() == null || mkproContext.getCurrentSession() == null) {
            sendJsonError(exchange, 503, "Runner not available");
            return;
        }

        try {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            JsonNode req = mapper.readTree(body);
            String message = req.has("message") ? req.get("message").asText() : "";

            if (message.isBlank()) {
                sendJsonError(exchange, 400, "message field required");
                return;
            }

            // Process attachments
            if (req.has("attachments") && req.get("attachments").isArray()) {
                StringBuilder contextBuilder = new StringBuilder();
                for (JsonNode att : req.get("attachments")) {
                    String name = att.has("name") ? att.get("name").asText() : "file";
                    String content = att.has("content") ? att.get("content").asText() : "";
                    contextBuilder.append("--- File: ").append(name).append(" ---\n");
                    if (content.length() > 10000) {
                        contextBuilder.append(content, 0, 10000).append("\n... [truncated]\n");
                    } else {
                        contextBuilder.append(content);
                    }
                    contextBuilder.append("\n--- End: ").append(name).append(" ---\n\n");
                }
                message = contextBuilder + message;
            }

            if (com.mkpro.events.EditApprovalService.INSTANCE != null) {
                com.mkpro.events.EditApprovalService.INSTANCE.startNewTurn();
            }

            long startTime = System.currentTimeMillis();
            final String finalMessage = message;
            com.mkpro.models.AgentConfig coordConfig = mkproContext.getAgentConfigs() != null
                ? mkproContext.getAgentConfigs().get("Coordinator") : null;
            String providerStr = coordConfig != null && coordConfig.getProvider() != null ? coordConfig.getProvider().name() : "OLLAMA";
            String modelStr = coordConfig != null && coordConfig.getModelName() != null ? coordConfig.getModelName() : "llama3";
            String sessId = mkproContext.getCurrentSession().id() != null ? mkproContext.getCurrentSession().id() : "default-session";

            com.mkpro.routing.FastRouteEvaluator.EvaluationResult eval =
                com.mkpro.routing.FastRouteEvaluator.evaluate(message, mkproContext);
            boolean useDirectDispatch = eval.shouldDirectDispatch && eval.targetAgent != null
                && mkproContext.getAgentManager() != null;

            StringBuilder responseText = new StringBuilder();
            long[] tokens = {0, 0, 0};
            AtomicReference<String> errorRef = new AtomicReference<>();

            if (useDirectDispatch) {
                try {
                    if (mkproContext.getMarkovRouter() != null && eval.category != null) {
                        mkproContext.getMarkovRouter().recordTransition(eval.category, null, eval.targetAgent);
                    }
                    String directOut = mkproContext.getAgentManager().executeDirectDispatch(eval.targetAgent, message, null);
                    if (directOut != null) {
                        responseText.append(directOut);
                    }
                    mkproContext.getAgentManager().recordDirectTurnInSession(
                        mkproContext.getCurrentSession(), message, eval.targetAgent, responseText.toString());
                } catch (Exception ex) {
                    errorRef.set(ex.getMessage());
                }
            } else {
                com.google.genai.types.Content content = com.google.genai.types.Content.fromParts(
                    new com.google.genai.types.Part[]{com.google.genai.types.Part.fromText(message)});
                CountDownLatch latch = new CountDownLatch(1);

                mkproContext.getRunner().runAsync(mkproContext.getCurrentSession().sessionKey(), content)
                    .blockingSubscribe(
                        event -> {
                            event.content().ifPresent(c -> {
                                c.parts().ifPresent(parts -> {
                                    for (com.google.genai.types.Part part : parts) {
                                        part.text().ifPresent(responseText::append);
                                    }
                                });
                            });
                            event.usageMetadata().ifPresent(u -> {
                                tokens[0] = u.promptTokenCount().orElse(0);
                                tokens[1] = u.candidatesTokenCount().orElse(0);
                                tokens[2] = u.totalTokenCount().orElse(0);
                            });
                        },
                        error -> { errorRef.set(error.getMessage()); latch.countDown(); },
                        latch::countDown
                    );

                latch.await(120, TimeUnit.SECONDS);
            }

            long duration = System.currentTimeMillis() - startTime;
            com.mkpro.CentralMemory cm = resolveCm();

            if (errorRef.get() != null) {
                if (!useDirectDispatch && cm != null) {
                    cm.saveAgentStat(new com.mkpro.models.AgentStat(
                        "Coordinator", providerStr, modelStr, duration, false,
                        finalMessage.length(), responseText.length(), tokens[0], tokens[1], tokens[2], sessId
                    ));
                }
                sendJsonError(exchange, 500, errorRef.get());
                return;
            }

            boolean turnOk = !responseText.toString().contains("Error executing") && !responseText.toString().contains("FAILED");
            if (!useDirectDispatch && cm != null) {
                cm.saveAgentStat(new com.mkpro.models.AgentStat(
                    "Coordinator", providerStr, modelStr, duration, turnOk,
                    finalMessage.length(), responseText.length(), tokens[0], tokens[1], tokens[2], sessId
                ));
            }

            // Self-Healing Auto-Verify Gate
            if (mkproContext.isAutoVerify() && com.mkpro.events.EditApprovalService.INSTANCE != null) {
                Set<String> modifiedFiles = com.mkpro.events.EditApprovalService.INSTANCE.getCurrentTurnModifiedFiles();
                if (!modifiedFiles.isEmpty()) {
                    com.mkpro.events.EditApprovalService.INSTANCE.clearTurnModifiedFiles();
                    com.mkpro.events.AutoVerifyGate.VerifyResult verifyRes =
                        com.mkpro.events.AutoVerifyGate.verifyFiles(mkproContext, modifiedFiles, false);
                    if (verifyRes.ran() && !verifyRes.passed()) {
                        String healPrompt = com.mkpro.events.AutoVerifyGate.buildSelfHealPrompt(verifyRes);
                        com.google.genai.types.Content healContent = com.google.genai.types.Content.fromParts(
                            new com.google.genai.types.Part[]{com.google.genai.types.Part.fromText(healPrompt)});
                        StringBuilder healText = new StringBuilder();
                        long healStart = System.currentTimeMillis();
                        long[] healTokens = {0, 0, 0};
                        CountDownLatch healLatch = new CountDownLatch(1);
                        mkproContext.getRunner().runAsync(mkproContext.getCurrentSession().sessionKey(), healContent)
                            .blockingSubscribe(
                                ev -> {
                                    ev.content().ifPresent(c -> c.parts().ifPresent(parts -> {
                                        for (com.google.genai.types.Part part : parts) {
                                            part.text().ifPresent(healText::append);
                                        }
                                    }));
                                    ev.usageMetadata().ifPresent(u -> {
                                        healTokens[0] = u.promptTokenCount().orElse(0);
                                        healTokens[1] = u.candidatesTokenCount().orElse(0);
                                        healTokens[2] = u.totalTokenCount().orElse(0);
                                    });
                                },
                                err -> healLatch.countDown(),
                                healLatch::countDown
                            );
                        healLatch.await(120, TimeUnit.SECONDS);
                        if (healText.length() > 0) {
                            responseText.append("\n\n").append(healText);
                        }
                        if (cm != null) {
                            cm.saveAgentStat(new com.mkpro.models.AgentStat(
                                "Coordinator", providerStr, modelStr, System.currentTimeMillis() - healStart, true,
                                healPrompt.length(), healText.length(), healTokens[0], healTokens[1], healTokens[2], sessId
                            ));
                        }
                        Set<String> postHealFiles = com.mkpro.events.EditApprovalService.INSTANCE.getCurrentTurnModifiedFiles();
                        if (!postHealFiles.isEmpty()) {
                            com.mkpro.events.EditApprovalService.INSTANCE.clearTurnModifiedFiles();
                            com.mkpro.events.AutoVerifyGate.verifyFiles(mkproContext, postHealFiles, false);
                        }
                        duration = System.currentTimeMillis() - startTime;
                    }
                }
            }

            String agent = com.mkpro.agents.AgentManager.lastDelegatedAgent;
            com.mkpro.agents.AgentManager.lastDelegatedAgent = null;

            Map<String, Object> response = new LinkedHashMap<>();
            response.put("agent", agent != null ? agent : "Coordinator");
            response.put("response", responseText.toString());
            response.put("duration_ms", duration);

            sendJsonResponse(exchange, 200, response);

        } catch (Exception e) {
            sendJsonError(exchange, 500, e.getMessage());
        }
    }

    /**
     * POST /api/chat/stream — SSE streaming chat.
     */
    private void handleChatStreamApi(HttpExchange exchange) throws IOException {
        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            exchange.sendResponseHeaders(405, -1);
            exchange.close();
            return;
        }

        if (mkproContext == null || mkproContext.getRunner() == null || mkproContext.getCurrentSession() == null) {
            sendJsonError(exchange, 503, "Runner not available");
            return;
        }

        try {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            JsonNode req = mapper.readTree(body);
            String message = req.has("message") ? req.get("message").asText() : "";

            if (message.isBlank()) {
                sendJsonError(exchange, 400, "message field required");
                return;
            }

            if (com.mkpro.events.EditApprovalService.INSTANCE != null) {
                com.mkpro.events.EditApprovalService.INSTANCE.startNewTurn();
            }

            // Set SSE headers
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream; charset=UTF-8");
            exchange.getResponseHeaders().set("Cache-Control", "no-cache");
            exchange.getResponseHeaders().set("Connection", "keep-alive");
            exchange.getResponseHeaders().set("Access-Control-Allow-Origin", "*");
            exchange.sendResponseHeaders(200, 0); // chunked

            OutputStream os = exchange.getResponseBody();

            long startTime = System.currentTimeMillis();
            final String finalMessage = message;
            com.mkpro.models.AgentConfig coordConfig = mkproContext.getAgentConfigs() != null
                ? mkproContext.getAgentConfigs().get("Coordinator") : null;
            String providerStr = coordConfig != null && coordConfig.getProvider() != null ? coordConfig.getProvider().name() : "OLLAMA";
            String modelStr = coordConfig != null && coordConfig.getModelName() != null ? coordConfig.getModelName() : "llama3";
            String sessId = mkproContext.getCurrentSession().id() != null ? mkproContext.getCurrentSession().id() : "default-session";

            com.mkpro.routing.FastRouteEvaluator.EvaluationResult streamEval =
                com.mkpro.routing.FastRouteEvaluator.evaluate(message, mkproContext);
            boolean useDirectStream = streamEval.shouldDirectDispatch && streamEval.targetAgent != null
                && mkproContext.getAgentManager() != null;

            AtomicBoolean first = new AtomicBoolean(true);
            StringBuilder responseBuilder = new StringBuilder();
            long[] tokens = {0, 0, 0};

            if (useDirectStream) {
                try {
                    if (mkproContext.getMarkovRouter() != null && streamEval.category != null) {
                        mkproContext.getMarkovRouter().recordTransition(streamEval.category, null, streamEval.targetAgent);
                    }
                    final String targetAgent = streamEval.targetAgent;
                    mkproContext.getAgentManager().executeDirectDispatch(targetAgent, message, text -> {
                        responseBuilder.append(text);
                        try {
                            if (first.compareAndSet(true, false)) {
                                String startEvent = "data: " + mapper.writeValueAsString(
                                    Map.of("type", "stream_start", "agent", targetAgent)) + "\n\n";
                                os.write(startEvent.getBytes(StandardCharsets.UTF_8));
                                os.flush();
                            }
                            String chunkEvent = "data: " + mapper.writeValueAsString(
                                Map.of("type", "chunk", "text", text)) + "\n\n";
                            os.write(chunkEvent.getBytes(StandardCharsets.UTF_8));
                            os.flush();
                        } catch (IOException ignored) {}
                    });
                    mkproContext.getAgentManager().recordDirectTurnInSession(
                        mkproContext.getCurrentSession(), message, targetAgent, responseBuilder.toString());
                    com.mkpro.agents.AgentManager.lastDelegatedAgent = null;
                    String endEvent = "data: " + mapper.writeValueAsString(
                        Map.of("type", "stream_end")) + "\n\n";
                    os.write(endEvent.getBytes(StandardCharsets.UTF_8));
                    os.flush();
                    os.close();
                } catch (Exception err) {
                    try {
                        String errEvent = "data: " + mapper.writeValueAsString(
                            Map.of("type", "error", "message", err.getMessage() != null ? err.getMessage() : "Direct dispatch error")) + "\n\n";
                        os.write(errEvent.getBytes(StandardCharsets.UTF_8));
                        os.flush();
                        os.close();
                    } catch (IOException ignored) {}
                }
                return;
            }

            com.google.genai.types.Content content = com.google.genai.types.Content.fromParts(
                new com.google.genai.types.Part[]{com.google.genai.types.Part.fromText(message)});

            mkproContext.getRunner().runAsync(mkproContext.getCurrentSession().sessionKey(), content)
                .blockingSubscribe(
                    event -> {
                        event.content().ifPresent(c -> {
                            c.parts().ifPresent(parts -> {
                                for (com.google.genai.types.Part part : parts) {
                                    part.text().ifPresent(text -> {
                                        responseBuilder.append(text);
                                        try {
                                            if (first.compareAndSet(true, false)) {
                                                String agent = com.mkpro.agents.AgentManager.lastDelegatedAgent;
                                                String startEvent = "data: " + mapper.writeValueAsString(
                                                    Map.of("type", "stream_start", "agent", agent != null ? agent : "Coordinator")) + "\n\n";
                                                os.write(startEvent.getBytes(StandardCharsets.UTF_8));
                                                os.flush();
                                            }
                                            String chunkEvent = "data: " + mapper.writeValueAsString(
                                                Map.of("type", "chunk", "text", text)) + "\n\n";
                                            os.write(chunkEvent.getBytes(StandardCharsets.UTF_8));
                                            os.flush();
                                        } catch (IOException ignored) {}
                                    });
                                }
                            });
                        });
                        event.usageMetadata().ifPresent(u -> {
                            tokens[0] = u.promptTokenCount().orElse(0);
                            tokens[1] = u.candidatesTokenCount().orElse(0);
                            tokens[2] = u.totalTokenCount().orElse(0);
                        });
                    },
                    error -> {
                        long duration = System.currentTimeMillis() - startTime;
                        com.mkpro.CentralMemory cm = resolveCm();
                        if (cm != null) {
                            cm.saveAgentStat(new com.mkpro.models.AgentStat(
                                "Coordinator", providerStr, modelStr, duration, false,
                                finalMessage.length(), responseBuilder.length(), tokens[0], tokens[1], tokens[2], sessId
                            ));
                        }
                        try {
                            String errEvent = "data: " + mapper.writeValueAsString(
                                Map.of("type", "error", "message", error.getMessage())) + "\n\n";
                            os.write(errEvent.getBytes(StandardCharsets.UTF_8));
                            os.flush();
                            os.close();
                        } catch (IOException ignored) {}
                    },
                    () -> {
                        long duration = System.currentTimeMillis() - startTime;
                        boolean turnOk = !responseBuilder.toString().contains("Error executing") && !responseBuilder.toString().contains("FAILED");
                        com.mkpro.CentralMemory cm = resolveCm();
                        if (cm != null) {
                            cm.saveAgentStat(new com.mkpro.models.AgentStat(
                                "Coordinator", providerStr, modelStr, duration, turnOk,
                                finalMessage.length(), responseBuilder.length(), tokens[0], tokens[1], tokens[2], sessId
                            ));
                        }

                        // Self-Healing Auto-Verify Gate
                        if (mkproContext.isAutoVerify() && com.mkpro.events.EditApprovalService.INSTANCE != null) {
                            Set<String> modifiedFiles = com.mkpro.events.EditApprovalService.INSTANCE.getCurrentTurnModifiedFiles();
                            if (!modifiedFiles.isEmpty()) {
                                com.mkpro.events.EditApprovalService.INSTANCE.clearTurnModifiedFiles();
                                com.mkpro.events.AutoVerifyGate.VerifyResult verifyRes =
                                    com.mkpro.events.AutoVerifyGate.verifyFiles(mkproContext, modifiedFiles, false);
                                if (verifyRes.ran() && !verifyRes.passed()) {
                                    String healPrompt = com.mkpro.events.AutoVerifyGate.buildSelfHealPrompt(verifyRes);
                                    com.google.genai.types.Content healContent = com.google.genai.types.Content.fromParts(
                                        new com.google.genai.types.Part[]{com.google.genai.types.Part.fromText(healPrompt)});
                                    StringBuilder healBuilder = new StringBuilder();
                                    long healStart = System.currentTimeMillis();
                                    long[] healTokens = {0, 0, 0};
                                    mkproContext.getRunner().runAsync(mkproContext.getCurrentSession().sessionKey(), healContent)
                                        .blockingSubscribe(
                                            ev -> {
                                                ev.content().ifPresent(c -> c.parts().ifPresent(parts -> {
                                                    for (com.google.genai.types.Part part : parts) {
                                                        part.text().ifPresent(text -> {
                                                            healBuilder.append(text);
                                                            try {
                                                                String chunkEvent = "data: " + mapper.writeValueAsString(
                                                                    Map.of("type", "chunk", "text", text)) + "\n\n";
                                                                os.write(chunkEvent.getBytes(StandardCharsets.UTF_8));
                                                                os.flush();
                                                            } catch (IOException ignored) {}
                                                        });
                                                    }
                                                }));
                                                ev.usageMetadata().ifPresent(u -> {
                                                    healTokens[0] = u.promptTokenCount().orElse(0);
                                                    healTokens[1] = u.candidatesTokenCount().orElse(0);
                                                    healTokens[2] = u.totalTokenCount().orElse(0);
                                                });
                                            },
                                            err -> {},
                                            () -> {}
                                        );
                                    if (cm != null) {
                                        cm.saveAgentStat(new com.mkpro.models.AgentStat(
                                            "Coordinator", providerStr, modelStr, System.currentTimeMillis() - healStart, true,
                                            healPrompt.length(), healBuilder.length(), healTokens[0], healTokens[1], healTokens[2], sessId
                                        ));
                                    }
                                    Set<String> postHealFiles = com.mkpro.events.EditApprovalService.INSTANCE.getCurrentTurnModifiedFiles();
                                    if (!postHealFiles.isEmpty()) {
                                        com.mkpro.events.EditApprovalService.INSTANCE.clearTurnModifiedFiles();
                                        com.mkpro.events.AutoVerifyGate.verifyFiles(mkproContext, postHealFiles, false);
                                    }
                                }
                            }
                        }

                        com.mkpro.agents.AgentManager.lastDelegatedAgent = null;
                        try {
                            String endEvent = "data: " + mapper.writeValueAsString(
                                Map.of("type", "stream_end")) + "\n\n";
                            os.write(endEvent.getBytes(StandardCharsets.UTF_8));
                            os.flush();
                            os.close();
                        } catch (IOException ignored) {}
                    }
                );

        } catch (Exception e) {
            sendJsonError(exchange, 500, e.getMessage());
        }
    }

    /**
     * POST /api/command — Execute a CLI command.
     */
    private void handleCommandApi(HttpExchange exchange) throws IOException {
        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            exchange.sendResponseHeaders(405, -1);
            exchange.close();
            return;
        }

        if (mkproContext == null) {
            sendJsonError(exchange, 503, "Context not available");
            return;
        }

        try {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            JsonNode req = mapper.readTree(body);
            String command = req.has("command") ? req.get("command").asText().trim() : "";

            if (command.isBlank()) {
                sendJsonError(exchange, 400, "command field required");
                return;
            }

            // Capture stdout and terminal writer safely with lock to prevent race conditions
            java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream();
            java.io.PrintStream capture = new java.io.PrintStream(baos, true, StandardCharsets.UTF_8);
            synchronized (com.mkpro.MkPro.STDOUT_CAPTURE_LOCK) {
                java.io.PrintStream originalOut = System.out;
                System.setOut(capture);
                org.jline.terminal.Terminal origTerminal = mkproContext.getTerminal();
                org.jline.terminal.Terminal captureTerminal = null;
                try {
                    captureTerminal = org.jline.terminal.TerminalBuilder.builder()
                        .streams(new java.io.ByteArrayInputStream(new byte[0]), baos)
                        .dumb(true)
                        .build();
                    mkproContext.setTerminal(captureTerminal);
                } catch (Exception ignored) {}
                try {
                    com.mkpro.commands.CommandRegistry reg = commandRegistry != null ? commandRegistry : com.mkpro.MkPro.getWebRegistry();
                    if (reg != null) {
                        reg.executeCommand(command, mkproContext);
                    }
                    if (captureTerminal != null) {
                        captureTerminal.writer().flush();
                    }
                } finally {
                    System.setOut(originalOut);
                    mkproContext.setTerminal(origTerminal);
                    if (captureTerminal != null) {
                        try { captureTerminal.close(); } catch (Exception ignored) {}
                    }
                }
            }

            String output = baos.toString(StandardCharsets.UTF_8);
            // Strip ANSI escape codes
            output = output.replaceAll("\u001B\\[[;\\d]*m", "");

            sendJsonResponse(exchange, 200, Map.of("output", output));

        } catch (Exception e) {
            sendJsonError(exchange, 500, e.getMessage());
        }
    }


    // ========================================================================
    // Status / Agents / History
    // ========================================================================

    /**
     * GET /api/status — System status overview.
     */
    private void handleStatusApi(HttpExchange exchange) throws IOException {
        if (mkproContext == null) {
            sendJsonError(exchange, 503, "Context not available");
            return;
        }

        try {
            Map<String, Object> status = new LinkedHashMap<>();
            status.put("version", "4.1.1");
            status.put("runner", mkproContext.getCurrentRunnerType().get() != null ?
                mkproContext.getCurrentRunnerType().get().name() : "UNKNOWN");
            status.put("scheduler_active", mkproContext.getKnowledgeScheduler() != null);
            status.put("auto_verify", mkproContext.isAutoVerify());
            status.put("last_verify_passed", mkproContext.isLastVerifyPassed());
            status.put("last_verify_summary", mkproContext.getLastVerifySummary());
            status.put("instance_name", mkproContext.getInstanceName());

            status.put("git_branch", getGitBranch());
            status.put("project_path", com.mkpro.CentralMemory.getCurrentProjectPath());
            status.put("project_name", java.nio.file.Paths.get(com.mkpro.CentralMemory.getCurrentProjectPath()).getFileName().toString());
            status.put("session_name", centralMemory != null ? centralMemory.getActiveSessionName() : "default");

            if (mkproContext.getAgentManager() != null) {
                status.put("agent_count", mkproContext.getAgentManager().getAgentDefinitions().size());
            }

            if (mkproContext.getMarkovRouter() != null) {
                status.put("markov_observations", mkproContext.getMarkovRouter().getTotalObservations());
                status.put("markov_threshold", mkproContext.getMarkovRouter().getConfidenceThreshold());
            }

            sendJsonResponse(exchange, 200, status);

        } catch (Exception e) {
            sendJsonError(exchange, 500, e.getMessage());
        }
    }

    /**
     * GET /api/telemetry — Live agent telemetry, token usage, latency, and cost breakdown.
     */
    private void serveTelemetry(HttpExchange exchange) throws IOException {
        try {
            com.mkpro.CentralMemory memory = centralMemory != null ? centralMemory :
                (mkproContext != null && mkproContext.getCentralMemory() != null
                    ? mkproContext.getCentralMemory()
                    : com.mkpro.CentralMemory.getInstance());

            List<com.mkpro.models.AgentStat> allStats = memory != null ? memory.getAgentStats() : Collections.emptyList();

            String sessionFilter = null;
            String rawQuery = exchange.getRequestURI().getQuery();
            if (rawQuery != null) {
                for (String param : rawQuery.split("&")) {
                    if (param.startsWith("session=")) {
                        sessionFilter = URLDecoder.decode(param.substring(8), StandardCharsets.UTF_8).trim();
                    }
                }
            }

            List<com.mkpro.models.AgentStat> filtered = allStats;
            if (sessionFilter != null && !sessionFilter.isEmpty() && !"all".equalsIgnoreCase(sessionFilter)) {
                final String sf = sessionFilter;
                filtered = allStats.stream()
                    .filter(s -> sf.equalsIgnoreCase(s.getSessionId()))
                    .collect(Collectors.toList());
            }

            long totalRequests = filtered.size();
            long totalSuccesses = 0;
            long totalFailures = 0;
            long totalInputTokens = 0;
            long totalOutputTokens = 0;
            long totalTokens = 0;
            long totalDurationMs = 0;
            double totalEstimatedCostUsd = 0.0;

            Map<String, List<com.mkpro.models.AgentStat>> byAgentGroup = new LinkedHashMap<>();
            Map<String, List<com.mkpro.models.AgentStat>> byModelGroup = new LinkedHashMap<>();

            for (com.mkpro.models.AgentStat s : filtered) {
                if (s.isSuccess()) {
                    totalSuccesses++;
                } else {
                    totalFailures++;
                }
                long inTok = Math.max(0, s.getInputTokens());
                long outTok = Math.max(0, s.getOutputTokens());
                long totTok = Math.max(inTok + outTok, s.getTotalTokens());
                long dur = Math.max(0, s.getDurationMs());
                double cost = estimateStatCostUsd(s.getProvider(), s.getModel(), inTok, outTok);

                totalInputTokens += inTok;
                totalOutputTokens += outTok;
                totalTokens += totTok;
                totalDurationMs += dur;
                totalEstimatedCostUsd += cost;

                String agentKey = s.getAgentName() != null && !s.getAgentName().isBlank() ? s.getAgentName() : "Unknown";
                byAgentGroup.computeIfAbsent(agentKey, k -> new ArrayList<>()).add(s);

                String prov = s.getProvider() != null && !s.getProvider().isBlank() ? s.getProvider() : "UNKNOWN";
                String mod = s.getModel() != null && !s.getModel().isBlank() ? s.getModel() : "unknown";
                String modelKey = prov + "::" + mod;
                byModelGroup.computeIfAbsent(modelKey, k -> new ArrayList<>()).add(s);
            }

            long avgLatencyMs = totalRequests > 0 ? Math.round((double) totalDurationMs / totalRequests) : 0L;

            List<Map<String, Object>> byAgent = new ArrayList<>();
            for (Map.Entry<String, List<com.mkpro.models.AgentStat>> entry : byAgentGroup.entrySet()) {
                List<com.mkpro.models.AgentStat> list = entry.getValue();
                long reqs = list.size();
                long succ = list.stream().filter(com.mkpro.models.AgentStat::isSuccess).count();
                long fail = reqs - succ;
                double succRate = reqs > 0 ? Math.round((succ * 1000.0) / reqs) / 10.0 : 100.0;
                long sumLat = list.stream().mapToLong(st -> Math.max(0, st.getDurationMs())).sum();
                long maxLat = list.stream().mapToLong(st -> Math.max(0, st.getDurationMs())).max().orElse(0L);
                long avgLat = reqs > 0 ? Math.round((double) sumLat / reqs) : 0L;
                long inT = list.stream().mapToLong(st -> Math.max(0, st.getInputTokens())).sum();
                long outT = list.stream().mapToLong(st -> Math.max(0, st.getOutputTokens())).sum();
                long totT = list.stream().mapToLong(st -> Math.max(Math.max(0, st.getInputTokens()) + Math.max(0, st.getOutputTokens()), st.getTotalTokens())).sum();
                double cost = list.stream().mapToDouble(st -> estimateStatCostUsd(st.getProvider(), st.getModel(), Math.max(0, st.getInputTokens()), Math.max(0, st.getOutputTokens()))).sum();

                Map<String, Object> row = new LinkedHashMap<>();
                row.put("agentName", entry.getKey());
                row.put("requests", reqs);
                row.put("successes", succ);
                row.put("failures", fail);
                row.put("successRate", succRate);
                row.put("avgLatencyMs", avgLat);
                row.put("maxLatencyMs", maxLat);
                row.put("inputTokens", inT);
                row.put("outputTokens", outT);
                row.put("totalTokens", totT);
                row.put("estimatedCostUsd", Math.round(cost * 1_000_000.0) / 1_000_000.0);
                byAgent.add(row);
            }
            byAgent.sort((a, b) -> Long.compare(((Number) b.get("totalTokens")).longValue(), ((Number) a.get("totalTokens")).longValue()));

            List<Map<String, Object>> byModel = new ArrayList<>();
            for (Map.Entry<String, List<com.mkpro.models.AgentStat>> entry : byModelGroup.entrySet()) {
                List<com.mkpro.models.AgentStat> list = entry.getValue();
                com.mkpro.models.AgentStat first = list.get(0);
                String prov = first.getProvider() != null && !first.getProvider().isBlank() ? first.getProvider() : "UNKNOWN";
                String mod = first.getModel() != null && !first.getModel().isBlank() ? first.getModel() : "unknown";
                long reqs = list.size();
                long sumLat = list.stream().mapToLong(st -> Math.max(0, st.getDurationMs())).sum();
                long avgLat = reqs > 0 ? Math.round((double) sumLat / reqs) : 0L;
                long inT = list.stream().mapToLong(st -> Math.max(0, st.getInputTokens())).sum();
                long outT = list.stream().mapToLong(st -> Math.max(0, st.getOutputTokens())).sum();
                long totT = list.stream().mapToLong(st -> Math.max(Math.max(0, st.getInputTokens()) + Math.max(0, st.getOutputTokens()), st.getTotalTokens())).sum();
                double cost = list.stream().mapToDouble(st -> estimateStatCostUsd(st.getProvider(), st.getModel(), Math.max(0, st.getInputTokens()), Math.max(0, st.getOutputTokens()))).sum();

                Map<String, Object> row = new LinkedHashMap<>();
                row.put("provider", prov);
                row.put("modelName", mod);
                row.put("requests", reqs);
                row.put("avgLatencyMs", avgLat);
                row.put("inputTokens", inT);
                row.put("outputTokens", outT);
                row.put("totalTokens", totT);
                row.put("estimatedCostUsd", Math.round(cost * 1_000_000.0) / 1_000_000.0);
                byModel.add(row);
            }
            byModel.sort((a, b) -> Long.compare(((Number) b.get("totalTokens")).longValue(), ((Number) a.get("totalTokens")).longValue()));

            Map<String, Object> response = new LinkedHashMap<>();
            response.put("totalRequests", totalRequests);
            response.put("totalSuccesses", totalSuccesses);
            response.put("totalFailures", totalFailures);
            response.put("totalInputTokens", totalInputTokens);
            response.put("totalOutputTokens", totalOutputTokens);
            response.put("totalTokens", totalTokens);
            response.put("avgLatencyMs", avgLatencyMs);
            response.put("totalEstimatedCostUsd", Math.round(totalEstimatedCostUsd * 1_000_000.0) / 1_000_000.0);
            response.put("byAgent", byAgent);
            response.put("byModel", byModel);

            sendJsonResponse(exchange, 200, response);
        } catch (Exception e) {
            sendJsonError(exchange, 500, e.getMessage());
        }
    }

    private static double estimateStatCostUsd(String provider, String model, long inputTokens, long outputTokens) {
        String p = provider != null ? provider.toUpperCase(Locale.ROOT) : "";
        String m = model != null ? model.toLowerCase(Locale.ROOT) : "";
        if (p.contains("OLLAMA") || m.contains("local") || m.contains("qwen") || m.contains("llama")) {
            return 0.0;
        }
        double inRatePerMillion;
        double outRatePerMillion;
        if (m.contains("flash") || m.contains("mini") || m.contains("haiku") || m.contains("lite") || m.contains("nano")) {
            inRatePerMillion = 0.15;
            outRatePerMillion = 0.60;
        } else {
            inRatePerMillion = 1.25;
            outRatePerMillion = 5.00;
        }
        return (inputTokens * inRatePerMillion / 1_000_000.0) + (outputTokens * outRatePerMillion / 1_000_000.0);
    }

    /**
     * GET /api/agents — List all agents with their configurations.
     */
    private void handleAgentsApi(HttpExchange exchange) throws IOException {
        if (mkproContext == null) {
            sendJsonError(exchange, 503, "Context not available");
            return;
        }

        try {
            List<Map<String, Object>> agents = new ArrayList<>();

            if (mkproContext.getAgentManager() != null) {
                for (var def : mkproContext.getAgentManager().getAgentDefinitions().values()) {
                    Map<String, Object> agent = new LinkedHashMap<>();
                    agent.put("name", def.getName());
                    agent.put("description", def.getDescription());
                    agent.put("tools", def.getTools());
                    agent.put("needs_context", def.isNeedsContext());
                    if (def.getRoutingKeywords() != null) {
                        agent.put("routing_keywords", def.getRoutingKeywords());
                    }

                    var config = mkproContext.getAgentConfigs().get(def.getName());
                    if (config != null) {
                        agent.put("provider", config.getProvider().name());
                        agent.put("model", config.getModelName());
                    }
                    agents.add(agent);
                }
            }

            sendJsonResponse(exchange, 200, Map.of("agents", agents));

        } catch (Exception e) {
            sendJsonError(exchange, 500, e.getMessage());
        }
    }

    /**
     * GET /api/history?offset=N&limit=M — paginated chat history from ActionLogger.
     */
    private void handleHistoryApi(HttpExchange exchange) throws IOException {
        try {
            int offset = 0;
            int limit = 20;
            String rawQuery = exchange.getRequestURI().getQuery();
            if (rawQuery != null) {
                for (String param : rawQuery.split("&")) {
                    if (param.startsWith("offset=")) {
                        try { offset = Integer.parseInt(param.substring(7)); } catch (NumberFormatException ignored) {}
                    } else if (param.startsWith("limit=")) {
                        try { limit = Integer.parseInt(param.substring(6)); } catch (NumberFormatException ignored) {}
                    }
                }
            }
            limit = Math.min(limit, 50);

            List<String> sessionLogs = new ArrayList<>();
            if (mkproContext != null && mkproContext.getCurrentSession() != null) {
                com.google.adk.sessions.Session session = mkproContext.getCurrentSession();
                if (mkproContext.getSessionService() != null) {
                    try {
                        com.google.adk.sessions.Session latest = mkproContext.getSessionService().getSession(session.sessionKey(), com.google.adk.sessions.GetSessionConfig.builder().build()).blockingGet();
                        if (latest != null) { session = latest; mkproContext.setCurrentSession(session); }
                    } catch (Exception ignored) {}
                }
                if (session != null && session.events() != null) {
                    for (com.google.adk.events.Event event : session.events()) {
                        StringBuilder textBuilder = new StringBuilder();
                        event.content().flatMap(com.google.genai.types.Content::parts).ifPresent(parts -> {
                            for (com.google.genai.types.Part part : parts) { part.text().ifPresent(textBuilder::append); }
                        });
                        String cleanText = textBuilder.toString().replaceAll("(?s)\\s*\\[Routing Guidance:.*?\\]", "").trim();
                        if (cleanText.isEmpty()) continue;
                        boolean isUser = "user".equalsIgnoreCase(event.author()) || event.content().flatMap(c -> c.role()).orElse("").equalsIgnoreCase("user");
                        String role = isUser ? "USER" : (event.author() != null && !event.author().isBlank() ? event.author() : "Coordinator");
                        String ts = java.time.Instant.ofEpochMilli(event.timestamp()).atZone(java.time.ZoneId.systemDefault()).toLocalDateTime().toString();
                        String entry = "[" + ts + "] " + role + ": " + cleanText;
                        sessionLogs.add(entry);
                    }
                }
            }
            int total = sessionLogs.size();
            List<Map<String, String>> messages = new ArrayList<>();
            int fromIndex = Math.max(0, total - offset - limit);
            int toIndex = Math.max(0, total - offset);
            for (int i = fromIndex; i < toIndex; i++) {
                String entry = sessionLogs.get(i);
                Map<String, String> msg = parseLogEntry(entry);
                if (msg != null) { messages.add(msg); }
            }
            boolean hasMore = fromIndex > 0;

            Map<String, Object> response = new LinkedHashMap<>();
            response.put("messages", messages);
            response.put("total", total);
            response.put("hasMore", hasMore);
            response.put("offset", offset);

            sendJsonResponse(exchange, 200, response);

        } catch (Exception e) {
            sendJsonError(exchange, 500, e.getMessage());
        }
    }

    // ========================================================================
    // Edit approval API
    // ========================================================================

    /**
     * POST /api/edit/approve — Approve a pending edit proposal.
     */
    private void handleEditApproveApi(HttpExchange exchange) throws IOException {
        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            exchange.sendResponseHeaders(405, -1); exchange.close(); return;
        }
        try {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            JsonNode req = mapper.readTree(body);
            String id = req.has("id") ? req.get("id").asText() : "";

            com.mkpro.events.EditApprovalService service = com.mkpro.events.EditApprovalService.INSTANCE;
            if (service == null || id.isBlank()) {
                sendJsonError(exchange, 400, "Invalid request");
                return;
            }

            boolean found = service.approve(id);
            if (found) {
                sendJsonResponse(exchange, 200, Map.of("status", "approved", "id", id));
            } else {
                sendJsonError(exchange, 404, "Proposal not found or already resolved: " + id);
            }
        } catch (Exception e) {
            sendJsonError(exchange, 500, e.getMessage());
        }
    }

    /**
     * POST /api/edit/reject — Reject a pending edit proposal.
     */
    private void handleEditRejectApi(HttpExchange exchange) throws IOException {
        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            exchange.sendResponseHeaders(405, -1); exchange.close(); return;
        }
        try {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            JsonNode req = mapper.readTree(body);
            String id = req.has("id") ? req.get("id").asText() : "";

            com.mkpro.events.EditApprovalService service = com.mkpro.events.EditApprovalService.INSTANCE;
            if (service == null || id.isBlank()) {
                sendJsonError(exchange, 400, "Invalid request");
                return;
            }

            boolean found = service.reject(id);
            if (found) {
                sendJsonResponse(exchange, 200, Map.of("status", "rejected", "id", id));
            } else {
                sendJsonError(exchange, 404, "Proposal not found or already resolved: " + id);
            }
        } catch (Exception e) {
            sendJsonError(exchange, 500, e.getMessage());
        }
    }

    /**
     * GET /api/edit/pending — List all pending edit proposals.
     */
    private void handleEditPendingApi(HttpExchange exchange) throws IOException {
        try {
            com.mkpro.events.EditApprovalService service = com.mkpro.events.EditApprovalService.INSTANCE;
            if (service == null) {
                sendJsonResponse(exchange, 200, Map.of("pending", List.of()));
                return;
            }

            List<Map<String, Object>> pending = new ArrayList<>();
            for (var entry : service.getPendingProposals().entrySet()) {
                com.mkpro.events.EditProposal p = entry.getValue();
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("id", p.getId());
                item.put("path", p.getFilePath());
                item.put("isNewFile", p.isNewFile());
                item.put("createdAt", p.getCreatedAt());
                item.put("diffLineCount", p.getDiffLines().size());
                pending.add(item);
            }

            sendJsonResponse(exchange, 200, Map.of("pending", pending));
        } catch (Exception e) {
            sendJsonError(exchange, 500, e.getMessage());
        }
    }

    /**
     * GET /api/edit/turn-summary — Cumulative diff and modified file summary for the active/last turn.
     */
    private void handleEditTurnSummaryApi(HttpExchange exchange) throws IOException {
        try {
            com.mkpro.events.EditApprovalService service = com.mkpro.events.EditApprovalService.INSTANCE;
            if (service == null) {
                sendJsonResponse(exchange, 200, Map.of(
                    "fileCount", 0,
                    "totalAdded", 0,
                    "totalRemoved", 0,
                    "files", List.of()
                ));
                return;
            }

            Map<String, com.mkpro.events.EditApprovalService.TurnEditRecord> snapshots = service.getTurnSnapshots();
            int totalAdded = 0;
            int totalRemoved = 0;
            List<Map<String, Object>> files = new ArrayList<>();

            for (com.mkpro.events.EditApprovalService.TurnEditRecord rec : snapshots.values()) {
                int added = rec.getAddedCount();
                int removed = rec.getRemovedCount();
                totalAdded += added;
                totalRemoved += removed;

                List<Map<String, Object>> diffList = new ArrayList<>();
                if (rec.getCumulativeDiff() != null) {
                    for (com.mkpro.events.EditProposal.DiffLine d : rec.getCumulativeDiff()) {
                        Map<String, Object> dl = new LinkedHashMap<>();
                        dl.put("type", d.getType().name());
                        dl.put("text", d.getText());
                        dl.put("line", d.getLineNumber());
                        diffList.add(dl);
                    }
                }

                Map<String, Object> fileItem = new LinkedHashMap<>();
                fileItem.put("path", rec.getFilePath());
                fileItem.put("filePath", rec.getFilePath());
                fileItem.put("resolvedPath", rec.getResolvedPath());
                fileItem.put("isNewFile", !rec.isExistedBeforeFirstEdit());
                fileItem.put("existedBeforeFirstEdit", rec.isExistedBeforeFirstEdit());
                fileItem.put("added", added);
                fileItem.put("removed", removed);
                fileItem.put("timestamp", rec.getTimestamp());
                fileItem.put("diff", diffList);
                files.add(fileItem);
            }

            Map<String, Object> result = new LinkedHashMap<>();
            result.put("fileCount", files.size());
            result.put("totalAdded", totalAdded);
            result.put("totalRemoved", totalRemoved);
            result.put("files", files);
            sendJsonResponse(exchange, 200, result);
        } catch (Exception e) {
            sendJsonError(exchange, 500, e.getMessage());
        }
    }

    /**
     * POST /api/edit/revert — Revert a single file to its pre-turn state.
     */
    private void handleEditRevertApi(HttpExchange exchange) throws IOException {
        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            exchange.sendResponseHeaders(405, -1); exchange.close(); return;
        }
        try {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            JsonNode req = mapper.readTree(body);
            String path = req.has("path") ? req.get("path").asText() : "";

            com.mkpro.events.EditApprovalService service = com.mkpro.events.EditApprovalService.INSTANCE;
            if (service == null || path.isBlank()) {
                sendJsonError(exchange, 400, "path field required");
                return;
            }

            boolean reverted = service.revertFile(path);
            sendJsonResponse(exchange, 200, Map.of(
                "status", reverted ? "reverted" : "not_found",
                "path", path
            ));
        } catch (Exception e) {
            sendJsonError(exchange, 500, e.getMessage());
        }
    }

    /**
     * POST /api/edit/revert-turn — Revert all files modified in the active turn snapshot.
     */
    private void handleEditRevertTurnApi(HttpExchange exchange) throws IOException {
        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            exchange.sendResponseHeaders(405, -1); exchange.close(); return;
        }
        try {
            com.mkpro.events.EditApprovalService service = com.mkpro.events.EditApprovalService.INSTANCE;
            List<String> reverted = service != null ? service.revertTurn() : List.of();
            sendJsonResponse(exchange, 200, Map.of(
                "status", "reverted",
                "revertedFiles", reverted
            ));
        } catch (Exception e) {
            sendJsonError(exchange, 500, e.getMessage());
        }
    }

    /**
     * GET / POST /api/verify — Query, toggle, or trigger the Self-Healing Auto-Verify Gate.
     */
    private void handleVerifyApi(HttpExchange exchange) throws IOException {
        try {
            if ("POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                JsonNode req = body.isBlank() ? mapper.createObjectNode() : mapper.readTree(body);

                if (req.has("enabled") || req.has("autoVerify")) {
                    boolean enabled = req.has("enabled") ? req.get("enabled").asBoolean() : req.get("autoVerify").asBoolean();
                    if (mkproContext != null) {
                        mkproContext.setAutoVerify(enabled);
                    }
                }

                if (req.has("action")) {
                    String action = req.get("action").asText("");
                    if ("on".equalsIgnoreCase(action) || "enable".equalsIgnoreCase(action)) {
                        if (mkproContext != null) mkproContext.setAutoVerify(true);
                    } else if ("off".equalsIgnoreCase(action) || "disable".equalsIgnoreCase(action)) {
                        if (mkproContext != null) mkproContext.setAutoVerify(false);
                    } else if ("toggle".equalsIgnoreCase(action)) {
                        if (mkproContext != null) mkproContext.setAutoVerify(!mkproContext.isAutoVerify());
                    } else if ("run".equalsIgnoreCase(action)) {
                        Collection<String> files = com.mkpro.events.EditApprovalService.INSTANCE != null
                            ? com.mkpro.events.EditApprovalService.INSTANCE.getTurnSnapshots().keySet()
                            : List.of();
                        com.mkpro.events.AutoVerifyGate.VerifyResult res =
                            com.mkpro.events.AutoVerifyGate.verifyFiles(mkproContext, files, true);
                        Map<String, Object> out = new LinkedHashMap<>();
                        out.put("autoVerify", mkproContext != null && mkproContext.isAutoVerify());
                        out.put("enabled", mkproContext != null && mkproContext.isAutoVerify());
                        out.put("ran", res.ran());
                        out.put("passed", res.passed());
                        out.put("lastPassed", res.passed());
                        out.put("command", res.command());
                        out.put("summary", res.summary());
                        out.put("lastSummary", res.summary());
                        out.put("errorOutput", res.errorOutput());
                        out.put("checkedFiles", res.checkedFiles());
                        sendJsonResponse(exchange, 200, out);
                        return;
                    }
                }
            }

            Map<String, Object> status = new LinkedHashMap<>();
            boolean enabled = mkproContext != null && mkproContext.isAutoVerify();
            status.put("autoVerify", enabled);
            status.put("enabled", enabled);
            status.put("lastPassed", mkproContext == null || mkproContext.isLastVerifyPassed());
            status.put("lastSummary", mkproContext != null ? mkproContext.getLastVerifySummary() : "Not run yet");
            sendJsonResponse(exchange, 200, status);
        } catch (Exception e) {
            sendJsonError(exchange, 500, e.getMessage());
        }
    }


    // ========================================================================
    // Git API
    // ========================================================================

    /**
     * GET /api/git/branch — Get current branch and list all local branches.
     */
    private void handleGitBranchApi(HttpExchange exchange) throws IOException {
        try {
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("current", getGitBranch());

            List<String> localBranches = new ArrayList<>();
            try {
                Process p = new ProcessBuilder("git", "branch", "--list").start();
                try (java.io.BufferedReader br = new java.io.BufferedReader(new java.io.InputStreamReader(p.getInputStream()))) {
                    String line;
                    while ((line = br.readLine()) != null) {
                        String branch = line.trim().replaceFirst("^\\* ", "");
                        if (!branch.isEmpty()) localBranches.add(branch);
                    }
                }
                p.waitFor(5, TimeUnit.SECONDS);
            } catch (Exception e) { /* ignore */ }

            List<String> remoteBranches = new ArrayList<>();
            try {
                Process p = new ProcessBuilder("git", "branch", "-r").start();
                try (java.io.BufferedReader br = new java.io.BufferedReader(new java.io.InputStreamReader(p.getInputStream()))) {
                    String line;
                    while ((line = br.readLine()) != null) {
                        String branch = line.trim();
                        if (branch.contains("->")) continue;
                        if (!branch.isEmpty()) remoteBranches.add(branch);
                    }
                }
                p.waitFor(5, TimeUnit.SECONDS);
            } catch (Exception e) { /* ignore */ }

            result.put("local", localBranches);
            result.put("remote", remoteBranches);

            List<String> all = new ArrayList<>(localBranches);
            for (String remote : remoteBranches) {
                String shortName = remote.contains("/") ? remote.substring(remote.indexOf('/') + 1) : remote;
                if (!localBranches.contains(shortName)) {
                    all.add(remote);
                }
            }
            result.put("branches", all);

            sendJsonResponse(exchange, 200, result);
        } catch (Exception e) {
            sendJsonError(exchange, 500, e.getMessage());
        }
    }

    /**
     * POST /api/git/switch — Request to switch to a different branch.
     */
    private void handleGitSwitchApi(HttpExchange exchange) throws IOException {
        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            exchange.sendResponseHeaders(405, -1); exchange.close(); return;
        }

        try {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            JsonNode req = mapper.readTree(body);
            String branch = req.has("branch") ? req.get("branch").asText().trim() : "";
            String requestedBy = req.has("sender") ? req.get("sender").asText() : "unknown";

            if (branch.isEmpty()) {
                sendJsonError(exchange, 400, "branch field required");
                return;
            }

            if (branch.contains("..") || branch.contains(";") || branch.contains("&") || branch.contains("|")) {
                sendJsonError(exchange, 400, "Invalid branch name");
                return;
            }

            if (webChatServer.getClientCount() <= 1) {
                executeBranchSwitch(branch, exchange);
                return;
            }

            String switchId = "switch-" + System.currentTimeMillis();
            ObjectNode confirmMsg = mapper.createObjectNode();
            confirmMsg.put("type", "branch_confirm");
            confirmMsg.put("id", switchId);
            confirmMsg.put("branch", branch);
            confirmMsg.put("requested_by", requestedBy);
            confirmMsg.put("timeout", 5);
            webChatServer.broadcast(confirmMsg);

            pendingBranchSwitch = new PendingSwitch(switchId, branch, exchange);

            new Thread(() -> {
                try {
                    Thread.sleep(5000);
                    PendingSwitch pending = pendingBranchSwitch;
                    if (pending != null && pending.id.equals(switchId) && !pending.resolved) {
                        pending.resolved = true;
                        executeBranchSwitch(pending.branch, pending.exchange);
                    }
                } catch (Exception ignored) {}
            }, "branch-switch-timer").start();

        } catch (Exception e) {
            sendJsonError(exchange, 500, e.getMessage());
        }
    }

    private volatile PendingSwitch pendingBranchSwitch;

    private static class PendingSwitch {
        final String id;
        final String branch;
        final HttpExchange exchange;
        volatile boolean resolved = false;

        PendingSwitch(String id, String branch, HttpExchange exchange) {
            this.id = id;
            this.branch = branch;
            this.exchange = exchange;
        }
    }

    /**
     * Handle branch switch rejection from any user.
     */
    void handleBranchReject(String switchId) {
        PendingSwitch pending = pendingBranchSwitch;
        if (pending != null && pending.id.equals(switchId) && !pending.resolved) {
            pending.resolved = true;
            try {
                sendJsonError(pending.exchange, 409, "Branch switch rejected by another user");
            } catch (Exception ignored) {}

            ObjectNode msg = mapper.createObjectNode();
            msg.put("type", "system");
            msg.put("text", "⚠️ Branch switch to '" + pending.branch + "' was rejected.");
            webChatServer.broadcast(msg);
            pendingBranchSwitch = null;
        }
    }

    private void executeBranchSwitch(String branch, HttpExchange exchange) {
        try {
            ProcessBuilder pb = new ProcessBuilder("git", "checkout", branch);
            pb.redirectErrorStream(true);
            Process p = pb.start();
            String output;
            try (java.io.BufferedReader br = new java.io.BufferedReader(new java.io.InputStreamReader(p.getInputStream()))) {
                output = br.lines().collect(Collectors.joining("\n"));
            }
            boolean success = p.waitFor(10, TimeUnit.SECONDS) && p.exitValue() == 0;

            if (success) {
                String newBranch = getGitBranch();
                ObjectNode msg = mapper.createObjectNode();
                msg.put("type", "branch_switched");
                msg.put("branch", newBranch);
                webChatServer.broadcast(msg);
                sendJsonResponse(exchange, 200, Map.of("status", "switched", "branch", newBranch));
            } else {
                sendJsonError(exchange, 400, "Switch failed: " + output);
            }
            pendingBranchSwitch = null;
        } catch (Exception e) {
            try { sendJsonError(exchange, 500, e.getMessage()); } catch (Exception ignored) {}
        }
    }

    // ========================================================================
    // SSH / Sandbox API Handlers
    // ========================================================================

    /**
     * POST /api/ssh/connect — Connect to a remote SSH/Sandbox host.
     */
    private void handleSshConnectApi(HttpExchange exchange) throws IOException {
        logger.debug("[RestApiHandler] >>> Incoming request: " + exchange.getRequestMethod() + " " + exchange.getRequestURI());
        logger.debug("[RestApiHandler] Headers: " + exchange.getRequestHeaders().entrySet());

        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            exchange.sendResponseHeaders(405, -1);
            exchange.close();
            return;
        }

        try {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            logger.debug("[RestApiHandler] Body: " + (body.length() > 500 ? body.substring(0, 500) + "..." : body));

            JsonNode req = mapper.readTree(body);
            String host = req.has("host") ? req.get("host").asText().trim() : "";
            int port = req.has("port") ? req.get("port").asInt(22) : 22;
            String username = req.has("username") ? req.get("username").asText().trim() : "";
            String authTypeStr = req.has("authType") ? req.get("authType").asText() : "PASSWORD";
            String sessionAlias = req.has("sessionAlias") ? req.get("sessionAlias").asText().trim() : (req.has("alias") ? req.get("alias").asText().trim() : "default");

            String password = req.has("password") ? req.get("password").asText() : null;
            String privateKeyPath = req.has("privateKeyPath") ? req.get("privateKeyPath").asText().trim() : null;
            String privateKeyContent = req.has("privateKeyContent") ? req.get("privateKeyContent").asText() : null;
            String passphrase = req.has("passphrase") ? req.get("passphrase").asText() : null;

            if (host.isEmpty() || username.isEmpty()) {
                Map<String, Object> errResponse = Map.of("error", "host and username are required");
                logger.debug("[RestApiHandler] <<< Response 400: " + mapper.writeValueAsString(errResponse));
                sendJsonResponse(exchange, 400, errResponse);
                return;
            }

            com.mkpro.infra.ssh.AuthType authType = com.mkpro.infra.ssh.AuthType.fromString(authTypeStr);
            com.mkpro.infra.ssh.SshSessionManager mgr = com.mkpro.infra.ssh.SshSessionManager.getInstance();
            var entry = mgr.connect(host, port, username, password, privateKeyPath, privateKeyContent, passphrase, authType, sessionAlias);

            // Sync legacy SSH modal connection into SandboxRegistry + encrypted sandbox_vault
            try {
                String safeId = com.mkpro.infra.sandbox.SandboxProfile.sanitizeId(entry.getAlias());
                if (!"local".equalsIgnoreCase(safeId)) {
                    com.mkpro.infra.sandbox.SandboxManager sbMgr = resolveSandboxManager();
                    com.mkpro.infra.sandbox.SandboxRegistry reg = sbMgr.getRegistry();
                    com.mkpro.CentralMemory cm = resolveCm();
                    if (cm != null) {
                        reg.setCentralMemory(cm);
                    }
                    com.mkpro.infra.sandbox.SandboxProfile profile = reg.getProfile(safeId)
                            .filter(p -> p.getType() == com.mkpro.infra.sandbox.SandboxType.SSH_VM)
                            .orElseGet(() -> new com.mkpro.infra.sandbox.SandboxProfile(safeId, com.mkpro.infra.sandbox.SandboxType.SSH_VM));
                    profile.setHost(host);
                    profile.setPort(port);
                    profile.setUsername(username);
                    profile.setAuthType(authType);
                    if (privateKeyPath != null && !privateKeyPath.isBlank()) {
                        profile.setPrivateKeyPath(privateKeyPath);
                    }
                    if (req.has("autoConnect")) {
                        profile.setAutoConnect(req.get("autoConnect").asBoolean(false));
                    }
                    com.mkpro.infra.sandbox.SandboxSecretBundle secrets = new com.mkpro.infra.sandbox.SandboxSecretBundle(
                            password, passphrase, privateKeyContent
                    );
                    reg.upsertProfile(profile, secrets.isEmpty() ? null : secrets);
                    sbMgr.evictRuntime(safeId);
                }
            } catch (Exception syncEx) {
                logger.debug("[RestApiHandler] SandboxRegistry sync skipped: " + syncEx.getMessage());
            }

            Map<String, Object> resp = new LinkedHashMap<>();
            resp.put("status", "connected");
            resp.put("alias", entry.getAlias());
            resp.put("host", entry.getHost());
            resp.put("port", entry.getPort());
            resp.put("username", entry.getUsername());

            String respJson = mapper.writeValueAsString(resp);
            logger.debug("[RestApiHandler] <<< Response 200: " + respJson);
            sendJsonResponse(exchange, 200, resp);

        } catch (Exception e) {
            logger.debug("[RestApiHandler] <<< Response 500 (Exception): " + e.getMessage());
            sendJsonResponse(exchange, 500, Map.of("error", e.getMessage() != null ? e.getMessage() : e.toString()));
        }
    }

    /**
     * POST /api/ssh/disconnect — Disconnect an active SSH session by alias.
     */
    private void handleSshDisconnectApi(HttpExchange exchange) throws IOException {
        logger.debug("[RestApiHandler] >>> Incoming request: " + exchange.getRequestMethod() + " " + exchange.getRequestURI());
        logger.debug("[RestApiHandler] Headers: " + exchange.getRequestHeaders().entrySet());

        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            exchange.sendResponseHeaders(405, -1);
            exchange.close();
            return;
        }

        try {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            logger.debug("[RestApiHandler] Body: " + body);

            JsonNode req = mapper.readTree(body);
            String alias = req.has("alias") ? req.get("alias").asText().trim() : (req.has("sessionAlias") ? req.get("sessionAlias").asText().trim() : "default");

            com.mkpro.infra.ssh.SshSessionManager mgr = com.mkpro.infra.ssh.SshSessionManager.getInstance();
            boolean disconnected = mgr.disconnect(alias);

            Map<String, Object> resp = Map.of(
                "status", disconnected ? "disconnected" : "not_found",
                "alias", alias
            );
            String respJson = mapper.writeValueAsString(resp);
            logger.debug("[RestApiHandler] <<< Response 200: " + respJson);
            sendJsonResponse(exchange, 200, resp);
        } catch (Exception e) {
            logger.debug("[RestApiHandler] <<< Response 500 (Exception): " + e.getMessage());
            sendJsonResponse(exchange, 500, Map.of("error", e.getMessage() != null ? e.getMessage() : e.toString()));
        }
    }

    /**
     * GET /api/ssh/status — Check active SSH sessions status.
     */
    private void handleSshStatusApi(HttpExchange exchange) throws IOException {
        logger.debug("[RestApiHandler] >>> Incoming request: " + exchange.getRequestMethod() + " " + exchange.getRequestURI());
        logger.debug("[RestApiHandler] Headers: " + exchange.getRequestHeaders().entrySet());

        try {
            com.mkpro.infra.ssh.SshSessionManager mgr = com.mkpro.infra.ssh.SshSessionManager.getInstance();
            var sessions = mgr.listSessions();

            List<Map<String, Object>> sessionList = new ArrayList<>();
            for (var s : sessions) {
                if (s.isConnected()) {
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("alias", s.getAlias());
                    item.put("host", s.getHost());
                    item.put("port", s.getPort());
                    item.put("username", s.getUsername());
                    item.put("connectedAt", s.getConnectedAt().toString());
                    sessionList.add(item);
                }
            }

            Map<String, Object> resp = new LinkedHashMap<>();
            resp.put("connected", !sessionList.isEmpty());
            resp.put("sessionCount", sessionList.size());
            resp.put("sessions", sessionList);

            String respJson = mapper.writeValueAsString(resp);
            logger.debug("[RestApiHandler] <<< Response 200: " + respJson);
            sendJsonResponse(exchange, 200, resp);
        } catch (Exception e) {
            logger.debug("[RestApiHandler] <<< Response 500 (Exception): " + e.getMessage());
            sendJsonResponse(exchange, 500, Map.of("error", e.getMessage() != null ? e.getMessage() : e.toString()));
        }
    }

    // ========================================================================
    // Computer Use / VM Desktop Sandbox API Handlers
    // ========================================================================

    private static boolean constantTimeEquals(String a, String b) {
        if (a == null || b == null || a.isEmpty() || b.isEmpty()) return false;
        return java.security.MessageDigest.isEqual(
                a.getBytes(StandardCharsets.UTF_8),
                b.getBytes(StandardCharsets.UTF_8)
        );
    }

    /**
     * Checks whether an HTTP Origin header is cross-site relative to the server's Host/port.
     */
    static boolean isCrossSiteOrigin(String origin, String hostHeader, int serverPort) {
        if (origin == null || origin.isBlank()) {
            return false;
        }
        String trimmed = origin.trim();
        if ("null".equalsIgnoreCase(trimmed)) {
            return true;
        }
        try {
            java.net.URI uri = java.net.URI.create(trimmed);
            String scheme = uri.getScheme();
            String originHost = uri.getHost();
            if (scheme == null || originHost == null ||
                    (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme))) {
                return true;
            }
            int originPort = uri.getPort();
            int effectiveOriginPort = originPort > 0 ? originPort : ("https".equalsIgnoreCase(scheme) ? 443 : 80);

            if (hostHeader != null && !hostHeader.isBlank()) {
                String normalizedHostHeader = hostHeader.trim().toLowerCase(Locale.ROOT);
                String originHostPort = originHost.toLowerCase(Locale.ROOT)
                        + (originPort > 0 ? ":" + originPort : "");
                if (normalizedHostHeader.equals(originHostPort)) {
                    return false;
                }
                if (normalizedHostHeader.equals(originHost.toLowerCase(Locale.ROOT) + ":" + effectiveOriginPort)) {
                    return false;
                }
            }

            String lowerHost = originHost.toLowerCase(Locale.ROOT);
            boolean originIsLoopback = "localhost".equals(lowerHost)
                    || "127.0.0.1".equals(lowerHost)
                    || "::1".equals(lowerHost)
                    || "[::1]".equals(lowerHost);
            if (originIsLoopback && (serverPort <= 0 || effectiveOriginPort == serverPort)) {
                return false;
            }
            return true;
        } catch (Exception e) {
            return true;
        }
    }

    /**
     * Pure security check for mutating {@code POST /api/computer/*} endpoints.
     *
     * @return empty Optional if authorized, or a 403 rejection reason.
     */
    static Optional<String> validateComputerMutationAuth(
            String origin,
            String hostHeader,
            int serverPort,
            boolean isLoopbackRemote,
            String providedCsrf,
            String expectedCsrf,
            String authHeader,
            String xApiKeyHeader,
            String expectedApiKey
    ) {
        // Reject cross-site browser Origins immediately (HTTP 403)
        if (isCrossSiteOrigin(origin, hostHeader, serverPort)) {
            return Optional.of("Forbidden: cross-site Origin '" + origin + "' is not allowed on /api/computer/*");
        }

        // (a) Valid per-startup CSRF token
        if (constantTimeEquals(providedCsrf, expectedCsrf)) {
            return Optional.empty();
        }

        // (b) Valid Bearer token or x-api-key matching ApiGatewayConfig
        if (expectedApiKey != null && !expectedApiKey.isBlank()) {
            if (constantTimeEquals(xApiKeyHeader, expectedApiKey)) {
                return Optional.empty();
            }
            if (authHeader != null && authHeader.regionMatches(true, 0, "Bearer ", 0, 7)) {
                String bearer = authHeader.substring(7).trim();
                if (constantTimeEquals(bearer, expectedApiKey)) {
                    return Optional.empty();
                }
            }
        }

        // (c) Loopback request with NO cross-site Origin header (supports local curl / CLI / tests)
        if (isLoopbackRemote) {
            return Optional.empty();
        }

        return Optional.of("Forbidden: missing valid X-MkPro-CSRF-Token or API key for /api/computer/* mutation");
    }

    private Optional<String> checkComputerMutationSecurity(HttpExchange exchange) {
        com.sun.net.httpserver.Headers hdrs = exchange.getRequestHeaders();
        String origin = hdrs != null ? hdrs.getFirst("Origin") : null;
        String host = hdrs != null ? hdrs.getFirst("Host") : null;
        String csrf = hdrs != null ? hdrs.getFirst("X-MkPro-CSRF-Token") : null;
        String auth = hdrs != null ? hdrs.getFirst("Authorization") : null;
        String xApiKey = hdrs != null ? hdrs.getFirst("x-api-key") : null;

        int port = webChatServer != null ? webChatServer.getHttpPort() : -1;
        String expectedCsrf = webChatServer != null ? webChatServer.getCsrfToken() : null;

        String expectedApiKey = null;
        if (mkproContext != null && mkproContext.getApiGatewayConfig() != null) {
            expectedApiKey = mkproContext.getApiGatewayConfig().getApiKey();
        }
        if ((expectedApiKey == null || expectedApiKey.isBlank())
                && webChatServer != null && webChatServer.getSharedApiGateway() != null
                && webChatServer.getSharedApiGateway().getConfig() != null) {
            expectedApiKey = webChatServer.getSharedApiGateway().getConfig().getApiKey();
        }

        boolean isLoopback = false;
        try {
            java.net.InetSocketAddress remote = exchange.getRemoteAddress();
            if (remote != null && remote.getAddress() != null) {
                isLoopback = remote.getAddress().isLoopbackAddress();
            }
        } catch (Exception ignored) {}

        return validateComputerMutationAuth(
                origin, host, port, isLoopback, csrf, expectedCsrf, auth, xApiKey, expectedApiKey
        );
    }

    private void sendComputerJsonResponse(HttpExchange exchange, int code, Object data) throws IOException {
        String json = mapper.writeValueAsString(data);
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=UTF-8");
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.sendResponseHeaders(code, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) { os.write(bytes); }
    }

    /**
     * Enforces CSRF / Origin / Bearer-token protection consistently across
     * {@code /api/computer/*} and {@code /api/sandboxes/*}.
     *
     * @return {@code true} if the request is authorized; {@code false} after sending HTTP 403.
     */
    private boolean authorizeComputerRequest(HttpExchange exchange) throws IOException {
        String method = exchange.getRequestMethod();
        if ("POST".equalsIgnoreCase(method) || "PUT".equalsIgnoreCase(method) || "DELETE".equalsIgnoreCase(method)) {
            Optional<String> authErr = checkComputerMutationSecurity(exchange);
            if (authErr.isPresent()) {
                sendComputerJsonResponse(exchange, 403, Map.of("status", "error", "error", authErr.get()));
                return false;
            }
            return true;
        }
        String origin = exchange.getRequestHeaders() != null ? exchange.getRequestHeaders().getFirst("Origin") : null;
        String host = exchange.getRequestHeaders() != null ? exchange.getRequestHeaders().getFirst("Host") : null;
        int port = webChatServer != null ? webChatServer.getHttpPort() : -1;
        if (isCrossSiteOrigin(origin, host, port)) {
            sendComputerJsonResponse(exchange, 403, Map.of("status", "error", "error", "Forbidden: cross-site Origin rejected"));
            return false;
        }
        return true;
    }

    private com.mkpro.infra.sandbox.SandboxManager resolveSandboxManager() {
        return webChatServer != null
                ? webChatServer.getSandboxManager()
                : com.mkpro.infra.sandbox.SandboxManager.getInstance();
    }

    private static String firstJsonText(JsonNode node, String... keys) {
        if (node == null || node.isNull()) return null;
        for (String key : keys) {
            if (node.has(key) && !node.get(key).isNull()) {
                String v = node.get(key).asText("").trim();
                if (!v.isEmpty()) return v;
            }
        }
        return null;
    }

    private static List<String> parseTagsJson(JsonNode node) {
        if (node == null || node.isNull()) return List.of();
        List<String> tags = new ArrayList<>();
        if (node.isArray()) {
            for (JsonNode item : node) {
                String t = item != null ? item.asText("").trim() : "";
                if (!t.isEmpty()) tags.add(t);
            }
            return tags;
        }
        String raw = node.asText("").trim();
        if (!raw.isEmpty()) {
            for (String part : raw.split(",")) {
                String t = part.trim();
                if (!t.isEmpty()) tags.add(t);
            }
        }
        return tags;
    }

    private Map<String, Object> buildSafeSandboxDto(
            com.mkpro.infra.sandbox.SandboxProfile profile,
            com.mkpro.infra.sandbox.SandboxManager sbMgr,
            com.mkpro.CentralMemory cm
    ) {
        Map<String, Object> dto = new LinkedHashMap<>(profile.toSafeMap());
        String id = profile.getId();
        boolean connected = sbMgr.isConnected(id);
        boolean active = id.equals(sbMgr.getActiveSandboxId());
        boolean hasSecret = false;
        if (cm != null) {
            try {
                com.mkpro.infra.sandbox.SandboxSecretBundle bundle = cm.getSandboxSecrets(id);
                hasSecret = bundle != null && !bundle.isEmpty();
            } catch (Exception ignored) {}
        }
        if (!hasSecret && !profile.getSecretRef().isBlank()) {
            hasSecret = true;
        }
        dto.put("endpoint", profile.getEndpointSummary());
        dto.put("effectiveContainerName", profile.getEffectiveContainerName());
        dto.put("connected", connected);
        dto.put("active", active);
        dto.put("has_secret", hasSecret);
        return dto;
    }

    /**
     * Handles Multi-Sandbox Fleet Management REST endpoints under {@code /api/sandboxes/*}:
     * <ul>
     *   <li>{@code GET /api/sandboxes}</li>
     *   <li>{@code POST /api/sandboxes}</li>
     *   <li>{@code GET /api/sandboxes/health}</li>
     *   <li>{@code POST /api/sandboxes/exec}</li>
     *   <li>{@code GET /api/sandboxes/{id}}</li>
     *   <li>{@code DELETE /api/sandboxes/{id}}</li>
     *   <li>{@code POST /api/sandboxes/{id}/connect}</li>
     *   <li>{@code POST /api/sandboxes/{id}/disconnect}</li>
     *   <li>{@code POST /api/sandboxes/{id}/use}</li>
     *   <li>{@code GET /api/sandboxes/{id}/health}</li>
     * </ul>
     */
    private void handleSandboxesApi(HttpExchange exchange, String path) throws IOException {
        if (!authorizeComputerRequest(exchange)) {
            return;
        }

        String method = exchange.getRequestMethod();
        com.mkpro.infra.sandbox.SandboxManager sbMgr = resolveSandboxManager();
        com.mkpro.infra.sandbox.SandboxRegistry registry = sbMgr.getRegistry();
        com.mkpro.CentralMemory cm = resolveCm();
        if (cm != null) {
            registry.setCentralMemory(cm);
        }

        String normalizedPath = path.endsWith("/") && path.length() > "/api/sandboxes".length()
                ? path.substring(0, path.length() - 1)
                : path;

        try {
            // GET / POST /api/sandboxes
            if ("/api/sandboxes".equals(normalizedPath)) {
                if ("GET".equalsIgnoreCase(method)) {
                    List<Map<String, Object>> items = new ArrayList<>();
                    for (com.mkpro.infra.sandbox.SandboxProfile p : registry.listProfiles()) {
                        items.add(buildSafeSandboxDto(p, sbMgr, cm));
                    }
                    Map<String, Object> resp = new LinkedHashMap<>();
                    resp.put("status", "ok");
                    resp.put("active_sandbox", sbMgr.getActiveSandboxId());
                    resp.put("count", items.size());
                    resp.put("sandboxes", items);
                    sendComputerJsonResponse(exchange, 200, resp);
                    return;
                }
                if ("POST".equalsIgnoreCase(method)) {
                    String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                    JsonNode req = body.isBlank() ? mapper.createObjectNode() : mapper.readTree(body);

                    String rawId = firstJsonText(req, "id", "sandbox", "alias");
                    if (rawId == null || rawId.isBlank()) {
                        sendComputerJsonResponse(exchange, 400, Map.of("status", "error", "error", "Field 'id' is required."));
                        return;
                    }
                    String validId;
                    try {
                        validId = com.mkpro.infra.sandbox.SandboxProfile.validateId(rawId);
                    } catch (IllegalArgumentException iae) {
                        sendComputerJsonResponse(exchange, 400, Map.of("status", "error", "error", iae.getMessage()));
                        return;
                    }

                    String typeStr = firstJsonText(req, "type");
                    com.mkpro.infra.sandbox.SandboxType type = typeStr != null
                            ? com.mkpro.infra.sandbox.SandboxType.parse(typeStr)
                            : ("local".equalsIgnoreCase(validId)
                                    ? com.mkpro.infra.sandbox.SandboxType.LOCAL
                                    : com.mkpro.infra.sandbox.SandboxType.SSH_VM);

                    com.mkpro.infra.sandbox.SandboxProfile profile = registry.getProfile(validId)
                            .orElseGet(() -> new com.mkpro.infra.sandbox.SandboxProfile(validId, type));
                    profile.setId(validId);
                    profile.setType(type);

                    String name = firstJsonText(req, "name");
                    if (name != null) profile.setName(name);

                    if (type == com.mkpro.infra.sandbox.SandboxType.SSH_VM) {
                        String host = firstJsonText(req, "host");
                        String username = firstJsonText(req, "username", "user");
                        if (host != null) profile.setHost(host);
                        if (username != null) profile.setUsername(username);
                        if (req.has("port") && !req.get("port").isNull()) {
                            profile.setPort(req.get("port").asInt(22));
                        }
                        if (profile.getHost().isBlank() || profile.getUsername().isBlank()) {
                            sendComputerJsonResponse(exchange, 400, Map.of(
                                    "status", "error",
                                    "error", "SSH_VM sandbox requires non-empty 'host' and 'username'."
                            ));
                            return;
                        }
                        String authTypeStr = firstJsonText(req, "authType", "auth_type");
                        if (authTypeStr != null) {
                            profile.setAuthType(com.mkpro.infra.ssh.AuthType.fromString(authTypeStr));
                        }
                        String keyPath = firstJsonText(req, "privateKeyPath", "private_key_path");
                        if (keyPath != null) profile.setPrivateKeyPath(keyPath);
                    } else if (type == com.mkpro.infra.sandbox.SandboxType.DOCKER) {
                        String dockerImage = firstJsonText(req, "dockerImage", "docker_image", "image");
                        String containerName = firstJsonText(req, "containerName", "container_name", "container");
                        if (dockerImage != null) profile.setDockerImage(dockerImage);
                        if (containerName != null) profile.setContainerName(containerName);
                    }

                    String display = firstJsonText(req, "display");
                    if (display != null) profile.setDisplay(display);
                    String workdir = firstJsonText(req, "defaultWorkdir", "default_workdir", "workdir");
                    if (workdir != null) profile.setDefaultWorkdir(workdir);
                    if (req.has("tags")) {
                        profile.setTags(parseTagsJson(req.get("tags")));
                    }
                    if (req.has("autoConnect")) {
                        profile.setAutoConnect(req.get("autoConnect").asBoolean(false));
                    } else if (req.has("auto_connect")) {
                        profile.setAutoConnect(req.get("auto_connect").asBoolean(false));
                    }
                    String notes = firstJsonText(req, "notes");
                    if (notes != null) profile.setNotes(notes);
                    String secretRef = firstJsonText(req, "secretRef", "secret_ref");
                    if (secretRef != null) profile.setSecretRef(secretRef);

                    String password = req.has("password") && !req.get("password").isNull()
                            ? req.get("password").asText("") : "";
                    String passphrase = req.has("passphrase") && !req.get("passphrase").isNull()
                            ? req.get("passphrase").asText("") : "";
                    String keyContent = "";
                    if (req.has("private_key_content") && !req.get("private_key_content").isNull()) {
                        keyContent = req.get("private_key_content").asText("");
                    } else if (req.has("privateKeyContent") && !req.get("privateKeyContent").isNull()) {
                        keyContent = req.get("privateKeyContent").asText("");
                    }
                    com.mkpro.infra.sandbox.SandboxSecretBundle secrets =
                            new com.mkpro.infra.sandbox.SandboxSecretBundle(password, passphrase, keyContent);

                    com.mkpro.infra.sandbox.SandboxProfile saved = registry.upsertProfile(
                            profile, secrets.isEmpty() ? null : secrets
                    );
                    sbMgr.evictRuntime(validId);

                    boolean connectNow = req.has("connect") && req.get("connect").asBoolean(false);
                    Map<String, Object> connectResult = null;
                    String connectError = null;
                    if (connectNow) {
                        try {
                            connectResult = sbMgr.connect(validId);
                        } catch (Exception ce) {
                            connectError = ce.getMessage() != null ? ce.getMessage() : ce.toString();
                        }
                    }

                    Map<String, Object> resp = new LinkedHashMap<>();
                    resp.put("status", "ok");
                    resp.put("active_sandbox", sbMgr.getActiveSandboxId());
                    resp.put("sandbox", buildSafeSandboxDto(saved, sbMgr, cm));
                    if (connectResult != null) resp.put("connect_result", connectResult);
                    if (connectError != null) resp.put("connect_error", connectError);
                    sendComputerJsonResponse(exchange, 200, resp);
                    return;
                }
                exchange.sendResponseHeaders(405, -1);
                exchange.close();
                return;
            }

            // GET /api/sandboxes/health
            if ("/api/sandboxes/health".equals(normalizedPath)) {
                if (!"GET".equalsIgnoreCase(method)) {
                    exchange.sendResponseHeaders(405, -1);
                    exchange.close();
                    return;
                }
                List<com.mkpro.infra.sandbox.SandboxHealth> all = sbMgr.checkAllHealth();
                List<Map<String, Object>> list = new ArrayList<>();
                for (com.mkpro.infra.sandbox.SandboxHealth h : all) {
                    list.add(h.toMap());
                }
                Map<String, Object> resp = new LinkedHashMap<>();
                resp.put("status", "ok");
                resp.put("active_sandbox", sbMgr.getActiveSandboxId());
                resp.put("count", list.size());
                resp.put("sandboxes", list);
                sendComputerJsonResponse(exchange, 200, resp);
                return;
            }

            // POST /api/sandboxes/exec
            if ("/api/sandboxes/exec".equals(normalizedPath)) {
                if (!"POST".equalsIgnoreCase(method)) {
                    exchange.sendResponseHeaders(405, -1);
                    exchange.close();
                    return;
                }
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                JsonNode req = body.isBlank() ? mapper.createObjectNode() : mapper.readTree(body);
                String command = firstJsonText(req, "command");
                if (command == null || command.isBlank()) {
                    sendComputerJsonResponse(exchange, 400, Map.of("status", "error", "error", "Field 'command' is required."));
                    return;
                }
                String target = firstJsonText(req, "target", "sandbox", "id");
                int timeout = req.has("timeout_seconds") ? req.get("timeout_seconds").asInt(30)
                        : (req.has("timeoutSeconds") ? req.get("timeoutSeconds").asInt(30) : 30);
                if (timeout <= 0) timeout = 30;

                boolean isMulti = target != null && (
                        "all".equalsIgnoreCase(target)
                                || target.toLowerCase(Locale.ROOT).startsWith("tag:")
                                || target.contains(",")
                );
                if (isMulti) {
                    Map<String, com.mkpro.infra.sandbox.SandboxManager.SandboxExecResult> batch =
                            sbMgr.execOnMany(target, command, timeout);
                    Map<String, Object> resultsMap = new LinkedHashMap<>();
                    for (var entry : batch.entrySet()) {
                        resultsMap.put(entry.getKey(), entry.getValue().toMap());
                    }
                    Map<String, Object> resp = new LinkedHashMap<>();
                    resp.put("status", "ok");
                    resp.put("target", target);
                    resp.put("count", resultsMap.size());
                    resp.put("results", resultsMap);
                    sendComputerJsonResponse(exchange, 200, resp);
                    return;
                }

                String resolvedId = sbMgr.resolveSandboxId(target);
                com.mkpro.infra.sandbox.SandboxManager.SandboxExecResult res = sbMgr.exec(resolvedId, command, timeout);
                Map<String, Object> resp = new LinkedHashMap<>();
                resp.put("status", res.isSuccess() ? "ok" : "error");
                resp.put("target", resolvedId);
                resp.putAll(res.toMap());
                resp.put("results", Map.of(resolvedId, res.toMap()));
                sendComputerJsonResponse(exchange, 200, resp);
                return;
            }

            // Sub-routes: /api/sandboxes/{id} and /api/sandboxes/{id}/{action}
            String sub = normalizedPath.substring("/api/sandboxes/".length());
            String[] segments = sub.split("/", 2);
            String id = URLDecoder.decode(segments[0], StandardCharsets.UTF_8).trim();
            String action = segments.length > 1 ? segments[1].trim().toLowerCase(Locale.ROOT) : "";

            if (id.isEmpty()) {
                sendComputerJsonResponse(exchange, 400, Map.of("status", "error", "error", "Sandbox ID is required."));
                return;
            }

            if (action.isEmpty()) {
                if ("GET".equalsIgnoreCase(method)) {
                    Optional<com.mkpro.infra.sandbox.SandboxProfile> opt = registry.getProfile(id);
                    if (opt.isEmpty()) {
                        sendComputerJsonResponse(exchange, 404, Map.of("status", "error", "error", "Sandbox not found: " + id));
                        return;
                    }
                    Map<String, Object> resp = new LinkedHashMap<>();
                    resp.put("status", "ok");
                    resp.put("active_sandbox", sbMgr.getActiveSandboxId());
                    resp.put("sandbox", buildSafeSandboxDto(opt.get(), sbMgr, cm));
                    sendComputerJsonResponse(exchange, 200, resp);
                    return;
                }
                if ("DELETE".equalsIgnoreCase(method)) {
                    if ("local".equalsIgnoreCase(id)) {
                        sendComputerJsonResponse(exchange, 400, Map.of(
                                "status", "error",
                                "error", "Built-in 'local' sandbox cannot be deleted."
                        ));
                        return;
                    }
                    try {
                        sbMgr.disconnect(id);
                    } catch (Exception ignored) {}
                    sbMgr.evictRuntime(id);
                    boolean removed = registry.removeProfile(id);
                    if (!removed) {
                        sendComputerJsonResponse(exchange, 404, Map.of("status", "error", "error", "Sandbox not found: " + id));
                        return;
                    }
                    if (id.equals(sbMgr.getActiveSandboxId())) {
                        sbMgr.setActiveSandboxId("local");
                    }
                    sendComputerJsonResponse(exchange, 200, Map.of(
                            "status", "deleted",
                            "id", id,
                            "active_sandbox", sbMgr.getActiveSandboxId()
                    ));
                    return;
                }
                exchange.sendResponseHeaders(405, -1);
                exchange.close();
                return;
            }

            switch (action) {
                case "connect" -> {
                    if (!"POST".equalsIgnoreCase(method)) {
                        exchange.sendResponseHeaders(405, -1);
                        exchange.close();
                        return;
                    }
                    if (registry.getProfile(id).isEmpty()) {
                        sendComputerJsonResponse(exchange, 404, Map.of("status", "error", "error", "Sandbox not found: " + id));
                        return;
                    }
                    try {
                        Map<String, Object> res = sbMgr.connect(id);
                        sendComputerJsonResponse(exchange, 200, res);
                    } catch (Exception ce) {
                        sendComputerJsonResponse(exchange, 500, Map.of(
                                "status", "error",
                                "sandbox_id", id,
                                "error", ce.getMessage() != null ? ce.getMessage() : ce.toString()
                        ));
                    }
                }
                case "disconnect" -> {
                    if (!"POST".equalsIgnoreCase(method)) {
                        exchange.sendResponseHeaders(405, -1);
                        exchange.close();
                        return;
                    }
                    boolean disconnected = sbMgr.disconnect(id);
                    sendComputerJsonResponse(exchange, 200, Map.of(
                            "status", disconnected ? "disconnected" : "not_connected",
                            "sandbox_id", id,
                            "disconnected", disconnected
                    ));
                }
                case "use" -> {
                    if (!"POST".equalsIgnoreCase(method)) {
                        exchange.sendResponseHeaders(405, -1);
                        exchange.close();
                        return;
                    }
                    Optional<com.mkpro.infra.sandbox.SandboxProfile> opt = registry.getProfile(id);
                    if (opt.isEmpty()) {
                        sendComputerJsonResponse(exchange, 404, Map.of("status", "error", "error", "Sandbox not found: " + id));
                        return;
                    }
                    sbMgr.setActiveSandboxId(id);
                    sendComputerJsonResponse(exchange, 200, Map.of(
                            "status", "ok",
                            "active_sandbox", sbMgr.getActiveSandboxId(),
                            "sandbox", buildSafeSandboxDto(opt.get(), sbMgr, cm)
                    ));
                }
                case "health" -> {
                    if (!"GET".equalsIgnoreCase(method)) {
                        exchange.sendResponseHeaders(405, -1);
                        exchange.close();
                        return;
                    }
                    com.mkpro.infra.sandbox.SandboxHealth h = sbMgr.checkHealth(id);
                    Map<String, Object> resp = new LinkedHashMap<>(h.toMap());
                    resp.put("status", "ok");
                    sendComputerJsonResponse(exchange, 200, resp);
                }
                default -> sendComputerJsonResponse(exchange, 404, Map.of(
                        "status", "error",
                        "error", "Unknown sandbox action: " + action
                ));
            }
        } catch (Exception e) {
            logger.debug("[RestApiHandler] <<< Sandboxes API Exception: " + e.getMessage());
            sendComputerJsonResponse(exchange, 500, Map.of(
                    "status", "error",
                    "error", e.getMessage() != null ? e.getMessage() : e.toString()
            ));
        }
    }

    private static List<String> parseModifiersJson(JsonNode node) {
        if (node == null || node.isNull()) return List.of();
        List<String> out = new ArrayList<>();
        if (node.isArray()) {
            for (JsonNode item : node) {
                if (item != null && !item.asText("").isBlank()) {
                    out.add(item.asText().trim());
                }
            }
            return out;
        }
        String raw = node.asText("").trim();
        if (!raw.isEmpty()) {
            for (String tok : raw.split("[,+]")) {
                if (!tok.trim().isEmpty()) out.add(tok.trim());
            }
        }
        return out;
    }

    private void handleComputerApi(HttpExchange exchange, String path, String method) throws IOException {
        com.mkpro.infra.computer.VmDesktopSandbox sandbox = com.mkpro.infra.computer.VmDesktopSandbox.getInstance();
        com.mkpro.infra.computer.ComputerUseKillSwitch killSwitch = sandbox.getKillSwitch();
        com.mkpro.infra.computer.macro.MacroRecorderReplayer macroRecorder =
                com.mkpro.infra.computer.macro.MacroRecorderReplayer.getInstance();

        // Enforce CSRF / Origin / Bearer-token verification on /api/computer/* routes
        if (!authorizeComputerRequest(exchange)) {
            return;
        }

        try {
            String alias = resolveSandboxManager().getActiveSandboxId();
            String querySandbox = null;
            String queryAlias = null;
            String querySessionAlias = null;
            String rawQuery = exchange.getRequestURI().getQuery();
            if (rawQuery != null) {
                for (String param : rawQuery.split("&")) {
                    if (param.startsWith("sandbox=")) {
                        querySandbox = URLDecoder.decode(param.substring(8), StandardCharsets.UTF_8).trim();
                    } else if (param.startsWith("alias=")) {
                        queryAlias = URLDecoder.decode(param.substring(6), StandardCharsets.UTF_8).trim();
                    } else if (param.startsWith("sessionAlias=")) {
                        querySessionAlias = URLDecoder.decode(param.substring(13), StandardCharsets.UTF_8).trim();
                    }
                }
            }
            if (querySandbox != null && !querySandbox.isBlank()) {
                alias = querySandbox;
            } else if (queryAlias != null && !queryAlias.isBlank()) {
                alias = queryAlias;
            } else if (querySessionAlias != null && !querySessionAlias.isBlank()) {
                alias = querySessionAlias;
            }

            if ("/api/computer/status".equals(path)) {
                Map<String, Object> resp = new LinkedHashMap<>(sandbox.getStatus(alias));
                String frame = sandbox.getLastFrameBase64(alias);
                if (frame != null && !frame.isEmpty()) {
                    resp.put("lastFrameBase64", frame);
                }
                sendComputerJsonResponse(exchange, 200, resp);
                return;
            }

            if ("/api/computer/stop".equals(path)) {
                if (!"POST".equalsIgnoreCase(method)) {
                    exchange.sendResponseHeaders(405, -1);
                    exchange.close();
                    return;
                }
                String reason = "Emergency stop triggered via Web UI";
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                if (!body.isBlank()) {
                    JsonNode req = mapper.readTree(body);
                    if (req.has("reason") && !req.get("reason").asText().isBlank()) {
                        reason = req.get("reason").asText().trim();
                    }
                }
                boolean alreadyTripped = killSwitch.isTripped();
                killSwitch.trip(reason);
                if (alreadyTripped && com.mkpro.events.MkProEventBus.INSTANCE != null) {
                    com.mkpro.events.MkProEventBus.INSTANCE.emit(
                            com.mkpro.events.MkProEvent.computerControlState("TRIPPED", reason)
                    );
                }
                Map<String, Object> resp = new LinkedHashMap<>(sandbox.getStatus(alias));
                resp.put("status", "ok");
                resp.put("tripped", killSwitch.isTripped());
                resp.put("paused", killSwitch.isPaused());
                sendComputerJsonResponse(exchange, 200, resp);
                return;
            }

            if ("/api/computer/resume".equals(path)) {
                if (!"POST".equalsIgnoreCase(method)) {
                    exchange.sendResponseHeaders(405, -1);
                    exchange.close();
                    return;
                }
                boolean wasActive = killSwitch.isTripped() || killSwitch.isPaused();
                killSwitch.resume();
                if (!wasActive && com.mkpro.events.MkProEventBus.INSTANCE != null) {
                    com.mkpro.events.MkProEventBus.INSTANCE.emit(
                            com.mkpro.events.MkProEvent.computerControlState("READY", "Resumed via Web UI")
                    );
                }
                Map<String, Object> resp = new LinkedHashMap<>(sandbox.getStatus(alias));
                resp.put("status", "ok");
                resp.put("tripped", killSwitch.isTripped());
                resp.put("paused", killSwitch.isPaused());
                sendComputerJsonResponse(exchange, 200, resp);
                return;
            }

            if ("/api/computer/control".equals(path)) {
                if (!"POST".equalsIgnoreCase(method)) {
                    exchange.sendResponseHeaders(405, -1);
                    exchange.close();
                    return;
                }
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                JsonNode req = body.isBlank() ? mapper.createObjectNode() : mapper.readTree(body);
                String cmd = req.path("command").asText("").trim().toLowerCase(Locale.ROOT);
                String reason = req.path("reason").asText("").trim();
                switch (cmd) {
                    case "pause" -> {
                        boolean already = killSwitch.isPaused();
                        killSwitch.pause();
                        if (already && com.mkpro.events.MkProEventBus.INSTANCE != null) {
                            com.mkpro.events.MkProEventBus.INSTANCE.emit(
                                    com.mkpro.events.MkProEvent.computerControlState("PAUSED", reason.isEmpty() ? "Paused by operator" : reason)
                            );
                        }
                    }
                    case "takeover" -> {
                        killSwitch.pause();
                        if (com.mkpro.events.MkProEventBus.INSTANCE != null) {
                            com.mkpro.events.MkProEventBus.INSTANCE.emit(
                                    com.mkpro.events.MkProEvent.computerControlState("TAKEOVER", reason.isEmpty() ? "Human takeover active" : reason)
                            );
                        }
                    }
                    case "resume" -> {
                        boolean wasActive = killSwitch.isTripped() || killSwitch.isPaused();
                        killSwitch.resume();
                        if (!wasActive && com.mkpro.events.MkProEventBus.INSTANCE != null) {
                            com.mkpro.events.MkProEventBus.INSTANCE.emit(
                                    com.mkpro.events.MkProEvent.computerControlState("READY", reason.isEmpty() ? "Resumed by operator" : reason)
                            );
                        }
                    }
                    case "stop" -> {
                        String stopReason = reason.isEmpty() ? "Emergency stop via control API" : reason;
                        boolean already = killSwitch.isTripped();
                        killSwitch.trip(stopReason);
                        if (already && com.mkpro.events.MkProEventBus.INSTANCE != null) {
                            com.mkpro.events.MkProEventBus.INSTANCE.emit(
                                    com.mkpro.events.MkProEvent.computerControlState("TRIPPED", stopReason)
                            );
                        }
                    }
                    case "reset" -> {
                        boolean wasActive = killSwitch.isTripped() || killSwitch.isPaused();
                        killSwitch.reset();
                        sandbox.getSafetyPolicy().resetRuntimeCounters();
                        if (!wasActive && com.mkpro.events.MkProEventBus.INSTANCE != null) {
                            com.mkpro.events.MkProEventBus.INSTANCE.emit(
                                    com.mkpro.events.MkProEvent.computerControlState("READY", "Kill-switch and counters reset")
                            );
                        }
                    }
                    default -> {
                        sendComputerJsonResponse(exchange, 400, Map.of("status", "error", "error", "Unknown control command: " + cmd));
                        return;
                    }
                }
                Map<String, Object> resp = new LinkedHashMap<>(sandbox.getStatus(alias));
                resp.put("status", "ok");
                resp.put("command", cmd);
                sendComputerJsonResponse(exchange, 200, resp);
                return;
            }

            if ("/api/computer/windows".equals(path)) {
                Map<String, Object> winRes = new LinkedHashMap<>(sandbox.windowAction(alias, "list", ""));
                sendComputerJsonResponse(exchange, 200, winRes);
                return;
            }

            if ("/api/computer/inspect".equals(path)) {
                if (!"POST".equalsIgnoreCase(method)) {
                    exchange.sendResponseHeaders(405, -1);
                    exchange.close();
                    return;
                }
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                if (!body.isBlank()) {
                    JsonNode req = mapper.readTree(body);
                    String bodySandbox = firstJsonText(req, "sandbox", "alias", "sessionAlias");
                    if (bodySandbox != null) alias = bodySandbox;
                }
                Map<String, Object> inspectRes = new LinkedHashMap<>(sandbox.inspectUi(alias));
                Map<String, Object> st = sandbox.getStatus(alias);
                for (Map.Entry<String, Object> e : st.entrySet()) {
                    inspectRes.putIfAbsent(e.getKey(), e.getValue());
                }
                String frame = sandbox.getLastFrameBase64(alias);
                if (frame != null && !frame.isEmpty()) {
                    inspectRes.put("lastFrameBase64", frame);
                }
                sendComputerJsonResponse(exchange, 200, inspectRes);
                return;
            }

            if ("/api/computer/macros".equals(path)) {
                if ("GET".equalsIgnoreCase(method)) {
                    Map<String, Object> resp = new LinkedHashMap<>();
                    resp.put("status", "ok");
                    resp.put("recording", macroRecorder.isRecording());
                    resp.put("activeMacro", macroRecorder.getActiveMacroName());
                    resp.put("recordedSteps", macroRecorder.getRecordedStepCount());
                    resp.put("macros", macroRecorder.listMacros());
                    sendComputerJsonResponse(exchange, 200, resp);
                    return;
                }
                if (!"POST".equalsIgnoreCase(method)) {
                    exchange.sendResponseHeaders(405, -1);
                    exchange.close();
                    return;
                }
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                JsonNode req = body.isBlank() ? mapper.createObjectNode() : mapper.readTree(body);
                String bodySandbox = firstJsonText(req, "sandbox", "alias", "sessionAlias");
                if (bodySandbox != null) alias = bodySandbox;
                String act = req.path("action").asText("list").trim().toLowerCase(Locale.ROOT);
                String name = req.path("name").asText("").trim();
                String desc = req.path("description").asText("").trim();

                Map<String, Object> macroRes;
                switch (act) {
                    case "record_start" -> macroRes = new LinkedHashMap<>(macroRecorder.startRecording(name, desc));
                    case "record_stop" -> macroRes = new LinkedHashMap<>(macroRecorder.stopRecording());
                    case "replay" -> {
                        Map<String, String> vars = new LinkedHashMap<>();
                        if (req.has("variables") && req.get("variables").isObject()) {
                            Iterator<Map.Entry<String, JsonNode>> it = req.get("variables").fields();
                            while (it.hasNext()) {
                                Map.Entry<String, JsonNode> e = it.next();
                                vars.put(e.getKey(), e.getValue().asText(""));
                            }
                        } else if (req.has("variables_json") && req.get("variables_json").isTextual()) {
                            vars.putAll(com.mkpro.infra.computer.macro.MacroRecorderReplayer.parseVariablesJson(
                                    req.get("variables_json").asText("")));
                        }
                        macroRes = new LinkedHashMap<>(macroRecorder.replay(name, alias, sandbox, vars));
                        String frame = sandbox.getLastFrameBase64(alias);
                        if (frame != null && !frame.isEmpty()) {
                            macroRes.put("lastFrameBase64", frame);
                        }
                    }
                    case "list" -> {
                        macroRes = new LinkedHashMap<>();
                        macroRes.put("status", "ok");
                        macroRes.put("recording", macroRecorder.isRecording());
                        macroRes.put("activeMacro", macroRecorder.getActiveMacroName());
                        macroRes.put("macros", macroRecorder.listMacros());
                    }
                    default -> {
                        sendComputerJsonResponse(exchange, 400, Map.of("status", "error", "error", "Unknown macro action: " + act));
                        return;
                    }
                }
                sendComputerJsonResponse(exchange, 200, macroRes);
                return;
            }

            if ("/api/computer/approve".equals(path)) {
                if (!"POST".equalsIgnoreCase(method)) {
                    exchange.sendResponseHeaders(405, -1);
                    exchange.close();
                    return;
                }
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                JsonNode req = body.isBlank() ? mapper.createObjectNode() : mapper.readTree(body);
                String id = req.path("id").asText("").trim();
                boolean approved = com.mkpro.events.ComputerApprovalService.INSTANCE != null
                        && com.mkpro.events.ComputerApprovalService.INSTANCE.approve(id);
                sendComputerJsonResponse(exchange, 200, Map.of("status", "ok", "id", id, "approved", approved));
                return;
            }

            if ("/api/computer/reject".equals(path)) {
                if (!"POST".equalsIgnoreCase(method)) {
                    exchange.sendResponseHeaders(405, -1);
                    exchange.close();
                    return;
                }
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                JsonNode req = body.isBlank() ? mapper.createObjectNode() : mapper.readTree(body);
                String id = req.path("id").asText("").trim();
                String reason = req.path("reason").asText("rejected_via_web_ui");
                boolean rejected = com.mkpro.events.ComputerApprovalService.INSTANCE != null
                        && com.mkpro.events.ComputerApprovalService.INSTANCE.reject(id, reason);
                sendComputerJsonResponse(exchange, 200, Map.of("status", "ok", "id", id, "rejected", rejected));
                return;
            }

            if ("/api/computer/init".equals(path)) {
                if (!"POST".equalsIgnoreCase(method)) {
                    exchange.sendResponseHeaders(405, -1);
                    exchange.close();
                    return;
                }
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                String backend = "ssh";
                String image = null;
                String container = null;
                if (!body.isBlank()) {
                    JsonNode req = mapper.readTree(body);
                    String bodySandbox = firstJsonText(req, "sandbox", "alias", "sessionAlias");
                    if (bodySandbox != null) alias = bodySandbox;
                    if (req.has("backend") && !req.get("backend").asText().isBlank()) {
                        backend = req.get("backend").asText().trim().toLowerCase(Locale.ROOT);
                    }
                    if (req.has("image") && !req.get("image").asText().isBlank()) {
                        image = req.get("image").asText().trim();
                    }
                    if (req.has("container") && !req.get("container").asText().isBlank()) {
                        container = req.get("container").asText().trim();
                    }
                }
                Map<String, Object> initRes = "docker".equals(backend)
                        ? new LinkedHashMap<>(sandbox.initDockerDesktop(image, container))
                        : new LinkedHashMap<>(sandbox.initVmDesktop(alias));
                if ("ok".equals(initRes.get("status"))) {
                    Map<String, Object> snap = sandbox.captureScreenshot(alias, null, null, "Init Desktop", true);
                    initRes.putAll(snap);
                    initRes.put("status", "ok");
                }
                String frame = sandbox.getLastFrameBase64(alias);
                if (frame != null && !frame.isEmpty()) {
                    initRes.put("lastFrameBase64", frame);
                }
                sendComputerJsonResponse(exchange, 200, initRes);
                return;
            }

            if ("/api/computer/screenshot".equals(path)) {
                String crop = null;
                if ("POST".equalsIgnoreCase(method)) {
                    String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                    if (!body.isBlank()) {
                        JsonNode req = mapper.readTree(body);
                        String bodySandbox = firstJsonText(req, "sandbox", "alias", "sessionAlias");
                        if (bodySandbox != null) alias = bodySandbox;
                        if (req.has("crop") && !req.get("crop").asText().isBlank()) {
                            crop = req.get("crop").asText().trim();
                        }
                    }
                }
                Map<String, Object> snap = new LinkedHashMap<>(sandbox.captureScreenshot(alias, null, null, "Manual Refresh", true, crop));
                Map<String, Object> st = sandbox.getStatus(alias);
                for (Map.Entry<String, Object> e : st.entrySet()) {
                    snap.putIfAbsent(e.getKey(), e.getValue());
                }
                String frame = sandbox.getLastFrameBase64(alias);
                if (frame != null && !frame.isEmpty()) {
                    snap.put("lastFrameBase64", frame);
                }
                sendComputerJsonResponse(exchange, 200, snap);
                return;
            }

            if ("/api/computer/action".equals(path)) {
                if (!"POST".equalsIgnoreCase(method)) {
                    exchange.sendResponseHeaders(405, -1);
                    exchange.close();
                    return;
                }
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                JsonNode req = body.isBlank() ? mapper.createObjectNode() : mapper.readTree(body);
                String bodySandbox = firstJsonText(req, "sandbox", "alias", "sessionAlias");
                if (bodySandbox != null) alias = bodySandbox;
                String action = req.has("action") ? req.get("action").asText("click").trim().toLowerCase(Locale.ROOT) : "click";
                Integer xObj = req.has("x") && !req.get("x").isNull() ? req.get("x").asInt(500) : null;
                Integer yObj = req.has("y") && !req.get("y").isNull() ? req.get("y").asInt(500) : null;
                int x = xObj != null ? xObj : 500;
                int y = yObj != null ? yObj : 500;
                int fromX = req.has("from_x") ? req.get("from_x").asInt(x) : (req.has("fromX") ? req.get("fromX").asInt(x) : x);
                int fromY = req.has("from_y") ? req.get("from_y").asInt(y) : (req.has("fromY") ? req.get("fromY").asInt(y) : y);
                Integer elementId = req.has("element_id") && !req.get("element_id").isNull() ? req.get("element_id").asInt() : null;
                String button = req.has("button") && !req.get("button").asText().isBlank() ? req.get("button").asText("left") : "left";
                List<String> modifiers = parseModifiersJson(req.get("modifiers"));
                int steps = req.has("steps") ? req.get("steps").asInt(10) : 10;
                String text = req.has("text") ? req.get("text").asText("") : "";
                String key = req.has("key") ? req.get("key").asText("Return") : "Return";
                String command = req.has("command") ? req.get("command").asText("") : "";
                String url = req.has("url") ? req.get("url").asText("") : text;
                String direction = req.has("direction") ? req.get("direction").asText("down") : "down";
                int clicks = req.has("clicks") ? req.get("clicks").asInt(4) : 4;
                boolean hasDxDy = req.has("dx") || req.has("dy");
                int dx = req.has("dx") ? req.get("dx").asInt(0) : 0;
                int dy = req.has("dy") ? req.get("dy").asInt(0) : 0;
                boolean pressEnter = !req.has("pressEnter") || req.get("pressEnter").asBoolean(true);
                if (req.has("press_enter")) {
                    pressEnter = req.get("press_enter").asBoolean(pressEnter);
                }
                boolean secret = req.has("secret") && req.get("secret").asBoolean(false);
                String query = req.has("query") ? req.get("query").asText("") : text;

                Map<String, Object> actionRes;
                switch (action) {
                    case "mode": {
                        String newMode = req.has("mode") ? req.get("mode").asText("vm") : "vm";
                        sandbox.setMode(newMode);
                        if (com.mkpro.events.MkProEventBus.INSTANCE != null) {
                            com.mkpro.events.MkProEventBus.INSTANCE.emit(
                                    com.mkpro.events.MkProEvent.computerControlState("MODE_CHANGED", "Mode switched to " + sandbox.getComputerUseMode().name())
                            );
                        }
                        actionRes = new LinkedHashMap<>(sandbox.getStatus(alias));
                        actionRes.put("status", "ok");
                        break;
                    }
                    case "click":
                        actionRes = new LinkedHashMap<>(sandbox.click(alias, xObj, yObj, elementId, button, req.path("click_count").asInt(1), modifiers));
                        break;
                    case "double_click":
                        actionRes = new LinkedHashMap<>(sandbox.click(alias, xObj, yObj, elementId, button, 2, modifiers));
                        break;
                    case "triple_click":
                        actionRes = new LinkedHashMap<>(sandbox.click(alias, xObj, yObj, elementId, button, 3, modifiers));
                        break;
                    case "right_click":
                        actionRes = new LinkedHashMap<>(sandbox.click(alias, xObj, yObj, elementId, "right", 1, modifiers));
                        break;
                    case "middle_click":
                        actionRes = new LinkedHashMap<>(sandbox.click(alias, xObj, yObj, elementId, "middle", 1, modifiers));
                        break;
                    case "move":
                        actionRes = new LinkedHashMap<>(sandbox.moveOrDrag(alias, "move", fromX, fromY, x, y, button, steps));
                        break;
                    case "drag":
                        actionRes = new LinkedHashMap<>(sandbox.moveOrDrag(alias, "drag", fromX, fromY, x, y, button, steps));
                        break;
                    case "mouse_down":
                        actionRes = new LinkedHashMap<>(sandbox.moveOrDrag(alias, "mouse_down", fromX, fromY, x, y, button, 1));
                        break;
                    case "mouse_up":
                        actionRes = new LinkedHashMap<>(sandbox.moveOrDrag(alias, "mouse_up", fromX, fromY, x, y, button, 1));
                        break;
                    case "type":
                        actionRes = new LinkedHashMap<>(sandbox.type(alias, text, pressEnter, secret));
                        break;
                    case "key":
                        actionRes = new LinkedHashMap<>(sandbox.key(alias, key));
                        break;
                    case "scroll":
                        actionRes = hasDxDy
                                ? new LinkedHashMap<>(sandbox.scroll(alias, x, y, dx, dy))
                                : new LinkedHashMap<>(sandbox.scroll(alias, x, y, direction, clicks));
                        break;
                    case "launch":
                        actionRes = new LinkedHashMap<>(sandbox.launchApp(alias, command));
                        break;
                    case "wait": {
                        String waitMode = req.has("wait_mode") ? req.get("wait_mode").asText("change")
                                : (req.has("mode") ? req.get("mode").asText("change") : "change");
                        long timeoutMs = req.has("timeout_ms") ? req.get("timeout_ms").asLong(5000L) : 5000L;
                        double threshold = req.has("threshold_percent") ? req.get("threshold_percent").asDouble(0.5) : 0.5;
                        actionRes = new LinkedHashMap<>(sandbox.waitForScreen(alias, waitMode, timeoutMs, threshold));
                        break;
                    }
                    case "window_focus":
                        actionRes = new LinkedHashMap<>(sandbox.windowAction(alias, "focus", query));
                        break;
                    case "window_minimize":
                        actionRes = new LinkedHashMap<>(sandbox.windowAction(alias, "minimize", query));
                        break;
                    case "window_maximize":
                        actionRes = new LinkedHashMap<>(sandbox.windowAction(alias, "maximize", query));
                        break;
                    case "window_restore":
                        actionRes = new LinkedHashMap<>(sandbox.windowAction(alias, "restore", query));
                        break;
                    case "open_url": {
                        String targetUrl = url != null ? url.trim() : "";
                        if (!targetUrl.isEmpty() && !targetUrl.contains("://") && !"about:blank".equalsIgnoreCase(targetUrl)) {
                            targetUrl = "https://" + targetUrl;
                        }
                        Optional<String> urlErr = com.mkpro.infra.computer.ComputerSafetyPolicy.validateUrl(targetUrl);
                        if (urlErr.isPresent()) {
                            actionRes = new LinkedHashMap<>(Map.of("status", "error", "error", urlErr.get()));
                            break;
                        }
                        if ("vm".equalsIgnoreCase(sandbox.getMode()) && com.mkpro.infra.ssh.SshSessionManager.getInstance().hasActiveSession(alias)) {
                            String safeUrl = targetUrl.replace("'", "");
                            String browserCmd = "chromium-browser --no-sandbox --window-size=1280,800 " + safeUrl;
                            actionRes = new LinkedHashMap<>(sandbox.launchApp(alias, browserCmd));
                        } else {
                            Map<String, Object> openArgs = new LinkedHashMap<>();
                            openArgs.put("url", targetUrl);
                            openArgs.put("target", sandbox.getMode());
                            actionRes = new LinkedHashMap<>(com.mkpro.tools.BrowserUseTools.createOpenTool().runAsync(openArgs, null).blockingGet());
                        }
                        break;
                    }
                    default:
                        sendComputerJsonResponse(exchange, 400, Map.of("status", "error", "error", "Unknown computer action: " + action));
                        return;
                }

                Map<String, Object> st = sandbox.getStatus(alias);
                for (Map.Entry<String, Object> e : st.entrySet()) {
                    actionRes.putIfAbsent(e.getKey(), e.getValue());
                }
                String frame = sandbox.getLastFrameBase64(alias);
                if (frame != null && !frame.isEmpty()) {
                    actionRes.put("lastFrameBase64", frame);
                }
                sendComputerJsonResponse(exchange, 200, actionRes);
                return;
            }

            sendComputerJsonResponse(exchange, 404, Map.of("status", "error", "error", "Unknown computer endpoint: " + path));
        } catch (Exception e) {
            logger.debug("[RestApiHandler] <<< Computer API Exception: " + e.getMessage());
            sendComputerJsonResponse(exchange, 500, Map.of("status", "error", "error", e.getMessage() != null ? e.getMessage() : e.toString()));
        }
    }

    // ========================================================================
    // New API Handlers
    // ========================================================================

    private void handleModelsApi(HttpExchange exchange) throws IOException {
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("models", com.mkpro.config.ModelRegistry.getAllModels());
        List<String> providers = Arrays.stream(com.mkpro.models.Provider.values())
            .map(Enum::name)
            .collect(Collectors.toList());
        response.put("providers", providers);
        sendJsonResponse(exchange, 200, response);
    }

    private void handleTeamsApi(HttpExchange exchange) throws IOException {
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("teams", List.of("full", "coding", "minimal", "sysadmin", "research", "data_science"));
        response.put("active", "full");
        sendJsonResponse(exchange, 200, response);
    }

    private void handleGoalsApi(HttpExchange exchange) throws IOException {
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("goals", centralMemory != null ? centralMemory.getGoals(".") : List.of());
        sendJsonResponse(exchange, 200, response);
    }

    // ========================================================================
    // Tasks and Notes API Handlers
    // ========================================================================

    private void handleTasksApi(HttpExchange exchange) throws IOException {
        String method = exchange.getRequestMethod();
        if ("GET".equalsIgnoreCase(method)) {
            List<TaskItem> tasks = centralMemory != null ? centralMemory.getAllTasks() : List.of();
            sendJsonResponse(exchange, 200, tasks);
        } else if ("POST".equalsIgnoreCase(method)) {
            try {
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                TaskItem task = mapper.readValue(body, TaskItem.class);
                TaskItem saved = centralMemory != null ? centralMemory.saveTask(task) : null;
                sendJsonResponse(exchange, 201, saved);
            } catch (Exception e) {
                sendJsonError(exchange, 400, "Failed to create task: " + e.getMessage());
            }
        } else {
            exchange.sendResponseHeaders(405, -1);
            exchange.close();
        }
    }

    private void handleTasksWithIdApi(HttpExchange exchange, String path) throws IOException {
        String sub = path.substring("/api/tasks/".length());
        if (sub.endsWith("/")) {
            sub = sub.substring(0, sub.length() - 1);
        }
        if (sub.isEmpty()) {
            handleTasksApi(exchange);
            return;
        }

        if (sub.endsWith("/toggle")) {
            String id = sub.substring(0, sub.length() - "/toggle".length());
            if (id.endsWith("/")) {
                id = id.substring(0, id.length() - 1);
            }
            id = URLDecoder.decode(id, StandardCharsets.UTF_8);
            String method = exchange.getRequestMethod();
            if ("POST".equalsIgnoreCase(method) || "PATCH".equalsIgnoreCase(method)) {
                TaskItem toggled = centralMemory != null ? centralMemory.toggleTask(id) : null;
                if (toggled != null) {
                    sendJsonResponse(exchange, 200, toggled);
                } else {
                    sendJsonError(exchange, 404, "Task not found: " + id);
                }
            } else {
                exchange.sendResponseHeaders(405, -1);
                exchange.close();
            }
            return;
        }

        String id = URLDecoder.decode(sub, StandardCharsets.UTF_8);
        String method = exchange.getRequestMethod();

        if ("GET".equalsIgnoreCase(method)) {
            TaskItem task = centralMemory != null ? centralMemory.getTask(id) : null;
            if (task != null) {
                sendJsonResponse(exchange, 200, task);
            } else {
                sendJsonError(exchange, 404, "Task not found: " + id);
            }
        } else if ("PUT".equalsIgnoreCase(method)) {
            try {
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                TaskItem task = mapper.readValue(body, TaskItem.class);
                task.setId(id);
                TaskItem saved = centralMemory != null ? centralMemory.saveTask(task) : null;
                sendJsonResponse(exchange, 200, saved);
            } catch (Exception e) {
                sendJsonError(exchange, 400, "Failed to update task: " + e.getMessage());
            }
        } else if ("DELETE".equalsIgnoreCase(method)) {
            if (centralMemory != null) {
                centralMemory.deleteTask(id);
            }
            sendJsonResponse(exchange, 200, Map.of("status", "deleted", "id", id));
        } else {
            exchange.sendResponseHeaders(405, -1);
            exchange.close();
        }
    }

    private void handleNotesApi(HttpExchange exchange) throws IOException {
        String method = exchange.getRequestMethod();
        if ("GET".equalsIgnoreCase(method)) {
            List<NoteItem> notes = centralMemory != null ? centralMemory.getAllNotes() : List.of();
            sendJsonResponse(exchange, 200, notes);
        } else if ("POST".equalsIgnoreCase(method)) {
            try {
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                NoteItem note = mapper.readValue(body, NoteItem.class);
                NoteItem saved = centralMemory != null ? centralMemory.saveNote(note) : null;
                sendJsonResponse(exchange, 201, saved);
            } catch (Exception e) {
                sendJsonError(exchange, 400, "Failed to create note: " + e.getMessage());
            }
        } else {
            exchange.sendResponseHeaders(405, -1);
            exchange.close();
        }
    }

    private void handleNotesWithIdApi(HttpExchange exchange, String path) throws IOException {
        String sub = path.substring("/api/notes/".length());
        if (sub.endsWith("/")) {
            sub = sub.substring(0, sub.length() - 1);
        }
        if (sub.isEmpty()) {
            handleNotesApi(exchange);
            return;
        }

        String id = URLDecoder.decode(sub, StandardCharsets.UTF_8);
        String method = exchange.getRequestMethod();

        if ("GET".equalsIgnoreCase(method)) {
            NoteItem note = centralMemory != null ? centralMemory.getNote(id) : null;
            if (note != null) {
                sendJsonResponse(exchange, 200, note);
            } else {
                sendJsonError(exchange, 404, "Note not found: " + id);
            }
        } else if ("PUT".equalsIgnoreCase(method)) {
            try {
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                NoteItem note = mapper.readValue(body, NoteItem.class);
                note.setId(id);
                NoteItem saved = centralMemory != null ? centralMemory.saveNote(note) : null;
                sendJsonResponse(exchange, 200, saved);
            } catch (Exception e) {
                sendJsonError(exchange, 400, "Failed to update note: " + e.getMessage());
            }
        } else if ("DELETE".equalsIgnoreCase(method)) {
            if (centralMemory != null) {
                centralMemory.deleteNote(id);
            }
            sendJsonResponse(exchange, 200, Map.of("status", "deleted", "id", id));
        } else {
            exchange.sendResponseHeaders(405, -1);
            exchange.close();
        }
    }

    private void handleMqStatusApi(HttpExchange exchange) throws IOException {
        com.mkpro.CentralMemory cm = centralMemory != null ? centralMemory : com.mkpro.CentralMemory.getInstance();
        com.mkpro.infra.mq.RabbitMqWorkerService w = mkproContext != null ? mkproContext.getRabbitMqWorkerService() : null;
        com.mkpro.infra.mq.MqConfig cfg = (w != null && w.getConfig() != null) ? w.getConfig() : com.mkpro.infra.mq.MqConfig.fromEnvAndMemory(cm);
        Map<String, Object> st = new LinkedHashMap<>();
        boolean running = w != null && w.isRunning();
        st.put("running", running);
        st.put("activeMode", running ? w.getActiveMode() : "NONE");
        st.put("configuredMode", cfg.getMode());
        st.put("workerInstanceId", w != null ? w.getWorkerInstanceId() : "");
        st.put("internalHttpPort", w != null ? w.getBoundInternalHttpPort() : cfg.getInternalHttpPort());
        st.put("host", cfg.getHost());
        st.put("port", cfg.getPort());
        st.put("taskQueue", cfg.getTaskQueue());
        st.put("resultQueue", cfg.getResultQueue());
        st.put("dlqQueue", cfg.getDlqQueue());
        st.put("pendingCount", w != null ? w.getInternalPendingCount() : 0);
        st.put("resultCount", w != null ? w.getInternalResultCount() : 0);
        st.put("dlqCount", w != null ? w.getInternalDlqCount() : 0);
        st.put("tasksProcessed", w != null ? w.getTasksProcessed() : 0L);
        st.put("tasksSucceeded", w != null ? w.getTasksSucceeded() : 0L);
        st.put("tasksFailed", w != null ? w.getTasksFailed() : 0L);
        st.put("activeTasks", w != null ? w.getActiveTasks() : 0);
        sendJsonResponse(exchange, 200, st);
    }

    private void handleMqResultsApi(HttpExchange exchange) throws IOException {
        int limit = 20;
        String q = exchange.getRequestURI().getQuery();
        if (q != null) {
            for (String pr : q.split("&")) if (pr.startsWith("limit=")) { try { limit = Integer.parseInt(pr.substring(6)); } catch (Exception ignored) {} }
        }
        com.mkpro.infra.mq.RabbitMqWorkerService w = mkproContext != null ? mkproContext.getRabbitMqWorkerService() : null;
        List<com.mkpro.infra.mq.MqResultMessage> res = w != null ? w.getRecentResults(limit) : Collections.emptyList();
        sendJsonResponse(exchange, 200, Map.of("results", res));
    }

    private void handleMqControlApi(HttpExchange exchange) throws IOException {
        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) { exchange.sendResponseHeaders(405, -1); exchange.close(); return; }
        try {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            JsonNode req = body.isBlank() ? mapper.createObjectNode() : mapper.readTree(body);
            String action = req.has("action") ? req.get("action").asText("start").trim().toLowerCase() : "start";
            String mode = req.has("mode") ? req.get("mode").asText("AUTO").trim().toUpperCase() : "AUTO";
            com.mkpro.CentralMemory cm = centralMemory != null ? centralMemory : com.mkpro.CentralMemory.getInstance();
            if ("stop".equals(action) || "off".equals(action)) {
                if (mkproContext != null && mkproContext.getRabbitMqWorkerService() != null) {
                    mkproContext.getRabbitMqWorkerService().stop();
                    mkproContext.setRabbitMqWorkerService(null);
                }
                handleMqStatusApi(exchange);
                return;
            }
            if ("internal".equals(action) || "rabbitmq".equals(action) || "auto".equals(action)) mode = action.toUpperCase();
            if (mkproContext != null && mkproContext.getRabbitMqWorkerService() != null) {
                mkproContext.getRabbitMqWorkerService().stop();
                mkproContext.setRabbitMqWorkerService(null);
            }
            com.mkpro.infra.mq.MqConfig cfg = com.mkpro.infra.mq.MqConfig.fromEnvAndMemory(cm);
            cfg.setMode(mode);
            cfg.saveToMemory(cm);
            com.mkpro.infra.mq.RabbitMqWorkerService w = new com.mkpro.infra.mq.RabbitMqWorkerService(cfg, mkproContext);
            w.start();
            if (mkproContext != null) mkproContext.setRabbitMqWorkerService(w);
            handleMqStatusApi(exchange);
        } catch (Exception e) {
            sendJsonError(exchange, 500, e.getMessage());
        }
    }

    private void handleMqSendApi(HttpExchange exchange) throws IOException {
        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) { exchange.sendResponseHeaders(405, -1); exchange.close(); return; }
        try {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            JsonNode req = mapper.readTree(body);
            String prompt = req.has("prompt") ? req.get("prompt").asText("").trim() : "";
            String agent = req.has("targetAgent") ? req.get("targetAgent").asText("Coordinator").trim() : (req.has("agent") ? req.get("agent").asText("Coordinator").trim() : "Coordinator");
            if (prompt.isEmpty()) { sendJsonError(exchange, 400, "prompt is required"); return; }
            com.mkpro.CentralMemory cm = centralMemory != null ? centralMemory : com.mkpro.CentralMemory.getInstance();
            com.mkpro.infra.mq.RabbitMqWorkerService w = mkproContext != null ? mkproContext.getRabbitMqWorkerService() : null;
            if (w == null || !w.isRunning()) {
                com.mkpro.infra.mq.MqConfig cfg = com.mkpro.infra.mq.MqConfig.fromEnvAndMemory(cm);
                w = new com.mkpro.infra.mq.RabbitMqWorkerService(cfg, mkproContext);
                try { w.start(); } catch (Exception ignored) {}
                if (mkproContext != null) mkproContext.setRabbitMqWorkerService(w);
            }
            String taskId = w.publishTask(prompt, agent, null);
            sendJsonResponse(exchange, 200, Map.of("status", "enqueued", "taskId", taskId, "targetAgent", agent, "activeMode", w.getActiveMode()));
        } catch (Exception e) {
            sendJsonError(exchange, 500, e.getMessage());
        }
    }

    private void handleMqSchedules(HttpExchange exchange) throws IOException {
        String method = exchange.getRequestMethod().toUpperCase();
        com.mkpro.infra.mq.JobScheduleManager mgr = com.mkpro.infra.mq.JobScheduleManager.getInstance();

        if ("GET".equals(method)) {
            sendJsonResponse(exchange, 200, Map.of("schedules", mgr.listSchedules()));
            return;
        }

        if ("DELETE".equals(method)) {
            String id = "";
            String rawQuery = exchange.getRequestURI().getQuery();
            if (rawQuery != null) {
                for (String param : rawQuery.split("&")) {
                    if (param.startsWith("id=")) {
                        id = URLDecoder.decode(param.substring(3), StandardCharsets.UTF_8).trim();
                    }
                }
            }
            if (id.isEmpty()) {
                try {
                    String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                    if (!body.isBlank()) {
                        JsonNode req = mapper.readTree(body);
                        if (req.has("id")) id = req.get("id").asText("").trim();
                    }
                } catch (Exception ignored) {}
            }
            if (id.isEmpty()) {
                sendJsonError(exchange, 400, "id is required");
                return;
            }
            boolean removed = mgr.removeSchedule(id);
            sendJsonResponse(exchange, 200, Map.of("status", removed ? "deleted" : "not_found", "id", id, "schedules", mgr.listSchedules()));
            return;
        }

        if ("POST".equals(method)) {
            try {
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                JsonNode req = body.isBlank() ? mapper.createObjectNode() : mapper.readTree(body);
                String action = req.has("action") ? req.get("action").asText("").trim().toLowerCase() : "";
                if (action.isEmpty() && req.has("prompt")) {
                    action = "create";
                }

                switch (action) {
                    case "create":
                    case "add": {
                        String name = req.has("name") ? req.get("name").asText("").trim() : "";
                        String prompt = req.has("prompt") ? req.get("prompt").asText("").trim() : "";
                        String targetAgent = req.has("targetAgent") ? req.get("targetAgent").asText("Coordinator").trim()
                            : (req.has("agent") ? req.get("agent").asText("Coordinator").trim() : "Coordinator");
                        int intervalSeconds = req.has("intervalSeconds") ? req.get("intervalSeconds").asInt(0)
                            : (req.has("interval") ? req.get("interval").asInt(0) : 0);
                        boolean triggerOnEdit = req.has("triggerOnEdit") && req.get("triggerOnEdit").asBoolean(false);

                        if (prompt.isEmpty()) {
                            sendJsonError(exchange, 400, "prompt is required");
                            return;
                        }

                        ensureMqWorkerRunning();
                        com.mkpro.infra.mq.JobScheduleManager.ScheduledJob job =
                            mgr.addSchedule(name, prompt, targetAgent, intervalSeconds, triggerOnEdit);
                        sendJsonResponse(exchange, 200, Map.of(
                            "status", "created",
                            "schedule", job,
                            "schedules", mgr.listSchedules()
                        ));
                        return;
                    }
                    case "toggle": {
                        String id = req.has("id") ? req.get("id").asText("").trim() : "";
                        if (id.isEmpty()) {
                            sendJsonError(exchange, 400, "id is required");
                            return;
                        }
                        boolean ok;
                        if (req.has("enabled") && !req.get("enabled").isNull()) {
                            ok = mgr.toggleSchedule(id, req.get("enabled").asBoolean());
                        } else {
                            ok = mgr.toggleSchedule(id);
                        }
                        if (!ok) {
                            sendJsonError(exchange, 404, "Schedule not found: " + id);
                            return;
                        }
                        sendJsonResponse(exchange, 200, Map.of(
                            "status", "toggled",
                            "id", id,
                            "schedule", mgr.getSchedule(id),
                            "schedules", mgr.listSchedules()
                        ));
                        return;
                    }
                    case "run":
                    case "trigger": {
                        String id = req.has("id") ? req.get("id").asText("").trim() : "";
                        if (id.isEmpty()) {
                            sendJsonError(exchange, 400, "id is required");
                            return;
                        }
                        ensureMqWorkerRunning();
                        boolean ok = mgr.triggerNow(id);
                        if (!ok) {
                            sendJsonError(exchange, 404, "Schedule not found: " + id);
                            return;
                        }
                        sendJsonResponse(exchange, 200, Map.of(
                            "status", "triggered",
                            "id", id,
                            "schedule", mgr.getSchedule(id),
                            "schedules", mgr.listSchedules()
                        ));
                        return;
                    }
                    case "delete":
                    case "remove": {
                        String id = req.has("id") ? req.get("id").asText("").trim() : "";
                        if (id.isEmpty()) {
                            sendJsonError(exchange, 400, "id is required");
                            return;
                        }
                        boolean removed = mgr.removeSchedule(id);
                        sendJsonResponse(exchange, 200, Map.of(
                            "status", removed ? "deleted" : "not_found",
                            "id", id,
                            "schedules", mgr.listSchedules()
                        ));
                        return;
                    }
                    default:
                        sendJsonError(exchange, 400, "Unsupported action: " + action);
                        return;
                }
            } catch (Exception e) {
                sendJsonError(exchange, 500, e.getMessage());
                return;
            }
        }

        exchange.sendResponseHeaders(405, -1);
        exchange.close();
    }

    private void ensureMqWorkerRunning() {
        try {
            com.mkpro.infra.mq.RabbitMqWorkerService w = mkproContext != null
                ? mkproContext.getRabbitMqWorkerService()
                : com.mkpro.infra.mq.RabbitMqWorkerService.getInstance();
            if (w == null || !w.isRunning()) {
                com.mkpro.CentralMemory cm = centralMemory != null ? centralMemory : com.mkpro.CentralMemory.getInstance();
                com.mkpro.infra.mq.MqConfig cfg = com.mkpro.infra.mq.MqConfig.fromEnvAndMemory(cm);
                w = new com.mkpro.infra.mq.RabbitMqWorkerService(cfg, mkproContext);
                try { w.start(); } catch (Exception ignored) {}
                if (mkproContext != null) mkproContext.setRabbitMqWorkerService(w);
            }
        } catch (Exception ignored) {}
    }

    private com.mkpro.CentralMemory resolveCm() { return centralMemory != null ? centralMemory : (mkproContext != null && mkproContext.getCentralMemory() != null ? mkproContext.getCentralMemory() : com.mkpro.CentralMemory.getInstance()); }
    private String resolveProjectName() { return java.nio.file.Paths.get(com.mkpro.CentralMemory.getCurrentProjectPath()).getFileName().toString(); }
    private void handleSessionsApi(HttpExchange exchange) throws IOException { handleSessionsListApi(exchange); }
    private void handleSessionsListApi(HttpExchange exchange) throws IOException {
        com.mkpro.CentralMemory cm = resolveCm();
        Map<String, String> map = cm.getProjectSessions();
        String active = cm.getActiveSessionName();
        List<Map<String, Object>> list = new ArrayList<>();
        map.forEach((k, sid) -> {
            int eventCount = 0;
            if (mkproContext != null && mkproContext.getSessionService() != null && sid != null) {
                try {
                    com.google.adk.sessions.Session s = mkproContext.getSessionService().getSession(new com.google.adk.sessions.SessionKey("mkpro", "Coordinator", sid), com.google.adk.sessions.GetSessionConfig.builder().build()).blockingGet();
                    if (s != null && s.events() != null) eventCount = s.events().size();
                } catch (Exception ignored) {}
            }
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("name", k); item.put("sessionId", sid); item.put("active", k.equals(active)); item.put("eventCount", eventCount);
            list.add(item);
        });
        sendJsonResponse(exchange, 200, Map.of("active", active, "activeSession", active, "projectName", resolveProjectName(), "activeSessionId", cm.getActiveSessionId(), "sessions", list, "sessionMap", map));
    }
    private void handleSessionSwitchApi(HttpExchange exchange) throws IOException { handleSessionsSwitchApi(exchange); }
    private void handleSessionsSwitchApi(HttpExchange exchange) throws IOException {
  if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) { exchange.sendResponseHeaders(405, -1); return; }
  String b = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
  JsonNode r = b.isBlank() ? mapper.createObjectNode() : mapper.readTree(b);
  String name = r.has("name") ? r.get("name").asText("default").trim() : "default";
  com.mkpro.commands.impl.SessionCommand.switchSession(name, mkproContext);
  com.mkpro.CentralMemory cm = resolveCm();
  sendJsonResponse(exchange, 200, Map.of("status", "switched", "active", cm.getActiveSessionName(), "activeSession", cm.getActiveSessionName(), "projectName", resolveProjectName(), "sessionId", cm.getActiveSessionId()));
}
private void handleSessionRenameApi(HttpExchange exchange) throws IOException {
  if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) { exchange.sendResponseHeaders(405, -1); return; }
  JsonNode r = mapper.readTree(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
  String o = r.has("oldName") ? r.get("oldName").asText("").trim() : (r.has("old") ? r.get("old").asText("").trim() : "");
  String n = r.has("newName") ? r.get("newName").asText("").trim() : (r.has("new") ? r.get("new").asText("").trim() : "");
  com.mkpro.CentralMemory cm = resolveCm();
  if (!cm.renameProjectSession(o, n)) { sendJsonError(exchange, 400, "Failed to rename session"); return; }
  sendJsonResponse(exchange, 200, Map.of("status", "renamed", "active", cm.getActiveSessionName()));
}
    private void handleSessionDeleteApi(HttpExchange exchange) throws IOException {
  if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) { exchange.sendResponseHeaders(405, -1); return; }
  JsonNode r = mapper.readTree(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
  String name = r.has("name") ? r.get("name").asText("").trim() : "";
  com.mkpro.CentralMemory cm = resolveCm();
  if (!cm.deleteProjectSession(name)) { sendJsonError(exchange, 400, "Failed to delete session"); return; }
  if (mkproContext != null) com.mkpro.commands.impl.SessionCommand.switchSession(cm.getActiveSessionName(), mkproContext);
  sendJsonResponse(exchange, 200, Map.of("status", "deleted", "active", cm.getActiveSessionName()));
}
private void handleNewSessionApi(HttpExchange exchange) throws IOException {
  if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) { exchange.sendResponseHeaders(405, -1); return; }
  String b = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
  JsonNode r = b.isBlank() ? mapper.createObjectNode() : mapper.readTree(b);
  String name = (r.has("name") && !r.get("name").asText("").isBlank()) ? r.get("name").asText().trim() : ("session-" + (System.currentTimeMillis() % 100000));
  com.mkpro.commands.impl.SessionCommand.switchSession(name, mkproContext);
  com.mkpro.CentralMemory cm = resolveCm();
  sendJsonResponse(exchange, 200, Map.of("status", "session_reset", "active", cm.getActiveSessionName(), "activeSession", cm.getActiveSessionName(), "projectName", resolveProjectName(), "sessionId", cm.getActiveSessionId()));
}

    // ========================================================================
    // Knowledge Topics API
    // ========================================================================

    /**
     * POST /api/knowledge/topics — Add a new topic.
     * DELETE /api/knowledge/topics?name= — Remove a topic.
     */
    private void handleKnowledgeTopicsApi(HttpExchange exchange) throws IOException {
        String method = exchange.getRequestMethod().toUpperCase();

        if ("POST".equals(method)) {
            if (mkproContext == null || mkproContext.getKnowledgeScheduler() == null) {
                sendJsonError(exchange, 503, "Knowledge scheduler not active. Start with --scheduler flag.");
                return;
            }

            try {
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                JsonNode req = mapper.readTree(body);

                String name = req.has("name") ? req.get("name").asText().trim() : "";
                if (name.isEmpty()) { sendJsonError(exchange, 400, "name field required"); return; }

                com.mkpro.knowledge.TopicConfig topic = new com.mkpro.knowledge.TopicConfig();
                topic.setName(name);
                topic.setTitle(req.has("title") ? req.get("title").asText() : name);
                topic.setInstruction(req.has("instruction") ? req.get("instruction").asText() : "");
                topic.setRefreshIntervalMinutes(req.has("refreshIntervalMinutes") ? req.get("refreshIntervalMinutes").asInt() : 60);
                if (req.has("agent")) topic.setAgent(req.get("agent").asText());

                List<String> sources = new ArrayList<>();
                if (req.has("sources") && req.get("sources").isArray()) {
                    for (JsonNode s : req.get("sources")) {
                        String url = s.asText().trim();
                        if (!url.isEmpty()) sources.add(url);
                    }
                }
                topic.setSources(sources);

                boolean created = mkproContext.getKnowledgeScheduler().addTopic(topic);
                if (created) {
                    sendJsonResponse(exchange, 201, Map.of(
                        "status", "created", "name", topic.getName(), "nextRefresh", "in 30s"));
                } else {
                    sendJsonError(exchange, 409, "Topic '" + name + "' already exists.");
                }
            } catch (Exception e) {
                sendJsonError(exchange, 500, e.getMessage());
            }

        } else if ("DELETE".equals(method)) {
            if (mkproContext == null || mkproContext.getKnowledgeScheduler() == null) {
                sendJsonError(exchange, 503, "Knowledge scheduler not active.");
                return;
            }

            String name = "";
            String rawQuery = exchange.getRequestURI().getQuery();
            if (rawQuery != null) {
                for (String param : rawQuery.split("&")) {
                    if (param.startsWith("name=")) {
                        name = URLDecoder.decode(param.substring(5), StandardCharsets.UTF_8);
                    }
                }
            }

            if (name.isEmpty()) { sendJsonError(exchange, 400, "name parameter required"); return; }

            boolean removed = mkproContext.getKnowledgeScheduler().removeTopic(name);
            if (removed) {
                sendJsonResponse(exchange, 200, Map.of("status", "deleted", "name", name));
            } else {
                sendJsonError(exchange, 404, "Topic '" + name + "' not found.");
            }

        } else {
            exchange.sendResponseHeaders(405, -1);
            exchange.close();
        }
    }


    // ========================================================================
    // Knowledge / DB / Files API
    // ========================================================================

    private void serveKnowledgeApi(HttpExchange exchange) throws IOException {
        if (knowledgeStore == null) {
            byte[] err = "{\"topics\":{}}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json; charset=UTF-8");
            exchange.sendResponseHeaders(200, err.length);
            try (OutputStream os = exchange.getResponseBody()) { os.write(err); }
            return;
        }

        try {
            List<com.mkpro.knowledge.TopicReport> reports = knowledgeStore.getAllReports();
            Map<String, com.mkpro.knowledge.TopicReport> topicMap = new LinkedHashMap<>();
            for (com.mkpro.knowledge.TopicReport r : reports) {
                topicMap.put(r.getName(), r);
            }
            Map<String, Object> response = Map.of("topics", topicMap);
            String json = mapper.writerWithDefaultPrettyPrinter().writeValueAsString(response);
            byte[] content = json.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json; charset=UTF-8");
            exchange.getResponseHeaders().set("Access-Control-Allow-Origin", "*");
            exchange.sendResponseHeaders(200, content.length);
            try (OutputStream os = exchange.getResponseBody()) { os.write(content); }
        } catch (Exception e) {
            byte[] err = ("{\"error\":\"" + e.getMessage() + "\"}").getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json; charset=UTF-8");
            exchange.sendResponseHeaders(500, err.length);
            try (OutputStream os = exchange.getResponseBody()) { os.write(err); }
        }
    }

    private void serveKnowledgeSearchApi(HttpExchange exchange) throws IOException {
        if (topicIndex == null) {
            byte[] err = "[]".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json; charset=UTF-8");
            exchange.sendResponseHeaders(200, err.length);
            try (OutputStream os = exchange.getResponseBody()) { os.write(err); }
            return;
        }

        try {
            String query = "";
            String rawQuery = exchange.getRequestURI().getQuery();
            if (rawQuery != null) {
                for (String param : rawQuery.split("&")) {
                    if (param.startsWith("q=")) {
                        query = URLDecoder.decode(param.substring(2), StandardCharsets.UTF_8);
                    }
                }
            }

            if (query.isBlank()) {
                byte[] empty = "[]".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json; charset=UTF-8");
                exchange.sendResponseHeaders(200, empty.length);
                try (OutputStream os = exchange.getResponseBody()) { os.write(empty); }
                return;
            }

            List<com.mkpro.knowledge.TopicIndex.SearchResult> results = topicIndex.search(query, 10);
            String json = mapper.writeValueAsString(results);
            byte[] content = json.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json; charset=UTF-8");
            exchange.getResponseHeaders().set("Access-Control-Allow-Origin", "*");
            exchange.sendResponseHeaders(200, content.length);
            try (OutputStream os = exchange.getResponseBody()) { os.write(content); }
        } catch (Exception e) {
            byte[] err = ("{\"error\":\"" + e.getMessage() + "\"}").getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json; charset=UTF-8");
            exchange.sendResponseHeaders(500, err.length);
            try (OutputStream os = exchange.getResponseBody()) { os.write(err); }
        }
    }

    private void serveDbApi(HttpExchange exchange) throws IOException {
        com.mkpro.CentralMemory cm = resolveCm();
        if (cm == null) {
            sendJsonError(exchange, 503, "CentralMemory not available");
            return;
        }

        try {
            Map<String, Map<String, String>> stores = cm.dumpAllStores();
            String reqPath = exchange.getRequestURI().getPath();
            String targetStore = null;
            if (reqPath != null && reqPath.startsWith("/api/db/") && reqPath.length() > "/api/db/".length()) {
                targetStore = URLDecoder.decode(reqPath.substring("/api/db/".length()), StandardCharsets.UTF_8).trim();
                if (targetStore.endsWith("/")) {
                    targetStore = targetStore.substring(0, targetStore.length() - 1);
                }
            }
            if ((targetStore == null || targetStore.isEmpty()) && exchange.getRequestURI().getQuery() != null) {
                for (String param : exchange.getRequestURI().getQuery().split("&")) {
                    if (param.startsWith("store=")) {
                        targetStore = URLDecoder.decode(param.substring(6), StandardCharsets.UTF_8).trim();
                    }
                }
            }

            Object payload = stores;
            if (targetStore != null && !targetStore.isEmpty()) {
                if (stores.containsKey(targetStore)) {
                    payload = Map.of(targetStore, stores.get(targetStore));
                } else {
                    sendJsonError(exchange, 404, "Store not found: " + targetStore);
                    return;
                }
            }

            String json = mapper.writerWithDefaultPrettyPrinter().writeValueAsString(payload);
            byte[] content = json.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json; charset=UTF-8");
            exchange.getResponseHeaders().set("Access-Control-Allow-Origin", "*");
            exchange.sendResponseHeaders(200, content.length);
            try (OutputStream os = exchange.getResponseBody()) { os.write(content); }
        } catch (Throwable e) {
            sendJsonError(exchange, 500, e.getMessage() != null ? e.getMessage() : e.toString());
        }
    }

    private void serveFilesApi(HttpExchange exchange) throws IOException {
        try {
            String relativePath = "";
            String rawQuery = exchange.getRequestURI().getQuery();
            if (rawQuery != null) {
                for (String param : rawQuery.split("&")) {
                    if (param.startsWith("path=")) {
                        relativePath = URLDecoder.decode(param.substring(5), StandardCharsets.UTF_8);
                    }
                }
            }

            Path targetDir;
            try {
                targetDir = PathValidator.getInstance().validateForRead(relativePath.isEmpty() ? "." : relativePath);
            } catch (SecurityException se) {
                sendJsonError(exchange, 403, "Access denied: " + se.getMessage());
                return;
            }

            if (!Files.isDirectory(targetDir)) {
                sendJsonError(exchange, 404, "Not a directory: " + relativePath);
                return;
            }

            List<Map<String, Object>> entries = new ArrayList<>();
            try (DirectoryStream<Path> stream = Files.newDirectoryStream(targetDir)) {
                for (Path entry : stream) {
                    String name = entry.getFileName().toString();
                    boolean isDir = Files.isDirectory(entry);

                    if (isDir && EXCLUDED_DIRS.contains(name)) continue;
                    if (name.startsWith(".") && !name.equals(".mkpro")) continue;

                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("name", name);
                    item.put("type", isDir ? "directory" : "file");
                    if (!isDir) {
                        try {
                            item.put("size", Files.size(entry));
                        } catch (Exception e) {
                            item.put("size", 0);
                        }
                    }
                    entries.add(item);
                }
            }

            entries.sort((a, b) -> {
                boolean aDir = "directory".equals(a.get("type"));
                boolean bDir = "directory".equals(b.get("type"));
                if (aDir != bDir) return aDir ? -1 : 1;
                return ((String) a.get("name")).compareToIgnoreCase((String) b.get("name"));
            });

            Map<String, Object> response = new LinkedHashMap<>();
            response.put("path", relativePath.isEmpty() ? "." : relativePath);
            response.put("entries", entries);

            sendJsonResponse(exchange, 200, response);

        } catch (Exception e) {
            sendJsonError(exchange, 500, e.getMessage());
        }
    }

    private void serveFileContentApi(HttpExchange exchange) throws IOException {
        try {
            String relativePath = "";
            String rawQuery = exchange.getRequestURI().getQuery();
            if (rawQuery != null) {
                for (String param : rawQuery.split("&")) {
                    if (param.startsWith("path=")) {
                        relativePath = URLDecoder.decode(param.substring(5), StandardCharsets.UTF_8);
                    }
                }
            }

            if (relativePath.isEmpty()) {
                sendJsonError(exchange, 400, "path parameter required");
                return;
            }

            Path targetFile;
            try {
                targetFile = PathValidator.getInstance().validateForRead(relativePath);
            } catch (SecurityException se) {
                sendJsonError(exchange, 403, "Access denied: " + se.getMessage());
                return;
            }

            if (!Files.isRegularFile(targetFile)) {
                sendJsonError(exchange, 404, "File not found: " + relativePath);
                return;
            }

            long fileSize = Files.size(targetFile);
            String filename = targetFile.getFileName().toString();
            String mime = getMimeType(targetFile);
            boolean isBinary = isBinaryFile(targetFile, mime);

            String fileContent;
            if (isBinary) {
                fileContent = "[Binary file: " + mime + ", " + fileSize + " bytes. Use /api/file-raw?path=" + URLEncoder.encode(relativePath, StandardCharsets.UTF_8) + " to view or download]";
            } else if (fileSize > 51200) {
                byte[] bytes = new byte[51200];
                try (InputStream is = Files.newInputStream(targetFile)) {
                    int read = is.read(bytes);
                    fileContent = new String(bytes, 0, Math.max(0, read), StandardCharsets.UTF_8) + "\n... [truncated at 50KB, total " + fileSize + " bytes]";
                }
            } else {
                fileContent = Files.readString(targetFile, StandardCharsets.UTF_8);
            }

            Map<String, Object> response = new LinkedHashMap<>();
            response.put("path", relativePath);
            response.put("name", filename);
            response.put("size", fileSize);
            response.put("mimeType", mime);
            response.put("isBinary", isBinary);
            response.put("rawUrl", "/api/file-raw?path=" + URLEncoder.encode(relativePath, StandardCharsets.UTF_8));
            response.put("content", fileContent);

            sendJsonResponse(exchange, 200, response);

        } catch (Exception e) {
            sendJsonError(exchange, 500, e.getMessage());
        }
    }

    private void serveFileRawApi(HttpExchange exchange) throws IOException {
        try {
            String relativePath = "";
            String rawQuery = exchange.getRequestURI().getQuery();
            if (rawQuery != null) {
                for (String param : rawQuery.split("&")) {
                    if (param.startsWith("path=")) {
                        relativePath = URLDecoder.decode(param.substring(5), StandardCharsets.UTF_8);
                    }
                }
            }

            if (relativePath.isEmpty()) {
                sendJsonError(exchange, 400, "path parameter required");
                return;
            }

            Path targetFile;
            try {
                targetFile = PathValidator.getInstance().validateForRead(relativePath);
            } catch (SecurityException se) {
                sendJsonError(exchange, 403, "Access denied: " + se.getMessage());
                return;
            }

            if (!Files.isRegularFile(targetFile)) {
                sendJsonError(exchange, 404, "File not found: " + relativePath);
                return;
            }

            long size = Files.size(targetFile);
            if (size > 100 * 1024 * 1024) {
                sendJsonError(exchange, 413, "File too large (>100MB)");
                return;
            }

            String mime = getMimeType(targetFile);
            String filename = targetFile.getFileName().toString();
            String safeFilename = filename.replaceAll("[\"\\r\\n]", "_");

            exchange.getResponseHeaders().set("Content-Type", mime);
            exchange.getResponseHeaders().set("Access-Control-Allow-Origin", "*");
            exchange.getResponseHeaders().set("Accept-Ranges", "bytes");
            exchange.getResponseHeaders().set("Content-Disposition", "inline; filename=\"" + safeFilename + "\"");

            // Stream file efficiently without buffering whole file in RAM
            exchange.sendResponseHeaders(200, size);
            try (InputStream is = Files.newInputStream(targetFile);
                 OutputStream os = exchange.getResponseBody()) {
                is.transferTo(os);
                os.flush();
            }

        } catch (Exception e) {
            try {
                sendJsonError(exchange, 500, e.getMessage());
            } catch (Exception ignored) {}
        }
    }

    static String getMimeType(Path file) {
        if (file == null || file.getFileName() == null) {
            return "application/octet-stream";
        }
        return getMimeType(file.getFileName().toString());
    }

    static String getMimeType(String filename) {
        if (filename == null) return "application/octet-stream";
        String lower = filename.toLowerCase();

        // Documents & Formats
        if (lower.endsWith(".pdf")) return "application/pdf";
        if (lower.endsWith(".docx")) return "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
        if (lower.endsWith(".xlsx")) return "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
        if (lower.endsWith(".pptx")) return "application/vnd.openxmlformats-officedocument.presentationml.presentation";
        if (lower.endsWith(".doc")) return "application/msword";
        if (lower.endsWith(".xls")) return "application/vnd.ms-excel";
        if (lower.endsWith(".ppt")) return "application/vnd.ms-powerpoint";

        // Images
        if (lower.endsWith(".png")) return "image/png";
        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) return "image/jpeg";
        if (lower.endsWith(".gif")) return "image/gif";
        if (lower.endsWith(".webp")) return "image/webp";
        if (lower.endsWith(".svg")) return "image/svg+xml";
        if (lower.endsWith(".ico")) return "image/x-icon";
        if (lower.endsWith(".bmp")) return "image/bmp";
        if (lower.endsWith(".tiff") || lower.endsWith(".tif")) return "image/tiff";
        if (lower.endsWith(".avif")) return "image/avif";

        // 3D & Models
        if (lower.endsWith(".stl")) return "model/stl";
        if (lower.endsWith(".obj")) return "text/plain";
        if (lower.endsWith(".gltf")) return "model/gltf+json";
        if (lower.endsWith(".glb")) return "model/gltf-binary";
        if (lower.endsWith(".dxf")) return "text/plain";
        if (lower.endsWith(".step") || lower.endsWith(".stp")) return "application/step";

        // Web & Data
        if (lower.endsWith(".html") || lower.endsWith(".htm")) return "text/html";
        if (lower.endsWith(".css")) return "text/css";
        if (lower.endsWith(".js") || lower.endsWith(".mjs")) return "application/javascript";
        if (lower.endsWith(".json")) return "application/json";
        if (lower.endsWith(".xml")) return "application/xml";
        if (lower.endsWith(".csv")) return "text/csv";
        if (lower.endsWith(".md") || lower.endsWith(".markdown")) return "text/markdown";
        if (lower.endsWith(".txt") || lower.endsWith(".log")) return "text/plain";

        // Source Code & Config (Text)
        if (lower.endsWith(".java") || lower.endsWith(".py") || lower.endsWith(".c") ||
            lower.endsWith(".cpp") || lower.endsWith(".h") || lower.endsWith(".hpp") ||
            lower.endsWith(".rs") || lower.endsWith(".go") || lower.endsWith(".kt") ||
            lower.endsWith(".swift") || lower.endsWith(".sh") || lower.endsWith(".bat") ||
            lower.endsWith(".ps1") || lower.endsWith(".groovy") || lower.endsWith(".yaml") ||
            lower.endsWith(".yml") || lower.endsWith(".toml") || lower.endsWith(".properties") ||
            lower.endsWith(".sql") || lower.endsWith(".ts") || lower.endsWith(".tsx") ||
            lower.endsWith(".jsx")) {
            return "text/plain";
        }

        // Archives
        if (lower.endsWith(".zip")) return "application/zip";
        if (lower.endsWith(".gz") || lower.endsWith(".gzip")) return "application/gzip";
        if (lower.endsWith(".tar")) return "application/x-tar";
        if (lower.endsWith(".7z")) return "application/x-7z-compressed";

        // Media (Audio / Video)
        if (lower.endsWith(".mp4")) return "video/mp4";
        if (lower.endsWith(".webm")) return "video/webm";
        if (lower.endsWith(".mp3")) return "audio/mpeg";
        if (lower.endsWith(".wav")) return "audio/wav";
        if (lower.endsWith(".ogg")) return "audio/ogg";

        return "application/octet-stream";
    }

    static boolean isBinaryFile(Path file, String mimeType) {
        if (mimeType != null) {
            if (mimeType.startsWith("image/") && !mimeType.equals("image/svg+xml")) return true;
            if (mimeType.equals("application/pdf")) return true;
            if (mimeType.startsWith("video/") || mimeType.startsWith("audio/")) return true;
            if (mimeType.equals("application/zip") || mimeType.equals("application/gzip") ||
                mimeType.equals("application/x-tar") || mimeType.equals("application/x-7z-compressed")) return true;
            if (mimeType.equals("model/gltf-binary")) return true;
            if (mimeType.startsWith("application/vnd.openxmlformats") || mimeType.startsWith("application/msword") ||
                mimeType.startsWith("application/vnd.ms-")) return true;
        }

        // Sniff first 512 bytes for null byte (common signature of binary formats)
        try {
            if (file != null && Files.isRegularFile(file) && Files.size(file) > 0) {
                try (InputStream is = Files.newInputStream(file)) {
                    byte[] buf = new byte[512];
                    int read = is.read(buf);
                    for (int i = 0; i < read; i++) {
                        if (buf[i] == 0) return true;
                    }
                }
            }
        } catch (Exception ignored) {}

        return false;
    }

    // ========================================================================
    // Model & Server Configuration API Handlers
    // ========================================================================

    /**
     * GET /api/config/state — Returns full agent model & inference server configuration state.
     */
    private void handleConfigStateApi(HttpExchange exchange) throws IOException {
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            exchange.sendResponseHeaders(405, -1);
            exchange.close();
            return;
        }
        try {
            com.mkpro.CentralMemory memory = centralMemory != null ? centralMemory :
                (mkproContext != null ? mkproContext.getCentralMemory() : com.mkpro.CentralMemory.getInstance());

            List<String> providerOptions = new ArrayList<>();
            List<String> ollamaServers = memory != null ? memory.getOllamaServers() : List.of();
            if (!ollamaServers.isEmpty()) {
                for (String entry : ollamaServers) {
                    int sep = entry.indexOf('|');
                    if (sep >= 0) {
                        providerOptions.add("OLLAMA [" + entry.substring(0, sep) + "]");
                    }
                }
            }
            providerOptions.add("OLLAMA");

            for (Provider p : Provider.values()) {
                if (p == Provider.OLLAMA) continue;
                if (p == Provider.OPENAI) {
                    List<String> openAiServers = memory != null ? memory.getOpenAiServers() : List.of();
                    if (openAiServers != null && !openAiServers.isEmpty()) {
                        for (String entry : openAiServers) {
                            int sep = entry.indexOf('|');
                            if (sep >= 0) {
                                providerOptions.add("OPENAI [" + entry.substring(0, sep) + "]");
                            }
                        }
                    }
                    providerOptions.add("OPENAI");
                } else {
                    providerOptions.add(p.name());
                }
            }

            List<String> agentNames = new ArrayList<>();
            agentNames.add("default");
            agentNames.add("Coordinator");
            if (mkproContext != null && mkproContext.getAgentManager() != null &&
                mkproContext.getAgentManager().getAgentDefinitions() != null) {
                for (String name : mkproContext.getAgentManager().getAgentDefinitions().keySet()) {
                    if (!agentNames.contains(name)) agentNames.add(name);
                }
            } else if (mkproContext != null && mkproContext.getAgentConfigs() != null) {
                for (String name : mkproContext.getAgentConfigs().keySet()) {
                    if (!agentNames.contains(name)) agentNames.add(name);
                }
            }

            Map<String, AgentConfig> effectiveConfigs = memory != null ? memory.getAllAgentConfigs() : Map.of();
            List<Map<String, Object>> agentsList = new ArrayList<>();

            for (String agentName : agentNames) {
                AgentConfig cfg = effectiveConfigs.get(agentName);
                if (cfg == null && mkproContext != null && mkproContext.getAgentConfigs() != null) {
                    cfg = mkproContext.getAgentConfigs().get(agentName);
                }
                if (cfg == null) {
                    cfg = effectiveConfigs.get("default");
                }

                String providerName = cfg != null && cfg.getProvider() != null ? cfg.getProvider().name() : "GEMINI";
                String modelName = cfg != null && cfg.getModelName() != null ? cfg.getModelName() : "gemini-2.5-flash";
                String serverUrl = cfg != null ? cfg.getServerUrl() : null;
                String serverName = null;
                String providerChoice = providerName;

                if (serverUrl != null && !serverUrl.isEmpty() && memory != null) {
                    if ("OPENAI".equalsIgnoreCase(providerName)) {
                        serverName = VllmCommand.resolveServerName(serverUrl, memory);
                        if (serverName != null) providerChoice = "OPENAI [" + serverName + "]";
                    } else if ("OLLAMA".equalsIgnoreCase(providerName)) {
                        for (String entry : memory.getOllamaServers()) {
                            int sep = entry.indexOf('|');
                            if (sep >= 0 && entry.substring(sep + 1).equalsIgnoreCase(serverUrl)) {
                                serverName = entry.substring(0, sep);
                                providerChoice = "OLLAMA [" + serverName + "]";
                                break;
                            }
                        }
                    }
                }

                boolean isProjectScoped = memory != null && memory.hasExplicitProjectAgentConfig(agentName);
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("name", agentName);
                item.put("provider", providerName);
                item.put("providerChoice", providerChoice);
                item.put("model", modelName);
                item.put("serverUrl", serverUrl != null ? serverUrl : "");
                item.put("serverName", serverName != null ? serverName : "");
                item.put("scope", isProjectScoped ? "project" : "global");
                agentsList.add(item);
            }

            List<Map<String, Object>> openAiList = new ArrayList<>();
            if (memory != null && memory.getOpenAiServers() != null) {
                String selectedOpenAi = memory.getSelectedOpenAiServer();
                for (String entry : memory.getOpenAiServers()) {
                    String[] parts = entry.split("\\|", -1);
                    String name = parts.length > 0 ? parts[0] : "";
                    String url = parts.length > 1 ? parts[1] : "";
                    boolean hasKey = parts.length > 2 && !parts[2].isEmpty();
                    int maxCtx = VllmCommand.resolveServerMaxContext(name, memory);
                    Map<String, Object> s = new LinkedHashMap<>();
                    s.put("name", name);
                    s.put("url", url);
                    s.put("hasKey", hasKey);
                    s.put("maxContext", maxCtx);
                    s.put("selected", url.equals(selectedOpenAi));
                    openAiList.add(s);
                }
            }

            List<Map<String, Object>> ollamaList = new ArrayList<>();
            if (memory != null && memory.getOllamaServers() != null) {
                String selectedOllama = memory.getSelectedOllamaServer();
                for (String entry : memory.getOllamaServers()) {
                    int sep = entry.indexOf('|');
                    String name = sep >= 0 ? entry.substring(0, sep) : "unnamed";
                    String url = sep >= 0 ? entry.substring(sep + 1) : entry;
                    Map<String, Object> s = new LinkedHashMap<>();
                    s.put("name", name);
                    s.put("url", url);
                    s.put("selected", url.equals(selectedOllama));
                    ollamaList.add(s);
                }
            }

            Map<String, List<String>> staticModels = new LinkedHashMap<>();
            staticModels.put("GEMINI", ModelRegistry.GEMINI_MODELS);
            staticModels.put("OPENAI", ModelRegistry.OPENAI_MODELS);
            staticModels.put("OLLAMA", ModelRegistry.OLLAMA_MODELS);
            staticModels.put("BEDROCK", ModelRegistry.BEDROCK_MODELS);
            staticModels.put("AZURE", ModelRegistry.AZURE_MODELS);

            Map<String, Object> resp = new LinkedHashMap<>();
            resp.put("projectPath", com.mkpro.CentralMemory.getCurrentProjectPath());
            resp.put("providerOptions", providerOptions);
            resp.put("agents", agentsList);
            resp.put("servers", Map.of("openai", openAiList, "ollama", ollamaList));
            resp.put("staticModels", staticModels);

            sendJsonResponse(exchange, 200, resp);
        } catch (Exception e) {
            sendJsonError(exchange, 500, e.getMessage());
        }
    }

    /**
     * GET /api/config/server-models?provider=OPENAI&server=local — Fetch models for a provider/server.
     */
    private void handleConfigServerModelsApi(HttpExchange exchange) throws IOException {
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            exchange.sendResponseHeaders(405, -1);
            exchange.close();
            return;
        }
        try {
            String provider = "GEMINI";
            String serverName = null;
            String rawQuery = exchange.getRequestURI().getQuery();
            if (rawQuery != null) {
                for (String param : rawQuery.split("&")) {
                    if (param.startsWith("provider=")) {
                        provider = URLDecoder.decode(param.substring(9), StandardCharsets.UTF_8).trim();
                    } else if (param.startsWith("server=")) {
                        serverName = URLDecoder.decode(param.substring(7), StandardCharsets.UTF_8).trim();
                    }
                }
            }

            if (provider.contains("[")) {
                int start = provider.indexOf('[');
                int end = provider.indexOf(']');
                if (end > start) {
                    serverName = provider.substring(start + 1, end).trim();
                }
                provider = provider.substring(0, start).trim();
            }

            com.mkpro.CentralMemory memory = centralMemory != null ? centralMemory :
                (mkproContext != null ? mkproContext.getCentralMemory() : com.mkpro.CentralMemory.getInstance());

            List<String> models = new ArrayList<>();
            String upper = provider.toUpperCase();
            if ("OLLAMA".equals(upper)) {
                if (serverName != null && !serverName.isEmpty() && memory != null) {
                    String url = OllamaCommand.resolveServerUrl(serverName, memory);
                    if (url != null) {
                        models.addAll(ModelRegistry.fetchModelsFromServer(url));
                    }
                }
                if (models.isEmpty()) {
                    models.addAll(ModelRegistry.OLLAMA_MODELS);
                }
            } else if ("OPENAI".equals(upper)) {
                if (serverName != null && !serverName.isEmpty() && memory != null) {
                    String url = VllmCommand.resolveServerUrl(serverName, memory);
                    String apiKey = VllmCommand.resolveServerApiKey(serverName, memory);
                    if (url != null) {
                        models.addAll(ModelRegistry.fetchOpenAiModelsFromServer(url, apiKey));
                    }
                }
                for (String m : ModelRegistry.OPENAI_MODELS) {
                    if (!models.contains(m)) models.add(m);
                }
            } else if ("GEMINI".equals(upper)) {
                models.addAll(ModelRegistry.GEMINI_MODELS);
            } else if ("BEDROCK".equals(upper)) {
                models.addAll(ModelRegistry.BEDROCK_MODELS);
            } else if ("AZURE".equals(upper)) {
                models.addAll(ModelRegistry.AZURE_MODELS);
            }

            sendJsonResponse(exchange, 200, Map.of(
                "provider", upper,
                "server", serverName != null ? serverName : "",
                "models", models
            ));
        } catch (Exception e) {
            sendJsonError(exchange, 500, e.getMessage());
        }
    }

    /**
     * POST /api/config/agent — Save agent model configuration (single agent or All Agents).
     */
    private void handleConfigAgentApi(HttpExchange exchange) throws IOException {
        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            exchange.sendResponseHeaders(405, -1);
            exchange.close();
            return;
        }
        try {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            JsonNode req = mapper.readTree(body);

            String agent = req.has("agent") ? req.get("agent").asText().trim() : "";
            String providerChoice = req.has("providerChoice") ? req.get("providerChoice").asText().trim() :
                (req.has("provider") ? req.get("provider").asText().trim() : "");
            String model = req.has("model") ? req.get("model").asText().trim() : "";
            String scope = req.has("scope") ? req.get("scope").asText().trim().toLowerCase() : "project";
            boolean globalScope = "global".equalsIgnoreCase(scope);

            if (agent.isEmpty() || providerChoice.isEmpty() || model.isEmpty()) {
                sendJsonError(exchange, 400, "agent, providerChoice, and model are required");
                return;
            }

            String providerStr = providerChoice;
            String serverName = req.has("serverName") ? req.get("serverName").asText().trim() : null;
            if (providerChoice.contains("[")) {
                int start = providerChoice.indexOf('[');
                int end = providerChoice.indexOf(']');
                if (end > start) {
                    serverName = providerChoice.substring(start + 1, end).trim();
                }
                providerStr = providerChoice.substring(0, start).trim();
            }

            if (model.contains("@")) {
                int atIdx = model.indexOf('@');
                serverName = model.substring(atIdx + 1).trim();
                model = model.substring(0, atIdx).trim();
            }

            Provider provider = Provider.valueOf(providerStr.toUpperCase());
            com.mkpro.CentralMemory memory = centralMemory != null ? centralMemory :
                (mkproContext != null ? mkproContext.getCentralMemory() : com.mkpro.CentralMemory.getInstance());

            String serverUrl = null;
            if (serverName != null && !serverName.isEmpty() && memory != null) {
                if (provider == Provider.OLLAMA) {
                    serverUrl = OllamaCommand.resolveServerUrl(serverName, memory);
                    if (serverUrl == null) {
                        sendJsonError(exchange, 400, "Unknown Ollama server: " + serverName);
                        return;
                    }
                } else if (provider == Provider.OPENAI) {
                    serverUrl = VllmCommand.resolveServerUrl(serverName, memory);
                    if (serverUrl == null) {
                        sendJsonError(exchange, 400, "Unknown OpenAI/vLLM server: " + serverName);
                        return;
                    }
                }
            }

            AgentConfig config = new AgentConfig(provider, model, serverUrl);

            if ("All Agents".equalsIgnoreCase(agent) || "all".equalsIgnoreCase(agent)) {
                if (globalScope) {
                    memory.saveGlobalAgentConfig("default", config);
                } else {
                    memory.saveAgentConfig("default", config);
                }
                List<String> activeAgents = new ArrayList<>();
                activeAgents.add("Coordinator");
                if (mkproContext != null && mkproContext.getAgentManager() != null &&
                    mkproContext.getAgentManager().getAgentDefinitions() != null) {
                    activeAgents.addAll(mkproContext.getAgentManager().getAgentDefinitions().keySet());
                } else if (mkproContext != null && mkproContext.getAgentConfigs() != null) {
                    activeAgents.addAll(mkproContext.getAgentConfigs().keySet());
                }
                for (String ag : activeAgents) {
                    if (!"default".equalsIgnoreCase(ag) && !"All Agents".equalsIgnoreCase(ag)) {
                        if (globalScope) {
                            memory.saveGlobalAgentConfig(ag, config);
                        } else {
                            memory.saveAgentConfig(ag, config);
                        }
                    }
                }
            } else {
                if (globalScope) {
                    memory.saveGlobalAgentConfig(agent, config);
                } else {
                    memory.saveAgentConfig(agent, config);
                }
            }

            if (mkproContext != null) {
                mkproContext.getAgentConfigs().clear();
                mkproContext.getAgentConfigs().putAll(memory.getAllAgentConfigs());
                mkproContext.rebuildRunner();
            }

            sendJsonResponse(exchange, 200, Map.of(
                "status", "updated",
                "agent", agent,
                "provider", provider.name(),
                "model", model,
                "scope", globalScope ? "global" : "project"
            ));
        } catch (Exception e) {
            sendJsonError(exchange, 500, e.getMessage());
        }
    }

    /**
     * POST /api/config/reset — Reset agent configuration override(s).
     */
    private void handleConfigResetApi(HttpExchange exchange) throws IOException {
        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            exchange.sendResponseHeaders(405, -1);
            exchange.close();
            return;
        }
        try {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            JsonNode req = mapper.readTree(body);
            String target = req.has("agent") ? req.get("agent").asText().trim() :
                (req.has("target") ? req.get("target").asText().trim() : "all");
            String scope = req.has("scope") ? req.get("scope").asText().trim().toLowerCase() : "project";
            boolean globalScope = "global".equalsIgnoreCase(scope);

            com.mkpro.CentralMemory memory = centralMemory != null ? centralMemory :
                (mkproContext != null ? mkproContext.getCentralMemory() : com.mkpro.CentralMemory.getInstance());

            if (globalScope) {
                if ("all".equalsIgnoreCase(target)) {
                    for (String k : new ArrayList<>(memory.getGlobalAgentConfigs().keySet())) {
                        memory.deleteGlobalAgentConfig(k);
                    }
                } else {
                    memory.deleteGlobalAgentConfig(target);
                }
            } else {
                if ("all".equalsIgnoreCase(target)) {
                    memory.clearProjectAgentConfigs();
                } else {
                    memory.deleteAgentConfig(target);
                }
            }

            if (mkproContext != null) {
                mkproContext.getAgentConfigs().clear();
                mkproContext.getAgentConfigs().putAll(memory.getAllAgentConfigs());
                mkproContext.rebuildRunner();
            }

            sendJsonResponse(exchange, 200, Map.of(
                "status", "reset",
                "target", target,
                "scope", globalScope ? "global" : "project"
            ));
        } catch (Exception e) {
            sendJsonError(exchange, 500, e.getMessage());
        }
    }

    /**
     * POST /api/config/servers — Add, remove, or update inference server (OpenAI/vLLM or Ollama).
     */
    private void handleConfigServersApi(HttpExchange exchange) throws IOException {
        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            exchange.sendResponseHeaders(405, -1);
            exchange.close();
            return;
        }
        try {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            JsonNode req = mapper.readTree(body);
            String action = req.has("action") ? req.get("action").asText().trim().toLowerCase() : "add";
            String type = req.has("type") ? req.get("type").asText().trim().toLowerCase() : "openai";
            String name = req.has("name") ? req.get("name").asText().trim() : "";

            com.mkpro.CentralMemory memory = centralMemory != null ? centralMemory :
                (mkproContext != null ? mkproContext.getCentralMemory() : com.mkpro.CentralMemory.getInstance());

            if (name.isEmpty()) {
                sendJsonError(exchange, 400, "Server name is required");
                return;
            }

            if ("remove".equals(action) || "delete".equals(action)) {
                if ("ollama".equals(type)) {
                    List<String> servers = new ArrayList<>(memory.getOllamaServers());
                    servers.removeIf(e -> {
                        int sep = e.indexOf('|');
                        return sep >= 0 && e.substring(0, sep).equalsIgnoreCase(name);
                    });
                    memory.saveOllamaServers(servers);
                } else {
                    List<String> servers = new ArrayList<>(memory.getOpenAiServers());
                    servers.removeIf(e -> e.split("\\|", -1)[0].equalsIgnoreCase(name));
                    memory.saveOpenAiServers(servers);
                }
                if (mkproContext != null) mkproContext.rebuildRunner();
                sendJsonResponse(exchange, 200, Map.of("status", "removed", "type", type, "name", name));
                return;
            }

            if ("context".equals(action)) {
                int maxContext = req.has("maxContext") ? req.get("maxContext").asInt(32768) : 32768;
                List<String> servers = new ArrayList<>(memory.getOpenAiServers());
                for (int i = 0; i < servers.size(); i++) {
                    String[] p = servers.get(i).split("\\|", -1);
                    if (p[0].equalsIgnoreCase(name)) {
                        String url = p.length > 1 ? p[1] : "";
                        String key = p.length > 2 ? p[2] : "";
                        servers.set(i, p[0] + "|" + url + "|" + key + "|" + maxContext);
                        break;
                    }
                }
                memory.saveOpenAiServers(servers);
                if (mkproContext != null) mkproContext.rebuildRunner();
                sendJsonResponse(exchange, 200, Map.of("status", "context_updated", "name", name, "maxContext", maxContext));
                return;
            }

            // Default action: add
            String url = req.has("url") ? req.get("url").asText().trim() : "";
            if (url.isEmpty()) {
                sendJsonError(exchange, 400, "Server url is required");
                return;
            }
            if (!url.startsWith("http://") && !url.startsWith("https://")) {
                url = "http://" + url;
            }
            if (url.endsWith("/")) {
                url = url.substring(0, url.length() - 1);
            }

            if ("ollama".equals(type)) {
                List<String> servers = new ArrayList<>(memory.getOllamaServers());
                servers.removeIf(e -> {
                    int sep = e.indexOf('|');
                    return sep >= 0 && e.substring(0, sep).equalsIgnoreCase(name);
                });
                servers.add(name + "|" + url);
                memory.saveOllamaServers(servers);
                sendJsonResponse(exchange, 200, Map.of("status", "added", "type", "ollama", "name", name, "url", url));
            } else {
                if (!url.contains("/v1") && !url.endsWith("/v1")) {
                    url += "/v1";
                }
                String apiKey = req.has("apiKey") ? req.get("apiKey").asText().trim() : "";
                Integer maxContext = (req.has("maxContext") && !req.get("maxContext").isNull() && !req.get("maxContext").asText().isBlank())
                    ? req.get("maxContext").asInt() : null;

                List<String> servers = new ArrayList<>(memory.getOpenAiServers());
                servers.removeIf(e -> e.split("\\|", -1)[0].equalsIgnoreCase(name));
                String entry = maxContext != null
                    ? (name + "|" + url + "|" + apiKey + "|" + maxContext)
                    : (!apiKey.isEmpty() ? (name + "|" + url + "|" + apiKey) : (name + "|" + url));
                servers.add(entry);
                memory.saveOpenAiServers(servers);
                if (mkproContext != null) mkproContext.rebuildRunner();
                sendJsonResponse(exchange, 200, Map.of("status", "added", "type", "openai", "name", name, "url", url));
            }
        } catch (Exception e) {
            sendJsonError(exchange, 500, e.getMessage());
        }
    }
}
