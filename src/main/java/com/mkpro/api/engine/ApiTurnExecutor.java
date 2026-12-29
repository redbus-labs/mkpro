package com.mkpro.api.engine;

import com.google.adk.agents.BaseAgent;
import com.google.adk.agents.LlmAgent;
import com.google.adk.agents.RunConfig;
import com.google.adk.artifacts.BaseArtifactService;
import com.google.adk.artifacts.InMemoryArtifactService;
import com.google.adk.events.Event;
import com.google.adk.memory.BaseMemoryService;
import com.google.adk.models.BaseLlm;
import com.google.adk.models.LlmRequest;
import com.google.adk.models.LlmResponse;
import com.google.adk.runner.Runner;
import com.google.adk.tools.BaseTool;
import com.google.genai.types.Blob;
import com.google.genai.types.Content;
import com.google.genai.types.FunctionCall;
import com.google.genai.types.GenerateContentConfig;
import com.google.genai.types.GenerateContentResponseUsageMetadata;
import com.google.genai.types.Part;
import com.mkpro.agents.AgentManager;
import com.mkpro.api.ApiGatewayConfig;
import com.mkpro.api.model.CanonicalDtos;
import com.mkpro.api.model.RouteDecision;
import com.mkpro.api.model.VirtualModelRouter;
import com.mkpro.core.MkProContext;
import com.mkpro.models.AgentConfig;
import com.mkpro.models.AgentDefinition;
import com.mkpro.models.Provider;
import com.mkpro.plugins.FilterConfig;
import com.mkpro.plugins.SmartEventFilterPlugin;
import io.reactivex.rxjava3.disposables.Disposable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.Lock;
import java.util.function.Consumer;

/**
 * Core API Gateway turn execution engine.
 *
 * <p>Provides concurrency bounding via semaphore, safe runner snapshotting via
 * {@link MkProContext#getRunnerLock()}, per-turn {@link TurnExecutionContext} isolation,
 * ADK SSE partial/final deduplication, usage rollup, and execution paths for:
 * <ul>
 *   <li>{@link RouteDecision.TargetKind#COORDINATOR} — isolated Runner over {@link SessionBridge}</li>
 *   <li>{@link RouteDecision.TargetKind#SPECIALIST} — direct specialist LlmAgent with SSE</li>
 *   <li>{@link RouteDecision.TargetKind#FAST_UTILITY} — direct BaseLlm invocation bypassing orchestration</li>
 * </ul>
 */
public class ApiTurnExecutor {

    private final MkProContext context;
    private volatile ApiGatewayConfig config;
    private final VirtualModelRouter router;
    private final SessionBridge sessionBridge;
    private final Semaphore concurrencySemaphore;
    private final AtomicInteger activeTurns = new AtomicInteger(0);

    // Cached isolated API Runner & its dedicated SmartEventFilterPlugin keyed by Coordinator BaseAgent identity
    private volatile BaseAgent cachedCoordinatorAgent;
    private volatile Runner cachedCoordinatorRunner;
    private volatile SmartEventFilterPlugin cachedCoordinatorFilterPlugin;
    private final Object runnerCacheLock = new Object();

    // Tracks whether the current request thread already acquired a concurrency permit via tryAdmitStream()
    private final ThreadLocal<Boolean> preAcquiredPermit = new ThreadLocal<>();

    public ApiTurnExecutor(MkProContext context,
                           ApiGatewayConfig config,
                           VirtualModelRouter router,
                           SessionBridge sessionBridge) {
        this.context = context;
        this.config = config;
        this.router = router != null ? router : new VirtualModelRouter();
        this.sessionBridge = sessionBridge != null ? sessionBridge : new SessionBridge(new ResponseStateStore());
        this.concurrencySemaphore = new Semaphore(config.getMaxConcurrentTurns(), true);
    }

    public void updateConfig(ApiGatewayConfig config) {
        if (config != null) {
            this.config = config;
        }
    }

    public int getActiveTurns() {
        return activeTurns.get();
    }

    public int getMaxConcurrentTurns() {
        return config.getMaxConcurrentTurns();
    }

    /**
     * Returns true when the underlying mkPro Coordinator runner is initialized and ready
     * to serve API requests.
     */
    public boolean isReady() {
        return context != null && context.getRunner() != null;
    }

    /**
     * Returns the API Coordinator Runner's dedicated {@link SmartEventFilterPlugin} instance,
     * if initialized (isolated from the interactive CLI/Web UI plugin).
     */
    public SmartEventFilterPlugin getApiFilterPlugin() {
        return cachedCoordinatorFilterPlugin;
    }

    /**
     * Pre-flight admission token for SSE streaming adapters. Acquires capacity and verifies
     * runner readiness BEFORE committing HTTP 200 SSE response headers, allowing proper
     * HTTP 429 (with Retry-After) and HTTP 503 JSON error envelopes.
     */
    public static final class StreamAdmission implements AutoCloseable {
        private final ApiTurnExecutor owner;
        private final boolean admitted;
        private final int errorStatus;
        private final String errorCode;
        private final String errorMessage;
        private final AtomicBoolean released = new AtomicBoolean(false);

        private StreamAdmission(ApiTurnExecutor owner, boolean admitted,
                                int errorStatus, String errorCode, String errorMessage) {
            this.owner = owner;
            this.admitted = admitted;
            this.errorStatus = errorStatus;
            this.errorCode = errorCode;
            this.errorMessage = errorMessage;
        }

        public static StreamAdmission admitted(ApiTurnExecutor owner) {
            return new StreamAdmission(owner, true, 200, null, null);
        }

        public static StreamAdmission rejected(int status, String code, String message) {
            return new StreamAdmission(null, false, status, code, message);
        }

        public boolean isAdmitted() { return admitted; }
        public int getErrorStatus() { return errorStatus; }
        public String getErrorCode() { return errorCode; }
        public String getErrorMessage() { return errorMessage; }

        @Override
        public void close() {
            if (admitted && owner != null && released.compareAndSet(false, true)) {
                owner.releasePreAcquiredPermit();
            }
        }
    }

    /**
     * Checks runner readiness and acquires a concurrency semaphore permit prior to starting
     * an HTTP SSE stream. Callers MUST close the returned {@link StreamAdmission} in a
     * try-with-resources block on the same thread that invokes {@link #executeStreaming}.
     */
    public StreamAdmission tryAdmitStream() {
        if (!isReady()) {
            return StreamAdmission.rejected(503, "service_unavailable",
                    "mkPro runner is not initialized. Please configure a provider first.");
        }
        try {
            if (!concurrencySemaphore.tryAcquire(5, TimeUnit.SECONDS)) {
                return StreamAdmission.rejected(429, "rate_limit_exceeded",
                        "Server busy: maximum concurrent API turns (" + config.getMaxConcurrentTurns() + ") reached.");
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            return StreamAdmission.rejected(503, "request_cancelled", "Request interrupted while waiting for capacity.");
        }
        activeTurns.incrementAndGet();
        preAcquiredPermit.set(Boolean.TRUE);
        return StreamAdmission.admitted(this);
    }

    private void releasePreAcquiredPermit() {
        preAcquiredPermit.remove();
        activeTurns.decrementAndGet();
        concurrencySemaphore.release();
    }

    /**
     * Handle returned or passed to streaming callers allowing immediate cancellation
     * when an HTTP/SSE client disconnects.
     */
    public static final class TurnCancellation {
        private final AtomicBoolean cancelled = new AtomicBoolean(false);
        private final AtomicReference<Disposable> disposableRef = new AtomicReference<>();
        private final AtomicReference<TurnExecutionContext> contextRef = new AtomicReference<>();

        public void bind(TurnExecutionContext ctx) {
            contextRef.set(ctx);
            if (cancelled.get() && ctx != null) {
                ctx.cancel();
            }
        }

        public void bindDisposable(Disposable d) {
            disposableRef.set(d);
            if (cancelled.get() && d != null && !d.isDisposed()) {
                d.dispose();
            }
        }

        public void cancel() {
            cancelled.set(true);
            TurnExecutionContext ctx = contextRef.get();
            if (ctx != null) {
                ctx.cancel();
            }
            Disposable d = disposableRef.get();
            if (d != null && !d.isDisposed()) {
                d.dispose();
            }
        }

        public boolean isCancelled() {
            return cancelled.get();
        }
    }

    private static final Set<String> HYBRID_READ_ONLY_TOOLS = Set.of(
            "recall_memory",
            "verify_fact",
            "search_codebase",
            "read_symbol_index",
            "list_scripts"
    );

    /**
     * Aggregated result returned by {@link #executeBlocking(CanonicalDtos.CanonicalTurnRequest)}.
     */
    public record TurnResult(
            String requestId,
            String sessionId,
            RouteDecision routeDecision,
            String content,
            String reasoningContent,
            List<CanonicalDtos.ToolCallYield> toolCalls,
            String finishReason,
            CanonicalDtos.UsageRollup usage,
            int httpErrorStatus,
            String errorCode,
            String errorMessage
    ) {
        public TurnResult {
            toolCalls = toolCalls != null ? List.copyOf(toolCalls) : Collections.emptyList();
        }

        public TurnResult(String requestId,
                          String sessionId,
                          RouteDecision routeDecision,
                          String content,
                          String reasoningContent,
                          String finishReason,
                          CanonicalDtos.UsageRollup usage,
                          int httpErrorStatus,
                          String errorCode,
                          String errorMessage) {
            this(requestId, sessionId, routeDecision, content, reasoningContent,
                    Collections.emptyList(), finishReason, usage, httpErrorStatus, errorCode, errorMessage);
        }

        public boolean isError() {
            return errorMessage != null && !errorMessage.isBlank();
        }

        public boolean hasToolCalls() {
            return !toolCalls.isEmpty();
        }
    }

    private record ContextSnapshot(
            BaseAgent coordinatorAgent,
            AgentManager agentManager,
            Map<String, AgentConfig> agentConfigs,
            FilterConfig filterConfig,
            BaseArtifactService artifactService,
            BaseMemoryService memoryService
    ) {}

    /**
     * Executes a turn synchronously and returns the aggregated {@link TurnResult}.
     */
    public TurnResult executeBlocking(CanonicalDtos.CanonicalTurnRequest request) {
        StringBuilder contentBuf = new StringBuilder();
        StringBuilder reasoningBuf = new StringBuilder();
        List<CanonicalDtos.ToolCallYield> yieldedToolCalls = new ArrayList<>();
        AtomicReference<String> finishReasonRef = new AtomicReference<>("stop");
        AtomicReference<CanonicalDtos.UsageRollup> usageRef = new AtomicReference<>(CanonicalDtos.UsageRollup.ZERO);
        AtomicReference<String> errCodeRef = new AtomicReference<>();
        AtomicReference<String> errMsgRef = new AtomicReference<>();
        AtomicReference<Integer> errStatusRef = new AtomicReference<>(0);

        String reqId = (request.requestId() != null && !request.requestId().isBlank())
                ? request.requestId()
                : ("req-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12));

        RouteDecision decision = router.route(request, context, config);
        AtomicReference<String> sessionIdRef = new AtomicReference<>("");

        executeStreamingInternal(request, reqId, decision, sessionIdRef, event -> {
            switch (event.type()) {
                case REASONING_DELTA -> {
                    if (event.text() != null) reasoningBuf.append(event.text());
                }
                case CONTENT_DELTA -> {
                    if (event.text() != null) contentBuf.append(event.text());
                }
                case TOOL_CALL_YIELD -> {
                    if (event.toolCall() != null) yieldedToolCalls.add(event.toolCall());
                }
                case USAGE -> {
                    if (event.usage() != null) usageRef.set(event.usage());
                }
                case COMPLETED -> {
                    if (event.finishReason() != null) finishReasonRef.set(event.finishReason());
                    if (event.usage() != null) usageRef.set(event.usage());
                }
                case ERROR -> {
                    errCodeRef.set(event.errorCode());
                    errMsgRef.set(event.errorMessage());
                    errStatusRef.set(mapErrorCodeToHttpStatus(event.errorCode()));
                }
                default -> {}
            }
        }, new TurnCancellation());

        String finalFinishReason = !yieldedToolCalls.isEmpty()
                ? "tool_calls"
                : finishReasonRef.get();

        return new TurnResult(
                reqId,
                sessionIdRef.get(),
                decision,
                contentBuf.toString(),
                reasoningBuf.toString(),
                yieldedToolCalls,
                finalFinishReason,
                usageRef.get(),
                errStatusRef.get(),
                errCodeRef.get(),
                errMsgRef.get()
        );
    }

    /**
     * Executes a turn in streaming mode, emitting {@link CanonicalDtos.TurnStreamEvent}s to {@code sink}.
     * Blocks the calling (virtual) thread until the turn completes, errors, times out, or is cancelled.
     */
    public RouteDecision executeStreaming(CanonicalDtos.CanonicalTurnRequest request,
                                          Consumer<CanonicalDtos.TurnStreamEvent> sink,
                                          TurnCancellation cancellation) {
        return executeStreaming(request, sink, cancellation, new AtomicReference<>());
    }

    /**
     * Executes a turn in streaming mode and populates {@code sessionIdOut} with the resolved
     * session ID (used by stateful adapters such as OpenAI {@code /v1/responses}).
     */
    public RouteDecision executeStreaming(CanonicalDtos.CanonicalTurnRequest request,
                                          Consumer<CanonicalDtos.TurnStreamEvent> sink,
                                          TurnCancellation cancellation,
                                          AtomicReference<String> sessionIdOut) {
        String reqId = (request.requestId() != null && !request.requestId().isBlank())
                ? request.requestId()
                : ("req-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12));
        RouteDecision decision = router.route(request, context, config);
        executeStreamingInternal(request, reqId, decision,
                sessionIdOut != null ? sessionIdOut : new AtomicReference<>(),
                sink,
                cancellation != null ? cancellation : new TurnCancellation());
        return decision;
    }

    private void executeStreamingInternal(CanonicalDtos.CanonicalTurnRequest request,
                                          String requestId,
                                          RouteDecision decision,
                                          AtomicReference<String> sessionIdOut,
                                          Consumer<CanonicalDtos.TurnStreamEvent> sink,
                                          TurnCancellation cancellation) {
        boolean alreadyAdmitted = Boolean.TRUE.equals(preAcquiredPermit.get());
        boolean acquiredLocally = false;
        boolean readLockHeld = false;
        Lock runnerReadLock = (context != null) ? context.getRunnerLock().readLock() : null;
        try {
            if (!alreadyAdmitted) {
                acquiredLocally = concurrencySemaphore.tryAcquire(5, TimeUnit.SECONDS);
                if (!acquiredLocally) {
                    sink.accept(CanonicalDtos.TurnStreamEvent.error(
                            "rate_limit_exceeded",
                            "Server busy: maximum concurrent API turns (" + config.getMaxConcurrentTurns() + ") reached."));
                    return;
                }
                activeTurns.incrementAndGet();
            }

            // Hold runnerLock.readLock() for the full duration of the turn so MkProContext.rebuildRunner()
            // cannot close vectorStore / memoryService out from under in-flight API turns.
            if (runnerReadLock != null) {
                readLockHeld = runnerReadLock.tryLock(30, TimeUnit.SECONDS);
                if (!readLockHeld) {
                    sink.accept(CanonicalDtos.TurnStreamEvent.error(
                            "service_unavailable",
                            "mkPro runner is currently rebuilding. Please retry shortly."));
                    return;
                }
            }

            ContextSnapshot snap = snapshotContextLocked();
            if (snap.agentManager() == null) {
                sink.accept(CanonicalDtos.TurnStreamEvent.error(
                        "service_unavailable",
                        "mkPro AgentManager is not initialized. Please configure a provider first."));
                return;
            }

            SessionBridge.ResolvedSession resolved = sessionBridge.resolve(request, decision.targetAgent(), context);
            sessionIdOut.set(resolved.sessionId());

            TurnExecutionContext turnCtx = new TurnExecutionContext(
                    requestId,
                    resolved.sessionId(),
                    config.getApprovalPolicy(),
                    sink
            );
            cancellation.bind(turnCtx);

            // Populate inline media parts into TurnExecutionContext for sub-agent forwarding
            List<Part> mediaParts = extractMediaParts(resolved.deltaMessages());
            for (Part mp : mediaParts) {
                turnCtx.addMediaPart(mp);
            }

            sink.accept(CanonicalDtos.TurnStreamEvent.turnStart(decision.targetAgent(), decision.resolvedModelId()));

            StringBuilder finalAssistantText = new StringBuilder();
            List<CanonicalDtos.ToolCallYield> yieldedToolCalls = Collections.synchronizedList(new ArrayList<>());
            Consumer<CanonicalDtos.TurnStreamEvent> recordingSink = evt -> {
                if (evt.type() == CanonicalDtos.TurnStreamEvent.Type.CONTENT_DELTA && evt.text() != null) {
                    finalAssistantText.append(evt.text());
                } else if (evt.type() == CanonicalDtos.TurnStreamEvent.Type.TOOL_CALL_YIELD && evt.toolCall() != null) {
                    yieldedToolCalls.add(evt.toolCall());
                }
                sink.accept(evt);
            };
            turnCtx.setLiveEventSink(recordingSink);

            TurnExecutionContext prev = TurnExecutionContext.attach(turnCtx);
            try {
                boolean hasClientTools = request.tools() != null && !request.tools().isEmpty();
                boolean useHybridPassthrough =
                        (decision.targetKind() == RouteDecision.TargetKind.HYBRID_PASSTHROUGH
                                || decision.executionMode() == ApiGatewayConfig.GatewayMode.HYBRID_PASSTHROUGH)
                                && decision.targetKind() != RouteDecision.TargetKind.FAST_UTILITY
                                && hasClientTools;

                if (useHybridPassthrough) {
                    runHybridPassthrough(request, decision, resolved, snap, turnCtx, recordingSink, cancellation);
                } else {
                    switch (decision.targetKind()) {
                        case FAST_UTILITY -> runFastUtility(request, snap, turnCtx, recordingSink, cancellation);
                        case SPECIALIST -> runSpecialist(request, decision, resolved, snap, turnCtx, recordingSink, cancellation);
                        case COORDINATOR -> runCoordinator(request, resolved, snap, turnCtx, recordingSink, cancellation);
                        case HYBRID_PASSTHROUGH -> {
                            // Empty tools in passthrough mode -> fall back cleanly to SPECIALIST or COORDINATOR
                            if (isKnownSpecialist(decision.targetAgent(), snap)) {
                                runSpecialist(request, decision, resolved, snap, turnCtx, recordingSink, cancellation);
                            } else {
                                runCoordinator(request, resolved, snap, turnCtx, recordingSink, cancellation);
                            }
                        }
                    }
                }

                if (!turnCtx.isCancelled() && decision.targetKind() != RouteDecision.TargetKind.FAST_UTILITY) {
                    sessionBridge.recordTurnCommitted(
                            resolved.sessionId(),
                            request.messages(),
                            finalAssistantText.toString(),
                            yieldedToolCalls
                    );
                }
            } finally {
                TurnExecutionContext.detach(prev);
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            sink.accept(CanonicalDtos.TurnStreamEvent.error("request_cancelled", "Turn interrupted."));
        } catch (Exception e) {
            sink.accept(CanonicalDtos.TurnStreamEvent.error("internal_error",
                    e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName()));
        } finally {
            if (readLockHeld && runnerReadLock != null) {
                runnerReadLock.unlock();
            }
            if (acquiredLocally) {
                activeTurns.decrementAndGet();
                concurrencySemaphore.release();
            }
        }
    }

    private ContextSnapshot snapshotContextLocked() {
        Runner r = context.getRunner();
        BaseAgent coordAgent = (r != null) ? r.agent() : null;
        Map<String, AgentConfig> cfgCopy = context.getAgentConfigs() != null
                ? new HashMap<>(context.getAgentConfigs())
                : Collections.emptyMap();
        return new ContextSnapshot(
                coordAgent,
                context.getAgentManager(),
                cfgCopy,
                context.getFilterConfig(),
                context.getArtifactService(),
                context.getMemoryService()
        );
    }

    private Runner getOrCreateCoordinatorRunner(ContextSnapshot snap) {
        BaseAgent coordAgent = snap.coordinatorAgent();
        if (coordAgent == null) {
            throw new IllegalStateException("Coordinator runner is not initialized. Check provider configuration.");
        }
        if (cachedCoordinatorRunner != null && cachedCoordinatorAgent == coordAgent) {
            return cachedCoordinatorRunner;
        }
        synchronized (runnerCacheLock) {
            if (cachedCoordinatorRunner != null && cachedCoordinatorAgent == coordAgent) {
                return cachedCoordinatorRunner;
            }
            Runner.Builder builder = Runner.builder()
                    .agent(coordAgent)
                    .appName(SessionBridge.API_APP_NAME)
                    .sessionService(sessionBridge.getSessionService())
                    .artifactService(new InMemoryArtifactService());
            if (snap.memoryService() != null) {
                builder.memoryService(snap.memoryService());
            }
            SmartEventFilterPlugin apiFilterPlugin = null;
            if (snap.filterConfig() != null) {
                apiFilterPlugin = new SmartEventFilterPlugin(snap.filterConfig());
                builder.plugins(Collections.singletonList(apiFilterPlugin));
            }
            cachedCoordinatorRunner = builder.build();
            cachedCoordinatorFilterPlugin = apiFilterPlugin;
            cachedCoordinatorAgent = coordAgent;
            sessionBridge.setApiFilterPlugin(apiFilterPlugin);
            return cachedCoordinatorRunner;
        }
    }

    private void runCoordinator(CanonicalDtos.CanonicalTurnRequest request,
                                SessionBridge.ResolvedSession resolved,
                                ContextSnapshot snap,
                                TurnExecutionContext turnCtx,
                                Consumer<CanonicalDtos.TurnStreamEvent> sink,
                                TurnCancellation cancellation) {
        if (request != null && request.messages() != null) {
            String lastUserText = "";
            for (int i = request.messages().size() - 1; i >= 0; i--) {
                CanonicalDtos.CanonicalMessage m = request.messages().get(i);
                if ("user".equalsIgnoreCase(m.role()) && m.text() != null && !m.text().isBlank()) {
                    lastUserText = m.text().trim();
                    break;
                }
            }
            if (!lastUserText.isBlank()) {
                com.mkpro.routing.FastRouteEvaluator.EvaluationResult eval =
                        com.mkpro.routing.FastRouteEvaluator.evaluate(lastUserText, context);
                if (eval.shouldDirectDispatch && eval.targetAgent != null && isKnownSpecialist(eval.targetAgent, snap)) {
                    turnCtx.setLastDelegatedAgent(eval.targetAgent);
                    turnCtx.emitLiveEvent(CanonicalDtos.TurnStreamEvent.reasoningDelta(
                            "[Direct-route -> " + eval.targetAgent + " (" + Math.round(eval.confidence * 100)
                                    + "% via " + eval.reason + ")]\n"));
                    RouteDecision directDecision = new RouteDecision(
                            RouteDecision.TargetKind.SPECIALIST,
                            eval.targetAgent,
                            ApiGatewayConfig.GatewayMode.AUTONOMOUS,
                            request.requestedModel(),
                            "Direct-route (" + eval.reason + ") -> " + eval.targetAgent
                    );
                    runSpecialist(request, directDecision, resolved, snap, turnCtx, sink, cancellation);
                    return;
                }
            }
        }
        Runner apiRunner = getOrCreateCoordinatorRunner(snap);
        Content userContent = buildAdkUserContent(request, resolved);
        runAdkRunnerWithDeduplication(apiRunner, resolved, userContent, turnCtx, sink, cancellation);
    }

    private void runSpecialist(CanonicalDtos.CanonicalTurnRequest request,
                               RouteDecision decision,
                               SessionBridge.ResolvedSession resolved,
                               ContextSnapshot snap,
                               TurnExecutionContext turnCtx,
                               Consumer<CanonicalDtos.TurnStreamEvent> sink,
                               TurnCancellation cancellation) {
        String agentName = decision.targetAgent();
        AgentManager am = snap.agentManager();
        AgentDefinition def = am.getAgentDefinitions() != null ? am.getAgentDefinitions().get(agentName) : null;

        AgentConfig agentCfg = snap.agentConfigs().get(agentName);
        if (agentCfg == null) {
            agentCfg = snap.agentConfigs().get("Coordinator");
        }
        if (agentCfg == null) {
            agentCfg = new AgentConfig(Provider.OLLAMA, "llama3");
        }

        BaseLlm llm = am.createLlmPublic(agentCfg);
        if (llm == null) {
            sink.accept(CanonicalDtos.TurnStreamEvent.error("upstream_error",
                    "Could not create LLM for specialist agent: " + agentName));
            return;
        }

        StringBuilder instruction = new StringBuilder();
        instruction.append(AgentManager.BASE_AGENT_POLICY_PUBLIC).append("\n");
        if (def != null && def.getInstruction() != null) {
            instruction.append(def.getInstruction()).append("\n");
        }
        if ((def == null || def.isNeedsContext()) && am.getProjectContext() != null && !am.getProjectContext().isBlank()) {
            instruction.append("\n").append(am.getProjectContext()).append("\n");
        }
        if (request.systemPrompt() != null && !request.systemPrompt().isBlank()) {
            instruction.append("\n── CLIENT SYSTEM INSTRUCTION ──\n").append(request.systemPrompt()).append("\n");
        }

        List<BaseTool> tools = am.getAgentToolMap().getOrDefault(agentName, Collections.emptyList());
        LlmAgent specialistAgent = LlmAgent.builder()
                .name(agentName)
                .description(def != null && def.getDescription() != null ? def.getDescription() : ("Specialist: " + agentName))
                .instruction(com.mkpro.utils.InstructionSanitizer.sanitize(instruction.toString()))
                .model(llm)
                .tools(tools)
                .planning(true)
                .beforeModelCallbackSync(AgentManager.createInLoopVisionCallback())
                .build();

        Runner.Builder runnerBuilder = Runner.builder()
                .agent(specialistAgent)
                .appName(SessionBridge.API_APP_NAME)
                .sessionService(sessionBridge.getSessionService())
                .artifactService(new InMemoryArtifactService());
        if (snap.memoryService() != null) {
            runnerBuilder.memoryService(snap.memoryService());
        }

        Content userContent = buildAdkUserContent(request, resolved);
        runAdkRunnerWithDeduplication(runnerBuilder.build(), resolved, userContent, turnCtx, sink, cancellation);
    }

    private boolean isKnownSpecialist(String agentName, ContextSnapshot snap) {
        if (agentName == null || agentName.isBlank() || "Coordinator".equalsIgnoreCase(agentName)) {
            return false;
        }
        return snap.agentManager() != null
                && snap.agentManager().getAgentDefinitions() != null
                && snap.agentManager().getAgentDefinitions().containsKey(agentName);
    }

    /**
     * Phase 4 — Hybrid Client-Tool Pass-Through execution path.
     * Assembles an ephemeral turn {@link LlmAgent} with client proxy tools (plus optional
     * non-colliding read-only mkPro tools) and streams via {@link RunConfig.StreamingMode#SSE}.
     * When the model invokes a client proxy tool, {@link ClientYieldToolBridge} emits
     * {@code TOOL_CALL_YIELD} and stops further ADK loop iterations so the turn completes
     * cleanly with {@code finish_reason = "tool_calls"}.
     */
    private void runHybridPassthrough(CanonicalDtos.CanonicalTurnRequest request,
                                      RouteDecision decision,
                                      SessionBridge.ResolvedSession resolved,
                                      ContextSnapshot snap,
                                      TurnExecutionContext turnCtx,
                                      Consumer<CanonicalDtos.TurnStreamEvent> sink,
                                      TurnCancellation cancellation) {
        AgentManager am = snap.agentManager();
        String targetAgent = decision.targetAgent() != null ? decision.targetAgent() : "Coordinator";
        AgentDefinition def = (am.getAgentDefinitions() != null && isKnownSpecialist(targetAgent, snap))
                ? am.getAgentDefinitions().get(targetAgent)
                : null;

        AgentConfig agentCfg = snap.agentConfigs().get(targetAgent);
        if (agentCfg == null) {
            agentCfg = snap.agentConfigs().get("Coordinator");
        }
        if (agentCfg == null) {
            agentCfg = snap.agentConfigs().get("default");
        }
        if (agentCfg == null) {
            agentCfg = new AgentConfig(Provider.OLLAMA, "llama3");
        }

        BaseLlm llm = am.createLlmPublic(agentCfg);
        if (llm == null) {
            sink.accept(CanonicalDtos.TurnStreamEvent.error("upstream_error",
                    "Could not create LLM for hybrid passthrough agent: " + targetAgent));
            return;
        }

        List<BaseTool> proxyTools = ClientYieldToolBridge.createProxyToolsAndAttach(
                request.tools(), request.protocol(), turnCtx);
        Set<String> registeredNames = new LinkedHashSet<>();
        List<BaseTool> combinedTools = new ArrayList<>();
        for (BaseTool t : proxyTools) {
            if (t != null && t.name() != null && registeredNames.add(t.name())) {
                combinedTools.add(t);
            }
        }

        // Attach optional non-colliding read-only mkPro tools so the model can still leverage
        // mkPro's local knowledge/search without colliding with client-owned tools.
        if (am.getAgentToolMap() != null) {
            for (List<BaseTool> toolList : am.getAgentToolMap().values()) {
                if (toolList == null) continue;
                for (BaseTool tool : toolList) {
                    if (tool != null && tool.name() != null
                            && HYBRID_READ_ONLY_TOOLS.contains(tool.name())
                            && registeredNames.add(tool.name())) {
                        combinedTools.add(tool);
                    }
                }
            }
        }

        StringBuilder instruction = new StringBuilder();
        if (request.systemPrompt() != null && !request.systemPrompt().isBlank()) {
            instruction.append(request.systemPrompt().trim()).append("\n\n");
        }
        if (def != null && def.getInstruction() != null && !def.getInstruction().isBlank()) {
            instruction.append(def.getInstruction()).append("\n\n");
        }
        instruction.append("Hybrid Client-Tool Execution Rules:\n")
                .append("- Client-declared tools are executed on the client side when you call them.\n")
                .append("- Whenever a client tool is needed, call it directly with accurate JSON arguments.\n")
                .append("- NEVER fabricate or simulate tool outputs; client tool results will arrive in subsequent messages marked [Tool Result ...].\n");

        if (am.getProjectContext() != null && !am.getProjectContext().isBlank()) {
            instruction.append("\n").append(am.getProjectContext()).append("\n");
        }

        String ephemeralName = isKnownSpecialist(targetAgent, snap) ? targetAgent : "HybridPassThrough";
        LlmAgent ephemeralAgent = LlmAgent.builder()
                .name(ephemeralName)
                .description("mkPro hybrid client-tool pass-through agent")
                .instruction(com.mkpro.utils.InstructionSanitizer.sanitize(instruction.toString()))
                .model(llm)
                .tools(combinedTools)
                .planning(false)
                .build();

        Runner.Builder runnerBuilder = Runner.builder()
                .agent(ephemeralAgent)
                .appName(SessionBridge.API_APP_NAME)
                .sessionService(sessionBridge.getSessionService())
                .artifactService(new InMemoryArtifactService());
        if (snap.memoryService() != null) {
            runnerBuilder.memoryService(snap.memoryService());
        }

        Content userContent = buildAdkUserContent(request, resolved, true);
        runAdkRunnerWithDeduplication(runnerBuilder.build(), resolved, userContent, turnCtx, sink, cancellation);
    }

    /**
     * Tracks per-LLM-step token usage across streaming SSE chunks without freezing on the
     * first partial chunk. Gemini emits monotonically growing {@code candidatesTokenCount}
     * on every partial SSE chunk and final totals on the closing chunk; this tracker retains
     * the maximum/latest counts seen in the current step and commits them once when the step
     * (or stream) completes.
     */
    public static final class StepUsageTracker {
        private long maxPrompt;
        private long maxCompletion;
        private long maxTotal;
        private boolean hasData;

        public synchronized void observe(GenerateContentResponseUsageMetadata u) {
            if (u == null) return;
            long p = u.promptTokenCount().orElse(0);
            long c = u.candidatesTokenCount().orElse(0);
            long t = u.totalTokenCount().orElse(0);
            observeCounts(p, c, t);
        }

        public synchronized void observeCounts(long prompt, long completion, long total) {
            if (prompt <= 0L && completion <= 0L && total <= 0L) {
                return;
            }
            if (prompt > this.maxPrompt) this.maxPrompt = prompt;
            if (completion > this.maxCompletion) this.maxCompletion = completion;
            long computedTotal = total > 0L ? total : (this.maxPrompt + this.maxCompletion);
            if (computedTotal > this.maxTotal) this.maxTotal = computedTotal;
            this.hasData = true;
        }

        public synchronized void commitTo(TurnExecutionContext turnCtx) {
            if (!hasData) return;
            long finalTotal = Math.max(maxTotal, maxPrompt + maxCompletion);
            if (turnCtx != null) {
                turnCtx.addUsage(maxPrompt, maxCompletion, finalTotal);
            }
            reset();
        }

        public synchronized void reset() {
            this.maxPrompt = 0L;
            this.maxCompletion = 0L;
            this.maxTotal = 0L;
            this.hasData = false;
        }
    }

    private void runAdkRunnerWithDeduplication(Runner runner,
                                               SessionBridge.ResolvedSession resolved,
                                               Content userContent,
                                               TurnExecutionContext turnCtx,
                                               Consumer<CanonicalDtos.TurnStreamEvent> sink,
                                               TurnCancellation cancellation) {
        RunConfig runConfig = RunConfig.builder()
                .streamingMode(RunConfig.StreamingMode.SSE)
                .autoCreateSession(true)
                .build();

        CountDownLatch latch = new CountDownLatch(1);
        AtomicBoolean sawPartialContentInStep = new AtomicBoolean(false);
        AtomicBoolean sawPartialThoughtInStep = new AtomicBoolean(false);
        StepUsageTracker stepUsage = new StepUsageTracker();
        AtomicReference<Throwable> errorRef = new AtomicReference<>();

        Disposable disposable = runner.runAsync(resolved.sessionKey(), userContent, runConfig)
                .subscribe(
                        event -> {
                            TurnExecutionContext prev = TurnExecutionContext.attach(turnCtx);
                            try {
                                if (turnCtx.isCancelled() || cancellation.isCancelled()) {
                                    return;
                                }
                                processAdkEvent(event, turnCtx, sink,
                                        sawPartialContentInStep, sawPartialThoughtInStep, stepUsage);
                            } finally {
                                TurnExecutionContext.detach(prev);
                            }
                        },
                        err -> {
                            stepUsage.commitTo(turnCtx);
                            errorRef.set(err);
                            latch.countDown();
                        },
                        () -> {
                            stepUsage.commitTo(turnCtx);
                            latch.countDown();
                        }
                );

        cancellation.bindDisposable(disposable);

        try {
            boolean finished = latch.await(config.getTurnTimeoutSec(), TimeUnit.SECONDS);
            if (!finished) {
                cancellation.cancel();
                sink.accept(CanonicalDtos.TurnStreamEvent.error(
                        "request_timeout",
                        "Turn timed out after " + config.getTurnTimeoutSec() + " seconds."));
                return;
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            cancellation.cancel();
            sink.accept(CanonicalDtos.TurnStreamEvent.error("request_cancelled", "Turn interrupted."));
            return;
        } finally {
            if (!disposable.isDisposed()) {
                disposable.dispose();
            }
        }

        if (turnCtx.isCancelled() || cancellation.isCancelled()) {
            return;
        }

        Throwable err = errorRef.get();
        if (err != null) {
            sink.accept(CanonicalDtos.TurnStreamEvent.error(
                    "upstream_error",
                    err.getMessage() != null ? err.getMessage() : err.getClass().getSimpleName()));
            return;
        }

        // Flush any remaining uncommitted step usage (e.g. partial-only streams)
        stepUsage.commitTo(turnCtx);

        ClientYieldToolBridge.YieldState yieldState = ClientYieldToolBridge.getYieldState(turnCtx);
        boolean yieldedTools = yieldState != null && yieldState.hasYieldedCalls();
        String finishReason = yieldedTools ? "tool_calls" : "stop";

        CanonicalDtos.UsageRollup usage = turnCtx.snapshotUsage();
        sink.accept(CanonicalDtos.TurnStreamEvent.usage(usage));
        sink.accept(CanonicalDtos.TurnStreamEvent.completed(finishReason, usage));
    }

    private void processAdkEvent(Event event,
                                 TurnExecutionContext turnCtx,
                                 Consumer<CanonicalDtos.TurnStreamEvent> sink,
                                 AtomicBoolean sawPartialContentInStep,
                                 AtomicBoolean sawPartialThoughtInStep,
                                 StepUsageTracker stepUsage) {
        if (event == null) return;

        ClientYieldToolBridge.YieldState yieldState = ClientYieldToolBridge.getYieldState(turnCtx);
        boolean alreadyYielded = yieldState != null && yieldState.hasYieldedCalls();

        boolean isPartial = event.partial().orElse(false);

        // Process content parts (thought vs final text), suppressing any post-yield sentinel events
        if (!alreadyYielded) {
            event.content().ifPresent(content -> content.parts().ifPresent(parts -> {
                for (Part part : parts) {
                    boolean isThought = part.thought().orElse(false);
                    if (part.text().isPresent()) {
                        String text = part.text().get();
                        if (text != null && !text.isEmpty()) {
                            if (isPartial) {
                                if (isThought) {
                                    sawPartialThoughtInStep.set(true);
                                    sink.accept(CanonicalDtos.TurnStreamEvent.reasoningDelta(text));
                                } else {
                                    sawPartialContentInStep.set(true);
                                    sink.accept(CanonicalDtos.TurnStreamEvent.contentDelta(text));
                                }
                            } else {
                                // Final aggregated event for this step: only emit if not already streamed via partial events
                                if (isThought) {
                                    if (!sawPartialThoughtInStep.get()) {
                                        sink.accept(CanonicalDtos.TurnStreamEvent.reasoningDelta(text));
                                    }
                                } else {
                                    if (!sawPartialContentInStep.get()) {
                                        sink.accept(CanonicalDtos.TurnStreamEvent.contentDelta(text));
                                    }
                                }
                            }
                        }
                    }
                }
            }));
        }

        // Emit server-side tool call progress as reasoning deltas on non-partial events
        // (skip client proxy tools, which emit structured TOOL_CALL_YIELD events instead)
        if (!isPartial) {
            List<FunctionCall> fcs = event.functionCalls();
            if (!fcs.isEmpty()) {
                for (FunctionCall fc : fcs) {
                    String toolName = fc.name().orElse("tool");
                    turnCtx.recordToolUsed(toolName);
                    if (yieldState == null || !yieldState.isClientTool(toolName)) {
                        sink.accept(CanonicalDtos.TurnStreamEvent.reasoningDelta("\n[Calling " + toolName + "]\n"));
                    }
                }
            }
        }

        // Track maximum/latest usage across partial SSE chunks for this step
        event.usageMetadata().ifPresent(stepUsage::observe);

        // Non-partial event completes an LLM step — commit final step usage and reset per-step flags
        if (!isPartial) {
            stepUsage.commitTo(turnCtx);
            sawPartialContentInStep.set(false);
            sawPartialThoughtInStep.set(false);
        }
    }

    private void runFastUtility(CanonicalDtos.CanonicalTurnRequest request,
                                ContextSnapshot snap,
                                TurnExecutionContext turnCtx,
                                Consumer<CanonicalDtos.TurnStreamEvent> sink,
                                TurnCancellation cancellation) {
        AgentConfig cfg = snap.agentConfigs().get("Coordinator");
        if (cfg == null) {
            cfg = snap.agentConfigs().get("default");
        }
        if (cfg == null) {
            cfg = new AgentConfig(Provider.OLLAMA, "llama3");
        }

        BaseLlm llm = snap.agentManager().createLlmPublic(cfg);
        if (llm == null) {
            sink.accept(CanonicalDtos.TurnStreamEvent.error("upstream_error",
                    "Could not create LLM for fast utility path."));
            return;
        }

        List<Content> contents = buildDirectLlmContents(request);
        GenerateContentConfig.Builder genCfg = GenerateContentConfig.builder();
        if (request.systemPrompt() != null && !request.systemPrompt().isBlank()) {
            genCfg.systemInstruction(Content.builder()
                    .role("user")
                    .parts(List.of(Part.fromText(request.systemPrompt())))
                    .build());
        }
        if (request.maxTokens() != null && request.maxTokens() > 0) {
            genCfg.maxOutputTokens(request.maxTokens());
        }
        if (request.temperature() != null) {
            genCfg.temperature(request.temperature().floatValue());
        }

        LlmRequest llmRequest = LlmRequest.builder()
                .model(llm.model())
                .contents(contents)
                .config(genCfg.build())
                .build();

        CountDownLatch latch = new CountDownLatch(1);
        AtomicBoolean sawPartialContent = new AtomicBoolean(false);
        AtomicBoolean sawPartialThought = new AtomicBoolean(false);
        StepUsageTracker stepUsage = new StepUsageTracker();
        AtomicReference<Throwable> errorRef = new AtomicReference<>();

        Disposable disposable = llm.generateContent(llmRequest, request.stream())
                .subscribe(
                        resp -> processDirectLlmResponse(resp, turnCtx, sink, sawPartialContent, sawPartialThought, stepUsage),
                        err -> {
                            stepUsage.commitTo(turnCtx);
                            errorRef.set(err);
                            latch.countDown();
                        },
                        () -> {
                            stepUsage.commitTo(turnCtx);
                            latch.countDown();
                        }
                );

        cancellation.bindDisposable(disposable);

        try {
            int timeoutSec = Math.min(config.getStepTimeoutSec(), config.getTurnTimeoutSec());
            boolean finished = latch.await(timeoutSec, TimeUnit.SECONDS);
            if (!finished) {
                cancellation.cancel();
                sink.accept(CanonicalDtos.TurnStreamEvent.error(
                        "request_timeout",
                        "Fast utility request timed out after " + timeoutSec + " seconds."));
                return;
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            cancellation.cancel();
            sink.accept(CanonicalDtos.TurnStreamEvent.error("request_cancelled", "Turn interrupted."));
            return;
        } finally {
            if (!disposable.isDisposed()) {
                disposable.dispose();
            }
        }

        if (turnCtx.isCancelled() || cancellation.isCancelled()) {
            return;
        }

        Throwable err = errorRef.get();
        if (err != null) {
            sink.accept(CanonicalDtos.TurnStreamEvent.error(
                    "upstream_error",
                    err.getMessage() != null ? err.getMessage() : err.getClass().getSimpleName()));
            return;
        }

        stepUsage.commitTo(turnCtx);
        CanonicalDtos.UsageRollup usage = turnCtx.snapshotUsage();
        sink.accept(CanonicalDtos.TurnStreamEvent.usage(usage));
        sink.accept(CanonicalDtos.TurnStreamEvent.completed("stop", usage));
    }

    private void processDirectLlmResponse(LlmResponse resp,
                                          TurnExecutionContext turnCtx,
                                          Consumer<CanonicalDtos.TurnStreamEvent> sink,
                                          AtomicBoolean sawPartialContent,
                                          AtomicBoolean sawPartialThought,
                                          StepUsageTracker stepUsage) {
        if (resp == null || turnCtx.isCancelled()) return;

        boolean isPartial = resp.partial().orElse(false);

        resp.content().ifPresent(content -> content.parts().ifPresent(parts -> {
            for (Part part : parts) {
                boolean isThought = part.thought().orElse(false);
                if (part.text().isPresent()) {
                    String text = part.text().get();
                    if (text != null && !text.isEmpty()) {
                        if (isPartial) {
                            if (isThought) {
                                sawPartialThought.set(true);
                                sink.accept(CanonicalDtos.TurnStreamEvent.reasoningDelta(text));
                            } else {
                                sawPartialContent.set(true);
                                sink.accept(CanonicalDtos.TurnStreamEvent.contentDelta(text));
                            }
                        } else {
                            if (isThought) {
                                if (!sawPartialThought.get()) {
                                    sink.accept(CanonicalDtos.TurnStreamEvent.reasoningDelta(text));
                                }
                            } else {
                                if (!sawPartialContent.get()) {
                                    sink.accept(CanonicalDtos.TurnStreamEvent.contentDelta(text));
                                }
                            }
                        }
                    }
                }
            }
        }));

        resp.usageMetadata().ifPresent(stepUsage::observe);
    }

    /**
     * Builds the ADK user {@link Content} for Coordinator/Specialist turns, folding in any
     * client system prompt and prior conversation turns (including assistant tool calls and
     * tool results) when starting a fresh/forked session, and attaching inline multimodal blobs.
     */
    private static Content buildAdkUserContent(CanonicalDtos.CanonicalTurnRequest request,
                                               SessionBridge.ResolvedSession resolved) {
        return buildAdkUserContent(request, resolved, false);
    }

    private static Content buildAdkUserContent(CanonicalDtos.CanonicalTurnRequest request,
                                               SessionBridge.ResolvedSession resolved,
                                               boolean systemPromptAlreadyInAgentInstruction) {
        List<CanonicalDtos.CanonicalMessage> msgs = resolved.deltaMessages();
        StringBuilder textBuilder = new StringBuilder();

        if (!systemPromptAlreadyInAgentInstruction
                && !resolved.reused()
                && request.systemPrompt() != null
                && !request.systemPrompt().isBlank()) {
            textBuilder.append("[Client System Instructions]\n")
                    .append(request.systemPrompt().trim())
                    .append("\n[/Client System Instructions]\n\n");
        }

        if (msgs.size() == 1) {
            formatCanonicalMessage(msgs.get(0), true, textBuilder.length() > 0, textBuilder);
        } else if (msgs.size() > 1) {
            for (int i = 0; i < msgs.size(); i++) {
                CanonicalDtos.CanonicalMessage m = msgs.get(i);
                boolean isLast = (i == msgs.size() - 1);
                formatCanonicalMessage(m, isLast, textBuilder.length() > 0, textBuilder);
            }
        }

        List<Part> parts = new ArrayList<>();
        String finalText = textBuilder.toString().trim();
        if (!finalText.isEmpty()) {
            parts.add(Part.fromText(finalText));
        }
        List<Part> mediaParts = extractMediaParts(msgs);
        parts.addAll(mediaParts);

        if (parts.isEmpty()) {
            parts.add(Part.fromText("Hello"));
        }

        return Content.builder()
                .role("user")
                .parts(parts)
                .build();
    }

    /**
     * Formats a {@link CanonicalDtos.CanonicalMessage} cleanly into conversation context text,
     * preserving assistant {@code toolCalls} and {@code tool}/{@code tool_result} metadata
     * for multi-turn tool round-trips across OpenAI Chat, OpenAI Responses, and Anthropic Messages.
     */
    static void formatCanonicalMessage(CanonicalDtos.CanonicalMessage m,
                                       boolean isLastMessage,
                                       boolean hasPriorText,
                                       StringBuilder out) {
        if (m == null) return;
        String role = m.role() != null ? m.role().trim().toLowerCase() : "user";

        if ("tool".equals(role)) {
            out.append("[Tool Result");
            if (m.toolCallId() != null && !m.toolCallId().isBlank()) {
                out.append(" | id=").append(m.toolCallId());
            }
            if (m.toolName() != null && !m.toolName().isBlank()) {
                out.append(" | tool=").append(m.toolName());
            }
            out.append("]\n");
            if (m.text() != null && !m.text().isEmpty()) {
                out.append(m.text()).append("\n");
            }
            out.append("[/Tool Result]\n");
            return;
        }

        if ("assistant".equals(role) || "model".equals(role)) {
            if (m.text() != null && !m.text().isBlank()) {
                out.append("[ASSISTANT]: ").append(m.text()).append("\n");
            }
            if (!m.toolCalls().isEmpty()) {
                for (CanonicalDtos.ToolCallItem tc : m.toolCalls()) {
                    out.append("[Assistant Tool Call");
                    if (tc.id() != null && !tc.id().isBlank()) {
                        out.append(" | id=").append(tc.id());
                    }
                    out.append(" | tool=").append(tc.name() != null ? tc.name() : "tool");
                    out.append("]: ").append(tc.argumentsJson() != null ? tc.argumentsJson() : "{}").append("\n");
                }
            }
            return;
        }

        // User message
        if (isLastMessage) {
            if (hasPriorText) {
                out.append("\n[Current User Request]\n");
            }
            if (m.text() != null && !m.text().isBlank()) {
                out.append(m.text());
            }
        } else {
            if (m.text() != null && !m.text().isBlank()) {
                out.append("[USER]: ").append(m.text()).append("\n");
            }
        }
    }

    private static List<Content> buildDirectLlmContents(CanonicalDtos.CanonicalTurnRequest request) {
        List<Content> contents = new ArrayList<>();
        for (CanonicalDtos.CanonicalMessage m : request.messages()) {
            if ("system".equalsIgnoreCase(m.role()) || "developer".equalsIgnoreCase(m.role())) {
                continue;
            }
            boolean isAssistant = "assistant".equalsIgnoreCase(m.role()) || "model".equalsIgnoreCase(m.role());
            String role = isAssistant ? "model" : "user";
            List<Part> parts = new ArrayList<>();

            StringBuilder msgText = new StringBuilder();
            if ("tool".equalsIgnoreCase(m.role())) {
                formatCanonicalMessage(m, false, false, msgText);
            } else {
                if (m.text() != null && !m.text().isEmpty()) {
                    msgText.append(m.text());
                }
                if (!m.toolCalls().isEmpty()) {
                    for (CanonicalDtos.ToolCallItem tc : m.toolCalls()) {
                        if (!msgText.isEmpty()) msgText.append("\n");
                        msgText.append("[Tool Call ").append(tc.name())
                                .append(tc.id() != null && !tc.id().isBlank() ? " (" + tc.id() + ")" : "")
                                .append("]: ").append(tc.argumentsJson() != null ? tc.argumentsJson() : "{}");
                    }
                }
            }
            if (!msgText.isEmpty()) {
                parts.add(Part.fromText(msgText.toString()));
            }
            for (CanonicalDtos.MediaBlob blob : m.mediaBlobs()) {
                if (blob.data() != null && blob.data().length > 0) {
                    parts.add(Part.builder()
                            .inlineData(Blob.builder()
                                    .mimeType(blob.mimeType() != null ? blob.mimeType() : "application/octet-stream")
                                    .data(blob.data())
                                    .build())
                            .build());
                }
            }
            if (!parts.isEmpty()) {
                contents.add(Content.builder().role(role).parts(parts).build());
            }
        }
        if (contents.isEmpty()) {
            contents.add(Content.builder().role("user").parts(List.of(Part.fromText("Hello"))).build());
        }
        return contents;
    }

    private static List<Part> extractMediaParts(List<CanonicalDtos.CanonicalMessage> messages) {
        List<Part> mediaParts = new ArrayList<>();
        if (messages == null) return mediaParts;
        for (CanonicalDtos.CanonicalMessage m : messages) {
            for (CanonicalDtos.MediaBlob blob : m.mediaBlobs()) {
                if (blob != null && blob.data() != null && blob.data().length > 0) {
                    String mime = (blob.mimeType() != null && !blob.mimeType().isBlank())
                            ? blob.mimeType()
                            : "image/png";
                    mediaParts.add(Part.builder()
                            .inlineData(Blob.builder()
                                    .mimeType(mime)
                                    .data(blob.data())
                                    .build())
                            .build());
                }
            }
        }
        return mediaParts;
    }

    public static int mapErrorCodeToHttpStatus(String errorCode) {
        if (errorCode == null) return 500;
        return switch (errorCode) {
            case "invalid_request" -> 400;
            case "invalid_api_key" -> 401;
            case "forbidden" -> 403;
            case "model_not_found" -> 404;
            case "rate_limit_exceeded" -> 429;
            case "upstream_error" -> 502;
            case "service_unavailable" -> 503;
            case "request_timeout" -> 504;
            default -> 500;
        };
    }
}
