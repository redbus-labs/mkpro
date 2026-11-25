package com.mkpro.commands.impl;

import com.mkpro.api.ApiGatewayConfig;
import com.mkpro.api.ApiGatewayServer;
import com.mkpro.api.security.ApprovalPolicy;
import com.mkpro.commands.Command;
import com.mkpro.core.MkProContext;

/**
 * {@code /api-server} command — manage the embedded OpenAI/vLLM &amp; Anthropic API Gateway.
 *
 * <p>Usage:
 * <pre>
 *   /api-server                                    - Show current status &amp; endpoints
 *   /api-server on [port]                          - Start standalone API gateway (default port 11435)
 *   /api-server off                                - Stop standalone API gateway
 *   /api-server mode &lt;autonomous|passthrough&gt;      - Switch default execution mode
 *   /api-server approval &lt;auto_approve|read_only|fail_fast&gt; - Switch file edit approval policy
 * </pre>
 */
public class ApiServerCommand implements Command {

    @Override
    public String getName() {
        return "api-server";
    }

    @Override
    public String getDescription() {
        return "Manage OpenAI/vLLM & Anthropic API Gateway. Usage: /api-server [on [port]|off|mode <mode>|approval <policy>]";
    }

    @Override
    public void execute(String[] args, MkProContext context) throws Exception {
        if (args == null || args.length == 0) {
            showStatus(context);
            return;
        }

        String sub = args[0].trim().toLowerCase();
        switch (sub) {
            case "on", "start" -> startServer(args, context);
            case "off", "stop" -> stopServer(context);
            case "mode" -> updateMode(args, context);
            case "approval" -> updateApproval(args, context);
            default -> showStatus(context);
        }
    }

    private void showStatus(MkProContext context) {
        ApiGatewayServer server = context.getApiGatewayServer();
        ApiGatewayServer shared = getActiveSharedGateway(context);
        if ((server == null || !server.isRunning()) && shared != null) {
            server = shared;
            context.setApiGatewayServer(shared);
        }
        if (server == null || !server.isRunning()) {
            System.out.println("\u001b[33m[API Gateway] OFF. Use /api-server on [port] or /web on [port] to enable.\u001b[0m");
            return;
        }

        ApiGatewayConfig cfg = server.getConfig();
        String host = "0.0.0.0".equals(cfg.getHost()) ? "localhost" : cfg.getHost();
        String baseUrl = "http://" + host + ":" + cfg.getPort();
        System.out.println("\u001b[32m[API Gateway] ON (" + (server.isStandalone() ? "standalone" : "shared with Web UI") + ")\u001b[0m");
        System.out.println("  OpenAI Base URL:    " + baseUrl + "/v1");
        System.out.println("  Anthropic Base URL: " + baseUrl + " (without /v1)");
        System.out.println("  Models:             GET  " + baseUrl + "/v1/models");
        System.out.println("  Chat:               POST " + baseUrl + "/v1/chat/completions");
        System.out.println("  Responses:          POST " + baseUrl + "/v1/responses");
        System.out.println("  Anthropic:          POST " + baseUrl + "/v1/messages");
        System.out.println("  Count Tokens:       POST " + baseUrl + "/v1/messages/count_tokens");
        System.out.println("  Health:             GET  " + baseUrl + "/health");
        System.out.println("  Tokenize:           POST " + baseUrl + "/tokenize");
        System.out.println("  Mode:               " + cfg.getDefaultMode());
        System.out.println("  Approval Policy:    " + cfg.getApprovalPolicy());
        System.out.println("  Auth:               " + (cfg.hasApiKey() ? "API key required" : "open (loopback)"));
        System.out.println("  Active Turns:       " + server.getExecutor().getActiveTurns() + " / " + cfg.getMaxConcurrentTurns());
        System.out.println("  Active Sessions:    " + server.getSessionBridge().activeSessionCount());
        if (server.isStandalone() && shared != null && shared != server) {
            System.out.println("  Shared Web Gateway: ALSO ACTIVE on port " + shared.getConfig().getPort()
                    + " (http://localhost:" + shared.getConfig().getPort() + "/v1)");
        }
    }

    private void startServer(String[] args, MkProContext context) {
        ApiGatewayServer existing = context.getApiGatewayServer();
        if (existing != null && existing.isRunning() && existing.isStandalone()) {
            System.out.println("\u001b[33m[API Gateway] Standalone server already running on "
                    + existing.getConfig().getHost() + ":" + existing.getConfig().getPort()
                    + ". Use /api-server off first.\u001b[0m");
            return;
        }

        int port = ApiGatewayConfig.DEFAULT_STANDALONE_PORT;
        if (args.length > 1) {
            try {
                port = Integer.parseInt(args[1].trim());
            } catch (NumberFormatException e) {
                System.out.println("\u001b[31mInvalid port: " + args[1] + "\u001b[0m");
                return;
            }
        }

        ApiGatewayServer shared = getActiveSharedGateway(context);
        if (shared != null && shared.getConfig().getPort() == port) {
            System.out.println("\u001b[33m[API Gateway] Port " + port
                    + " is already serving the shared Web UI API Gateway. Choose a different port or use the shared gateway.\u001b[0m");
            return;
        }

        try {
            ApiGatewayConfig base = context.getApiGatewayConfig();
            ApiGatewayConfig cfg = (base != null)
                    ? base.toBuilder().port(port).sharedWithWeb(false).build()
                    : ApiGatewayConfig.fromEnvironment(false).port(port).sharedWithWeb(false).build();

            ApiGatewayServer server = new ApiGatewayServer(context, cfg);
            server.start();
            context.setApiGatewayConfig(cfg);
            context.setApiGatewayServer(server);
            if (shared != null) {
                System.out.println("\u001b[90m  Note: Shared Web UI gateway on port "
                        + shared.getConfig().getPort() + " remains active.\u001b[0m");
            }
        } catch (Exception e) {
            System.out.println("\u001b[31m[API Gateway] Failed to start: " + e.getMessage() + "\u001b[0m");
        }
    }

    private void stopServer(MkProContext context) {
        ApiGatewayServer server = context.getApiGatewayServer();
        if (server == null || !server.isRunning()) {
            System.out.println("\u001b[33m[API Gateway] Not running.\u001b[0m");
            return;
        }
        if (!server.isStandalone()) {
            System.out.println("\u001b[33m[API Gateway] Running on shared Web UI port. Use /web off to stop the shared server.\u001b[0m");
            return;
        }
        server.stop();

        // Restore shared Web UI gateway reference if WebChatServer is still running so it is never orphaned
        ApiGatewayServer shared = getActiveSharedGateway(context);
        if (shared != null) {
            context.setApiGatewayServer(shared);
            System.out.println("\u001b[32m[API Gateway] Standalone server stopped. Shared Web UI gateway on port "
                    + shared.getConfig().getPort() + " remains active.\u001b[0m");
        } else {
            context.setApiGatewayServer(null);
            System.out.println("\u001b[32m[API Gateway] Standalone server stopped.\u001b[0m");
        }
    }

    private void updateMode(String[] args, MkProContext context) {
        if (args.length < 2) {
            System.out.println("Usage: /api-server mode <autonomous|passthrough>");
            return;
        }
        ApiGatewayConfig.GatewayMode newMode = ApiGatewayConfig.GatewayMode.parse(args[1], ApiGatewayConfig.GatewayMode.AUTONOMOUS);
        ApiGatewayServer server = context.getApiGatewayServer();
        ApiGatewayServer shared = getActiveSharedGateway(context);
        ApiGatewayConfig current = server != null ? server.getConfig()
                : (context.getApiGatewayConfig() != null ? context.getApiGatewayConfig() : ApiGatewayConfig.fromEnvironment(false).build());
        ApiGatewayConfig updated = current.toBuilder().defaultMode(newMode).build();
        context.setApiGatewayConfig(updated);
        if (server != null) {
            server.updateConfig(updated);
        }
        if (shared != null && shared != server) {
            shared.updateConfig(shared.getConfig().toBuilder().defaultMode(newMode).build());
        }
        System.out.println("\u001b[32m[API Gateway] Default mode set to: " + newMode + "\u001b[0m");
    }

    private void updateApproval(String[] args, MkProContext context) {
        if (args.length < 2) {
            System.out.println("Usage: /api-server approval <auto_approve|read_only|fail_fast>");
            return;
        }
        ApprovalPolicy newPolicy = ApprovalPolicy.parse(args[1], ApprovalPolicy.AUTO_APPROVE);
        ApiGatewayServer server = context.getApiGatewayServer();
        ApiGatewayServer shared = getActiveSharedGateway(context);
        ApiGatewayConfig current = server != null ? server.getConfig()
                : (context.getApiGatewayConfig() != null ? context.getApiGatewayConfig() : ApiGatewayConfig.fromEnvironment(false).build());
        ApiGatewayConfig updated = current.toBuilder().approvalPolicy(newPolicy).build();
        context.setApiGatewayConfig(updated);
        if (server != null) {
            server.updateConfig(updated);
        }
        if (shared != null && shared != server) {
            shared.updateConfig(shared.getConfig().toBuilder().approvalPolicy(newPolicy).build());
        }
        System.out.println("\u001b[32m[API Gateway] Approval policy set to: " + newPolicy + "\u001b[0m");
    }

    private static ApiGatewayServer getActiveSharedGateway(MkProContext context) {
        if (context == null || context.getWebChatServer() == null) {
            return null;
        }
        ApiGatewayServer shared = context.getWebChatServer().getSharedApiGateway();
        return (shared != null && shared.isRunning()) ? shared : null;
    }
}
