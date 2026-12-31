package com.mkpro.infra.sandbox;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.mkpro.CentralMemory;
import com.mkpro.api.engine.TurnExecutionContext;
import com.mkpro.api.security.ApprovalPolicy;
import com.mkpro.commands.impl.SandboxCommand;
import com.mkpro.core.MkProContext;
import com.mkpro.events.MkProEvent;
import com.mkpro.events.WebSocketSink;
import com.mkpro.infra.computer.DesktopBackend;
import com.mkpro.infra.computer.VmDesktopSandbox;
import com.mkpro.infra.computer.backend.DockerDesktopBackend;
import com.mkpro.infra.computer.backend.SshX11Backend;
import com.mkpro.infra.ssh.AuthType;
import com.mkpro.infra.ssh.SshSandboxConfig;
import com.mkpro.infra.ssh.SshSessionManager;
import com.mkpro.web.WebChatServer;
import org.jline.terminal.Terminal;
import org.jline.terminal.TerminalBuilder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for Multi-Sandbox Fleet Management Wave 1 (Phase 1 + Phase 2 + Phase 3).
 */
class MultiSandboxWave1Test {

    @Test
    void testSandboxTypeParse() {
        assertEquals(SandboxType.SSH_VM, SandboxType.parse(null));
        assertEquals(SandboxType.SSH_VM, SandboxType.parse("ssh"));
        assertEquals(SandboxType.SSH_VM, SandboxType.parse("ssh_vm"));
        assertEquals(SandboxType.SSH_VM, SandboxType.parse("vm"));
        assertEquals(SandboxType.DOCKER, SandboxType.parse("docker"));
        assertEquals(SandboxType.DOCKER, SandboxType.parse("container"));
        assertEquals(SandboxType.LOCAL, SandboxType.parse("local"));
        assertEquals(SandboxType.LOCAL, SandboxType.parse("host"));
    }

    @Test
    void testSandboxSecretBundleNeverLeaksInToString() {
        SandboxSecretBundle bundle = new SandboxSecretBundle(
                "SuperSecretPassword123!",
                "KeyPassphrase999!",
                "-----BEGIN OPENSSH PRIVATE KEY-----\nTOPSECRET\n-----END OPENSSH PRIVATE KEY-----"
        );
        String rendered = bundle.toString();
        assertFalse(rendered.contains("SuperSecretPassword123!"));
        assertFalse(rendered.contains("KeyPassphrase999!"));
        assertFalse(rendered.contains("TOPSECRET"));
        assertTrue(rendered.contains("hasPassword=true"));
        assertTrue(rendered.contains("hasPassphrase=true"));
        assertTrue(rendered.contains("hasPrivateKeyContent=true"));

        SandboxSecretBundle empty = SandboxSecretBundle.empty();
        assertTrue(empty.isEmpty());
        SandboxSecretBundle merged = bundle.mergeWith(new SandboxSecretBundle("NewPass!", "", ""));
        assertEquals("NewPass!", merged.password());
        assertEquals("KeyPassphrase999!", merged.passphrase());
    }

    @Test
    void testSandboxProfileIdValidationAndSanitization() {
        assertEquals("prod-vm_01.us", SandboxProfile.validateId("prod-vm_01.us"));
        assertThrows(IllegalArgumentException.class, () -> SandboxProfile.validateId(null));
        assertThrows(IllegalArgumentException.class, () -> SandboxProfile.validateId("   "));
        assertThrows(IllegalArgumentException.class, () -> SandboxProfile.validateId("../escape"));
        assertThrows(IllegalArgumentException.class, () -> SandboxProfile.validateId("bad/id"));
        assertThrows(IllegalArgumentException.class, () -> SandboxProfile.validateId("bad id"));

        assertEquals("my-vm-1", SandboxProfile.sanitizeId("my vm/1"));
        assertEquals("default", SandboxProfile.sanitizeId("   "));
    }

    @Test
    void testRegistryYamlPersistenceVaultEncryptionSecretHygieneAndLegacyMigration(@TempDir Path tempDir) throws Exception {
        Path sharedDb = tempDir.resolve("shared.db");
        Path localDb = tempDir.resolve("local.db");
        Path yamlPath = tempDir.resolve("sandboxes.yaml");

        CentralMemory cm = new CentralMemory(sharedDb, localDb);
        try {
            // Seed legacy SshSandboxConfig
            SshSandboxConfig legacy = new SshSandboxConfig("10.0.0.10", 2222, "ubuntu", "default", AuthType.PASSWORD);
            legacy.setPassword("LegacyTopSecret!");
            legacy.setAutoConnect(true);
            cm.saveSshSandboxConfig(legacy);

            SandboxRegistry registry = new SandboxRegistry(yamlPath, cm);
            registry.load();

            // Built-in local is always present
            assertTrue(registry.getProfile("local").isPresent());
            assertEquals(SandboxType.LOCAL, registry.getProfile("local").get().getType());

            // Migrate legacy default idempotently
            assertTrue(registry.migrateLegacyDefault(cm));
            assertFalse(registry.migrateLegacyDefault(cm), "Second migration call must be idempotent");

            SandboxProfile migrated = registry.getProfile("default").orElseThrow();
            assertEquals("10.0.0.10", migrated.getHost());
            assertEquals(2222, migrated.getPort());
            assertEquals("ubuntu", migrated.getUsername());
            assertTrue(migrated.isAutoConnect());
            assertEquals("vault:default", migrated.getSecretRef());

            // Secret lives encrypted in sandbox_vault, NOT in sandboxes.yaml
            SandboxSecretBundle decryptedLegacy = cm.getSandboxSecrets("default");
            assertNotNull(decryptedLegacy);
            assertEquals("LegacyTopSecret!", decryptedLegacy.password());

            // Upsert a second SSH box and a Docker box
            SandboxProfile boxA = new SandboxProfile("box-a", SandboxType.SSH_VM);
            boxA.setHost("10.0.0.21");
            boxA.setPort(22);
            boxA.setUsername("dev");
            boxA.setDefaultWorkdir("/opt/app");
            boxA.setTags(List.of("web", "staging"));
            registry.upsertProfile(boxA, SandboxSecretBundle.ofPassword("BoxASecretPwd!"));

            SandboxProfile dockerBox = new SandboxProfile("gui-docker", SandboxType.DOCKER);
            dockerBox.setDockerImage("dorowu/ubuntu-desktop-lxde-vnc");
            dockerBox.setContainerName("mkpro-gui-1");
            dockerBox.setDisplay(":98");
            dockerBox.setTags(List.of("gui", "staging"));
            registry.upsertProfile(dockerBox, null);

            // Verify raw YAML on disk NEVER contains plaintext secrets
            String yamlOnDisk = Files.readString(yamlPath, StandardCharsets.UTF_8);
            assertFalse(yamlOnDisk.contains("LegacyTopSecret!"));
            assertFalse(yamlOnDisk.contains("BoxASecretPwd!"));
            assertTrue(yamlOnDisk.contains("box-a"));
            assertTrue(yamlOnDisk.contains("gui-docker"));

            // Secret-hygiene guard rejects raw password keys and PEM headers
            assertThrows(SecurityException.class, () ->
                    SandboxRegistry.assertNoPlaintextSecrets("sandboxes:\n  - id: x\n    password: secret\n"));
            assertThrows(SecurityException.class, () ->
                    SandboxRegistry.assertNoPlaintextSecrets("notes: \"-----BEGIN RSA PRIVATE KEY-----\""));

            // Reload from disk in a brand-new SandboxRegistry instance
            SandboxRegistry reloaded = new SandboxRegistry(yamlPath, cm);
            reloaded.load();
            assertEquals(4, reloaded.listProfiles().size()); // default, box-a, gui-docker, built-in local
            assertEquals(2, reloaded.findByTag("staging").size());
            assertEquals("/opt/app", reloaded.getProfile("box-a").orElseThrow().getDefaultWorkdir());
            assertEquals("BoxASecretPwd!", cm.getSandboxSecrets("box-a").password());

            // Remove profile purges vault secrets
            assertTrue(reloaded.removeProfile("box-a"));
            assertTrue(reloaded.getProfile("box-a").isEmpty());
            assertNull(cm.getSandboxSecrets("box-a"));

            // Built-in local cannot be permanently removed
            assertFalse(reloaded.removeProfile("local"));
            assertTrue(reloaded.getProfile("local").isPresent());
        } finally {
            cm.close();
            System.gc(); // Suggest GC to release file handles
            try { Thread.sleep(500); } catch (InterruptedException ignored) {}
        }
    }

    @Test
    void testSandboxManagerResolutionBackendPoolIsolationAndSelector(@TempDir Path tempDir) throws Exception {
        Path yamlPath = tempDir.resolve("sandboxes.yaml");
        SandboxRegistry registry = new SandboxRegistry(yamlPath, null);
        DesktopBackendPool pool = new DesktopBackendPool();
        SandboxManager manager = new SandboxManager(registry, pool, new SshSessionManager(), null);

        SandboxProfile boxA = new SandboxProfile("box-a", SandboxType.SSH_VM);
        boxA.setHost("10.1.1.1");
        boxA.setUsername("alice");
        boxA.setDisplay(":99");
        boxA.setTags(List.of("backend"));
        registry.upsertProfile(boxA, null);

        SandboxProfile boxB = new SandboxProfile("box-b", SandboxType.DOCKER);
        boxB.setContainerName("mkpro-box-b");
        boxB.setDisplay(":97");
        boxB.setTags(List.of("backend", "gpu"));
        registry.upsertProfile(boxB, null);

        // Precedence: explicit > TurnExecutionContext > activeSandboxId > "default"
        assertEquals("default", manager.resolveSandboxId(null));
        manager.setActiveSandboxId("box-a");
        assertEquals("box-a", manager.resolveSandboxId(null));
        assertEquals("explicit-id", manager.resolveSandboxId("explicit-id"));

        TurnExecutionContext turnCtx = new TurnExecutionContext("req-sb", "sess-sb", ApprovalPolicy.AUTO_APPROVE, null);
        turnCtx.setSandboxId("box-b");
        TurnExecutionContext prev = TurnExecutionContext.attach(turnCtx);
        try {
            assertEquals("box-b", manager.resolveSandboxId(null));
            assertEquals("override", manager.resolveSandboxId("override"));
        } finally {
            TurnExecutionContext.detach(prev);
        }

        // Per-sandbox runtime isolation: independent backends, locks, and state
        SandboxRuntime rtA = manager.getOrCreateRuntime("box-a");
        SandboxRuntime rtB = manager.getOrCreateRuntime("box-b");
        assertNotSame(rtA, rtB);
        assertNotSame(rtA.getLock(), rtB.getLock());
        assertNotSame(rtA.getState(), rtB.getState());

        DesktopBackend backendA = rtA.getBackend();
        DesktopBackend backendB = rtB.getBackend();
        assertInstanceOf(SshX11Backend.class, backendA);
        assertInstanceOf(DockerDesktopBackend.class, backendB);
        assertEquals("box-a", ((SshX11Backend) backendA).getAlias());
        assertEquals("mkpro-box-b", ((DockerDesktopBackend) backendB).getContainerName());
        assertEquals(":97", ((DockerDesktopBackend) backendB).getDisplay());

        // Selector resolution
        assertEquals(List.of("box-a", "box-b"), manager.resolveSelector("tag:backend"));
        assertEquals(List.of("box-b"), manager.resolveSelector("tag:gpu"));
        assertEquals(List.of("box-a", "box-b"), manager.resolveSelector("box-a, box-b"));
        assertTrue(manager.resolveSelector("all").containsAll(List.of("box-a", "box-b", "local")));

        // Workdir wrapping helper
        assertEquals("cd '/opt/my app' && ls -la", SandboxManager.applyUnixWorkdir("/opt/my app", "ls -la"));
        assertEquals("ls -la", SandboxManager.applyUnixWorkdir("", "ls -la"));

        // Health check for built-in local
        SandboxHealth localHealth = manager.checkHealth("local");
        assertEquals("local", localHealth.sandboxId());
        assertEquals(SandboxType.LOCAL, localHealth.type());
        assertTrue(localHealth.connected());
        assertTrue(localHealth.reachable());
    }

    @Test
    void testVmDesktopSandboxPerSandboxFramesAndWebSocketSinkSandboxId() {
        VmDesktopSandbox sandbox = VmDesktopSandbox.getInstance();
        sandbox.setLastFrame("box-alpha", "QUxQSEE=", "/tmp/alpha.png", "click_alpha");
        sandbox.setLastFrame("box-beta", "QkVUQQ==", "/tmp/beta.png", "click_beta");

        assertEquals("QUxQSEE=", sandbox.getLastFrameBase64("box-alpha"));
        assertEquals("QkVUQQ==", sandbox.getLastFrameBase64("box-beta"));

        Map<String, Object> statusAlpha = sandbox.getStatus("box-alpha");
        assertEquals("box-alpha", statusAlpha.get("sandbox_id"));
        assertEquals("click_alpha", statusAlpha.get("lastAction"));
        assertNotNull(statusAlpha.get("active_sandbox"));

        List<ObjectNode> captured = new ArrayList<>();
        WebChatServer stubServer = new WebChatServer(18081) {
            @Override
            public void broadcast(ObjectNode message) {
                captured.add(message);
            }
        };
        WebSocketSink sink = new WebSocketSink(stubServer);
        sink.onEvent(MkProEvent.computerFrame("box-beta", "vm", "ssh_x11", "/tmp/beta.png", "click_beta", 1280, 800, 1.5));

        assertEquals(1, captured.size());
        ObjectNode msg = captured.get(0);
        assertEquals("computer_frame", msg.path("type").asText());
        assertEquals("box-beta", msg.path("sandbox_id").asText());
        assertEquals("QkVUQQ==", msg.path("frame_base64").asText());
    }

    @Test
    void testSandboxCommandCliSubcommands(@TempDir Path tempDir) throws Exception {
        Path yamlPath = tempDir.resolve("sandboxes.yaml");
        SandboxRegistry registry = new SandboxRegistry(yamlPath, null);
        SandboxManager manager = new SandboxManager(registry, new DesktopBackendPool(), new SshSessionManager(), null);
        SandboxCommand cmd = new SandboxCommand(manager);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (Terminal terminal = TerminalBuilder.builder()
                .streams(new ByteArrayInputStream(new byte[0]), out)
                .dumb(true)
                .build()) {
            MkProContext ctx = new MkProContext();
            ctx.setTerminal(terminal);

            cmd.execute(new String[]{"add", "ssh", "edge-1", "192.168.1.50", "ops", "--port", "2200", "--tags", "edge,prod", "--workdir", "/srv/app"}, ctx);
            cmd.execute(new String[]{"add", "docker", "dk-1", "--container", "mkpro-dk1", "--display", ":95", "--tags", "gui"}, ctx);
            cmd.execute(new String[]{"use", "edge-1"}, ctx);
            cmd.execute(new String[]{"list"}, ctx);
            cmd.execute(new String[]{"health", "local"}, ctx);
            cmd.execute(new String[]{"remove", "dk-1"}, ctx);

            terminal.writer().flush();
        }

        String text = out.toString(StandardCharsets.UTF_8);
        assertTrue(text.contains("Saved SSH sandbox 'edge-1'"));
        assertTrue(text.contains("Saved Docker sandbox 'dk-1'"));
        assertTrue(text.contains("Active default sandbox switched to 'edge-1'"));
        assertTrue(text.contains("Managed Sandboxes"));
        assertTrue(text.contains("Sandbox Health Report"));
        assertTrue(text.contains("Removed sandbox 'dk-1'"));
        assertEquals("edge-1", manager.getActiveSandboxId());
        assertTrue(registry.getProfile("dk-1").isEmpty());
        assertTrue(registry.getProfile("edge-1").isPresent());
    }
}
