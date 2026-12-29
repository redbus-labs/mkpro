package com.mkpro.api.engine;

import com.google.genai.types.Part;
import com.mkpro.api.model.CanonicalDtos;
import com.mkpro.api.security.ApprovalPolicy;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Per-turn isolated execution context stored in a {@link ThreadLocal}, with explicit
 * snapshot/attach/detach helpers so RxJava worker threads, CompletableFuture fan-outs,
 * and delegated sub-agent invocations cleanly inherit the active turn state without
 * cross-turn static field contention.
 */
public final class TurnExecutionContext {

    public static final int MAX_IN_LOOP_MEDIA_PARTS = 2;

    private static final ThreadLocal<TurnExecutionContext> CURRENT = new ThreadLocal<>();

    private final String requestId;
    private final String sessionId;
    private final ApprovalPolicy approvalPolicy;
    private final AtomicLong promptTokens = new AtomicLong(0);
    private final AtomicLong completionTokens = new AtomicLong(0);
    private final AtomicLong totalTokens = new AtomicLong(0);
    private final List<Part> mediaParts = new CopyOnWriteArrayList<>();
    private final Deque<Part> inLoopMediaParts = new ArrayDeque<>();
    private final Object inLoopMediaLock = new Object();
    private final List<String> toolsUsed = new CopyOnWriteArrayList<>();
    private final List<String> modifiedFiles = new CopyOnWriteArrayList<>();
    private final AtomicBoolean cancelled = new AtomicBoolean(false);

    private volatile String lastDelegatedAgent;
    private volatile Consumer<CanonicalDtos.TurnStreamEvent> liveEventSink;
    private volatile Object clientYieldState; // Phase 4 hook for hybrid client tool yield

    public TurnExecutionContext(String requestId,
                                String sessionId,
                                ApprovalPolicy approvalPolicy,
                                Consumer<CanonicalDtos.TurnStreamEvent> liveEventSink) {
        this.requestId = requestId != null ? requestId : "";
        this.sessionId = sessionId != null ? sessionId : "";
        this.approvalPolicy = approvalPolicy != null ? approvalPolicy : ApprovalPolicy.AUTO_APPROVE;
        this.liveEventSink = liveEventSink;
    }

    /**
     * Returns the {@link TurnExecutionContext} bound to the current thread, or {@code null}
     * if executing outside an API gateway turn (e.g. interactive CLI or Web UI).
     */
    public static TurnExecutionContext current() {
        return CURRENT.get();
    }

    /**
     * Captures the current thread's context snapshot for propagation across thread boundaries.
     */
    public static TurnExecutionContext snapshot() {
        return CURRENT.get();
    }

    /**
     * Attaches {@code ctx} to the current thread and returns the previously bound context
     * (which may be {@code null}) so callers can restore it in a {@code finally} block.
     */
    public static TurnExecutionContext attach(TurnExecutionContext ctx) {
        TurnExecutionContext previous = CURRENT.get();
        if (ctx != null) {
            CURRENT.set(ctx);
        } else {
            CURRENT.remove();
        }
        return previous;
    }

    /**
     * Restores the previously bound context (or clears the ThreadLocal if {@code previous} is null).
     */
    public static void detach(TurnExecutionContext previous) {
        if (previous != null) {
            CURRENT.set(previous);
        } else {
            CURRENT.remove();
        }
    }

    /**
     * Wraps a {@link Runnable} so it executes with the calling thread's {@link TurnExecutionContext}.
     */
    public static Runnable wrap(Runnable task) {
        final TurnExecutionContext captured = current();
        if (captured == null) {
            return task;
        }
        return () -> {
            TurnExecutionContext prev = attach(captured);
            try {
                task.run();
            } finally {
                detach(prev);
            }
        };
    }

    /**
     * Wraps a {@link Callable} so it executes with the calling thread's {@link TurnExecutionContext}.
     */
    public static <T> Callable<T> wrap(Callable<T> task) {
        final TurnExecutionContext captured = current();
        if (captured == null) {
            return task;
        }
        return () -> {
            TurnExecutionContext prev = attach(captured);
            try {
                return task.call();
            } finally {
                detach(prev);
            }
        };
    }

    /**
     * Wraps a {@link Supplier} so it executes with the calling thread's {@link TurnExecutionContext}.
     */
    public static <T> Supplier<T> wrap(Supplier<T> task) {
        final TurnExecutionContext captured = current();
        if (captured == null) {
            return task;
        }
        return () -> {
            TurnExecutionContext prev = attach(captured);
            try {
                return task.get();
            } finally {
                detach(prev);
            }
        };
    }

    public String getRequestId() { return requestId; }
    public String getSessionId() { return sessionId; }
    public ApprovalPolicy getApprovalPolicy() { return approvalPolicy; }

    public AtomicLong getPromptTokens() { return promptTokens; }
    public AtomicLong getCompletionTokens() { return completionTokens; }
    public AtomicLong getTotalTokens() { return totalTokens; }

    /**
     * Accumulates prompt, completion, and total token counts for this turn (coordinator + sub-agents).
     */
    public void addUsage(long prompt, long completion, long total) {
        long p = Math.max(0L, prompt);
        long c = Math.max(0L, completion);
        long t = total > 0L ? total : (p + c);
        if (p > 0L) promptTokens.addAndGet(p);
        if (c > 0L) completionTokens.addAndGet(c);
        if (t > 0L) totalTokens.addAndGet(t);
    }

    public CanonicalDtos.UsageRollup snapshotUsage() {
        long p = promptTokens.get();
        long c = completionTokens.get();
        long t = totalTokens.get();
        if (t == 0L && (p > 0L || c > 0L)) {
            t = p + c;
        }
        return new CanonicalDtos.UsageRollup(p, c, t);
    }

    public List<Part> getMediaParts() { return mediaParts; }

    public void addMediaPart(Part part) {
        if (part != null) {
            mediaParts.add(part);
        }
    }

    /**
     * Enqueues a post-action screenshot/media Part into this turn's bounded sliding-window
     * in-loop vision queue (retaining at most {@value #MAX_IN_LOOP_MEDIA_PARTS} recent frames).
     */
    public void enqueueInLoopMediaPart(Part part) {
        if (part == null) return;
        synchronized (inLoopMediaLock) {
            while (inLoopMediaParts.size() >= MAX_IN_LOOP_MEDIA_PARTS) {
                inLoopMediaParts.pollFirst();
            }
            inLoopMediaParts.addLast(part);
        }
    }

    /**
     * Returns an immutable snapshot of the recent in-loop screenshot Parts (at most 2).
     */
    public List<Part> snapshotInLoopMediaParts() {
        synchronized (inLoopMediaLock) {
            if (inLoopMediaParts.isEmpty()) {
                return List.of();
            }
            return List.copyOf(inLoopMediaParts);
        }
    }

    /**
     * Clears the in-loop screenshot queue.
     */
    public void clearInLoopMediaParts() {
        synchronized (inLoopMediaLock) {
            inLoopMediaParts.clear();
        }
    }

    public String getLastDelegatedAgent() { return lastDelegatedAgent; }

    public void setLastDelegatedAgent(String lastDelegatedAgent) {
        this.lastDelegatedAgent = lastDelegatedAgent;
    }

    public List<String> getToolsUsed() { return toolsUsed; }

    public void recordToolUsed(String toolName) {
        if (toolName != null && !toolName.isBlank()) {
            toolsUsed.add(toolName);
        }
    }

    public List<String> getModifiedFiles() { return modifiedFiles; }

    public void recordModifiedFile(String filePath) {
        if (filePath != null && !filePath.isBlank() && !modifiedFiles.contains(filePath)) {
            modifiedFiles.add(filePath);
        }
    }

    public AtomicBoolean getCancelled() { return cancelled; }

    public boolean isCancelled() { return cancelled.get(); }

    public void cancel() { cancelled.set(true); }

    public Consumer<CanonicalDtos.TurnStreamEvent> getLiveEventSink() { return liveEventSink; }

    public void setLiveEventSink(Consumer<CanonicalDtos.TurnStreamEvent> liveEventSink) {
        this.liveEventSink = liveEventSink;
    }

    /**
     * Emits a live event to the turn's stream sink if present and not cancelled.
     */
    public void emitLiveEvent(CanonicalDtos.TurnStreamEvent event) {
        if (event == null || cancelled.get()) {
            return;
        }
        Consumer<CanonicalDtos.TurnStreamEvent> sink = this.liveEventSink;
        if (sink != null) {
            try {
                sink.accept(event);
            } catch (Exception ignored) {
                // Never allow sink notification failure to crash agent execution
            }
        }
    }

    public Object getClientYieldState() { return clientYieldState; }

    public void setClientYieldState(Object clientYieldState) {
        this.clientYieldState = clientYieldState;
    }
}
