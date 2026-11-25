package com.mkpro.api;

import com.mkpro.api.engine.ApiTurnExecutor;
import com.mkpro.api.engine.ResponseStateStore;
import com.mkpro.api.engine.SessionBridge;
import com.mkpro.api.model.VirtualModelRouter;
import com.mkpro.api.protocol.AnthropicMessagesAdapter;
import com.mkpro.api.protocol.ModelsAndHealthAdapter;
import com.mkpro.api.protocol.OpenAiChatAdapter;
import com.mkpro.api.protocol.OpenAiResponsesAdapter;
import com.mkpro.api.security.ApiAuthCorsFilter;
import com.mkpro.core.MkProContext;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Embedded OpenAI / vLLM &amp; Anthropic API Gateway Server for mkPro.
 *
 * <p>Can run in two deployment modes:
 * <ul>
 *   <li><b>Shared port</b>: Mounted directly onto {@link com.mkpro.web.WebChatServer}'s
 *       {@link HttpServer} via {@link #handleIfApiRoute(HttpExchange, String)}.</li>
 *   <li><b>Standalone</b>: Dedicated {@link HttpServer} bound to {@code config.getHost():config.getPort()}
 *       with {@link Executors#newVirtualThreadPerTaskExecutor()}.</li>
 * </ul>
 */
public final class ApiGatewayServer {

    @FunctionalInterface
    public interface RouteHandler {
        void handle(HttpExchange exchange, String path) throws IOException;
    }

    private final MkProContext context;
    private volatile ApiGatewayConfig config;
    private final VirtualModelRouter router;
    private final ResponseStateStore responseStateStore;
    private final SessionBridge sessionBridge;
    private final ApiAuthCorsFilter authCorsFilter;
    private final ApiTurnExecutor executor;
    private final ModelsAndHealthAdapter modelsAndHealthAdapter;
    private final OpenAiChatAdapter openAiChatAdapter;
    private final OpenAiResponsesAdapter openAiResponsesAdapter;
    private final AnthropicMessagesAdapter anthropicMessagesAdapter;

    // Optional override hooks for custom routing/testing
    private volatile RouteHandler responsesHandler;
    private volatile RouteHandler anthropicMessagesHandler;

    private HttpServer standaloneServer;
    private ExecutorService virtualExecutor;
    private final AtomicBoolean running = new AtomicBoolean(false);

    public ApiGatewayServer(MkProContext context, ApiGatewayConfig config) {
        this(context, config, null);
    }

    ApiGatewayServer(MkProContext context, ApiGatewayConfig config, ApiTurnExecutor customExecutor) {
        this.context = context;
        this.config = config != null ? config : ApiGatewayConfig.fromEnvironment(false).build();
        this.router = new VirtualModelRouter();
        this.responseStateStore = new ResponseStateStore();
        this.sessionBridge = new SessionBridge(responseStateStore);
        this.authCorsFilter = new ApiAuthCorsFilter(this.config);
        this.executor = customExecutor != null
                ? customExecutor
                : new ApiTurnExecutor(context, this.config, router, sessionBridge);
        this.modelsAndHealthAdapter = new ModelsAndHealthAdapter(context, router, this.executor, authCorsFilter, this.config);
        this.openAiChatAdapter = new OpenAiChatAdapter(this.executor, authCorsFilter, this.config);
        this.openAiResponsesAdapter = new OpenAiResponsesAdapter(this.executor, responseStateStore, authCorsFilter, this.config);
        this.anthropicMessagesAdapter = new AnthropicMessagesAdapter(this.executor, authCorsFilter, this.config);
    }

    public ApiGatewayConfig getConfig() { return config; }
    public VirtualModelRouter getRouter() { return router; }
    public ResponseStateStore getResponseStateStore() { return responseStateStore; }
    public SessionBridge getSessionBridge() { return sessionBridge; }
    public ApiAuthCorsFilter getAuthCorsFilter() { return authCorsFilter; }
    public ApiTurnExecutor getExecutor() { return executor; }
    public OpenAiChatAdapter getOpenAiChatAdapter() { return openAiChatAdapter; }
    public OpenAiResponsesAdapter getOpenAiResponsesAdapter() { return openAiResponsesAdapter; }
    public AnthropicMessagesAdapter getAnthropicMessagesAdapter() { return anthropicMessagesAdapter; }
    public boolean isRunning() { return running.get(); }
    public boolean isStandalone() { return standaloneServer != null; }

    public void setResponsesHandler(RouteHandler handler) {
        this.responsesHandler = handler;
    }

    public void setAnthropicMessagesHandler(RouteHandler handler) {
        this.anthropicMessagesHandler = handler;
    }

    /**
     * Dynamically updates runtime policy configuration (mode, approval policy, API key, timeouts).
     */
    public void updateConfig(ApiGatewayConfig newConfig) {
        if (newConfig == null) return;
        this.config = newConfig;
        this.authCorsFilter.updateConfig(newConfig);
        this.executor.updateConfig(newConfig);
        this.modelsAndHealthAdapter.updateConfig(newConfig);
        this.openAiChatAdapter.updateConfig(newConfig);
        this.openAiResponsesAdapter.updateConfig(newConfig);
        this.anthropicMessagesAdapter.updateConfig(newConfig);
    }

    /**
     * Marks this gateway as active in shared-port mode (mounted on {@link com.mkpro.web.WebChatServer}).
     */
    public void markSharedMounted() {
        config.validateBindSafety();
        running.set(true);
    }

    /**
     * Starts a standalone {@link HttpServer} on {@code config.getHost():config.getPort()}.
     */
    public synchronized void start() throws IOException {
        if (running.get() && standaloneServer != null) {
            return;
        }
        config.validateBindSafety();

        InetSocketAddress bindAddr = new InetSocketAddress(config.getHost(), config.getPort());
        standaloneServer = HttpServer.create(bindAddr, 0);
        virtualExecutor = Executors.newVirtualThreadPerTaskExecutor();
        standaloneServer.setExecutor(virtualExecutor);
        standaloneServer.createContext("/", exchange -> {
            String rawPath = exchange.getRequestURI().getPath();
            String normPath = normalizePath(rawPath);
            try {
                if (!handleIfApiRoute(exchange, normPath)) {
                    authCorsFilter.writeOpenAiError(exchange, 404,
                            "Unknown API endpoint: " + rawPath,
                            "not_found_error", "not_found");
                }
            } catch (Exception e) {
                try {
                    authCorsFilter.writeProtocolError(exchange, normPath, 500,
                            "Internal server error: " + e.getMessage());
                } catch (Exception ignored) {
                    try { exchange.close(); } catch (Exception ignored2) {}
                }
            }
        });
        standaloneServer.start();
        running.set(true);

        String displayHost = "0.0.0.0".equals(config.getHost()) ? "localhost" : config.getHost();
        String rootUrl = "http://" + displayHost + ":" + config.getPort();
        System.out.println("\u001b[36m[API Gateway] OpenAI/vLLM: " + rootUrl + "/v1"
                + " | Anthropic: ANTHROPIC_BASE_URL=" + rootUrl + " (without /v1)"
                + " (mode=" + config.getDefaultMode()
                + ", approval=" + config.getApprovalPolicy()
                + ", auth=" + (config.hasApiKey() ? "key" : "open-local") + ")\u001b[0m");
    }

    /**
     * Stops the standalone HTTP server (if running) and clears active API sessions.
     */
    public synchronized void stop() {
        running.set(false);
        if (standaloneServer != null) {
            try {
                standaloneServer.stop(0);
            } catch (Exception ignored) {
            }
            standaloneServer = null;
        }
        if (virtualExecutor != null) {
            try {
                virtualExecutor.shutdownNow();
            } catch (Exception ignored) {
            }
            virtualExecutor = null;
        }
        try {
            sessionBridge.clearAll(context);
        } catch (Exception ignored) {
        }
    }

    /**
     * Normalizes trailing slashes and duplicate {@code /v1/v1/} prefixes (e.g. when a client
     * configures {@code ANTHROPIC_BASE_URL=http://127.0.0.1:11435/v1} and the SDK appends {@code /v1/messages}).
     */
    public static String normalizePath(String path) {
        if (path == null || path.isEmpty()) {
            return path;
        }
        String normalized = path;
        while (normalized.length() > 1 && normalized.endsWith("/")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        while (normalized.startsWith("/v1/v1/")) {
            normalized = normalized.substring(3);
        }
        if ("/v1/v1".equals(normalized)) {
            normalized = "/v1";
        }
        return normalized;
    }

    /**
     * Alias for {@link #isApiGatewayPath(String)} matching all OpenAI/vLLM and Anthropic routes.
     */
    public static boolean isApiPath(String path) {
        return isApiGatewayPath(path);
    }

    /**
     * Checks whether the path belongs to the OpenAI/vLLM/Anthropic API Gateway surface.
     */
    public static boolean isApiGatewayPath(String path) {
        String norm = normalizePath(path);
        if (norm == null) return false;
        return norm.equals("/health")
                || norm.equals("/tokenize")
                || norm.equals("/v1/models")
                || norm.startsWith("/v1/models/")
                || norm.equals("/v1/chat/completions")
                || norm.equals("/v1/responses")
                || norm.startsWith("/v1/responses/")
                || norm.equals("/v1/messages")
                || norm.equals("/v1/messages/count_tokens");
    }

    /**
     * Dispatches an incoming HTTP exchange if it matches an API Gateway route (or CORS preflight
     * targeting an API route).
     *
     * @return true if handled by the API Gateway; false to let callers fall through (e.g. WebChatServer UI).
     */
    public boolean handleIfApiRoute(HttpExchange exchange, String path) throws IOException {
        String normPath = normalizePath(path);
        if (normPath == null) return false;

        // Handle CORS preflight OPTIONS for API gateway routes
        if ("OPTIONS".equalsIgnoreCase(exchange.getRequestMethod())
                && (isApiPath(normPath) || normPath.startsWith("/v1/"))) {
            return authCorsFilter.handlePreflightIfOptions(exchange);
        }

        if (!isApiPath(normPath)) {
            return false;
        }

        // Liveness/readiness probe (/health) stays accessible for health checks
        if ("/health".equals(normPath)) {
            modelsAndHealthAdapter.handleHealth(exchange);
            return true;
        }

        // Authenticate all /v1/* and /tokenize routes
        if (!authCorsFilter.authenticate(exchange, normPath)) {
            return true;
        }

        if ("/v1/models".equals(normPath)) {
            modelsAndHealthAdapter.handleListModels(exchange);
            return true;
        }
        if (normPath.startsWith("/v1/models/")) {
            String rawId = normPath.substring("/v1/models/".length());
            modelsAndHealthAdapter.handleGetModel(exchange, rawId);
            return true;
        }
        if ("/tokenize".equals(normPath)) {
            modelsAndHealthAdapter.handleTokenize(exchange);
            return true;
        }
        if ("/v1/chat/completions".equals(normPath)) {
            openAiChatAdapter.handleChatCompletions(exchange);
            return true;
        }
        if ("/v1/responses".equals(normPath) || normPath.startsWith("/v1/responses/")) {
            RouteHandler handler = this.responsesHandler;
            if (handler != null) {
                handler.handle(exchange, normPath);
            } else {
                openAiResponsesAdapter.handle(exchange, normPath);
            }
            return true;
        }
        if ("/v1/messages".equals(normPath) || "/v1/messages/count_tokens".equals(normPath)) {
            RouteHandler handler = this.anthropicMessagesHandler;
            if (handler != null) {
                handler.handle(exchange, normPath);
            } else {
                anthropicMessagesAdapter.handle(exchange, normPath);
            }
            return true;
        }

        return false;
    }
}
