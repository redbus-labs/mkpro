package com.mkpro.api;

import com.mkpro.api.security.ApprovalPolicy;

import java.util.Locale;

/**
 * Immutable configuration for the mkPro OpenAI/vLLM &amp; Anthropic API Gateway.
 */
public final class ApiGatewayConfig {

    public static final String DEFAULT_HOST = "127.0.0.1";
    public static final int DEFAULT_SHARED_PORT = 8080;
    public static final int DEFAULT_STANDALONE_PORT = 11435;
    public static final int DEFAULT_MAX_CONCURRENT_TURNS = 8;
    public static final int DEFAULT_STEP_TIMEOUT_SEC = 120;
    public static final int DEFAULT_TURN_TIMEOUT_SEC = 600;
    public static final long DEFAULT_MAX_BODY_BYTES = 16L * 1024L * 1024L;
    public static final int DEFAULT_HEARTBEAT_SEC = 15;

    /** Execution mode for API gateway requests. */
    public enum GatewayMode {
        AUTONOMOUS,
        HYBRID_PASSTHROUGH;

        public static GatewayMode parse(String value, GatewayMode fallback) {
            GatewayMode def = fallback != null ? fallback : AUTONOMOUS;
            if (value == null || value.isBlank()) {
                return def;
            }
            String normalized = value.trim().toLowerCase(Locale.ROOT).replace('-', '_');
            return switch (normalized) {
                case "autonomous", "auto", "server", "mkpro" -> AUTONOMOUS;
                case "hybrid", "passthrough", "hybrid_passthrough", "client" -> HYBRID_PASSTHROUGH;
                default -> def;
            };
        }
    }

    private final String host;
    private final int port;
    private final String apiKey;
    private final GatewayMode defaultMode;
    private final ApprovalPolicy approvalPolicy;
    private final int maxConcurrentTurns;
    private final int stepTimeoutSec;
    private final int turnTimeoutSec;
    private final long maxBodyBytes;
    private final int heartbeatSec;
    private final boolean sharedWithWeb;
    private final boolean requireApiKeyOnNonLoopback;

    private ApiGatewayConfig(Builder b) {
        this.host = (b.host == null || b.host.isBlank()) ? DEFAULT_HOST : b.host.trim();
        this.port = b.port > 0 ? b.port : (b.sharedWithWeb ? DEFAULT_SHARED_PORT : DEFAULT_STANDALONE_PORT);
        this.apiKey = (b.apiKey == null || b.apiKey.isBlank()) ? null : b.apiKey.trim();
        this.defaultMode = b.defaultMode != null ? b.defaultMode : GatewayMode.AUTONOMOUS;
        this.approvalPolicy = b.approvalPolicy != null ? b.approvalPolicy : ApprovalPolicy.AUTO_APPROVE;
        this.maxConcurrentTurns = Math.max(1, b.maxConcurrentTurns);
        this.stepTimeoutSec = Math.max(5, b.stepTimeoutSec);
        this.turnTimeoutSec = Math.max(10, b.turnTimeoutSec);
        this.maxBodyBytes = Math.max(64L * 1024L, b.maxBodyBytes);
        this.heartbeatSec = Math.max(5, b.heartbeatSec);
        this.sharedWithWeb = b.sharedWithWeb;
        this.requireApiKeyOnNonLoopback = b.requireApiKeyOnNonLoopback;
    }

    public String getHost() { return host; }
    public int getPort() { return port; }
    public String getApiKey() { return apiKey; }
    public boolean hasApiKey() { return apiKey != null && !apiKey.isBlank(); }
    public GatewayMode getDefaultMode() { return defaultMode; }
    public ApprovalPolicy getApprovalPolicy() { return approvalPolicy; }
    public int getMaxConcurrentTurns() { return maxConcurrentTurns; }
    public int getStepTimeoutSec() { return stepTimeoutSec; }
    public int getTurnTimeoutSec() { return turnTimeoutSec; }
    public long getMaxBodyBytes() { return maxBodyBytes; }
    public int getHeartbeatSec() { return heartbeatSec; }
    public boolean isSharedWithWeb() { return sharedWithWeb; }
    public boolean isRequireApiKeyOnNonLoopback() { return requireApiKeyOnNonLoopback; }

    /**
     * Returns true if {@link #host} resolves to a local loopback interface.
     */
    public boolean isLoopbackHost() {
        String h = host.toLowerCase(Locale.ROOT);
        return "127.0.0.1".equals(h)
                || "localhost".equals(h)
                || "::1".equals(h)
                || "[::1]".equals(h)
                || h.startsWith("127.");
    }

    /**
     * Validates bind safety when binding to a non-loopback address without an API key.
     * Throws {@link IllegalStateException} when {@link #requireApiKeyOnNonLoopback} is enabled,
     * otherwise prints a prominent warning to stderr.
     */
    public void validateBindSafety() {
        if (!isLoopbackHost() && !hasApiKey()) {
            String msg = "[API Gateway] WARNING: Binding to non-loopback host '" + host
                    + "' without an API key configured (set MKPRO_API_KEY, -Dmkpro.api.key, or --api-key).";
            if (requireApiKeyOnNonLoopback) {
                throw new IllegalStateException(msg + " Refusing to start because requireApiKeyOnNonLoopback=true.");
            }
            System.err.println("\u001b[33m" + msg + "\u001b[0m");
        }
    }

    public Builder toBuilder() {
        return new Builder()
                .host(host)
                .port(port)
                .apiKey(apiKey)
                .defaultMode(defaultMode)
                .approvalPolicy(approvalPolicy)
                .maxConcurrentTurns(maxConcurrentTurns)
                .stepTimeoutSec(stepTimeoutSec)
                .turnTimeoutSec(turnTimeoutSec)
                .maxBodyBytes(maxBodyBytes)
                .heartbeatSec(heartbeatSec)
                .sharedWithWeb(sharedWithWeb)
                .requireApiKeyOnNonLoopback(requireApiKeyOnNonLoopback);
    }

    public static Builder builder() {
        return new Builder();
    }

    /**
     * Builds a config seeded from environment variables and JVM system properties.
     */
    public static Builder fromEnvironment(boolean sharedWithWeb) {
        String key = resolvePropOrEnv("mkpro.api.key", "MKPRO_API_KEY", null);
        String host = resolvePropOrEnv("mkpro.api.host", "MKPRO_API_HOST", DEFAULT_HOST);
        int defaultPort = sharedWithWeb ? DEFAULT_SHARED_PORT : DEFAULT_STANDALONE_PORT;
        int port = parseIntOrDefault(resolvePropOrEnv("mkpro.api.port", "MKPRO_API_PORT", null), defaultPort);
        GatewayMode mode = GatewayMode.parse(
                resolvePropOrEnv("mkpro.api.mode", "MKPRO_API_MODE", null),
                GatewayMode.AUTONOMOUS);
        ApprovalPolicy approval = ApprovalPolicy.parse(
                resolvePropOrEnv("mkpro.api.approval", "MKPRO_API_APPROVAL", null),
                ApprovalPolicy.AUTO_APPROVE);
        int maxConcurrent = parseIntOrDefault(
                resolvePropOrEnv("mkpro.api.maxConcurrentTurns", "MKPRO_API_MAX_CONCURRENT_TURNS", null),
                DEFAULT_MAX_CONCURRENT_TURNS);
        int stepTimeout = parseIntOrDefault(
                resolvePropOrEnv("mkpro.api.stepTimeoutSec", "MKPRO_API_STEP_TIMEOUT_SEC", null),
                DEFAULT_STEP_TIMEOUT_SEC);
        int turnTimeout = parseIntOrDefault(
                resolvePropOrEnv("mkpro.api.turnTimeoutSec", "MKPRO_API_TURN_TIMEOUT_SEC", null),
                DEFAULT_TURN_TIMEOUT_SEC);
        long maxBody = parseLongOrDefault(
                resolvePropOrEnv("mkpro.api.maxBodyBytes", "MKPRO_API_MAX_BODY_BYTES", null),
                DEFAULT_MAX_BODY_BYTES);
        int heartbeat = parseIntOrDefault(
                resolvePropOrEnv("mkpro.api.heartbeatSec", "MKPRO_API_HEARTBEAT_SEC", null),
                DEFAULT_HEARTBEAT_SEC);
        boolean requireKey = Boolean.parseBoolean(
                resolvePropOrEnv("mkpro.api.requireKeyOnNonLoopback", "MKPRO_API_REQUIRE_KEY_NON_LOOPBACK", "false"));

        return new Builder()
                .host(host)
                .port(port)
                .apiKey(key)
                .defaultMode(mode)
                .approvalPolicy(approval)
                .maxConcurrentTurns(maxConcurrent)
                .stepTimeoutSec(stepTimeout)
                .turnTimeoutSec(turnTimeout)
                .maxBodyBytes(maxBody)
                .heartbeatSec(heartbeat)
                .sharedWithWeb(sharedWithWeb)
                .requireApiKeyOnNonLoopback(requireKey);
    }

    /**
     * Convenience factory for shared-port WebChatServer mounting.
     */
    public static ApiGatewayConfig forSharedWeb(int webPort) {
        return fromEnvironment(true).port(webPort).sharedWithWeb(true).build();
    }

    /**
     * Parses CLI arguments overlaid on top of environment/system properties.
     * Supports both space-separated and {@code --flag=value} forms:
     * {@code --api [port]}, {@code --api=<port>}, {@code --api-port <port>}, {@code --api-host <host>},
     * {@code --api-key <key>}, {@code --api-mode <mode>}, {@code --api-approval <policy>}.
     */
    public static ApiGatewayConfig fromCliArgs(String[] args, boolean sharedWithWeb) {
        Builder b = fromEnvironment(sharedWithWeb);
        if (args != null) {
            for (int i = 0; i < args.length; i++) {
                String rawArg = args[i];
                if (rawArg == null) continue;
                int eqIdx = rawArg.indexOf('=');
                String flag = (eqIdx >= 0) ? rawArg.substring(0, eqIdx) : rawArg;
                String inlineVal = (eqIdx >= 0) ? rawArg.substring(eqIdx + 1) : null;

                if ("--api".equalsIgnoreCase(flag)) {
                    if (inlineVal != null && !inlineVal.isBlank()) {
                        b.port(parseIntOrDefault(inlineVal, DEFAULT_STANDALONE_PORT));
                    } else if (i + 1 < args.length && args[i + 1] != null && !args[i + 1].startsWith("-")) {
                        try {
                            b.port(Integer.parseInt(args[i + 1].trim()));
                            i++;
                        } catch (NumberFormatException ignored) {
                            // Next arg is not a port; keep default standalone port
                        }
                    }
                } else if ("--api-port".equalsIgnoreCase(flag)) {
                    String val = inlineVal != null ? inlineVal : (i + 1 < args.length ? args[++i] : null);
                    if (val != null) {
                        b.port(parseIntOrDefault(val, DEFAULT_STANDALONE_PORT));
                    }
                } else if ("--api-host".equalsIgnoreCase(flag)) {
                    String val = inlineVal != null ? inlineVal : (i + 1 < args.length ? args[++i] : null);
                    if (val != null) {
                        b.host(val);
                    }
                } else if ("--api-key".equalsIgnoreCase(flag)) {
                    String val = inlineVal != null ? inlineVal : (i + 1 < args.length ? args[++i] : null);
                    if (val != null) {
                        b.apiKey(val);
                    }
                } else if ("--api-mode".equalsIgnoreCase(flag)) {
                    String val = inlineVal != null ? inlineVal : (i + 1 < args.length ? args[++i] : null);
                    if (val != null) {
                        b.defaultMode(GatewayMode.parse(val, GatewayMode.AUTONOMOUS));
                    }
                } else if ("--api-approval".equalsIgnoreCase(flag)) {
                    String val = inlineVal != null ? inlineVal : (i + 1 < args.length ? args[++i] : null);
                    if (val != null) {
                        b.approvalPolicy(ApprovalPolicy.parse(val, ApprovalPolicy.AUTO_APPROVE));
                    }
                }
            }
        }
        return b.build();
    }

    /**
     * Checks whether {@code --api} or {@code --api-port} (with or without {@code =value})
     * was explicitly supplied on CLI.
     */
    public static boolean hasStandaloneApiFlag(String[] args) {
        if (args == null) return false;
        for (String arg : args) {
            if (arg == null) continue;
            int eqIdx = arg.indexOf('=');
            String flag = (eqIdx >= 0) ? arg.substring(0, eqIdx) : arg;
            if ("--api".equalsIgnoreCase(flag) || "--api-port".equalsIgnoreCase(flag)) {
                return true;
            }
        }
        return false;
    }

    private static String resolvePropOrEnv(String propKey, String envKey, String defaultVal) {
        String val = System.getProperty(propKey);
        if (val != null && !val.isBlank()) {
            return val.trim();
        }
        val = System.getenv(envKey);
        if (val != null && !val.isBlank()) {
            return val.trim();
        }
        return defaultVal;
    }

    private static int parseIntOrDefault(String raw, int def) {
        if (raw == null || raw.isBlank()) return def;
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException e) {
            return def;
        }
    }

    private static long parseLongOrDefault(String raw, long def) {
        if (raw == null || raw.isBlank()) return def;
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException e) {
            return def;
        }
    }

    public static final class Builder {
        private String host = DEFAULT_HOST;
        private int port = DEFAULT_STANDALONE_PORT;
        private String apiKey = null;
        private GatewayMode defaultMode = GatewayMode.AUTONOMOUS;
        private ApprovalPolicy approvalPolicy = ApprovalPolicy.AUTO_APPROVE;
        private int maxConcurrentTurns = DEFAULT_MAX_CONCURRENT_TURNS;
        private int stepTimeoutSec = DEFAULT_STEP_TIMEOUT_SEC;
        private int turnTimeoutSec = DEFAULT_TURN_TIMEOUT_SEC;
        private long maxBodyBytes = DEFAULT_MAX_BODY_BYTES;
        private int heartbeatSec = DEFAULT_HEARTBEAT_SEC;
        private boolean sharedWithWeb = false;
        private boolean requireApiKeyOnNonLoopback = false;

        public Builder host(String host) { this.host = host; return this; }
        public Builder port(int port) { this.port = port; return this; }
        public Builder apiKey(String apiKey) { this.apiKey = apiKey; return this; }
        public Builder defaultMode(GatewayMode defaultMode) { this.defaultMode = defaultMode; return this; }
        public Builder approvalPolicy(ApprovalPolicy approvalPolicy) { this.approvalPolicy = approvalPolicy; return this; }
        public Builder maxConcurrentTurns(int maxConcurrentTurns) { this.maxConcurrentTurns = maxConcurrentTurns; return this; }
        public Builder stepTimeoutSec(int stepTimeoutSec) { this.stepTimeoutSec = stepTimeoutSec; return this; }
        public Builder turnTimeoutSec(int turnTimeoutSec) { this.turnTimeoutSec = turnTimeoutSec; return this; }
        public Builder maxBodyBytes(long maxBodyBytes) { this.maxBodyBytes = maxBodyBytes; return this; }
        public Builder heartbeatSec(int heartbeatSec) { this.heartbeatSec = heartbeatSec; return this; }
        public Builder sharedWithWeb(boolean sharedWithWeb) { this.sharedWithWeb = sharedWithWeb; return this; }
        public Builder requireApiKeyOnNonLoopback(boolean require) { this.requireApiKeyOnNonLoopback = require; return this; }

        public ApiGatewayConfig build() {
            return new ApiGatewayConfig(this);
        }
    }
}
