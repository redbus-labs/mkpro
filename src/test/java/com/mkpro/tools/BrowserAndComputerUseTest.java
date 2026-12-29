package com.mkpro.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.google.adk.models.LlmRequest;
import com.google.adk.tools.BaseTool;
import com.google.genai.types.Blob;
import com.google.genai.types.Content;
import com.google.genai.types.FunctionDeclaration;
import com.google.genai.types.Part;
import com.mkpro.agents.AgentManager;
import com.mkpro.agents.ToolRegistry;
import com.mkpro.api.engine.ClientYieldToolBridge;
import com.mkpro.api.engine.TurnExecutionContext;
import com.mkpro.api.model.CanonicalDtos;
import com.mkpro.api.protocol.ComputerUseProtocolBridge;
import com.mkpro.api.security.ApprovalPolicy;
import com.mkpro.events.ComputerApprovalService;
import com.mkpro.events.MkProEvent;
import com.mkpro.infra.computer.*;
import com.mkpro.infra.computer.ScreenGridAnnotator.SomElement;
import com.mkpro.infra.computer.backend.DockerDesktopBackend;
import com.mkpro.infra.computer.backend.LocalDesktopBackend;
import com.mkpro.infra.computer.backend.X11CommandBuilder;
import com.mkpro.infra.computer.macro.ComputerMacro;
import com.mkpro.infra.computer.macro.MacroRecorderReplayer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.awt.*;
import java.awt.image.BufferedImage;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for ScreenGridAnnotator, VmDesktopSandbox, ComputerUseTools, BrowserUseTools, and ToolRegistry.
 */
public class BrowserAndComputerUseTest {

    // =========================================================================
    // 1. ScreenGridAnnotator Tests
    // =========================================================================

    @Test
    void testCoordinateNormalizationAndClamping() {
        assertEquals(0, ScreenGridAnnotator.normToPixelX(0, 1280));
        assertEquals(640, ScreenGridAnnotator.normToPixelX(500, 1280));
        assertEquals(1280, ScreenGridAnnotator.normToPixelX(1000, 1280));

        assertEquals(0, ScreenGridAnnotator.normToPixelY(0, 800));
        assertEquals(400, ScreenGridAnnotator.normToPixelY(500, 800));
        assertEquals(800, ScreenGridAnnotator.normToPixelY(1000, 800));

        // Clamping out-of-range inputs
        assertEquals(0, ScreenGridAnnotator.normToPixelX(-150, 1280));
        assertEquals(1280, ScreenGridAnnotator.normToPixelX(1500, 1280));
        assertEquals(0, ScreenGridAnnotator.normToPixelY(-50, 800));
        assertEquals(800, ScreenGridAnnotator.normToPixelY(2000, 800));

        // Inverse pixel-to-normalized conversion
        assertEquals(500, ScreenGridAnnotator.pixelToNormX(640, 1280));
        assertEquals(500, ScreenGridAnnotator.pixelToNormY(400, 800));
        assertEquals(0, ScreenGridAnnotator.pixelToNormX(-10, 1280));
        assertEquals(1000, ScreenGridAnnotator.pixelToNormX(1400, 1280));
    }

    @Test
    void testAnnotateWithGridAndCrosshair() {
        BufferedImage raw = new BufferedImage(400, 300, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = raw.createGraphics();
        g.setColor(Color.DARK_GRAY);
        g.fillRect(0, 0, 400, 300);
        g.dispose();

        BufferedImage annotated = ScreenGridAnnotator.annotateWithGridAndCrosshair(
                raw, 500, 500, "click(500,500)", true
        );
        assertNotNull(annotated);
        assertEquals(400, annotated.getWidth());
        assertEquals(300, annotated.getHeight());

        // Center pixel (200, 150) should be modified by the red target crosshair
        int centerRgb = annotated.getRGB(200, 150);
        assertNotEquals(raw.getRGB(200, 150), centerRgb);
        Color centerColor = new Color(centerRgb, true);
        assertTrue(centerColor.getRed() > 200, "Target crosshair center should have high red component");
    }

    @Test
    void testAnnotateWithSomBadges() {
        BufferedImage raw = new BufferedImage(400, 300, BufferedImage.TYPE_INT_RGB);
        List<SomElement> elements = List.of(
                new SomElement(1, "button", "button", "Submit", 50, 60, 100, 32),
                new SomElement(2, "a", "link", "Learn More", 200, 120, 120, 24)
        );

        BufferedImage annotated = ScreenGridAnnotator.annotateWithSomBadges(raw, elements);
        assertNotNull(annotated);
        assertEquals(400, annotated.getWidth());
        assertEquals(300, annotated.getHeight());

        // Bounding box border at (50, 60) should be colored
        assertNotEquals(raw.getRGB(50, 60), annotated.getRGB(50, 60));
    }

    // =========================================================================
    // 2. VmDesktopSandbox Command Builder & State Tests
    // =========================================================================

    @Test
    void testBuildClickCommand() {
        String singleClick = VmDesktopSandbox.buildClickCommand(":99", 640, 400, 1, false);
        assertTrue(singleClick.contains(".local/mkpro_gui/usr/bin"));
        assertTrue(singleClick.endsWith("DISPLAY=:99 xdotool mousemove --sync 640 400 click 1"));

        String doubleClick = VmDesktopSandbox.buildClickCommand(":99", 320, 200, 1, true);
        assertTrue(doubleClick.endsWith("DISPLAY=:99 xdotool mousemove --sync 320 200 click --repeat 2 --delay 80 1"));

        String rightClick = VmDesktopSandbox.buildClickCommand(":99", 100, 150, 3, false);
        assertTrue(rightClick.endsWith("DISPLAY=:99 xdotool mousemove --sync 100 150 click 3"));

        // Sanitize invalid display injection attempt
        String sanitized = VmDesktopSandbox.buildClickCommand(":99; rm -rf /", 10, 20, 1, false);
        assertTrue(sanitized.contains("DISPLAY=:99 "));
        assertFalse(sanitized.contains("rm -rf"));
    }

    @Test
    void testBuildMoveOrDragCommand() {
        String moveCmd = VmDesktopSandbox.buildMoveOrDragCommand(":99", 100, 100, 500, 600, false);
        assertTrue(moveCmd.endsWith("DISPLAY=:99 xdotool mousemove --sync 500 600"));

        String dragCmd = VmDesktopSandbox.buildMoveOrDragCommand(":99", 100, 100, 500, 600, true);
        assertTrue(dragCmd.contains("mousemove --sync 100 100 mousedown 1"));
        assertTrue(dragCmd.contains("mousemove --sync 500 600"));
        assertTrue(dragCmd.contains("mouseup 1"));
    }

    @Test
    void testBuildTypeCommand() {
        String text = "https://example.com/search?q=mkpro&lang=en";
        String expectedB64 = Base64.getEncoder().encodeToString(text.getBytes(StandardCharsets.UTF_8));

        String cmdWithEnter = VmDesktopSandbox.buildTypeCommand(":99", text, true);
        assertTrue(cmdWithEnter.contains(".local/mkpro_gui/usr/bin"));
        assertTrue(cmdWithEnter.contains(expectedB64));
        assertTrue(cmdWithEnter.contains("xclip -selection clipboard"));
        assertTrue(cmdWithEnter.contains("xdotool key Return"));

        String cmdNoEnter = VmDesktopSandbox.buildTypeCommand(":99", text, false);
        assertFalse(cmdNoEnter.contains("xdotool key Return"));
    }

    @Test
    void testBuildKeyCommand() {
        String enterCmd = VmDesktopSandbox.buildKeyCommand(":99", "enter");
        assertTrue(enterCmd.endsWith("DISPLAY=:99 xdotool key --clearmodifiers 'Return'"));

        String shortcutCmd = VmDesktopSandbox.buildKeyCommand(":99", "ctrl+l");
        assertTrue(shortcutCmd.endsWith("DISPLAY=:99 xdotool key --clearmodifiers 'ctrl+l'"));

        String altF4Cmd = VmDesktopSandbox.buildKeyCommand(":99", "alt+F4");
        assertTrue(altF4Cmd.endsWith("DISPLAY=:99 xdotool key --clearmodifiers 'alt+F4'"));
    }

    @Test
    void testBuildScrollCommand() {
        String scrollDown = VmDesktopSandbox.buildScrollCommand(":99", 640, 400, "down", 5);
        assertTrue(scrollDown.endsWith("DISPLAY=:99 xdotool mousemove --sync 640 400 click --repeat 5 --delay 40 5"));

        String scrollUp = VmDesktopSandbox.buildScrollCommand(":99", 640, 400, "up", 3);
        assertTrue(scrollUp.endsWith("DISPLAY=:99 xdotool mousemove --sync 640 400 click --repeat 3 --delay 40 4"));
    }

    @Test
    void testVmDesktopSandboxStatusAndModeSwitching() {
        VmDesktopSandbox sandbox = VmDesktopSandbox.getInstance();
        String originalMode = sandbox.getMode();
        try {
            sandbox.setMode("local");
            assertEquals("local", sandbox.getMode());

            sandbox.setMode("vm");
            assertEquals("vm", sandbox.getMode());

            sandbox.setLastFrame("dGVzdA==", "/tmp/test.png", "unit_test_action");
            Map<String, Object> status = sandbox.getStatus("default");
            assertNotNull(status);
            assertEquals("vm", status.get("mode"));
            assertEquals(":99", status.get("display"));
            assertEquals("unit_test_action", status.get("lastAction"));
            assertEquals(Boolean.TRUE, status.get("hasFrame"));
        } finally {
            sandbox.setMode(originalMode);
        }
    }

    // =========================================================================
    // 3. ToolRegistry & Tool Suites Resolution Tests
    // =========================================================================

    @Test
    void testToolRegistryResolvesComputerAndBrowserSuites() {
        ToolRegistry registry = new ToolRegistry(null, null);

        List<BaseTool> computerTools = registry.resolve(List.of("computer_use"));
        assertEquals(12, computerTools.size());
        Set<String> computerNames = computerTools.stream().map(BaseTool::name).collect(Collectors.toSet());
        assertTrue(computerNames.containsAll(Set.of(
                "computer_init_vm",
                "computer_screenshot",
                "computer_click",
                "computer_move_or_drag",
                "computer_type",
                "computer_key",
                "computer_scroll",
                "computer_launch_app",
                "computer_wait",
                "computer_window",
                "computer_inspect_ui",
                "computer_macro"
        )));

        assertEquals(1, registry.resolve(List.of("computer_wait")).size());
        assertEquals(1, registry.resolve(List.of("computer_window")).size());
        assertEquals(1, registry.resolve(List.of("computer_inspect_ui")).size());
        assertEquals(1, registry.resolve(List.of("computer_macro")).size());

        for (BaseTool tool : computerTools) {
            Optional<FunctionDeclaration> decl = tool.declaration();
            assertTrue(decl.isPresent(), "Declaration missing for " + tool.name());
            assertNotNull(decl.get().parameters(), "Parameters missing for " + tool.name());
        }

        List<BaseTool> browserTools = registry.resolve(List.of("browser_use"));
        assertEquals(5, browserTools.size());
        Set<String> browserNames = browserTools.stream().map(BaseTool::name).collect(Collectors.toSet());
        assertTrue(browserNames.containsAll(Set.of(
                "browser_open",
                "browser_snapshot",
                "browser_act",
                "browser_extract_markdown",
                "browser_close"
        )));

        for (BaseTool tool : browserTools) {
            Optional<FunctionDeclaration> decl = tool.declaration();
            assertTrue(decl.isPresent(), "Declaration missing for " + tool.name());
            assertNotNull(decl.get().parameters(), "Parameters missing for " + tool.name());
        }
    }

    @Test
    void testBrowserHtmlToCleanMarkdown() {
        String html = "<html><head><title>Test Page</title><script>alert(1)</script></head>" +
                "<body><h1>Welcome</h1><p>Hello world</p><a href='https://example.com'>Example Link</a></body></html>";
        String md = BrowserUseTools.htmlToCleanMarkdown(html);
        assertTrue(md.contains("# Test Page"));
        assertTrue(md.contains("# Welcome"));
        assertTrue(md.contains("Hello world"));
        assertTrue(md.contains("[Example Link](https://example.com)"));
        assertFalse(md.contains("alert(1)"));
    }

    // =========================================================================
    // 4. Wave 1 Safety, Kill-Switch, Redactor & Approval Service Tests
    // =========================================================================

    @Test
    void testComputerUseModeParse() {
        assertEquals(ComputerUseMode.VM_ONLY, ComputerUseMode.parse(null));
        assertEquals(ComputerUseMode.VM_ONLY, ComputerUseMode.parse("vm"));
        assertEquals(ComputerUseMode.VM_ONLY, ComputerUseMode.parse("docker"));
        assertEquals(ComputerUseMode.LOCAL_SUPERVISED, ComputerUseMode.parse("local"));
        assertEquals(ComputerUseMode.LOCAL_SUPERVISED, ComputerUseMode.parse("local_supervised"));
        assertEquals(ComputerUseMode.LOCAL_AUTONOMOUS, ComputerUseMode.parse("local_autonomous"));
        assertFalse(ComputerUseMode.VM_ONLY.isLocal());
        assertTrue(ComputerUseMode.LOCAL_SUPERVISED.requiresApproval());
        assertFalse(ComputerUseMode.LOCAL_AUTONOMOUS.requiresApproval());
    }

    @Test
    void testKillSwitchLatchAndCornerFailsafe() {
        ComputerUseKillSwitch ks = new ComputerUseKillSwitch();
        assertFalse(ks.isTripped());
        assertDoesNotThrow(ks::assertReady);

        ks.pause();
        assertTrue(ks.isPaused());
        assertThrows(IllegalStateException.class, ks::assertReady);
        ks.resume();
        assertFalse(ks.isPaused());
        assertDoesNotThrow(ks::assertReady);

        // Moving into top-left 8px corner latches permanently
        assertThrows(IllegalStateException.class, () -> ks.checkCornerFailsafe(4, 3, 1920, 1080));
        assertTrue(ks.isTripped());
        assertTrue(ks.getTrippedAtMs() > 0);
        // Even after cursor leaves corner, assertReady() stays latched until reset()
        assertThrows(IllegalStateException.class, ks::assertReady);

        ks.reset();
        assertFalse(ks.isTripped());
        assertDoesNotThrow(ks::assertReady);
    }

    @Test
    void testSafetyPolicyHotkeysUrlsLaunchRateAndLoop() {
        ComputerSafetyPolicy policy = new ComputerSafetyPolicy(3, 6);

        // Dangerous hotkeys blocked
        assertTrue(ComputerSafetyPolicy.validateKeyCombo("ctrl+alt+del").isPresent());
        assertTrue(ComputerSafetyPolicy.validateKeyCombo("ctrl+alt+delete").isPresent());
        assertTrue(ComputerSafetyPolicy.validateKeyCombo("win+r").isPresent());
        assertTrue(ComputerSafetyPolicy.validateKeyCombo("super+l").isPresent());
        assertTrue(ComputerSafetyPolicy.validateKeyCombo("alt+F4").isPresent());
        assertTrue(ComputerSafetyPolicy.validateKeyCombo("ctrl+shift+esc").isPresent());
        assertTrue(ComputerSafetyPolicy.validateKeyCombo("ctrl+alt+f3").isPresent());
        assertTrue(ComputerSafetyPolicy.validateKeyCombo("win+x").isPresent());
        // Safe shortcuts allowed
        assertTrue(ComputerSafetyPolicy.validateKeyCombo("ctrl+c").isEmpty());
        assertTrue(ComputerSafetyPolicy.validateKeyCombo("ctrl+l").isEmpty());

        // URL validation
        assertTrue(ComputerSafetyPolicy.validateUrl("https://example.com").isEmpty());
        assertTrue(ComputerSafetyPolicy.validateUrl("http://localhost:8080").isEmpty());
        assertTrue(ComputerSafetyPolicy.validateUrl("about:blank").isEmpty());
        assertTrue(ComputerSafetyPolicy.validateUrl("file:///etc/passwd").isPresent());
        assertTrue(ComputerSafetyPolicy.validateUrl("javascript:alert(1)").isPresent());
        assertTrue(ComputerSafetyPolicy.validateUrl("data:text/html,<h1>x</h1>").isPresent());
        assertTrue(ComputerSafetyPolicy.validateUrl("vbscript:msgbox(1)").isPresent());

        // Launch command validation
        assertTrue(policy.validateLaunchCommand("notepad", ComputerUseMode.LOCAL_SUPERVISED).isEmpty());
        assertTrue(policy.validateLaunchCommand("notepad && calc", ComputerUseMode.LOCAL_SUPERVISED).isPresent());
        assertTrue(policy.validateLaunchCommand("powershell -c whoami", ComputerUseMode.LOCAL_SUPERVISED).isPresent());
        assertTrue(policy.validateLaunchCommand("xterm; rm -rf /", ComputerUseMode.VM_ONLY).isPresent());
        assertTrue(policy.validateLaunchCommand("xterm", ComputerUseMode.VM_ONLY).isEmpty());

        // Rate limiter (max 3/min in this test instance)
        assertTrue(policy.recordAndCheckRateLimit().isEmpty());
        assertTrue(policy.recordAndCheckRateLimit().isEmpty());
        assertTrue(policy.recordAndCheckRateLimit().isEmpty());
        assertTrue(policy.recordAndCheckRateLimit().isPresent());

        // Loop detector (halts on 6th identical consecutive action)
        policy.resetRuntimeCounters();
        for (int i = 1; i <= 5; i++) {
            assertTrue(policy.checkLoopDetector("click:500:500").isEmpty());
        }
        assertTrue(policy.checkLoopDetector("click:500:500").isPresent());
    }

    @Test
    void testTurnExecutionContextReadOnlyPolicyEnforcement() {
        TurnExecutionContext roCtx = new TurnExecutionContext("req-1", "sess-1", ApprovalPolicy.READ_ONLY, null);
        TurnExecutionContext prev = TurnExecutionContext.attach(roCtx);
        try {
            // Mutating actions blocked
            Optional<String> blocked = ComputerSafetyPolicy.checkTurnApprovalPolicy(true, "click(500,500)");
            assertTrue(blocked.isPresent());
            assertTrue(blocked.get().startsWith("Blocked by API READ_ONLY policy:"));

            // Read-only actions allowed
            assertTrue(ComputerSafetyPolicy.checkTurnApprovalPolicy(false, "screenshot").isEmpty());

            // browser_act blocked in READ_ONLY
            Map<String, Object> actRes = BrowserUseTools.createActTool()
                    .runAsync(Map.of("action", "click", "element_id", 1), null)
                    .blockingGet();
            assertEquals("error", actRes.get("status"));
            assertTrue(String.valueOf(actRes.get("error")).contains("Blocked by API READ_ONLY policy"));
        } finally {
            TurnExecutionContext.detach(prev);
        }
    }

    @Test
    void testScreenRedactorSecretsAndSensitiveWindows() {
        String redactedLabel = ScreenRedactor.sanitizeTypeLabel("SuperSecretP@ss!", true, true);
        assertEquals("type(16 chars)+Enter", redactedLabel);
        assertFalse(redactedLabel.contains("SuperSecret"));

        assertTrue(ScreenRedactor.isSensitiveWindowTitle("1Password - Vault"));
        assertTrue(ScreenRedactor.isSensitiveWindowTitle("Sign in - Google Accounts"));
        assertTrue(ScreenRedactor.isSensitiveWindowTitle(".env - Visual Studio Code"));
        assertFalse(ScreenRedactor.isSensitiveWindowTitle("Untitled - Notepad"));

        BufferedImage img = new BufferedImage(200, 150, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = img.createGraphics();
        g.setColor(Color.WHITE);
        g.fillRect(0, 0, 200, 150);
        g.dispose();

        WindowInfo secretWin = new WindowInfo("1", "Bitwarden Vault", "bitwarden", 10, 10, 120, 80, true, false);
        BufferedImage redacted = ScreenRedactor.redactSensitiveWindows(img, List.of(secretWin));
        // Inside redacted region near corner (15, 15) should be solid black
        assertEquals(Color.BLACK.getRGB(), redacted.getRGB(15, 15));
        // Outside redacted region (180, 130) remains white
        assertEquals(Color.WHITE.getRGB(), redacted.getRGB(180, 130));
    }

    @Test
    void testComputerApprovalServiceFailClosedAndAudit(@TempDir Path tempDir) throws Exception {
        Path auditPath = tempDir.resolve("computer_audit.jsonl");
        ComputerApprovalService svc = new ComputerApprovalService(120L, auditPath);

        // VM_ONLY and LOCAL_AUTONOMOUS resolve immediately to true
        var vmProp = ComputerApprovalService.ComputerActionProposal.create(ComputerUseMode.VM_ONLY, "ssh_x11", "click", "500,500");
        assertTrue(svc.submitProposal(vmProp).get(1, TimeUnit.SECONDS));

        var autoProp = ComputerApprovalService.ComputerActionProposal.create(ComputerUseMode.LOCAL_AUTONOMOUS, "local", "click", "500,500");
        assertTrue(svc.submitProposal(autoProp).get(1, TimeUnit.SECONDS));

        // LOCAL_SUPERVISED fails CLOSED (false) on timeout — never auto-approves!
        var supProp = ComputerApprovalService.ComputerActionProposal.create(ComputerUseMode.LOCAL_SUPERVISED, "local", "click", "500,500");
        CompletableFuture<Boolean> supFuture = svc.submitProposal(supProp);
        assertFalse(supFuture.get(2, TimeUnit.SECONDS), "LOCAL_SUPERVISED must fail closed to false on timeout");

        // Explicit approve works before timeout
        var supProp2 = ComputerApprovalService.ComputerActionProposal.create(ComputerUseMode.LOCAL_SUPERVISED, "local", "type", "type(5 chars)");
        CompletableFuture<Boolean> supFuture2 = svc.submitProposal(supProp2);
        assertTrue(svc.approve(supProp2.id()));
        assertTrue(supFuture2.get(1, TimeUnit.SECONDS));

        // Audit log writes valid JSONL
        svc.logAudit("VM_ONLY", "ssh_x11", "type", "type(8 chars)", true, "ok", null);
        String content = Files.readString(auditPath);
        assertTrue(content.contains("\"action\":\"type\""));
        assertTrue(content.contains("type(8 chars)"));
    }

    // =========================================================================
    // 5. Wave 1 Annotator Diff, Desktop SoM, Backends & In-Loop Vision Tests
    // =========================================================================

    @Test
    void testScreenDiffPercentAndDesktopSomAnnotation() {
        BufferedImage a = new BufferedImage(100, 100, BufferedImage.TYPE_INT_RGB);
        BufferedImage b = new BufferedImage(100, 100, BufferedImage.TYPE_INT_RGB);
        Graphics2D ga = a.createGraphics();
        ga.setColor(Color.BLACK);
        ga.fillRect(0, 0, 100, 100);
        ga.dispose();
        Graphics2D gb = b.createGraphics();
        gb.setColor(Color.BLACK);
        gb.fillRect(0, 0, 100, 100);
        gb.setColor(Color.WHITE);
        gb.fillRect(0, 0, 50, 50); // 25% of pixels changed
        gb.dispose();

        ScreenDiffResult same = ScreenGridAnnotator.computeDiffPercent(a, a);
        assertEquals(0.0, same.diffPercent(), 0.01);
        assertFalse(same.hasChange());

        ScreenDiffResult diff = ScreenGridAnnotator.computeDiffPercent(a, b);
        assertEquals(25.0, diff.diffPercent(), 0.5);
        assertTrue(diff.hasChange());
        assertEquals(0, diff.minX());
        assertEquals(49, diff.maxX());

        UiElementNode node = new UiElementNode(1, "Save", "Button", "btnSave", 10, 20, 60, 25, 100, 200, 600, 250, true);
        BufferedImage desktopSom = ScreenGridAnnotator.annotateWithDesktopSom(a, List.of(node));
        assertNotNull(desktopSom);
        assertNotEquals(a.getRGB(10, 20), desktopSom.getRGB(10, 20));
    }

    @Test
    void testX11AndDockerCommandBuildersAndStrictVmOnlyNoFallback() {
        String modClick = X11CommandBuilder.buildClickCommand(":99", 640, 400, "right", 3, List.of("ctrl", "shift"));
        assertTrue(modClick.contains("keydown 'ctrl'"));
        assertTrue(modClick.contains("keydown 'shift'"));
        assertTrue(modClick.contains("click --repeat 3 --delay 80 3"));
        assertTrue(modClick.contains("keyup 'ctrl'"));

        String steppedDrag = X11CommandBuilder.buildSteppedDragCommand(":99", 0, 0, 100, 100, "left", 4);
        assertTrue(steppedDrag.contains("mousedown 1"));
        assertTrue(steppedDrag.contains("mousemove --sync 50 50"));
        assertTrue(steppedDrag.contains("mouseup 1"));

        String hScroll = X11CommandBuilder.buildScrollDeltaCommand(":99", 200, 200, 3, -2);
        assertTrue(hScroll.contains("click --repeat 2 --delay 40 4"));
        assertTrue(hScroll.contains("click --repeat 3 --delay 40 7"));

        List<String> dockerArgs = DockerDesktopBackend.buildDockerExecArgs("mkpro-desktop", ":99", "echo hi");
        assertEquals("docker", dockerArgs.get(0));
        assertEquals("DISPLAY=:99", dockerArgs.get(3));
        assertEquals("mkpro-desktop", dockerArgs.get(4));

        assertEquals(List.of("notepad", "C:\\My Docs\\file.txt"),
                LocalDesktopBackend.tokenizeCommand("notepad \"C:\\My Docs\\file.txt\""));

        // CRITICAL SAFETY: VM_ONLY must NOT silently fall back to local desktop when SSH is disconnected
        VmDesktopSandbox sandbox = VmDesktopSandbox.getInstance();
        String origMode = sandbox.getMode();
        try {
            sandbox.setMode("vm");
            Map<String, Object> res = sandbox.captureScreenshot("nonexistent-ssh-alias-xyz", null, null, "test", true);
            assertEquals("error", res.get("status"));
            assertTrue(String.valueOf(res.get("error")).contains("VM_ONLY"));
        } finally {
            sandbox.setMode(origMode);
        }
    }

    @Test
    void testBrowserUrlBlockingAndUntrustedWrapping() {
        Map<String, Object> bad1 = BrowserUseTools.createOpenTool()
                .runAsync(Map.of("url", "file:///etc/passwd"), null).blockingGet();
        assertEquals("error", bad1.get("status"));

        Map<String, Object> bad2 = BrowserUseTools.createOpenTool()
                .runAsync(Map.of("url", "javascript:alert(1)"), null).blockingGet();
        assertEquals("error", bad2.get("status"));

        String wrapped = BrowserUseTools.wrapUntrustedScreenContent("Hello Page");
        assertTrue(wrapped.startsWith("<untrusted_screen_content>"));
        assertTrue(wrapped.endsWith("</untrusted_screen_content>"));

        MkProEvent frameEv = MkProEvent.computerFrame("vm", "ssh_x11", "/tmp/a.png", "click", 1280, 800, 12.5);
        assertEquals(MkProEvent.Type.COMPUTER_FRAME, frameEv.getType());
        assertEquals("12.50", frameEv.get("diffPercent"));
    }

    @Test
    void testInLoopVisionQueueSlidingWindowAndBeforeModelCallback() {
        TurnExecutionContext ctx = new TurnExecutionContext("req-vis", "sess-vis", ApprovalPolicy.AUTO_APPROVE, null);
        TurnExecutionContext prev = TurnExecutionContext.attach(ctx);
        try {
            Part p1 = Part.builder().inlineData(Blob.builder().mimeType("image/png").data(new byte[]{1}).build()).build();
            Part p2 = Part.builder().inlineData(Blob.builder().mimeType("image/png").data(new byte[]{2}).build()).build();
            Part p3 = Part.builder().inlineData(Blob.builder().mimeType("image/png").data(new byte[]{3}).build()).build();

            AgentManager.enqueueInLoopMediaPart(p1);
            AgentManager.enqueueInLoopMediaPart(p2);
            AgentManager.enqueueInLoopMediaPart(p3);

            // Bounded to at most 2 recent screenshots (p2, p3)
            List<Part> snap = AgentManager.snapshotInLoopMediaParts();
            assertEquals(2, snap.size());

            LlmRequest.Builder reqBuilder = LlmRequest.builder()
                    .contents(List.of(Content.builder()
                            .role("user")
                            .parts(List.of(Part.fromText("Click Save")))
                            .build()));

            Optional<?> override = AgentManager.createInLoopVisionCallback().call(null, reqBuilder);
            assertTrue(override.isEmpty());

            LlmRequest built = reqBuilder.build();
            assertEquals(1, built.contents().size());
            List<Part> injectedParts = built.contents().get(0).parts().orElse(List.of());
            // Original text + header text + 2 screenshot Parts = 4
            assertEquals(4, injectedParts.size());
        } finally {
            TurnExecutionContext.detach(prev);
        }
    }

    // =========================================================================
    // 6. Wave 2 Tests: Static Init Fix, Macro Recorder/Replayer & Protocol Bridge
    // =========================================================================

    @Test
    void testComputerSafetyPolicySingletonStaticInitialization() {
        assertNotNull(ComputerSafetyPolicy.INSTANCE);
        assertSame(ComputerSafetyPolicy.INSTANCE, ComputerSafetyPolicy.getInstance());
        assertTrue(ComputerSafetyPolicy.INSTANCE.getAllowedApps().contains("notepad"));
        assertTrue(ComputerSafetyPolicy.INSTANCE.getAllowedApps().contains("chrome"));
    }

    @Test
    void testMacroRecordingSecretMaskingPersistenceAndVariableSubstitution(@TempDir Path tempDir) throws Exception {
        MacroRecorderReplayer recorder = new MacroRecorderReplayer(tempDir);
        assertFalse(recorder.isRecording());

        Map<String, Object> startRes = recorder.startRecording("login flow/../test", "Login macro");
        assertEquals("ok", startRes.get("status"));
        assertTrue(recorder.isRecording());
        String safeName = String.valueOf(startRes.get("name"));
        assertFalse(safeName.contains(".."));
        assertFalse(safeName.contains("/"));

        recorder.recordStep("click", Map.of("x", 400, "y", 300, "button", "left", "click_count", 1));
        recorder.recordStep("type", Map.of("text", "{{username}}", "press_enter", false, "secret", false));
        recorder.recordStep("type", Map.of("text", "MyTopSecretPass!", "press_enter", true, "secret", true));

        Map<String, Object> stopRes = recorder.stopRecording();
        assertEquals("ok", stopRes.get("status"));
        assertEquals(3, stopRes.get("stepCount"));
        assertFalse(recorder.isRecording());

        // Verify persisted JSON does NOT contain raw secret
        Path savedPath = Path.of(String.valueOf(stopRes.get("path")));
        assertTrue(Files.exists(savedPath));
        String jsonOnDisk = Files.readString(savedPath);
        assertFalse(jsonOnDisk.contains("MyTopSecretPass!"), "Raw secret must NEVER be saved to macro JSON");
        assertTrue(jsonOnDisk.contains("{{secret}}"));

        // Verify list & load
        List<Map<String, Object>> list = recorder.listMacros();
        assertEquals(1, list.size());
        Optional<ComputerMacro> loaded = recorder.loadMacro(safeName);
        assertTrue(loaded.isPresent());
        assertEquals(3, loaded.get().steps().size());

        // Verify {{var}} substitution
        assertEquals("alice@example.com",
                MacroRecorderReplayer.substituteVariables("{{username}}@example.com", Map.of("username", "alice")));

        // Verify replay enforces kill-switch immediately
        VmDesktopSandbox sb = VmDesktopSandbox.getInstance();
        sb.getKillSwitch().trip("unit_test_macro_halt");
        try {
            Map<String, Object> replayRes = recorder.replay(safeName, sb, Map.of("username", "alice"));
            assertEquals("error", replayRes.get("status"));
            assertTrue(String.valueOf(replayRes.get("error")).contains("KILL-SWITCH"));
        } finally {
            sb.getKillSwitch().reset();
        }
    }

    @Test
    void testComputerUseProtocolBridgeAnthropicAndOpenAiTranslations() throws Exception {
        ObjectMapper om = new ObjectMapper();

        // 1. Anthropic computer_20250124 tool definition -> synthetic schema
        JsonNode anthTool = om.readTree("{\"type\":\"computer_20250124\",\"name\":\"computer\",\"display_width_px\":1280,\"display_height_px\":800}");
        assertTrue(ComputerUseProtocolBridge.isComputerTool(anthTool));
        CanonicalDtos.ClientToolDefinition anthDef = ComputerUseProtocolBridge.toClientToolDefinition(anthTool);
        assertNotNull(anthDef);
        assertEquals("computer", anthDef.name());
        assertNotNull(ClientYieldToolBridge.jsonSchemaToGenAiParametersSchema(anthDef.parametersJson()));

        // 2. OpenAI computer_use_preview tool definition -> synthetic schema
        JsonNode oaiTool = om.readTree("{\"type\":\"computer_use_preview\",\"display_width\":1280,\"display_height\":800,\"environment\":\"linux\"}");
        assertTrue(ComputerUseProtocolBridge.isComputerTool(oaiTool));
        CanonicalDtos.ClientToolDefinition oaiDef = ComputerUseProtocolBridge.toClientToolDefinition(oaiTool);
        assertNotNull(oaiDef);
        assertEquals("computer_use_preview", oaiDef.name());
        assertNotNull(ClientYieldToolBridge.jsonSchemaToGenAiParametersSchema(oaiDef.parametersJson()));

        // 3. Anthropic -> Canonical -> Anthropic round-trip
        JsonNode anthClick = om.readTree("{\"action\":\"double_click\",\"coordinate\":[640,400]}");
        ObjectNode canon = ComputerUseProtocolBridge.translateAnthropicToCanonical(anthClick, 1280, 800);
        assertEquals("click", canon.path("action").asText());
        assertEquals(2, canon.path("click_count").asInt());
        assertEquals(500, canon.path("x").asInt());
        assertEquals(500, canon.path("y").asInt());

        ObjectNode backToAnth = ComputerUseProtocolBridge.translateCanonicalToAnthropic(canon, 1280, 800);
        assertEquals("double_click", backToAnth.path("action").asText());
        assertEquals(640, backToAnth.path("coordinate").get(0).asInt());
        assertEquals(400, backToAnth.path("coordinate").get(1).asInt());

        // 4. OpenAI -> Canonical -> OpenAI round-trip
        JsonNode oaiKeypress = om.readTree("{\"type\":\"keypress\",\"keys\":[\"CTRL\",\"L\"]}");
        ObjectNode canonKey = ComputerUseProtocolBridge.translateOpenAiToCanonical(oaiKeypress, 1280, 800);
        assertEquals("key", canonKey.path("action").asText());
        assertEquals("ctrl+L", canonKey.path("key").asText());

        JsonNode oaiClick = om.readTree("{\"type\":\"click\",\"x\":320,\"y\":200,\"button\":\"right\"}");
        ObjectNode canonOaiClick = ComputerUseProtocolBridge.translateOpenAiToCanonical(oaiClick, 1280, 800);
        assertEquals("click", canonOaiClick.path("action").asText());
        assertEquals("right", canonOaiClick.path("button").asText());
        assertEquals(250, canonOaiClick.path("x").asInt());
        assertEquals(250, canonOaiClick.path("y").asInt());

        // 5. Dangerous hotkey blocked via protocol bridge
        JsonNode dangerKey = om.readTree("{\"action\":\"key\",\"text\":\"ctrl+alt+del\"}");
        Map<String, Object> dangerRes = ComputerUseProtocolBridge.executeAnthropicAction(
                dangerKey, 1280, 800, "default", VmDesktopSandbox.getInstance());
        assertEquals("error", dangerRes.get("status"));
        assertTrue(String.valueOf(dangerRes.get("error")).contains("Blocked dangerous OS hotkey"));
    }
}
