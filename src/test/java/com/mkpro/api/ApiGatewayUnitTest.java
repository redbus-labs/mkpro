package com.mkpro.api;

import com.google.adk.agents.BaseAgent;
import com.google.adk.agents.InvocationContext;
import com.google.adk.agents.RunConfig;
import com.google.adk.events.Event;
import com.google.adk.events.EventActions;
import com.google.adk.sessions.InMemorySessionService;
import com.google.adk.sessions.Session;
import com.google.adk.tools.BaseTool;
import com.google.adk.tools.ToolContext;
import com.google.genai.types.FunctionDeclaration;
import com.google.genai.types.Part;
import com.google.genai.types.Schema;
import com.mkpro.agents.AgentManager;
import com.mkpro.api.engine.ClientYieldToolBridge;
import com.mkpro.api.engine.ResponseStateStore;
import com.mkpro.api.engine.SessionBridge;
import com.mkpro.api.engine.TurnExecutionContext;
import com.mkpro.api.model.CanonicalDtos;
import com.mkpro.api.model.RouteDecision;
import com.mkpro.api.model.VirtualModelRouter;
import com.mkpro.api.security.ApprovalPolicy;
import com.mkpro.core.MkProContext;
import com.mkpro.events.EditApprovalService;
import com.mkpro.events.EditProposal;
import com.mkpro.models.AgentConfig;
import com.mkpro.models.AgentDefinition;
import com.mkpro.models.Provider;
import io.reactivex.rxjava3.core.Flowable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Comprehensive JUnit 5 unit tests for the {@code com.mkpro.api} gateway core components:
 * {@link VirtualModelRouter}, {@link SessionBridge}, {@link ResponseStateStore},
 * {@link TurnExecutionContext}, {@link EditApprovalService}, {@link ClientYieldToolBridge},
 * and {@link ApiGatewayConfig}.
 */
class ApiGatewayUnitTest {

    @AfterEach
    void cleanupThreadLocal() {
        TurnExecutionContext.detach(null);
    }

    // =========================================================================
    // 1. VirtualModelRouter
    // =========================================================================

    @Nested
    @DisplayName("VirtualModelRouter")
    class VirtualModelRouterTests {

        private final VirtualModelRouter router = new VirtualModelRouter();
        private final ApiGatewayConfig defaultConfig = ApiGatewayConfig.builder().build();

        private MkProContext buildContextWithAgents() {
            MkProContext ctx = new MkProContext();
            Map<String, AgentDefinition> defs = new LinkedHashMap<>();
            defs.put("Coordinator", new AgentDefinition("Coordinator", "Main coordinator", "Coordinate"));
            defs.put("Coder", new AgentDefinition("Coder", "Writes code", "Write clean Java"));
            defs.put("SecurityAuditor", new AgentDefinition("SecurityAuditor", "Audits security", "Audit"));
            defs.put("SysAdmin", new AgentDefinition("SysAdmin", "System admin", "Manage systems"));
            AgentManager am = new AgentManager(
                    null, null, null, null, null, null, null, null, null, null, null) {
                @Override
                public Map<String, AgentDefinition> getAgentDefinitions() {
                    return defs;
                }
            };
            ctx.setAgentManager(am);
            ctx.setAgentConfigs(Map.of(
                    "Coordinator", new AgentConfig(Provider.OLLAMA, "qwen3-coder:32b")
            ));
            return ctx;
        }

        private CanonicalDtos.ClientToolDefinition sampleTool() {
            return new CanonicalDtos.ClientToolDefinition(
                    "read_file",
                    "Read a file from disk",
                    "{\"type\":\"object\",\"properties\":{\"path\":{\"type\":\"string\"}},\"required\":[\"path\"]}"
            );
        }

        @Test
        @DisplayName("mkpro-auto routes to Coordinator in AUTONOMOUS mode")
        void routesMkproAutoToCoordinator() {
            MkProContext ctx = buildContextWithAgents();
            CanonicalDtos.CanonicalTurnRequest req = CanonicalDtos.CanonicalTurnRequest.builder()
                    .requestedModel("mkpro-auto")
                    .messages(List.of(CanonicalDtos.CanonicalMessage.ofText("user", "Refactor the authentication module")))
                    .build();

            RouteDecision decision = router.route(req, ctx, defaultConfig);

            assertEquals(RouteDecision.TargetKind.COORDINATOR, decision.targetKind());
            assertEquals("Coordinator", decision.targetAgent());
            assertEquals(ApiGatewayConfig.GatewayMode.AUTONOMOUS, decision.executionMode());
            assertEquals("mkpro-auto", decision.resolvedModelId());
        }

        @Test
        @DisplayName("mkpro-coder and specialist aliases route directly to SPECIALIST")
        void routesMkproCoderToSpecialist() {
            MkProContext ctx = buildContextWithAgents();
            CanonicalDtos.CanonicalTurnRequest coderReq = CanonicalDtos.CanonicalTurnRequest.builder()
                    .requestedModel("mkpro-coder")
                    .messages(List.of(CanonicalDtos.CanonicalMessage.ofText("user", "Implement binary search")))
                    .build();

            RouteDecision coderDecision = router.route(coderReq, ctx, defaultConfig);
            assertEquals(RouteDecision.TargetKind.SPECIALIST, coderDecision.targetKind());
            assertEquals("Coder", coderDecision.targetAgent());
            assertEquals(ApiGatewayConfig.GatewayMode.AUTONOMOUS, coderDecision.executionMode());

            CanonicalDtos.CanonicalTurnRequest secReq = CanonicalDtos.CanonicalTurnRequest.builder()
                    .requestedModel("mkpro-security-auditor")
                    .messages(List.of(CanonicalDtos.CanonicalMessage.ofText("user", "Audit SQL queries")))
                    .build();
            RouteDecision secDecision = router.route(secReq, ctx, defaultConfig);
            assertEquals(RouteDecision.TargetKind.SPECIALIST, secDecision.targetKind());
            assertEquals("SecurityAuditor", secDecision.targetAgent());

            assertEquals("mkpro-sysadmin", VirtualModelRouter.toVirtualAgentModelId("SysAdmin"));
        }

        @Test
        @DisplayName("mkpro-auto:passthrough routes to HYBRID_PASSTHROUGH with tools, falls back without tools")
        void routesPassthroughWithAndWithoutTools() {
            MkProContext ctx = buildContextWithAgents();

            // With client tools -> HYBRID_PASSTHROUGH
            CanonicalDtos.CanonicalTurnRequest withTools = CanonicalDtos.CanonicalTurnRequest.builder()
                    .requestedModel("mkpro-auto:passthrough")
                    .messages(List.of(CanonicalDtos.CanonicalMessage.ofText("user", "Read pom.xml and explain it")))
                    .tools(List.of(sampleTool()))
                    .build();
            RouteDecision withToolsDecision = router.route(withTools, ctx, defaultConfig);
            assertEquals(RouteDecision.TargetKind.HYBRID_PASSTHROUGH, withToolsDecision.targetKind());
            assertEquals("Coordinator", withToolsDecision.targetAgent());
            assertEquals(ApiGatewayConfig.GatewayMode.HYBRID_PASSTHROUGH, withToolsDecision.executionMode());

            // Without client tools -> falls back to COORDINATOR
            CanonicalDtos.CanonicalTurnRequest withoutTools = CanonicalDtos.CanonicalTurnRequest.builder()
                    .requestedModel("mkpro-auto:passthrough")
                    .messages(List.of(CanonicalDtos.CanonicalMessage.ofText("user", "Refactor the API gateway architecture")))
                    .tools(Collections.emptyList())
                    .build();
            RouteDecision withoutToolsDecision = router.route(withoutTools, ctx, defaultConfig);
            assertEquals(RouteDecision.TargetKind.COORDINATOR, withoutToolsDecision.targetKind());
            assertEquals("Coordinator", withoutToolsDecision.targetAgent());
            assertEquals(ApiGatewayConfig.GatewayMode.HYBRID_PASSTHROUGH, withoutToolsDecision.executionMode());

            // Specialist passthrough with tools -> HYBRID_PASSTHROUGH targeting Coder
            CanonicalDtos.CanonicalTurnRequest specialistPassthrough = CanonicalDtos.CanonicalTurnRequest.builder()
                    .requestedModel("mkpro-coder:passthrough")
                    .messages(List.of(CanonicalDtos.CanonicalMessage.ofText("user", "Edit Main.java")))
                    .tools(List.of(sampleTool()))
                    .build();
            RouteDecision specDecision = router.route(specialistPassthrough, ctx, defaultConfig);
            assertEquals(RouteDecision.TargetKind.HYBRID_PASSTHROUGH, specDecision.targetKind());
            assertEquals("Coder", specDecision.targetAgent());
        }

        @Test
        @DisplayName("X-MkPro-Mode: passthrough header activates HYBRID_PASSTHROUGH and autonomous overrides suffix")
        void routesExplicitModeHeader() {
            MkProContext ctx = buildContextWithAgents();

            CanonicalDtos.CanonicalTurnRequest headerPassthrough = CanonicalDtos.CanonicalTurnRequest.builder()
                    .requestedModel("mkpro-auto")
                    .explicitModeHeader("passthrough")
                    .messages(List.of(CanonicalDtos.CanonicalMessage.ofText("user", "Inspect files")))
                    .tools(List.of(sampleTool()))
                    .build();
            RouteDecision d1 = router.route(headerPassthrough, ctx, defaultConfig);
            assertEquals(RouteDecision.TargetKind.HYBRID_PASSTHROUGH, d1.targetKind());
            assertEquals(ApiGatewayConfig.GatewayMode.HYBRID_PASSTHROUGH, d1.executionMode());

            // Explicit header "autonomous" overrides ":passthrough" suffix
            CanonicalDtos.CanonicalTurnRequest headerOverride = CanonicalDtos.CanonicalTurnRequest.builder()
                    .requestedModel("mkpro-auto:passthrough")
                    .explicitModeHeader("autonomous")
                    .messages(List.of(CanonicalDtos.CanonicalMessage.ofText("user", "Inspect files")))
                    .tools(List.of(sampleTool()))
                    .build();
            RouteDecision d2 = router.route(headerOverride, ctx, defaultConfig);
            assertEquals(RouteDecision.TargetKind.COORDINATOR, d2.targetKind());
            assertEquals(ApiGatewayConfig.GatewayMode.AUTONOMOUS, d2.executionMode());
        }

        @Test
        @DisplayName("Codex aliases (gpt-5, codex-mini) and Claude aliases (claude-sonnet-4-5, claude-haiku-3-5) resolve cleanly")
        void routesCodexAndClaudeAliases() {
            MkProContext ctx = buildContextWithAgents();

            for (String alias : List.of("gpt-5", "codex-mini", "claude-sonnet-4-5", "claude-haiku-3-5")) {
                assertTrue(router.findModel(ctx, alias).isPresent(), "findModel should recognize alias: " + alias);

                CanonicalDtos.CanonicalTurnRequest codingReq = CanonicalDtos.CanonicalTurnRequest.builder()
                        .requestedModel(alias)
                        .messages(List.of(CanonicalDtos.CanonicalMessage.ofText("user", "Refactor the session manager and run tests")))
                        .build();
                RouteDecision decision = router.route(codingReq, ctx, defaultConfig);
                assertEquals(RouteDecision.TargetKind.COORDINATOR, decision.targetKind(),
                        "Coding task on alias " + alias + " should route to Coordinator");
                assertEquals("Coordinator", decision.targetAgent());
                assertEquals(alias, decision.resolvedModelId());
            }

            // claude-haiku-3-5 lightweight short non-coding prompt with maxTokens <= 256 -> FAST_UTILITY
            CanonicalDtos.CanonicalTurnRequest haikuLite = CanonicalDtos.CanonicalTurnRequest.builder()
                    .requestedModel("claude-haiku-3-5")
                    .maxTokens(200)
                    .messages(List.of(CanonicalDtos.CanonicalMessage.ofText("user", "What is the capital of France?")))
                    .build();
            RouteDecision haikuDecision = router.route(haikuLite, ctx, defaultConfig);
            assertEquals(RouteDecision.TargetKind.FAST_UTILITY, haikuDecision.targetKind());
        }

        @Test
        @DisplayName("FAST_UTILITY detects X-MkPro-Fast-Path header, title/classification prompts, and short max_tokens <= 128")
        void detectsFastUtilityPaths() {
            MkProContext ctx = buildContextWithAgents();

            // 1. Explicit X-MkPro-Fast-Path: true
            CanonicalDtos.CanonicalTurnRequest explicitFast = CanonicalDtos.CanonicalTurnRequest.builder()
                    .requestedModel("mkpro-auto")
                    .fastPathHint(Boolean.TRUE)
                    .messages(List.of(CanonicalDtos.CanonicalMessage.ofText("user", "Refactor everything in the codebase")))
                    .tools(List.of(sampleTool()))
                    .build();
            RouteDecision dExplicit = router.route(explicitFast, ctx, defaultConfig);
            assertEquals(RouteDecision.TargetKind.FAST_UTILITY, dExplicit.targetKind());
            assertEquals("FastUtility", dExplicit.targetAgent());

            // 2. Title / classification prompt
            CanonicalDtos.CanonicalTurnRequest titleReq = CanonicalDtos.CanonicalTurnRequest.builder()
                    .requestedModel("claude-sonnet-4-5")
                    .maxTokens(64)
                    .messages(List.of(CanonicalDtos.CanonicalMessage.ofText("user",
                            "Generate a concise title for this conversation: User asked about Docker compose networking.")))
                    .build();
            RouteDecision dTitle = router.route(titleReq, ctx, defaultConfig);
            assertEquals(RouteDecision.TargetKind.FAST_UTILITY, dTitle.targetKind());

            // 3. Short non-coding prompt with max_tokens <= 128 and no tools
            CanonicalDtos.CanonicalTurnRequest shortBounded = CanonicalDtos.CanonicalTurnRequest.builder()
                    .requestedModel("mkpro-auto")
                    .maxTokens(128)
                    .messages(List.of(CanonicalDtos.CanonicalMessage.ofText("user", "Translate 'hello world' to Spanish.")))
                    .build();
            RouteDecision dShort = router.route(shortBounded, ctx, defaultConfig);
            assertEquals(RouteDecision.TargetKind.FAST_UTILITY, dShort.targetKind());

            // 4. Short coding task with max_tokens <= 128 should NOT be hijacked to FAST_UTILITY
            CanonicalDtos.CanonicalTurnRequest shortCoding = CanonicalDtos.CanonicalTurnRequest.builder()
                    .requestedModel("mkpro-auto")
                    .maxTokens(128)
                    .messages(List.of(CanonicalDtos.CanonicalMessage.ofText("user", "Fix the bug in AuthFilter.java")))
                    .build();
            RouteDecision dCoding = router.route(shortCoding, ctx, defaultConfig);
            assertEquals(RouteDecision.TargetKind.COORDINATOR, dCoding.targetKind());

            // 5. Explicit X-MkPro-Fast-Path: false disables fast path even for title prompts
            CanonicalDtos.CanonicalTurnRequest explicitDisable = CanonicalDtos.CanonicalTurnRequest.builder()
                    .requestedModel("mkpro-auto")
                    .fastPathHint(Boolean.FALSE)
                    .maxTokens(64)
                    .messages(List.of(CanonicalDtos.CanonicalMessage.ofText("user", "Generate a concise title for this conversation")))
                    .build();
            RouteDecision dDisabled = router.route(explicitDisable, ctx, defaultConfig);
            assertEquals(RouteDecision.TargetKind.COORDINATOR, dDisabled.targetKind());
        }

        @Test
        @DisplayName("listModels includes mkpro-auto, mkpro-auto:passthrough, specialists, and underlying configured models")
        void listsVirtualAndUnderlyingModels() {
            MkProContext ctx = buildContextWithAgents();
            List<String> ids = router.listModels(ctx).stream()
                    .map(VirtualModelRouter.VirtualModelInfo::id)
                    .toList();

            assertTrue(ids.contains("mkpro-auto"));
            assertTrue(ids.contains("mkpro-auto:passthrough"));
            assertTrue(ids.contains("mkpro-coder"));
            assertTrue(ids.contains("mkpro-security-auditor"));
            assertTrue(ids.contains("mkpro-sysadmin"));
            assertTrue(ids.contains("qwen3-coder:32b"));
        }
    }

    // =========================================================================
    // 2. SessionBridge & ResponseStateStore
    // =========================================================================

    @Nested
    @DisplayName("SessionBridge & ResponseStateStore")
    class SessionBridgeAndResponseStoreTests {

        @Test
        @DisplayName("Sticky X-MkPro-Session-Id reuses session on strict prefix and resets on forked history")
        void stickySessionHeaderReuseAndFork() {
            ResponseStateStore store = new ResponseStateStore();
            SessionBridge bridge = new SessionBridge(store);

            var u1 = CanonicalDtos.CanonicalMessage.ofText("user", "Hi mkPro");
            CanonicalDtos.CanonicalTurnRequest req1 = CanonicalDtos.CanonicalTurnRequest.builder()
                    .sessionIdHeader("ide-session-42")
                    .messages(List.of(u1))
                    .build();

            SessionBridge.ResolvedSession s1 = bridge.resolve(req1, "Coordinator", null);
            assertEquals("hdr-ide-session-42", s1.sessionId());
            assertFalse(s1.reused());
            assertFalse(s1.forked());
            assertEquals(1, s1.deltaMessages().size());

            bridge.recordTurnCommitted(s1.sessionId(), List.of(u1), "Hello! How can I help?");

            // Follow-up turn extending prefix
            var a1 = CanonicalDtos.CanonicalMessage.ofText("assistant", "Hello! How can I help?");
            var u2 = CanonicalDtos.CanonicalMessage.ofText("user", "Check build status");
            CanonicalDtos.CanonicalTurnRequest req2 = CanonicalDtos.CanonicalTurnRequest.builder()
                    .sessionIdHeader("ide-session-42")
                    .messages(List.of(u1, a1, u2))
                    .build();

            SessionBridge.ResolvedSession s2 = bridge.resolve(req2, "Coordinator", null);
            assertEquals(s1.sessionId(), s2.sessionId());
            assertTrue(s2.reused());
            assertFalse(s2.forked());
            assertEquals(1, s2.deltaMessages().size());
            assertEquals("Check build status", s2.deltaMessages().get(0).text());

            // Edited / forked history under same sticky header -> reset with forked=true
            var u1Edited = CanonicalDtos.CanonicalMessage.ofText("user", "Completely different first turn");
            CanonicalDtos.CanonicalTurnRequest reqFork = CanonicalDtos.CanonicalTurnRequest.builder()
                    .sessionIdHeader("ide-session-42")
                    .messages(List.of(u1Edited, a1, u2))
                    .build();

            SessionBridge.ResolvedSession sFork = bridge.resolve(reqFork, "Coordinator", null);
            assertEquals("hdr-ide-session-42", sFork.sessionId());
            assertFalse(sFork.reused());
            assertTrue(sFork.forked());
            assertEquals(3, sFork.deltaMessages().size());
        }

        @Test
        @DisplayName("Prefix-hash reuses stateless sessions and isolates conversation forks")
        void prefixHashReuseAndForkDetection() {
            ResponseStateStore store = new ResponseStateStore();
            SessionBridge bridge = new SessionBridge(store);

            var u1 = CanonicalDtos.CanonicalMessage.ofText("user", "Explain Java virtual threads");
            CanonicalDtos.CanonicalTurnRequest t1 = CanonicalDtos.CanonicalTurnRequest.builder()
                    .systemPrompt("Be concise.")
                    .messages(List.of(u1))
                    .build();

            SessionBridge.ResolvedSession r1 = bridge.resolve(t1, "Coordinator", null);
            assertFalse(r1.reused());
            assertFalse(r1.forked());
            assertTrue(r1.sessionId().startsWith("api-"));

            bridge.recordTurnCommitted(r1.sessionId(), List.of(u1), "Virtual threads are lightweight JVM threads.");

            // Turn 2 matching prefix -> reuses r1.sessionId() with only u2 delta
            var a1 = CanonicalDtos.CanonicalMessage.ofText("assistant", "Virtual threads are lightweight JVM threads.");
            var u2 = CanonicalDtos.CanonicalMessage.ofText("user", "Show an example.");
            CanonicalDtos.CanonicalTurnRequest t2 = CanonicalDtos.CanonicalTurnRequest.builder()
                    .systemPrompt("Be concise.")
                    .messages(List.of(u1, a1, u2))
                    .build();

            SessionBridge.ResolvedSession r2 = bridge.resolve(t2, "Coordinator", null);
            assertEquals(r1.sessionId(), r2.sessionId());
            assertTrue(r2.reused());
            assertFalse(r2.forked());
            assertEquals(1, r2.deltaMessages().size());
            assertEquals("Show an example.", r2.deltaMessages().get(0).text());

            // Forked branch (same first message u1, but altered assistant reply) -> brand new isolated session!
            var a1Edited = CanonicalDtos.CanonicalMessage.ofText("assistant", "Edited assistant response");
            var u2Branch = CanonicalDtos.CanonicalMessage.ofText("user", "Alternative follow-up");
            CanonicalDtos.CanonicalTurnRequest tFork = CanonicalDtos.CanonicalTurnRequest.builder()
                    .systemPrompt("Be concise.")
                    .messages(List.of(u1, a1Edited, u2Branch))
                    .build();

            SessionBridge.ResolvedSession rFork = bridge.resolve(tFork, "Coordinator", null);
            assertNotEquals(r1.sessionId(), rFork.sessionId());
            assertFalse(rFork.reused());
            assertTrue(rFork.forked());
            assertEquals(3, rFork.deltaMessages().size());
        }

        @Test
        @DisplayName("Multi-turn tool-call commit tracking matches assistant toolCalls + tool result delta")
        void multiTurnToolCallCommitTracking() {
            ResponseStateStore store = new ResponseStateStore();
            SessionBridge bridge = new SessionBridge(store);

            var u1 = CanonicalDtos.CanonicalMessage.ofText("user", "Read README.md");
            CanonicalDtos.CanonicalTurnRequest t1 = CanonicalDtos.CanonicalTurnRequest.builder()
                    .messages(List.of(u1))
                    .build();
            SessionBridge.ResolvedSession r1 = bridge.resolve(t1, "Coordinator", null);

            CanonicalDtos.ToolCallYield yield = new CanonicalDtos.ToolCallYield(
                    "call_abc123", "read_file", "{\"path\":\"README.md\"}");
            bridge.recordTurnCommitted(r1.sessionId(), List.of(u1), "", List.of(yield));

            // Turn 2 sends original user message + assistant tool_call + client tool result
            var assistantCallMsg = new CanonicalDtos.CanonicalMessage(
                    "assistant",
                    "",
                    Collections.emptyList(),
                    List.of(new CanonicalDtos.ToolCallItem("call_abc123", "read_file", "{\"path\":\"README.md\"}")),
                    null,
                    null
            );
            var toolResultMsg = new CanonicalDtos.CanonicalMessage(
                    "tool",
                    "# mkPro README",
                    Collections.emptyList(),
                    Collections.emptyList(),
                    "call_abc123",
                    "read_file"
            );

            CanonicalDtos.CanonicalTurnRequest t2 = CanonicalDtos.CanonicalTurnRequest.builder()
                    .messages(List.of(u1, assistantCallMsg, toolResultMsg))
                    .build();
            SessionBridge.ResolvedSession r2 = bridge.resolve(t2, "Coordinator", null);

            assertEquals(r1.sessionId(), r2.sessionId());
            assertTrue(r2.reused(), "Session must reuse cleanly across tool-call -> tool-result round-trip");
            assertFalse(r2.forked());
            assertEquals(1, r2.deltaMessages().size());
            assertEquals("tool", r2.deltaMessages().get(0).role());
            assertEquals("call_abc123", r2.deltaMessages().get(0).toolCallId());
            assertEquals("# mkPro README", r2.deltaMessages().get(0).text());
        }

        @Test
        @DisplayName("ResponseStateStore stores, retrieves, chains previous_response_id, and expires old records")
        void responseStateStoreChainAndExpiration() {
            ResponseStateStore store = new ResponseStateStore(16, 60_000L);
            SessionBridge bridge = new SessionBridge(store);

            // Start a real session first
            var u1 = CanonicalDtos.CanonicalMessage.ofText("user", "Initial question");
            SessionBridge.ResolvedSession r1 = bridge.resolve(
                    CanonicalDtos.CanonicalTurnRequest.builder().messages(List.of(u1)).build(),
                    "Coordinator",
                    null);
            bridge.recordTurnCommitted(r1.sessionId(), List.of(u1), "Initial answer");

            long now = System.currentTimeMillis();
            ResponseStateStore.ResponseRecord activeRec = new ResponseStateStore.ResponseRecord(
                    "resp_live_001",
                    r1.sessionId(),
                    "mkpro-auto",
                    "Initial answer",
                    List.of(u1, CanonicalDtos.CanonicalMessage.ofText("assistant", "Initial answer")),
                    new CanonicalDtos.UsageRollup(10, 20, 30),
                    now
            );
            store.put(activeRec);

            // Direct lookup + session chaining via previous_response_id
            Optional<ResponseStateStore.ResponseRecord> fetched = store.get("resp_live_001");
            assertTrue(fetched.isPresent());
            assertEquals("Initial answer", fetched.get().outputText());
            assertEquals(Optional.of(r1.sessionId()), store.resolveSessionId("resp_live_001"));

            var a1 = CanonicalDtos.CanonicalMessage.ofText("assistant", "Initial answer");
            var u2 = CanonicalDtos.CanonicalMessage.ofText("user", "Follow up via previous_response_id");
            SessionBridge.ResolvedSession rChained = bridge.resolve(
                    CanonicalDtos.CanonicalTurnRequest.builder()
                            .previousResponseId("resp_live_001")
                            .messages(List.of(u1, a1, u2))
                            .build(),
                    "Coordinator",
                    null);
            assertEquals(r1.sessionId(), rChained.sessionId());
            assertTrue(rChained.reused());
            assertEquals(1, rChained.deltaMessages().size());
            assertEquals("Follow up via previous_response_id", rChained.deltaMessages().get(0).text());

            // Expired record (older than 60s TTL) is evicted and never returned
            ResponseStateStore.ResponseRecord expiredRec = new ResponseStateStore.ResponseRecord(
                    "resp_expired_999",
                    "sess-old",
                    "mkpro-auto",
                    "Stale answer",
                    Collections.emptyList(),
                    CanonicalDtos.UsageRollup.ZERO,
                    now - 120_000L
            );
            store.put(expiredRec);
            assertTrue(store.get("resp_expired_999").isEmpty(), "Expired response must not be returned");
            assertTrue(store.resolveSessionId("resp_expired_999").isEmpty());
            assertEquals(1, store.size());

            // Bounded LRU eviction above maxEntries (16)
            for (int i = 0; i < 20; i++) {
                store.put(new ResponseStateStore.ResponseRecord(
                        "resp_lru_" + i, "sess-" + i, "mkpro-auto", "out-" + i,
                        Collections.emptyList(), CanonicalDtos.UsageRollup.ZERO, System.currentTimeMillis()));
            }
            assertEquals(16, store.size());
            assertTrue(store.get("resp_live_001").isEmpty(), "Oldest LRU entry should be evicted");
            assertTrue(store.get("resp_lru_19").isPresent(), "Most recent entry should remain");
        }
    }

    // =========================================================================
    // 3. TurnExecutionContext & EditApprovalService
    // =========================================================================

    @Nested
    @DisplayName("TurnExecutionContext & EditApprovalService")
    class TurnExecutionContextAndApprovalTests {

        @Test
        @DisplayName("AUTO_APPROVE returns immediate true (<50ms) and READ_ONLY / FAIL_FAST return immediate false (<50ms)")
        void approvalPoliciesResolveImmediatelyWithoutStall() throws Exception {
            EditApprovalService approvalService = new EditApprovalService();

            // AUTO_APPROVE -> immediate true
            TurnExecutionContext autoCtx = new TurnExecutionContext("req-auto", "s-auto", ApprovalPolicy.AUTO_APPROVE, null);
            TurnExecutionContext prev = TurnExecutionContext.attach(autoCtx);
            try {
                long startNs = System.nanoTime();
                CompletableFuture<Boolean> future = approvalService.submitProposal(
                        new EditProposal("p-auto", "App.java", "old", "new"));
                assertTrue(future.isDone(), "AUTO_APPROVE must complete immediately");
                assertTrue(future.get(50, TimeUnit.MILLISECONDS));
                long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs);
                assertTrue(elapsedMs < 50, "AUTO_APPROVE took too long: " + elapsedMs + "ms");
                assertFalse(approvalService.hasPending(), "Headless API approval must not queue interactive pending edits");
            } finally {
                TurnExecutionContext.detach(prev);
            }

            // READ_ONLY -> immediate false
            TurnExecutionContext roCtx = new TurnExecutionContext("req-ro", "s-ro", ApprovalPolicy.READ_ONLY, null);
            prev = TurnExecutionContext.attach(roCtx);
            try {
                long startNs = System.nanoTime();
                CompletableFuture<Boolean> future = approvalService.submitProposal(
                        new EditProposal("p-ro", "App.java", "old", "new"));
                assertTrue(future.isDone(), "READ_ONLY must complete immediately");
                assertFalse(future.get(50, TimeUnit.MILLISECONDS));
                long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs);
                assertTrue(elapsedMs < 50, "READ_ONLY took too long: " + elapsedMs + "ms");
            } finally {
                TurnExecutionContext.detach(prev);
            }

            // FAIL_FAST -> immediate false
            TurnExecutionContext ffCtx = new TurnExecutionContext("req-ff", "s-ff", ApprovalPolicy.FAIL_FAST, null);
            prev = TurnExecutionContext.attach(ffCtx);
            try {
                long startNs = System.nanoTime();
                CompletableFuture<Boolean> future = approvalService.submitProposal(
                        new EditProposal("p-ff", "App.java", "old", "new"));
                assertTrue(future.isDone(), "FAIL_FAST must complete immediately");
                assertFalse(future.get(50, TimeUnit.MILLISECONDS));
                long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs);
                assertTrue(elapsedMs < 50, "FAIL_FAST took too long: " + elapsedMs + "ms");
            } finally {
                TurnExecutionContext.detach(prev);
            }

            // Outside API context (interactive mode) -> remains pending until explicitly approved
            assertNull(TurnExecutionContext.current());
            CompletableFuture<Boolean> interactiveFuture = approvalService.submitProposal(
                    new EditProposal("p-interactive", "App.java", "old", "new"));
            assertFalse(interactiveFuture.isDone());
            assertTrue(approvalService.hasPending());
            assertTrue(approvalService.approve("p-interactive"));
            assertTrue(interactiveFuture.get(1, TimeUnit.SECONDS));
        }

        @Test
        @DisplayName("10 concurrent virtual threads have completely isolated TurnExecutionContext state")
        void tenConcurrentVirtualThreadsAreCompletelyIsolated() throws Exception {
            final int threadCount = 10;
            CountDownLatch allAttached = new CountDownLatch(threadCount);
            CountDownLatch proceedToVerify = new CountDownLatch(1);

            try (ExecutorService vexec = Executors.newVirtualThreadPerTaskExecutor()) {
                List<Future<String>> futures = new ArrayList<>();

                for (int i = 0; i < threadCount; i++) {
                    final int idx = i;
                    futures.add(vexec.submit(() -> {
                        assertTrue(Thread.currentThread().isVirtual(), "Expected virtual thread");
                        ApprovalPolicy policy = (idx % 2 == 0) ? ApprovalPolicy.AUTO_APPROVE : ApprovalPolicy.READ_ONLY;
                        TurnExecutionContext ctx = new TurnExecutionContext(
                                "req-" + idx, "sess-" + idx, policy, null);

                        TurnExecutionContext prev = TurnExecutionContext.attach(ctx);
                        try {
                            long expectedPrompt = (idx + 1) * 100L;
                            long expectedCompletion = (idx + 1) * 25L;
                            ctx.addUsage(expectedPrompt, expectedCompletion, 0L);
                            ctx.addMediaPart(Part.fromText("media-marker-" + idx));
                            ctx.setLastDelegatedAgent("Agent-" + idx);
                            ctx.recordToolUsed("tool-" + idx + "-a");
                            ctx.recordToolUsed("tool-" + idx + "-b");

                            // Synchronize so all 10 virtual threads hold live contexts simultaneously
                            allAttached.countDown();
                            assertTrue(proceedToVerify.await(5, TimeUnit.SECONDS), "Timed out waiting for all threads");

                            // Re-read strictly via ThreadLocal TurnExecutionContext.current()
                            TurnExecutionContext current = TurnExecutionContext.current();
                            assertSame(ctx, current, "ThreadLocal context bled or disappeared for thread " + idx);
                            assertEquals("req-" + idx, current.getRequestId());
                            assertEquals("sess-" + idx, current.getSessionId());
                            assertEquals(policy, current.getApprovalPolicy());

                            CanonicalDtos.UsageRollup usage = current.snapshotUsage();
                            assertEquals(expectedPrompt, usage.promptTokens());
                            assertEquals(expectedCompletion, usage.completionTokens());
                            assertEquals(expectedPrompt + expectedCompletion, usage.totalTokens());

                            assertEquals(1, current.getMediaParts().size());
                            assertEquals("media-marker-" + idx, current.getMediaParts().get(0).text().orElse(""));
                            assertEquals("Agent-" + idx, current.getLastDelegatedAgent());
                            assertEquals(List.of("tool-" + idx + "-a", "tool-" + idx + "-b"), current.getToolsUsed());

                            // Also verify EditApprovalService respects each thread's isolated policy
                            EditApprovalService svc = new EditApprovalService();
                            Boolean approved = svc.submitProposal(
                                    new EditProposal("prop-" + idx, "f" + idx + ".java", "a", "b")).get(50, TimeUnit.MILLISECONDS);
                            assertEquals(policy == ApprovalPolicy.AUTO_APPROVE, approved);

                            return "ok-" + idx;
                        } finally {
                            TurnExecutionContext.detach(prev);
                            assertNull(TurnExecutionContext.current(), "ThreadLocal must be clean after detach");
                        }
                    }));
                }

                assertTrue(allAttached.await(5, TimeUnit.SECONDS), "All 10 virtual threads should attach");
                proceedToVerify.countDown();

                for (int i = 0; i < threadCount; i++) {
                    assertEquals("ok-" + i, futures.get(i).get(5, TimeUnit.SECONDS));
                }
            }
        }
    }

    // =========================================================================
    // 4. ClientYieldToolBridge
    // =========================================================================

    @Nested
    @DisplayName("ClientYieldToolBridge")
    class ClientYieldToolBridgeTests {

        @Test
        @DisplayName("Recursively converts JSON Schema (objects, arrays, nested props, required, enums, union types) to GenAI Schema")
        void convertsComplexJsonSchemaToGenAiSchema() {
            String complexSchemaJson = """
                    {
                      "type": "object",
                      "description": "Search and filter repository files",
                      "properties": {
                        "query": {
                          "type": "string",
                          "description": "Search query string"
                        },
                        "mode": {
                          "type": "string",
                          "enum": ["regex", "literal", "symbol"]
                        },
                        "limit": {
                          "type": "integer"
                        },
                        "optional_dir": {
                          "type": ["string", "null"],
                          "description": "Optional directory filter"
                        },
                        "tags": {
                          "type": "array",
                          "items": {
                            "type": "string"
                          }
                        },
                        "options": {
                          "type": "object",
                          "properties": {
                            "case_sensitive": { "type": "boolean" },
                            "score_threshold": { "type": "number" }
                          },
                          "required": ["case_sensitive"]
                        }
                      },
                      "required": ["query", "mode", "nonexistent_field"]
                    }
                    """;

            Schema root = ClientYieldToolBridge.jsonSchemaToGenAiParametersSchema(complexSchemaJson);
            assertNotNull(root);
            assertEquals("OBJECT", root.type().orElseThrow().toString());
            assertEquals("Search and filter repository files", root.description().orElse(""));

            Map<String, Schema> props = root.properties().orElseThrow();
            assertEquals(6, props.size());
            assertEquals("STRING", props.get("query").type().orElseThrow().toString());
            assertEquals("INTEGER", props.get("limit").type().orElseThrow().toString());

            // Enum
            Schema modeSchema = props.get("mode");
            assertEquals("STRING", modeSchema.type().orElseThrow().toString());
            assertEquals(List.of("regex", "literal", "symbol"), modeSchema.enum_().orElseThrow());

            // Union type ["string", "null"] -> STRING + nullable=true
            Schema optionalDir = props.get("optional_dir");
            assertEquals("STRING", optionalDir.type().orElseThrow().toString());
            assertEquals(Boolean.TRUE, optionalDir.nullable().orElse(Boolean.FALSE));
            assertEquals("Optional directory filter", optionalDir.description().orElse(""));

            // Array + items
            Schema tagsSchema = props.get("tags");
            assertEquals("ARRAY", tagsSchema.type().orElseThrow().toString());
            assertEquals("STRING", tagsSchema.items().orElseThrow().type().orElseThrow().toString());

            // Nested object + required
            Schema optionsSchema = props.get("options");
            assertEquals("OBJECT", optionsSchema.type().orElseThrow().toString());
            Map<String, Schema> nestedProps = optionsSchema.properties().orElseThrow();
            assertEquals("BOOLEAN", nestedProps.get("case_sensitive").type().orElseThrow().toString());
            assertEquals("NUMBER", nestedProps.get("score_threshold").type().orElseThrow().toString());
            assertEquals(List.of("case_sensitive"), optionsSchema.required().orElseThrow());

            // Top-level required filters out unknown fields
            assertEquals(List.of("query", "mode"), root.required().orElseThrow());

            // Malformed or null JSON falls back safely to empty OBJECT schema
            Schema fallback1 = ClientYieldToolBridge.jsonSchemaToGenAiParametersSchema("{not valid json");
            assertEquals("OBJECT", fallback1.type().orElseThrow().toString());
            Schema fallback2 = ClientYieldToolBridge.jsonSchemaToGenAiParametersSchema(null);
            assertEquals("OBJECT", fallback2.type().orElseThrow().toString());
        }

        @Test
        @DisplayName("Generates protocol-specific ID prefixes (call_ for OpenAI, toolu_ for Anthropic)")
        void generatesProtocolSpecificToolCallIds() {
            ClientYieldToolBridge.YieldState openAiChat = new ClientYieldToolBridge.YieldState(
                    CanonicalDtos.Protocol.OPENAI_CHAT);
            ClientYieldToolBridge.YieldState openAiResp = new ClientYieldToolBridge.YieldState(
                    CanonicalDtos.Protocol.OPENAI_RESPONSES);
            ClientYieldToolBridge.YieldState anthropic = new ClientYieldToolBridge.YieldState(
                    CanonicalDtos.Protocol.ANTHROPIC_MESSAGES);

            assertTrue(openAiChat.nextCallId().startsWith("call_"));
            assertTrue(openAiResp.nextCallId().startsWith("call_"));
            assertTrue(anthropic.nextCallId().startsWith("toolu_"));
        }

        @Test
        @DisplayName("Proxy tool invocation yields ToolCallYield, emits event, and sets skipSummarization + endOfAgent")
        void proxyToolInvocationYieldsAndStopsAgentLoop() {
            List<CanonicalDtos.TurnStreamEvent> emittedEvents = new ArrayList<>();
            TurnExecutionContext turnCtx = new TurnExecutionContext(
                    "req-yield", "sess-yield", ApprovalPolicy.AUTO_APPROVE, emittedEvents::add);

            CanonicalDtos.ClientToolDefinition def = new CanonicalDtos.ClientToolDefinition(
                    "run_shell",
                    "Execute a shell command on client machine",
                    "{\"type\":\"object\",\"properties\":{\"cmd\":{\"type\":\"string\"}},\"required\":[\"cmd\"]}"
            );

            List<BaseTool> proxies = ClientYieldToolBridge.createProxyToolsAndAttach(
                    List.of(def), CanonicalDtos.Protocol.ANTHROPIC_MESSAGES, turnCtx);

            assertEquals(1, proxies.size());
            BaseTool proxy = proxies.get(0);
            assertEquals("run_shell", proxy.name());
            Optional<FunctionDeclaration> decl = proxy.declaration();
            assertTrue(decl.isPresent());
            assertEquals("run_shell", decl.get().name().orElse(""));

            InMemorySessionService sessionService = new InMemorySessionService();
            Session session = sessionService.createSession("test-app", "test-user").blockingGet();
            BaseAgent dummyAgent = new BaseAgent("test-agent", "test", List.of(), null, null) {
                @Override
                protected Flowable<Event> runAsyncImpl(InvocationContext ctx) {
                    return Flowable.empty();
                }

                @Override
                protected Flowable<Event> runLiveImpl(InvocationContext ctx) {
                    return Flowable.empty();
                }
            };
            InvocationContext invocationContext = InvocationContext.builder()
                    .sessionService(sessionService)
                    .invocationId("inv-test-1")
                    .agent(dummyAgent)
                    .session(session)
                    .runConfig(RunConfig.builder().build())
                    .build();
            EventActions actions = EventActions.builder().build();
            ToolContext toolContext = ToolContext.builder(invocationContext).actions(actions).build();

            Map<String, Object> sentinel = proxy.runAsync(Map.of("cmd", "git status"), toolContext).blockingGet();

            assertEquals(Boolean.TRUE, sentinel.get("__mkpro_client_yield"));
            assertEquals("yielded_to_client", sentinel.get("status"));
            assertEquals("run_shell", sentinel.get("tool_name"));
            assertTrue(String.valueOf(sentinel.get("tool_call_id")).startsWith("toolu_"));

            // Verify YieldState recorded the call
            ClientYieldToolBridge.YieldState ys = ClientYieldToolBridge.getYieldState(turnCtx);
            assertNotNull(ys);
            assertTrue(ys.hasYieldedCalls());
            assertEquals(1, ys.getYieldedCalls().size());
            CanonicalDtos.ToolCallYield yielded = ys.getYieldedCalls().get(0);
            assertTrue(yielded.id().startsWith("toolu_"));
            assertEquals("run_shell", yielded.name());
            assertTrue(yielded.argumentsJson().contains("git status"));

            // Verify live stream event and tool tracking
            assertEquals(1, emittedEvents.size());
            assertEquals(CanonicalDtos.TurnStreamEvent.Type.TOOL_CALL_YIELD, emittedEvents.get(0).type());
            assertEquals(yielded, emittedEvents.get(0).toolCall());
            assertTrue(turnCtx.getToolsUsed().contains("run_shell"));

            // Verify ADK loop termination flags on real EventActions
            assertEquals(Optional.of(Boolean.TRUE), actions.skipSummarization());
            assertTrue(actions.endOfAgent());
        }
    }

    // =========================================================================
    // 5. ApiGatewayConfig
    // =========================================================================

    @Nested
    @DisplayName("ApiGatewayConfig")
    class ApiGatewayConfigTests {

        @Test
        @DisplayName("Parses CLI arguments (--api, --api-host, --api-key, --api-mode, --api-approval)")
        void parsesCliArguments() {
            String[] args = {
                    "--api", "11435",
                    "--api-host", "0.0.0.0",
                    "--api-key", "mkpro-secret-key",
                    "--api-mode", "passthrough",
                    "--api-approval", "read_only"
            };

            assertTrue(ApiGatewayConfig.hasStandaloneApiFlag(args));
            ApiGatewayConfig cfg = ApiGatewayConfig.fromCliArgs(args, false);

            assertEquals(11435, cfg.getPort());
            assertEquals("0.0.0.0", cfg.getHost());
            assertEquals("mkpro-secret-key", cfg.getApiKey());
            assertTrue(cfg.hasApiKey());
            assertEquals(ApiGatewayConfig.GatewayMode.HYBRID_PASSTHROUGH, cfg.getDefaultMode());
            assertEquals(ApprovalPolicy.READ_ONLY, cfg.getApprovalPolicy());
            assertFalse(cfg.isLoopbackHost());

            // Verify --api-port and fail_fast
            String[] args2 = {"--api-port", "19999", "--api-approval", "fail_fast", "--api-mode", "autonomous"};
            assertTrue(ApiGatewayConfig.hasStandaloneApiFlag(args2));
            ApiGatewayConfig cfg2 = ApiGatewayConfig.fromCliArgs(args2, false);
            assertEquals(19999, cfg2.getPort());
            assertEquals(ApprovalPolicy.FAIL_FAST, cfg2.getApprovalPolicy());
            assertEquals(ApiGatewayConfig.GatewayMode.AUTONOMOUS, cfg2.getDefaultMode());

            // No standalone flag
            assertFalse(ApiGatewayConfig.hasStandaloneApiFlag(new String[]{"--web", "8080"}));
        }

        @Test
        @DisplayName("validateBindSafety enforces API key on non-loopback when requireApiKeyOnNonLoopback=true")
        void validatesBindSafety() {
            // Loopback without key is safe even when strict flag is true
            ApiGatewayConfig loopbackStrict = ApiGatewayConfig.builder()
                    .host("127.0.0.1")
                    .requireApiKeyOnNonLoopback(true)
                    .build();
            assertTrue(loopbackStrict.isLoopbackHost());
            assertDoesNotThrow(loopbackStrict::validateBindSafety);

            ApiGatewayConfig localhostStrict = ApiGatewayConfig.builder()
                    .host("localhost")
                    .requireApiKeyOnNonLoopback(true)
                    .build();
            assertTrue(localhostStrict.isLoopbackHost());
            assertDoesNotThrow(localhostStrict::validateBindSafety);

            // Non-loopback with API key is safe
            ApiGatewayConfig nonLoopbackWithKey = ApiGatewayConfig.builder()
                    .host("0.0.0.0")
                    .apiKey("strong-key")
                    .requireApiKeyOnNonLoopback(true)
                    .build();
            assertFalse(nonLoopbackWithKey.isLoopbackHost());
            assertDoesNotThrow(nonLoopbackWithKey::validateBindSafety);

            // Non-loopback without API key throws when requireApiKeyOnNonLoopback=true
            ApiGatewayConfig nonLoopbackNoKeyStrict = ApiGatewayConfig.builder()
                    .host("0.0.0.0")
                    .requireApiKeyOnNonLoopback(true)
                    .build();
            assertThrows(IllegalStateException.class, nonLoopbackNoKeyStrict::validateBindSafety);

            // Non-loopback without API key warns (does not throw) when requireApiKeyOnNonLoopback=false
            ApiGatewayConfig nonLoopbackNoKeyWarn = ApiGatewayConfig.builder()
                    .host("0.0.0.0")
                    .requireApiKeyOnNonLoopback(false)
                    .build();
            assertDoesNotThrow(nonLoopbackNoKeyWarn::validateBindSafety);
        }

        @Test
        @DisplayName("Supports --flag=value CLI argument syntax (including keys containing '=')")
        void parsesEqualsFlagValueSyntax() {
            String[] args = {
                    "--api=12345",
                    "--api-host=0.0.0.0",
                    "--api-key=secret==base64=",
                    "--api-mode=passthrough",
                    "--api-approval=read_only"
            };
            assertTrue(ApiGatewayConfig.hasStandaloneApiFlag(args));
            ApiGatewayConfig cfg = ApiGatewayConfig.fromCliArgs(args, false);
            assertEquals(12345, cfg.getPort());
            assertEquals("0.0.0.0", cfg.getHost());
            assertEquals("secret==base64=", cfg.getApiKey());
            assertEquals(ApiGatewayConfig.GatewayMode.HYBRID_PASSTHROUGH, cfg.getDefaultMode());
            assertEquals(ApprovalPolicy.READ_ONLY, cfg.getApprovalPolicy());

            assertTrue(ApiGatewayConfig.hasStandaloneApiFlag(new String[]{"--api-port=19000"}));
            ApiGatewayConfig cfg2 = ApiGatewayConfig.fromCliArgs(new String[]{"--api-port=19000"}, false);
            assertEquals(19000, cfg2.getPort());
        }
    }

    // =========================================================================
    // 6. Production Hardening Unit Tests
    // =========================================================================

    @Nested
    @DisplayName("Production Hardening Unit Tests")
    class ProductionHardeningUnitTests {

        @Test
        @DisplayName("StepUsageTracker retains latest/max Gemini SSE token counts per step without freezing on first partial chunk")
        void stepUsageTrackerHandlesMonotonicallyGrowingGeminiChunks() {
            TurnExecutionContext turnCtx = new TurnExecutionContext(
                    "req-usage", "sess-usage", ApprovalPolicy.AUTO_APPROVE, null);
            com.mkpro.api.engine.ApiTurnExecutor.StepUsageTracker tracker =
                    new com.mkpro.api.engine.ApiTurnExecutor.StepUsageTracker();

            // Step 1: Gemini partial SSE chunks with monotonically growing candidatesTokenCount
            tracker.observeCounts(500, 4, 504);
            tracker.observeCounts(500, 19, 519);
            tracker.observeCounts(500, 82, 582);
            tracker.commitTo(turnCtx);

            // Step 2: second LLM step after tool call
            tracker.observeCounts(650, 5, 655);
            tracker.observeCounts(650, 140, 790);
            tracker.commitTo(turnCtx);

            CanonicalDtos.UsageRollup rollup = turnCtx.snapshotUsage();
            assertEquals(1150, rollup.promptTokens());
            assertEquals(222, rollup.completionTokens());
            assertEquals(1372, rollup.totalTokens());
        }

        @Test
        @DisplayName("ClientYieldToolBridge omits empty properties on OBJECT schemas and handles allOf/const/additionalProperties")
        void clientYieldToolBridgeGeminiSchemaEdgeCases() {
            // Empty OBJECT with additionalProperties: false -> omits properties map for Gemini compatibility
            Schema emptyObj = ClientYieldToolBridge.jsonSchemaToGenAiParametersSchema(
                    "{\"type\":\"object\",\"properties\":{},\"additionalProperties\":false,\"required\":[\"ghost\"]}");
            assertEquals("OBJECT", emptyObj.type().orElseThrow().toString());
            assertTrue(emptyObj.properties().isEmpty(), "Empty OBJECT schema must omit empty properties map");
            assertTrue(emptyObj.required().isEmpty(), "Dangling required keys must be dropped when properties are empty");

            // allOf + const + nested empty object
            String schemaWithAllOf = """
                    {
                      "type": "object",
                      "additionalProperties": false,
                      "allOf": [
                        {
                          "properties": {
                            "action": { "const": "deploy" },
                            "metadata": { "type": "object", "additionalProperties": true }
                          },
                          "required": ["action"]
                        },
                        {
                          "properties": {
                            "dry_run": { "type": "boolean" }
                          }
                        }
                      ]
                    }
                    """;
            Schema merged = ClientYieldToolBridge.jsonSchemaToGenAiParametersSchema(schemaWithAllOf);
            Map<String, Schema> props = merged.properties().orElseThrow();
            assertEquals(3, props.size());
            assertEquals("STRING", props.get("action").type().orElseThrow().toString());
            assertEquals(List.of("deploy"), props.get("action").enum_().orElseThrow());
            assertEquals("BOOLEAN", props.get("dry_run").type().orElseThrow().toString());
            assertEquals("OBJECT", props.get("metadata").type().orElseThrow().toString());
            assertTrue(props.get("metadata").properties().isEmpty());
            assertEquals(List.of("action"), merged.required().orElseThrow());
        }

        @Test
        @DisplayName("SessionBridge preserves parent session on fork and resets ONLY isolated apiFilterPlugin on eviction")
        void sessionBridgeForkPreservationAndPluginIsolation() {
            ResponseStateStore store = new ResponseStateStore();
            SessionBridge bridge = new SessionBridge(store);

            // Track resets on interactive vs API filter plugins
            List<String> interactiveResets = new ArrayList<>();
            List<String> apiResets = new ArrayList<>();

            com.mkpro.plugins.SmartEventFilterPlugin interactivePlugin =
                    new com.mkpro.plugins.SmartEventFilterPlugin(new com.mkpro.plugins.FilterConfig()) {
                        @Override
                        public void resetSessionState(String sessionId) {
                            interactiveResets.add(sessionId);
                        }
                    };
            com.mkpro.plugins.SmartEventFilterPlugin apiPlugin =
                    new com.mkpro.plugins.SmartEventFilterPlugin(new com.mkpro.plugins.FilterConfig()) {
                        @Override
                        public void resetSessionState(String sessionId) {
                            apiResets.add(sessionId);
                        }
                    };

            MkProContext ctx = new MkProContext();
            AgentManager am = new AgentManager(null, null, null, null, null, null, null, null, null, null, null);
            am.setSmartEventFilterPlugin(interactivePlugin);
            ctx.setAgentManager(am);
            bridge.setApiFilterPlugin(apiPlugin);

            // Turn 1 on parent branch
            var u1 = CanonicalDtos.CanonicalMessage.ofText("user", "Start conversation");
            var a1 = CanonicalDtos.CanonicalMessage.ofText("assistant", "Reply A");
            var r1 = bridge.resolve(CanonicalDtos.CanonicalTurnRequest.builder().messages(List.of(u1)).build(), "Coordinator", ctx);
            bridge.recordTurnCommitted(r1.sessionId(), List.of(u1), "Reply A");

            // Fork branch with altered assistant reply
            var a1Fork = CanonicalDtos.CanonicalMessage.ofText("assistant", "Edited Reply B");
            var u2Fork = CanonicalDtos.CanonicalMessage.ofText("user", "Branch B follow-up");
            var rFork = bridge.resolve(
                    CanonicalDtos.CanonicalTurnRequest.builder().messages(List.of(u1, a1Fork, u2Fork)).build(),
                    "Coordinator", ctx);
            assertTrue(rFork.forked());
            assertNotEquals(r1.sessionId(), rFork.sessionId());
            bridge.recordTurnCommitted(rFork.sessionId(), List.of(u1, a1Fork, u2Fork), "Branch B answer");

            // Parent branch continuation MUST still find r1 (not clobbered by rFork!)
            var u2Parent = CanonicalDtos.CanonicalMessage.ofText("user", "Parent follow-up");
            var rParentContinue = bridge.resolve(
                    CanonicalDtos.CanonicalTurnRequest.builder().messages(List.of(u1, a1, u2Parent)).build(),
                    "Coordinator", ctx);
            assertEquals(r1.sessionId(), rParentContinue.sessionId());
            assertTrue(rParentContinue.reused());
            assertFalse(rParentContinue.forked());
            assertEquals(1, rParentContinue.deltaMessages().size());
            assertEquals("Parent follow-up", rParentContinue.deltaMessages().get(0).text());

            // Eviction resets ONLY apiPlugin — NEVER interactivePlugin!
            bridge.clearAll(ctx);
            assertTrue(interactiveResets.isEmpty(), "Interactive CLI/Web SmartEventFilterPlugin must NEVER be touched by API eviction");
            assertTrue(apiResets.contains(r1.sessionId()));
            assertTrue(apiResets.contains(rFork.sessionId()));
        }

        @Test
        @DisplayName("ModelsAndHealthAdapter.estimateTokens never produces negative token IDs (including Integer.MIN_VALUE hashCode)")
        void estimateTokensNeverNegative() {
            // "polygenelubricants".hashCode() == Integer.MIN_VALUE
            assertEquals(Integer.MIN_VALUE, "polygenelubricants".hashCode());
            List<Integer> tokens = com.mkpro.api.protocol.ModelsAndHealthAdapter.estimateTokens(
                    "polygenelubricants GydZG_ DESIGNING WORKHOUSES");
            assertFalse(tokens.isEmpty());
            for (int tok : tokens) {
                assertTrue(tok >= 1 && tok <= 100_000, "Token ID must be in [1, 100000], got: " + tok);
            }
        }

        @Test
        @DisplayName("CommandRegistry does not throw NPE when terminal is null in headless mode")
        void commandRegistryNullTerminalSafe() {
            com.mkpro.commands.CommandRegistry reg = new com.mkpro.commands.CommandRegistry();
            reg.register(new com.mkpro.commands.Command() {
                @Override public String getName() { return "boom"; }
                @Override public String getDescription() { return "Always fails"; }
                @Override public void execute(String[] args, MkProContext context) {
                    throw new RuntimeException("boom failure");
                }
            });
            MkProContext headlessCtx = new MkProContext();
            headlessCtx.setHeadless(true);
            assertNull(headlessCtx.getTerminal());

            assertDoesNotThrow(() -> assertTrue(reg.executeCommand("/boom", headlessCtx)));
            assertDoesNotThrow(() -> assertTrue(reg.executeCommand("/nonexistent", headlessCtx)));
        }

        @Test
        @DisplayName("READ_ONLY policy blocks ShellTools, image_crop, and save_component with clear policy message and isolates EditApprovalService")
        void readOnlyEnforcementAndRollbackIsolation() throws Exception {
            TurnExecutionContext roCtx = new TurnExecutionContext("req-ro-tools", "sess-ro", ApprovalPolicy.READ_ONLY, null);
            TurnExecutionContext prev = TurnExecutionContext.attach(roCtx);
            try {
                // ShellTools.runCommand
                String shellRes = com.mkpro.tools.ShellTools.runCommand("echo hello");
                assertTrue(shellRes.contains("Blocked by API READ_ONLY policy"), "Expected READ_ONLY block, got: " + shellRes);

                // run_shell tool
                Map<String, Object> runShellRes = com.mkpro.tools.MkProTools.createRunShellTool()
                        .runAsync(Map.of("command", "echo hello"), null).blockingGet();
                assertTrue(String.valueOf(runShellRes.get("error")).contains("Blocked by API READ_ONLY policy"));

                // image_crop tool
                Map<String, Object> cropRes = com.mkpro.tools.MkProTools.createImageCropTool()
                        .runAsync(Map.of("path", "test.png", "x", 0, "y", 0, "width", 10, "height", 10), null).blockingGet();
                assertTrue(String.valueOf(cropRes.get("error")).contains("Blocked by API READ_ONLY policy"));

                // save_component tool
                Map<String, Object> saveRes = com.mkpro.tools.McpServerConnectTools.createSaveComponentTool()
                        .runAsync(Map.of("filename", "Test.java", "content", "class Test {}"), null).blockingGet();
                assertTrue(String.valueOf(saveRes.get("error")).contains("Blocked by API READ_ONLY policy"));

                // EditApprovalService.recordAppliedEdit does not pollute interactive snapshots when inside TurnExecutionContext
                EditApprovalService svc = new EditApprovalService();
                svc.recordAppliedEdit(new EditProposal("p1", "Foo.java", "old", "new"), null, true);
                assertTrue(svc.getTurnSnapshots().isEmpty(), "Interactive turn snapshots must remain isolated from API turns");
                assertTrue(roCtx.getModifiedFiles().contains("Foo.java"));
            } finally {
                TurnExecutionContext.detach(prev);
            }
        }
    }
}
