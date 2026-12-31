package com.mkpro.infra.sandbox;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.adk.tools.BaseTool;
import com.google.genai.types.Part;
import com.mkpro.CentralMemory;
import com.mkpro.agents.AgentManager;
import com.mkpro.agents.ToolRegistry;
import com.mkpro.api.engine.TurnExecutionContext;
import com.mkpro.api.model.CanonicalDtos;
import com.mkpro.api.security.ApprovalPolicy;
import com.mkpro.infra.computer.VmDesktopSandbox;
import com.mkpro.infra.ssh.SshSessionManager;
import com.mkpro.models.AgentDefinition;
import com.mkpro.tools.SandboxTools;
import com.mkpro.web.WebChatServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit & integration tests for Multi-Sandbox Fleet Management Wave 2 (Phase 4 + Phase 5).
 */
class MultiSandboxWave2Test {

    private static final ObjectMapper mapper = new ObjectMapper();

    @Test
    @SuppressWarnings("unchecked")
    void testSandboxToolsAndToolRegistryResolution(@TempDir Path tempDir) throws Exception {
        Path yamlPath = tempDir.resolve("sandboxes.yaml");
        SandboxRegistry registry = new SandboxRegistry(yamlPath, null);
        SandboxManager manager = new SandboxManager(registry, new DesktopBackendPool(), new SshSessionManager(), null);

        SandboxProfile vm1 = new SandboxProfile("qa-vm", SandboxType.SSH_VM);
        vm1.setHost("10.10.0.5");
        vm1.setPort(22);
        vm1.setUsername("tester");
        vm1.setTags(List.of("qa", "linux"));
        registry.upsertProfile(vm1, null);

        SandboxProfile dk1 = new SandboxProfile("qa-docker", SandboxType.DOCKER);
        dk1.setDockerImage("dorowu/ubuntu-desktop-lxde-vnc");
        dk1.setContainerName("mkpro-qa-dk");
        dk1.setTags(List.of("qa", "gui"));
        registry.upsertProfile(dk1, null);

        // sandbox_list
        BaseTool listTool = SandboxTools.createListTool(manager);
        Map<String, Object> listRes = listTool.runAsync(Map.of(), null).blockingGet();
        assertEquals("ok", listRes.get("status"));
        assertEquals("default", listRes.get("active_sandbox"));
        List<Map<String, Object>> sandboxes = (List<Map<String, Object>>) listRes.get("sandboxes");
        assertEquals(3, sandboxes.size()); // qa-vm, qa-docker, built-in local

        // sandbox_use
        BaseTool useTool = SandboxTools.createUseTool(manager);
        Map<String, Object> useRes = useTool.runAsync(Map.of("sandbox", "qa-vm"), null).blockingGet();
        assertEquals("ok", useRes.get("status"));
        assertEquals("qa-vm", useRes.get("active_sandbox"));
        assertEquals("qa-vm", manager.getActiveSandboxId());

        // Unknown sandbox_use returns error
        Map<String, Object> badUse = useTool.runAsync(Map.of("sandbox", "nonexistent"), null).blockingGet();
        assertEquals("error", badUse.get("status"));

        // sandbox_health (single & all)
        BaseTool healthTool = SandboxTools.createHealthTool(manager);
        Map<String, Object> localHealth = healthTool.runAsync(Map.of("sandbox", "local"), null).blockingGet();
        assertEquals("ok", localHealth.get("status"));
        Map<String, Object> hMap = (Map<String, Object>) localHealth.get("health");
        assertEquals("local", hMap.get("sandbox_id"));
        assertEquals(true, hMap.get("reachable"));

        Map<String, Object> allHealth = healthTool.runAsync(Map.of(), null).blockingGet();
        assertEquals("ok", allHealth.get("status"));
        assertEquals(3, ((Number) allHealth.get("count")).intValue());

        // sandbox_exec on local works in AUTO_APPROVE
        BaseTool execTool = SandboxTools.createExecTool(manager);
        Map<String, Object> execRes = execTool.runAsync(
                Map.of("target", "local", "command", "echo MKPRO_WAVE2_OK", "timeout_seconds", 10),
                null
        ).blockingGet();
        assertEquals("ok", execRes.get("status"));
        assertEquals(0, ((Number) execRes.get("exit_code")).intValue());
        assertTrue(String.valueOf(execRes.get("stdout")).contains("MKPRO_WAVE2_OK"));

        // sandbox_exec MUST be blocked when TurnExecutionContext has READ_ONLY ApprovalPolicy
        TurnExecutionContext roCtx = new TurnExecutionContext("req-ro", "sess-ro", ApprovalPolicy.READ_ONLY, null);
        TurnExecutionContext prev = TurnExecutionContext.attach(roCtx);
        try {
            Map<String, Object> blocked = execTool.runAsync(
                    Map.of("target", "local", "command", "echo SHOULD_NOT_RUN"),
                    null
            ).blockingGet();
            assertEquals("blocked", blocked.get("status"));
            assertTrue(String.valueOf(blocked.get("error")).contains("READ_ONLY"));
        } finally {
            TurnExecutionContext.detach(prev);
        }

        // AgentManager available sandboxes context block
        String ctxBlock = AgentManager.buildAvailableSandboxesContext(manager);
        assertTrue(ctxBlock.contains("AVAILABLE SANDBOXES"));
        assertTrue(ctxBlock.contains("qa-vm [active]"));
        assertTrue(ctxBlock.contains("qa-docker"));

        // AgentDefinition optional sandbox field
        AgentDefinition def = new AgentDefinition("Tester", "QA", "Run tests");
        def.setSandbox("qa-vm");
        assertEquals("qa-vm", def.getSandbox());

        // ToolRegistry resolution for suite aliases & individual tools
        ToolRegistry toolRegistry = new ToolRegistry(null, null);
        List<BaseTool> fromSuite = toolRegistry.resolve(List.of("sandbox_tools"));
        List<BaseTool> fromShortAlias = toolRegistry.resolve(List.of("sandbox"));
        assertEquals(6, fromSuite.size());
        assertEquals(6, fromShortAlias.size());

        Set<String> expectedNames = Set.of(
                "sandbox_list", "sandbox_connect", "sandbox_disconnect",
                "sandbox_use", "sandbox_exec", "sandbox_health"
        );
        Set<String> resolvedNames = new HashSet<>();
        for (BaseTool t : fromSuite) {
            resolvedNames.add(t.name());
            List<BaseTool> single = toolRegistry.resolve(List.of(t.name()));
            assertEquals(1, single.size());
            assertEquals(t.name(), single.get(0).name());
        }
        assertEquals(expectedNames, resolvedNames);

        // Verify SshTools & ComputerUseTools expose 'sandbox' parameter in declarations
        List<BaseTool> sshSuite = toolRegistry.resolve(List.of("ssh"));
        for (BaseTool t : sshSuite) {
            if (!"ssh_status".equals(t.name())) {
                assertTrue(t.declaration().orElseThrow().parameters().orElseThrow().properties().orElseThrow().containsKey("sandbox"),
                        "Expected 'sandbox' parameter on " + t.name());
            }
        }
        List<BaseTool> computerSuite = toolRegistry.resolve(List.of("computer_use"));
        for (BaseTool t : computerSuite) {
            assertTrue(t.declaration().orElseThrow().parameters().orElseThrow().properties().orElseThrow().containsKey("sandbox"),
                    "Expected 'sandbox' parameter on " + t.name());
        }
    }

    @Test
    void testTurnExecutionContextForkForSubAgentIsolationAcrossConcurrentThreads() throws Exception {
        List<CanonicalDtos.TurnStreamEvent> emittedEvents = new CopyOnWriteArrayList<>();
        TurnExecutionContext parent = new TurnExecutionContext(
                "req-parallel-1", "sess-parallel-1", ApprovalPolicy.READ_ONLY, emittedEvents::add
        );
        parent.setSandboxId("parent-box");
        parent.enqueueInLoopMediaPart(Part.fromText("parent-frame"));

        CountDownLatch bothReady = new CountDownLatch(2);
        CountDownLatch proceed = new CountDownLatch(1);

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<Map<String, Object>> futA = pool.submit(() -> {
                TurnExecutionContext childA = parent.forkForSubAgent("box-a");
                TurnExecutionContext prev = TurnExecutionContext.attach(childA);
                try {
                    TurnExecutionContext cur = TurnExecutionContext.current();
                    cur.enqueueInLoopMediaPart(Part.fromText("box-a-frame-1"));
                    cur.enqueueInLoopMediaPart(Part.fromText("box-a-frame-2"));
                    cur.addUsage(100, 50, 150);
                    cur.emitLiveEvent(CanonicalDtos.TurnStreamEvent.reasoningDelta("from-a"));
                    bothReady.countDown();
                    assertTrue(proceed.await(5, TimeUnit.SECONDS));

                    return Map.of(
                            "requestId", cur.getRequestId(),
                            "policy", cur.getApprovalPolicy(),
                            "sandboxId", cur.getSandboxId(),
                            "frames", cur.snapshotInLoopMediaParts().stream()
                                    .map(p -> p.text().orElse(""))
                                    .toList()
                    );
                } finally {
                    TurnExecutionContext.detach(prev);
                }
            });

            Future<Map<String, Object>> futB = pool.submit(() -> {
                TurnExecutionContext childB = parent.forkForSubAgent("box-b");
                TurnExecutionContext prev = TurnExecutionContext.attach(childB);
                try {
                    TurnExecutionContext cur = TurnExecutionContext.current();
                    cur.enqueueInLoopMediaPart(Part.fromText("box-b-frame-1"));
                    cur.addUsage(200, 80, 280);
                    cur.emitLiveEvent(CanonicalDtos.TurnStreamEvent.reasoningDelta("from-b"));
                    bothReady.countDown();
                    assertTrue(proceed.await(5, TimeUnit.SECONDS));

                    return Map.of(
                            "requestId", cur.getRequestId(),
                            "policy", cur.getApprovalPolicy(),
                            "sandboxId", cur.getSandboxId(),
                            "frames", cur.snapshotInLoopMediaParts().stream()
                                    .map(p -> p.text().orElse(""))
                                    .toList()
                    );
                } finally {
                    TurnExecutionContext.detach(prev);
                }
            });

            assertTrue(bothReady.await(5, TimeUnit.SECONDS));
            proceed.countDown();

            Map<String, Object> resA = futA.get(5, TimeUnit.SECONDS);
            Map<String, Object> resB = futB.get(5, TimeUnit.SECONDS);

            // Isolated sandboxId per parallel sub-agent
            assertEquals("box-a", resA.get("sandboxId"));
            assertEquals("box-b", resB.get("sandboxId"));
            assertEquals("parent-box", parent.getSandboxId());

            // Isolated inLoopMediaParts sliding windows (zero cross-contamination)
            assertEquals(List.of("box-a-frame-1", "box-a-frame-2"), resA.get("frames"));
            assertEquals(List.of("box-b-frame-1"), resB.get("frames"));
            assertEquals(List.of("parent-frame"),
                    parent.snapshotInLoopMediaParts().stream().map(p -> p.text().orElse("")).toList());

            // Shared requestId, ApprovalPolicy, UsageRollup, liveEventSink, and cancelled state
            assertEquals("req-parallel-1", resA.get("requestId"));
            assertEquals("req-parallel-1", resB.get("requestId"));
            assertEquals(ApprovalPolicy.READ_ONLY, resA.get("policy"));
            assertEquals(ApprovalPolicy.READ_ONLY, resB.get("policy"));

            CanonicalDtos.UsageRollup usage = parent.snapshotUsage();
            assertEquals(300L, usage.promptTokens());
            assertEquals(130L, usage.completionTokens());
            assertEquals(430L, usage.totalTokens());
            assertEquals(2, emittedEvents.size());

            TurnExecutionContext childC = parent.forkForSubAgent("box-c");
            parent.cancel();
            assertTrue(childC.isCancelled());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void testRestApiSandboxesCrudSecretHygieneOriginProtectionAndComputerStatus(@TempDir Path tempDir) throws Exception {
        Path sharedDb = tempDir.resolve("shared.db");
        Path localDb = tempDir.resolve("local.db");
        Path yamlPath = tempDir.resolve("sandboxes.yaml");

        int httpPort = findConsecutiveFreePort();

        CentralMemory cm = new CentralMemory(sharedDb, localDb);
        SandboxRegistry registry = new SandboxRegistry(yamlPath, cm);
        SandboxManager sbManager = new SandboxManager(registry, new DesktopBackendPool(), new SshSessionManager(), cm);
        WebChatServer server = new WebChatServer(httpPort);
        server.setCentralMemory(cm);
        server.setSandboxManager(sbManager);
        server.start();

        HttpClient client = HttpClient.newHttpClient();
        String baseUrl = "http://127.0.0.1:" + httpPort;
        String csrf = server.getCsrfToken();

        try {
            // 1. POST /api/sandboxes — upsert SSH_VM with secret password
            String sshBody = mapper.writeValueAsString(Map.ofEntries(
                    Map.entry("id", "stage-vm"),
                    Map.entry("name", "Staging VM"),
                    Map.entry("type", "SSH_VM"),
                    Map.entry("host", "10.20.30.40"),
                    Map.entry("port", 2222),
                    Map.entry("username", "deploy"),
                    Map.entry("authType", "PASSWORD"),
                    Map.entry("password", "TopSecretVaultPwd999!"),
                    Map.entry("display", ":99"),
                    Map.entry("defaultWorkdir", "/srv/app"),
                    Map.entry("tags", List.of("staging", "api"))
            ));
            HttpResponse<String> createSsh = client.send(
                    HttpRequest.newBuilder(URI.create(baseUrl + "/api/sandboxes"))
                            .header("Content-Type", "application/json")
                            .header("X-MkPro-CSRF-Token", csrf)
                            .POST(HttpRequest.BodyPublishers.ofString(sshBody))
                            .build(),
                    HttpResponse.BodyHandlers.ofString()
            );
            assertEquals(200, createSsh.statusCode(), createSsh.body());
            assertFalse(createSsh.body().contains("TopSecretVaultPwd999!"), "Secret must NEVER be echoed in POST response");
            JsonNode sshJson = mapper.readTree(createSsh.body());
            assertTrue(sshJson.path("sandbox").path("has_secret").asBoolean());

            // Verify secret was encrypted & stored in sandbox_vault
            SandboxSecretBundle stored = cm.getSandboxSecrets("stage-vm");
            assertNotNull(stored);
            assertEquals("TopSecretVaultPwd999!", stored.password());

            // 2. POST /api/sandboxes — upsert DOCKER sandbox
            String dockerBody = mapper.writeValueAsString(Map.of(
                    "id", "gui-dk",
                    "type", "DOCKER",
                    "dockerImage", "dorowu/ubuntu-desktop-lxde-vnc",
                    "containerName", "mkpro-gui-dk",
                    "display", ":96",
                    "tags", "gui,qa"
            ));
            HttpResponse<String> createDocker = client.send(
                    HttpRequest.newBuilder(URI.create(baseUrl + "/api/sandboxes"))
                            .header("Content-Type", "application/json")
                            .header("X-MkPro-CSRF-Token", csrf)
                            .POST(HttpRequest.BodyPublishers.ofString(dockerBody))
                            .build(),
                    HttpResponse.BodyHandlers.ofString()
            );
            assertEquals(200, createDocker.statusCode(), createDocker.body());
            assertEquals("DOCKER", mapper.readTree(createDocker.body()).path("sandbox").path("type").asText());

            // 3. GET /api/sandboxes — verify list & secret non-leakage
            HttpResponse<String> listResp = client.send(
                    HttpRequest.newBuilder(URI.create(baseUrl + "/api/sandboxes")).GET().build(),
                    HttpResponse.BodyHandlers.ofString()
            );
            assertEquals(200, listResp.statusCode());
            assertFalse(listResp.body().contains("TopSecretVaultPwd999!"), "GET /api/sandboxes must NEVER leak secrets");
            JsonNode listJson = mapper.readTree(listResp.body());
            assertEquals(3, listJson.path("sandboxes").size()); // stage-vm, gui-dk, built-in local
            boolean foundStageVm = false;
            for (JsonNode sb : listJson.path("sandboxes")) {
                if ("stage-vm".equals(sb.path("id").asText())) {
                    foundStageVm = true;
                    assertTrue(sb.path("has_secret").asBoolean());
                    assertFalse(sb.has("password"));
                    assertFalse(sb.has("passphrase"));
                    assertFalse(sb.has("privateKeyContent"));
                }
            }
            assertTrue(foundStageVm);

            // 4. POST /api/sandboxes/stage-vm/use — switch active sandbox
            HttpResponse<String> useResp = client.send(
                    HttpRequest.newBuilder(URI.create(baseUrl + "/api/sandboxes/stage-vm/use"))
                            .header("X-MkPro-CSRF-Token", csrf)
                            .POST(HttpRequest.BodyPublishers.noBody())
                            .build(),
                    HttpResponse.BodyHandlers.ofString()
            );
            assertEquals(200, useResp.statusCode(), useResp.body());
            assertEquals("stage-vm", mapper.readTree(useResp.body()).path("active_sandbox").asText());
            assertEquals("stage-vm", sbManager.getActiveSandboxId());

            // 5. DELETE /api/sandboxes/local -> MUST return HTTP 400
            HttpResponse<String> delLocal = client.send(
                    HttpRequest.newBuilder(URI.create(baseUrl + "/api/sandboxes/local"))
                            .header("X-MkPro-CSRF-Token", csrf)
                            .DELETE()
                            .build(),
                    HttpResponse.BodyHandlers.ofString()
            );
            assertEquals(400, delLocal.statusCode(), delLocal.body());

            // 6. Cross-site Origin on /api/sandboxes -> MUST return HTTP 403
            HttpResponse<String> crossSitePost = client.send(
                    HttpRequest.newBuilder(URI.create(baseUrl + "/api/sandboxes/gui-dk/use"))
                            .header("Origin", "https://evil.example.com")
                            .header("X-MkPro-CSRF-Token", csrf)
                            .POST(HttpRequest.BodyPublishers.noBody())
                            .build(),
                    HttpResponse.BodyHandlers.ofString()
            );
            assertEquals(403, crossSitePost.statusCode(), crossSitePost.body());

            // 7. DELETE /api/sandboxes/gui-dk -> HTTP 200
            HttpResponse<String> delDocker = client.send(
                    HttpRequest.newBuilder(URI.create(baseUrl + "/api/sandboxes/gui-dk"))
                            .header("X-MkPro-CSRF-Token", csrf)
                            .DELETE()
                            .build(),
                    HttpResponse.BodyHandlers.ofString()
            );
            assertEquals(200, delDocker.statusCode(), delDocker.body());
            assertTrue(registry.getProfile("gui-dk").isEmpty());

            // 8. GET /api/computer/status?sandbox=box-status-test -> resolves sandbox_id & per-sandbox frame
            VmDesktopSandbox.getInstance().setLastFrame("box-status-test", "V0FWRTI=", "/tmp/wave2.png", "wave2_click");
            HttpResponse<String> compStatus = client.send(
                    HttpRequest.newBuilder(URI.create(baseUrl + "/api/computer/status?sandbox=box-status-test"))
                            .GET()
                            .build(),
                    HttpResponse.BodyHandlers.ofString()
            );
            assertEquals(200, compStatus.statusCode(), compStatus.body());
            JsonNode compJson = mapper.readTree(compStatus.body());
            assertEquals("box-status-test", compJson.path("sandbox_id").asText());
            assertEquals("V0FWRTI=", compJson.path("lastFrameBase64").asText());
            assertEquals("wave2_click", compJson.path("lastAction").asText());
        } finally {
            server.stop();
            cm.close();
            System.gc();
            try { Thread.sleep(500); } catch (InterruptedException ignored) {}
        }
    }

    private static int findConsecutiveFreePort() throws Exception {
        for (int attempt = 0; attempt < 25; attempt++) {
            int candidate;
            try (ServerSocket s1 = new ServerSocket(0)) {
                candidate = s1.getLocalPort();
            }
            if (candidate >= 65534) continue;
            try (ServerSocket s1 = new ServerSocket(candidate);
                 ServerSocket s2 = new ServerSocket(candidate + 1)) {
                return candidate;
            } catch (Exception ignored) {
                // Retry with next ephemeral port
            }
        }
        throw new IllegalStateException("Could not allocate two consecutive free TCP ports");
    }
}
