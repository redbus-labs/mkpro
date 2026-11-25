package com.mkpro.api.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.mkpro.api.ApiGatewayConfig;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * Handles CORS headers, OPTIONS preflight, constant-time API key authentication,
 * request body size enforcement, and OpenAI / Anthropic error envelope formatting.
 */
public final class ApiAuthCorsFilter {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    public static final String CORS_ALLOW_ORIGIN = "*";
    public static final String CORS_ALLOW_METHODS = "GET, POST, OPTIONS";
    public static final String CORS_ALLOW_HEADERS =
            "Authorization, Content-Type, x-api-key, anthropic-version, "
                    + "anthropic-beta, anthropic-dangerous-direct-browser-access, OpenAI-Beta, "
                    + "x-stainless-lang, x-stainless-package-version, x-stainless-os, x-stainless-arch, "
                    + "x-stainless-runtime, x-stainless-runtime-version, x-stainless-retry-count, x-stainless-timeout, "
                    + "X-MkPro-Session-Id, X-MkPro-Mode, X-MkPro-Fast-Path";

    private volatile ApiGatewayConfig config;

    public ApiAuthCorsFilter(ApiGatewayConfig config) {
        this.config = config;
    }

    public void updateConfig(ApiGatewayConfig config) {
        if (config != null) {
            this.config = config;
        }
    }

    /**
     * Applies standard CORS headers to the HTTP response.
     */
    public void applyCorsHeaders(HttpExchange exchange) {
        Headers resp = exchange.getResponseHeaders();
        resp.set("Access-Control-Allow-Origin", CORS_ALLOW_ORIGIN);
        resp.set("Access-Control-Allow-Methods", CORS_ALLOW_METHODS);
        resp.set("Access-Control-Allow-Headers", CORS_ALLOW_HEADERS);
        resp.set("Access-Control-Max-Age", "86400");
    }

    /**
     * Handles CORS preflight OPTIONS requests with HTTP 204.
     *
     * @return true if the request was an OPTIONS preflight and has been completely handled.
     */
    public boolean handlePreflightIfOptions(HttpExchange exchange) throws IOException {
        if ("OPTIONS".equalsIgnoreCase(exchange.getRequestMethod())) {
            applyCorsHeaders(exchange);
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
            return true;
        }
        return false;
    }

    /**
     * Authenticates an incoming request against the configured API key using constant-time comparison.
     * Checks both {@code Authorization: Bearer <token>} and {@code x-api-key: <token>}.
     *
     * @return true if authenticated (or auth is disabled on loopback); false if a 401 response was written.
     */
    public boolean authenticate(HttpExchange exchange, String path) throws IOException {
        ApiGatewayConfig cfg = this.config;
        if (cfg == null || !cfg.hasApiKey()) {
            if (cfg != null && !cfg.isLoopbackHost() && cfg.isRequireApiKeyOnNonLoopback()) {
                writeProtocolError(exchange, path, 401,
                        "API key authentication is required for non-loopback access.");
                return false;
            }
            return true;
        }

        String provided = extractApiKey(exchange.getRequestHeaders());
        if (provided == null || !constantTimeEquals(cfg.getApiKey(), provided)) {
            writeProtocolError(exchange, path, 401, "Invalid or missing API key.");
            return false;
        }
        return true;
    }

    /**
     * Extracts an API key from {@code Authorization: Bearer <token>} or {@code x-api-key}.
     */
    public static String extractApiKey(Headers headers) {
        if (headers == null) return null;

        String auth = headers.getFirst("Authorization");
        if (auth != null && !auth.isBlank()) {
            String trimmed = auth.trim();
            if (trimmed.regionMatches(true, 0, "Bearer ", 0, 7)) {
                String token = trimmed.substring(7).trim();
                if (!token.isEmpty()) {
                    return token;
                }
            }
        }

        String xApiKey = headers.getFirst("x-api-key");
        if (xApiKey != null && !xApiKey.isBlank()) {
            return xApiKey.trim();
        }
        return null;
    }

    /**
     * Constant-time byte comparison to prevent timing side-channel attacks.
     */
    public static boolean constantTimeEquals(String expected, String actual) {
        if (expected == null || actual == null) {
            return false;
        }
        byte[] a = expected.getBytes(StandardCharsets.UTF_8);
        byte[] b = actual.getBytes(StandardCharsets.UTF_8);
        return MessageDigest.isEqual(a, b);
    }

    /**
     * Returns true if the request path belongs to the Anthropic Messages protocol family.
     */
    public static boolean isAnthropicPath(String path) {
        return path != null && path.startsWith("/v1/messages");
    }

    /**
     * Reads the full UTF-8 request body while enforcing {@code maxBodyBytes}.
     *
     * @throws PayloadTooLargeException if the request body exceeds the configured limit.
     */
    public byte[] readRequestBody(HttpExchange exchange) throws IOException {
        long limit = config != null ? config.getMaxBodyBytes() : ApiGatewayConfig.DEFAULT_MAX_BODY_BYTES;
        String contentLengthHeader = exchange.getRequestHeaders().getFirst("Content-Length");
        if (contentLengthHeader != null) {
            try {
                long declared = Long.parseLong(contentLengthHeader.trim());
                if (declared > limit) {
                    throw new PayloadTooLargeException("Request body exceeds maximum allowed size of " + limit + " bytes.");
                }
            } catch (NumberFormatException ignored) {
            }
        }

        try (InputStream is = exchange.getRequestBody();
             ByteArrayOutputStream baos = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            long total = 0;
            int read;
            while ((read = is.read(buf)) != -1) {
                total += read;
                if (total > limit) {
                    throw new PayloadTooLargeException("Request body exceeds maximum allowed size of " + limit + " bytes.");
                }
                baos.write(buf, 0, read);
            }
            return baos.toByteArray();
        }
    }

    /**
     * Writes a JSON payload with CORS headers and UTF-8 content type.
     */
    public void writeJson(HttpExchange exchange, int status, String json) throws IOException {
        applyCorsHeaders(exchange);
        byte[] bytes = (json != null ? json : "{}").getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }

    /**
     * Writes a protocol-appropriate error response (Anthropic or OpenAI format based on path).
     */
    public void writeProtocolError(HttpExchange exchange, String path, int status, String message) throws IOException {
        if (isAnthropicPath(path)) {
            writeAnthropicError(exchange, status, message, mapAnthropicErrorType(status));
        } else {
            writeOpenAiError(exchange, status, message, mapOpenAiErrorType(status), mapOpenAiErrorCode(status));
        }
    }

    /**
     * Writes an OpenAI-formatted error JSON envelope.
     */
    public void writeOpenAiError(HttpExchange exchange, int status, String message, String type, String code) throws IOException {
        writeJson(exchange, status, buildOpenAiErrorJson(message, type, code));
    }

    /**
     * Writes an Anthropic-formatted error JSON envelope.
     */
    public void writeAnthropicError(HttpExchange exchange, int status, String message, String type) throws IOException {
        writeJson(exchange, status, buildAnthropicErrorJson(message, type));
    }

    public static String buildOpenAiErrorJson(String message, String type, String code) {
        ObjectNode root = MAPPER.createObjectNode();
        ObjectNode err = root.putObject("error");
        err.put("message", message != null ? message : "Unknown error");
        err.put("type", type != null ? type : "server_error");
        err.putNull("param");
        if (code != null) {
            err.put("code", code);
        } else {
            err.putNull("code");
        }
        return root.toString();
    }

    public static String buildAnthropicErrorJson(String message, String type) {
        ObjectNode root = MAPPER.createObjectNode();
        root.put("type", "error");
        ObjectNode err = root.putObject("error");
        err.put("type", type != null ? type : "api_error");
        err.put("message", message != null ? message : "Unknown error");
        return root.toString();
    }

    public static String mapOpenAiErrorType(int status) {
        return switch (status) {
            case 400, 413 -> "invalid_request_error";
            case 401 -> "authentication_error";
            case 403 -> "permission_error";
            case 404 -> "not_found_error";
            case 429 -> "rate_limit_error";
            case 502 -> "bad_gateway_error";
            case 503 -> "service_unavailable_error";
            case 504 -> "timeout_error";
            default -> "server_error";
        };
    }

    public static String mapOpenAiErrorCode(int status) {
        return switch (status) {
            case 400 -> "invalid_request";
            case 401 -> "invalid_api_key";
            case 403 -> "forbidden";
            case 404 -> "model_not_found";
            case 413 -> "payload_too_large";
            case 429 -> "rate_limit_exceeded";
            case 501 -> "not_implemented";
            case 502 -> "upstream_error";
            case 503 -> "service_unavailable";
            case 504 -> "request_timeout";
            default -> "internal_error";
        };
    }

    public static String mapAnthropicErrorType(int status) {
        return switch (status) {
            case 400, 413 -> "invalid_request_error";
            case 401 -> "authentication_error";
            case 403 -> "permission_error";
            case 404 -> "not_found_error";
            case 429 -> "rate_limit_error";
            case 502, 503, 504 -> "overloaded_error";
            default -> "api_error";
        };
    }

    public static final class PayloadTooLargeException extends IOException {
        public PayloadTooLargeException(String message) {
            super(message);
        }
    }
}
