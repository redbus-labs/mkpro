package com.mkpro.api.protocol;

import com.mkpro.api.security.ApiAuthCorsFilter;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Thread-safe chunked UTF-8 {@code text/event-stream} writer with periodic heartbeat support
 * and automatic client-disconnect detection that triggers an {@code onDisconnect} callback
 * to cancel upstream RxJava execution immediately.
 */
public final class SseStreamWriter implements AutoCloseable {

    private static final ScheduledExecutorService HEARTBEAT_SCHEDULER =
            Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "mkpro-api-sse-heartbeat");
                t.setDaemon(true);
                return t;
            });

    // Dedicated virtual-thread dispatcher so a stalled client socket write never blocks
    // heartbeats for other active SSE streams (eliminates head-of-line blocking).
    private static final ExecutorService HEARTBEAT_DISPATCHER =
            Executors.newVirtualThreadPerTaskExecutor();

    private final HttpExchange exchange;
    private final OutputStream out;
    private final Runnable onDisconnect;
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final AtomicBoolean disconnectedNotified = new AtomicBoolean(false);
    private final AtomicBoolean heartbeatInFlight = new AtomicBoolean(false);
    private volatile ScheduledFuture<?> heartbeatFuture;

    public SseStreamWriter(HttpExchange exchange,
                           ApiAuthCorsFilter corsFilter,
                           Runnable onDisconnect) throws IOException {
        this.exchange = exchange;
        this.onDisconnect = onDisconnect;

        if (corsFilter != null) {
            corsFilter.applyCorsHeaders(exchange);
        }
        Headers headers = exchange.getResponseHeaders();
        headers.set("Content-Type", "text/event-stream; charset=utf-8");
        headers.set("Cache-Control", "no-cache, no-transform");
        headers.set("Connection", "keep-alive");
        headers.set("X-Accel-Buffering", "no");

        exchange.sendResponseHeaders(200, 0); // chunked transfer encoding
        this.out = exchange.getResponseBody();
    }

    /**
     * Starts periodic keep-alive heartbeats until the stream closes or disconnects.
     *
     * @param intervalSec   heartbeat interval in seconds
     * @param anthropicPing when true, emits {@code event: ping\ndata: {"type":"ping"}\n\n};
     *                      otherwise emits SSE comment {@code : keep-alive\n\n}
     */
    public void startHeartbeat(int intervalSec, boolean anthropicPing) {
        int sec = Math.max(5, intervalSec);
        stopHeartbeat();
        this.heartbeatFuture = HEARTBEAT_SCHEDULER.scheduleAtFixedRate(() -> {
            if (closed.get()) {
                stopHeartbeat();
                return;
            }
            if (!heartbeatInFlight.compareAndSet(false, true)) {
                // Previous heartbeat write on this stalled stream is still in flight; skip tick
                return;
            }
            HEARTBEAT_DISPATCHER.execute(() -> {
                try {
                    if (closed.get()) {
                        return;
                    }
                    if (anthropicPing) {
                        writeNamedEvent("ping", "{\"type\":\"ping\"}");
                    } else {
                        writeRaw(": keep-alive\n\n");
                    }
                } finally {
                    heartbeatInFlight.set(false);
                }
            });
        }, sec, sec, TimeUnit.SECONDS);
    }

    public void stopHeartbeat() {
        ScheduledFuture<?> future = this.heartbeatFuture;
        if (future != null) {
            future.cancel(false);
            this.heartbeatFuture = null;
        }
    }

    /**
     * Writes an unnamed SSE data frame: {@code data: <json>\n\n}.
     *
     * @return true if written successfully, false if the stream is closed or disconnected.
     */
    public synchronized boolean writeData(String json) {
        return writeRaw("data: " + (json != null ? json : "") + "\n\n");
    }

    /**
     * Writes a named SSE event frame: {@code event: <event>\ndata: <json>\n\n}.
     *
     * @return true if written successfully, false if the stream is closed or disconnected.
     */
    public synchronized boolean writeNamedEvent(String event, String json) {
        return writeRaw("event: " + event + "\ndata: " + (json != null ? json : "") + "\n\n");
    }

    /**
     * Writes raw UTF-8 text to the SSE stream and flushes immediately.
     *
     * @return true if written successfully, false if the stream is closed or disconnected.
     */
    public synchronized boolean writeRaw(String raw) {
        if (closed.get() || raw == null) {
            return false;
        }
        try {
            out.write(raw.getBytes(StandardCharsets.UTF_8));
            out.flush();
            return true;
        } catch (IOException e) {
            handleDisconnect();
            return false;
        }
    }

    public boolean isClosed() {
        return closed.get();
    }

    private void handleDisconnect() {
        closed.set(true);
        stopHeartbeat();
        if (disconnectedNotified.compareAndSet(false, true) && onDisconnect != null) {
            try {
                onDisconnect.run();
            } catch (Exception ignored) {
            }
        }
        quietClose();
    }

    @Override
    public synchronized void close() {
        if (closed.compareAndSet(false, true)) {
            stopHeartbeat();
            quietClose();
        } else {
            stopHeartbeat();
        }
    }

    private void quietClose() {
        try {
            out.close();
        } catch (Exception ignored) {
        }
        try {
            exchange.close();
        } catch (Exception ignored) {
        }
    }
}
