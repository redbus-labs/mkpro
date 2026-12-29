package com.mkpro.infra.computer;

import com.google.genai.types.Blob;
import com.google.genai.types.Part;
import com.mkpro.agents.AgentManager;
import com.mkpro.api.engine.TurnExecutionContext;
import com.mkpro.events.ComputerApprovalService;
import com.mkpro.events.MkProEvent;
import com.mkpro.events.MkProEventBus;
import com.mkpro.infra.computer.backend.DockerDesktopBackend;
import com.mkpro.infra.computer.backend.LocalDesktopBackend;
import com.mkpro.infra.computer.backend.SshX11Backend;
import com.mkpro.infra.computer.backend.X11CommandBuilder;
import com.mkpro.infra.computer.macro.MacroRecorderReplayer;
import com.mkpro.infra.ssh.SshSessionManager;
import com.mkpro.utils.PathUtils;

import javax.imageio.ImageIO;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.file.Path;
import java.time.Instant;
import java.util.*;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

/**
 * VmDesktopSandbox is the unified safety-enforced Computer Use facade delegating to pluggable
 * {@link DesktopBackend} implementations:
 * <ul>
 *   <li>{@link SshX11Backend} — Remote Ubuntu Xvfb (:99) via SSH</li>
 *   <li>{@link DockerDesktopBackend} — Isolated local Docker Linux X11 container</li>
 *   <li>{@link LocalDesktopBackend} — Local host DPI-aware Robot + OS accessibility (explicit opt-in only)</li>
 * </ul>
 *
 * <p>CRITICAL SAFETY GUARANTEE: In {@link ComputerUseMode#VM_ONLY} (default), NEVER silently falls back
 * to {@link LocalDesktopBackend} when SSH or Docker is unavailable.
 */
public class VmDesktopSandbox {

    public static final VmDesktopSandbox INSTANCE = new VmDesktopSandbox();

    public static VmDesktopSandbox getInstance() {
        return INSTANCE;
    }

    public static final String DEFAULT_DISPLAY = X11CommandBuilder.DEFAULT_DISPLAY;
    public static final int DEFAULT_WIDTH = 1280;
    public static final int DEFAULT_HEIGHT = 800;

    public static final String VM_GUI_ENV_EXPORTS = X11CommandBuilder.VM_GUI_ENV_EXPORTS;

    private final ComputerUseKillSwitch killSwitch = ComputerUseKillSwitch.getInstance();
    private final ComputerSafetyPolicy safetyPolicy = ComputerSafetyPolicy.getInstance();
    private final SshX11Backend sshBackend = new SshX11Backend("default", DEFAULT_DISPLAY, DEFAULT_WIDTH, DEFAULT_HEIGHT);
    private final DockerDesktopBackend dockerBackend = new DockerDesktopBackend(DockerDesktopBackend.DEFAULT_CONTAINER, DEFAULT_DISPLAY);
    private final LocalDesktopBackend localBackend = new LocalDesktopBackend(killSwitch);

    private volatile ComputerUseMode computerUseMode = ComputerUseMode.VM_ONLY;
    private volatile String activeBackendKey = "ssh"; // "ssh", "docker", "local"
    private volatile String mode = "vm"; // Backward-compatible label: "vm", "docker", "local", "local_supervised", "local_autonomous"
    private volatile String display = DEFAULT_DISPLAY;
    private volatile int screenWidth = DEFAULT_WIDTH;
    private volatile int screenHeight = DEFAULT_HEIGHT;
    private volatile String lastScreenshotPath = "";
    private volatile String lastFrameBase64 = "";
    private volatile String lastAction = "idle";
    private volatile long lastUpdatedEpochMs = 0L;
    private volatile double lastDiffPercent = 0.0;
    private volatile BufferedImage lastRawImage = null;

    private final Map<Integer, UiElementNode> lastDesktopUiElements = new ConcurrentHashMap<>();

    private VmDesktopSandbox() {}

    // =========================================================================
    // Mode, Backend & Component Accessors
    // =========================================================================

    public ComputerUseKillSwitch getKillSwitch() {
        return killSwitch;
    }

    public ComputerSafetyPolicy getSafetyPolicy() {
        return safetyPolicy;
    }

    public ComputerApprovalService getApprovalService() {
        return ComputerApprovalService.INSTANCE != null
                ? ComputerApprovalService.INSTANCE
                : new ComputerApprovalService();
    }

    public MacroRecorderReplayer getMacroRecorder() {
        return MacroRecorderReplayer.getInstance();
    }

    public SshX11Backend getSshBackend() {
        return sshBackend;
    }

    public DockerDesktopBackend getDockerBackend() {
        return dockerBackend;
    }

    public LocalDesktopBackend getLocalBackend() {
        return localBackend;
    }

    public Map<Integer, UiElementNode> getLastDesktopUiElements() {
        return Collections.unmodifiableMap(lastDesktopUiElements);
    }

    public String getMode() {
        return mode;
    }

    public ComputerUseMode getComputerUseMode() {
        if (computerUseMode == ComputerUseMode.LOCAL_AUTONOMOUS && safetyPolicy.isLocalAutonomousExpired()) {
            computerUseMode = ComputerUseMode.LOCAL_SUPERVISED;
            mode = "local_supervised";
        }
        return computerUseMode;
    }

    public void setComputerUseMode(ComputerUseMode newMode) {
        if (newMode == null) return;
        this.computerUseMode = newMode;
        switch (newMode) {
            case VM_ONLY -> {
                if ("local".equals(activeBackendKey)) {
                    this.activeBackendKey = "ssh";
                }
                this.mode = "docker".equals(activeBackendKey) ? "docker" : "vm";
            }
            case LOCAL_SUPERVISED -> {
                this.activeBackendKey = "local";
                this.mode = "local_supervised";
            }
            case LOCAL_AUTONOMOUS -> {
                this.activeBackendKey = "local";
                this.mode = "local_autonomous";
            }
        }
    }

    /**
     * Sets execution mode. Supports:
     * {@code vm}, {@code vm_only}, {@code docker}, {@code local}, {@code local_supervised}, {@code local_autonomous}.
     * Preserves {@code getMode()} returning {@code "local"} when set to {@code "local"} and {@code "vm"} when set to {@code "vm"}.
     */
    public void setMode(String mode) {
        if (mode == null || mode.isBlank()) return;
        String m = mode.trim().toLowerCase(Locale.ROOT).replace('-', '_');
        switch (m) {
            case "vm", "vm_only", "ssh" -> {
                this.computerUseMode = ComputerUseMode.VM_ONLY;
                this.activeBackendKey = "ssh";
                this.mode = "vm";
            }
            case "docker" -> {
                this.computerUseMode = ComputerUseMode.VM_ONLY;
                this.activeBackendKey = "docker";
                this.mode = "docker";
            }
            case "local" -> {
                this.computerUseMode = ComputerUseMode.LOCAL_SUPERVISED;
                this.activeBackendKey = "local";
                this.mode = "local";
            }
            case "local_supervised", "supervised" -> {
                this.computerUseMode = ComputerUseMode.LOCAL_SUPERVISED;
                this.activeBackendKey = "local";
                this.mode = "local_supervised";
            }
            case "local_autonomous", "autonomous" -> {
                this.computerUseMode = ComputerUseMode.LOCAL_AUTONOMOUS;
                this.activeBackendKey = "local";
                this.mode = "local_autonomous";
            }
            default -> {
                // Ignore unrecognized mode string (preserves previous behavior)
            }
        }
    }

    public String getDisplay() {
        return display;
    }

    public void setDisplay(String display) {
        if (display != null && !display.isBlank()) {
            String clean = X11CommandBuilder.sanitizeDisplay(display);
            this.display = clean;
            this.sshBackend.setDisplay(clean);
            this.dockerBackend.setDisplay(clean);
        }
    }

    public int getScreenWidth() { return screenWidth; }
    public int getScreenHeight() { return screenHeight; }
    public String getLastScreenshotPath() { return lastScreenshotPath; }
    public String getLastFrameBase64() { return lastFrameBase64; }
    public String getLastAction() { return lastAction; }
    public long getLastUpdatedEpochMs() { return lastUpdatedEpochMs; }
    public double getLastDiffPercent() { return lastDiffPercent; }

    public synchronized void setLastFrame(String base64, String screenshotPath, String action) {
        if (base64 != null) this.lastFrameBase64 = base64;
        if (screenshotPath != null) this.lastScreenshotPath = screenshotPath;
        if (action != null) this.lastAction = action;
        this.lastUpdatedEpochMs = System.currentTimeMillis();
    }

    // =========================================================================
    // Backward-Compatible Pure Static Shell Command Builders
    // =========================================================================

    public static String vmEnvPrefix(String display) {
        return X11CommandBuilder.vmEnvPrefix(display);
    }

    public static String displaySocketPath(String display) {
        return X11CommandBuilder.displaySocketPath(display);
    }

    public static String sanitizeDisplay(String display) {
        return X11CommandBuilder.sanitizeDisplay(display);
    }

    public static String buildClickCommand(String display, int px, int py, int button, boolean doubleClick) {
        return X11CommandBuilder.buildClickCommand(display, px, py, button, doubleClick);
    }

    public static String buildMoveOrDragCommand(String display, int fromPx, int fromPy, int toPx, int toPy, boolean drag) {
        return X11CommandBuilder.buildMoveOrDragCommand(display, fromPx, fromPy, toPx, toPy, drag);
    }

    public static String buildTypeCommand(String display, String text, boolean pressEnter) {
        return X11CommandBuilder.buildTypeCommand(display, text, pressEnter);
    }

    public static String buildKeyCommand(String display, String keyCombo) {
        return X11CommandBuilder.buildKeyCommand(display, keyCombo);
    }

    public static String buildScrollCommand(String display, int px, int py, String direction, int clicks) {
        return X11CommandBuilder.buildScrollCommand(display, px, py, direction, clicks);
    }

    // =========================================================================
    // Backend Resolution (STRICT: NO silent local fallback in VM_ONLY!)
    // =========================================================================

    private DesktopBackend resolveBackend(String alias) {
        ComputerUseMode effMode = getComputerUseMode();
        if (effMode.isLocal() || "local".equals(activeBackendKey)) {
            if (!effMode.isLocal()) {
                throw new IllegalStateException(
                        "VM_ONLY mode prohibits local desktop control. Explicitly switch to /computer mode local_supervised or local_autonomous."
                );
            }
            if (!localBackend.isAvailable()) {
                throw new IllegalStateException("Local desktop environment is headless.");
            }
            return localBackend;
        }

        if ("docker".equals(activeBackendKey)) {
            if (!dockerBackend.isAvailable()) {
                throw new IllegalStateException(
                        "Docker desktop container '" + dockerBackend.getContainerName() +
                        "' is not running. Initialize via /computer init docker, switch to SSH VM (/computer mode vm), or opt into /computer mode local_supervised."
                );
            }
            return dockerBackend;
        }

        // Default: SSH X11 VM backend — NEVER silently fall back to local!
        String resolved = sshBackend.resolveAlias(alias);
        sshBackend.setAlias(resolved);
        sshBackend.setDisplay(this.display);
        if (!sshBackend.isAvailable(resolved)) {
            throw new IllegalStateException(
                    "VM_ONLY mode: No active SSH session for alias '" + resolved +
                    "'. Silent fallback to local desktop is disabled for safety. " +
                    "Connect SSH (/ssh connect), switch to Docker (/computer mode docker), or explicitly opt into local mode (/computer mode local_supervised)."
            );
        }
        return sshBackend;
    }

    /**
     * Common safety gate executed before every action.
     *
     * @return empty Optional if allowed, or an error map if blocked/rejected.
     */
    private Optional<Map<String, Object>> enforceGuards(
            DesktopBackend backend,
            boolean mutating,
            String actionName,
            String safeTarget,
            String loopSignature
    ) {
        ComputerUseMode effMode = getComputerUseMode();
        String backendName = backend != null ? backend.name() : activeBackendKey;

        // 1. Per-turn API ApprovalPolicy check (READ_ONLY blocks mutating actions; reads remain allowed)
        Optional<String> policyErr = ComputerSafetyPolicy.checkTurnApprovalPolicy(mutating, actionName + "(" + safeTarget + ")");
        if (policyErr.isPresent()) {
            getApprovalService().logAudit(effMode.name(), backendName, actionName, safeTarget, false, "blocked_api_policy", policyErr.get());
            return Optional.of(errorMap(policyErr.get()));
        }

        if (!mutating) {
            return Optional.empty();
        }

        // 2. Kill-switch / pause check
        try {
            killSwitch.assertReady();
        } catch (IllegalStateException ex) {
            getApprovalService().logAudit(effMode.name(), backendName, actionName, safeTarget, false, "blocked_kill_switch", ex.getMessage());
            return Optional.of(errorMap(ex.getMessage()));
        }

        // 3. Rate limit check
        Optional<String> rateErr = safetyPolicy.recordAndCheckRateLimit();
        if (rateErr.isPresent()) {
            getApprovalService().logAudit(effMode.name(), backendName, actionName, safeTarget, false, "blocked_rate_limit", rateErr.get());
            return Optional.of(errorMap(rateErr.get()));
        }

        // 4. Loop detection check
        Optional<String> loopErr = safetyPolicy.checkLoopDetector(loopSignature);
        if (loopErr.isPresent()) {
            getApprovalService().logAudit(effMode.name(), backendName, actionName, safeTarget, false, "blocked_loop", loopErr.get());
            return Optional.of(errorMap(loopErr.get()));
        }

        // 5. Fail-closed approval check in LOCAL_SUPERVISED mode
        if (effMode.requiresApproval()) {
            ComputerApprovalService.ComputerActionProposal proposal =
                    ComputerApprovalService.ComputerActionProposal.create(effMode, backendName, actionName, safeTarget);
            boolean approved = getApprovalService().awaitApproval(proposal);
            if (!approved) {
                String msg = "Action rejected or timed out in LOCAL_SUPERVISED mode (fail-closed): " + actionName + "(" + safeTarget + ")";
                getApprovalService().logAudit(effMode.name(), backendName, actionName, safeTarget, false, "rejected", msg);
                return Optional.of(errorMap(msg));
            }
        }

        return Optional.empty();
    }

    private static Map<String, Object> errorMap(String message) {
        Map<String, Object> err = new LinkedHashMap<>();
        err.put("status", "error");
        err.put("error", message != null ? message : "Unknown error");
        return err;
    }

    // =========================================================================
    // Initialization & Status
    // =========================================================================

    public Map<String, Object> initVmDesktop(String alias) {
        String resolved = sshBackend.resolveAlias(alias);
        sshBackend.setAlias(resolved);
        sshBackend.setDisplay(this.display);
        try {
            SshSessionManager.CommandResult res = sshBackend.initVmDesktop(resolved);
            this.computerUseMode = ComputerUseMode.VM_ONLY;
            this.activeBackendKey = "ssh";
            this.mode = "vm";
            this.lastAction = "init_vm_desktop(" + this.display + ")";
            this.lastUpdatedEpochMs = System.currentTimeMillis();

            Map<String, Object> out = getStatus(resolved);
            out.put("status", "ok");
            out.put("bootstrapStdout", res.getStdout() != null ? res.getStdout().trim() : "");
            out.put("bootstrapStderr", res.getStderr() != null ? res.getStderr().trim() : "");
            return out;
        } catch (Exception e) {
            return errorMap("Failed to initialize VM desktop: " + e.getMessage());
        }
    }

    public Map<String, Object> initDockerDesktop(String image, String containerName) {
        dockerBackend.setDisplay(this.display);
        Map<String, Object> res = dockerBackend.initDockerDesktop(image, containerName);
        if ("ok".equals(res.get("status"))) {
            this.computerUseMode = ComputerUseMode.VM_ONLY;
            this.activeBackendKey = "docker";
            this.mode = "docker";
            this.lastAction = "init_docker_desktop(" + dockerBackend.getContainerName() + ")";
            this.lastUpdatedEpochMs = System.currentTimeMillis();
        }
        return res;
    }

    public Map<String, Object> getStatus(String alias) {
        String resolved = sshBackend.resolveAlias(alias);
        boolean sshConnected = SshSessionManager.getInstance().hasActiveSession(resolved);
        boolean xvfbRunning = sshConnected && sshBackend.isXvfbRunning(resolved);
        boolean dockerRunning = "docker".equals(activeBackendKey) && dockerBackend.isAvailable();

        ComputerUseMode effMode = getComputerUseMode();
        int width = screenWidth;
        int height = screenHeight;
        if (effMode.isLocal() && localBackend.isAvailable()) {
            Dimension d = localBackend.getScreenSize();
            width = d.width;
            height = d.height;
        }

        boolean connected = switch (activeBackendKey) {
            case "docker" -> dockerRunning;
            case "local" -> effMode.isLocal() && localBackend.isAvailable();
            default -> sshConnected;
        };

        Map<String, Object> status = new LinkedHashMap<>();
        status.put("connected", connected);
        status.put("sshConnected", sshConnected);
        status.put("dockerRunning", dockerRunning);
        status.put("alias", resolved);
        status.put("mode", mode);
        status.put("computerUseMode", effMode.name());
        status.put("backend", activeBackendKey);
        status.put("display", display);
        status.put("width", width);
        status.put("height", height);
        status.put("xvfbRunning", xvfbRunning);
        status.put("killSwitchTripped", killSwitch.isTripped());
        status.put("killSwitchReason", killSwitch.getReason());
        status.put("paused", killSwitch.isPaused());
        status.put("recordingMacro", MacroRecorderReplayer.getInstance().isRecording());
        status.put("activeMacroName", MacroRecorderReplayer.getInstance().getActiveMacroName());
        status.put("lastScreenshotPath", lastScreenshotPath);
        status.put("lastAction", lastAction);
        status.put("lastDiffPercent", Math.round(lastDiffPercent * 100.0) / 100.0);
        status.put("lastUpdatedEpochMs", lastUpdatedEpochMs);
        status.put("hasFrame", lastFrameBase64 != null && !lastFrameBase64.isEmpty());
        return status;
    }

    // =========================================================================
    // Screenshot & Vision Loop Pipeline
    // =========================================================================

    public Map<String, Object> captureScreenshot(
            String alias,
            Integer markNormX,
            Integer markNormY,
            String actionLabel,
            boolean showGrid
    ) {
        return captureScreenshot(alias, markNormX, markNormY, actionLabel, showGrid, null);
    }

    public Map<String, Object> captureScreenshot(
            String alias,
            Integer markNormX,
            Integer markNormY,
            String actionLabel,
            boolean showGrid,
            String cropSpec
    ) {
        String resolved = sshBackend.resolveAlias(alias);
        DesktopBackend backend;
        try {
            backend = resolveBackend(resolved);
        } catch (Exception e) {
            return errorMap(e.getMessage());
        }

        // Screenshot is read-only (allowed in READ_ONLY turns!)
        Optional<Map<String, Object>> guardErr = enforceGuards(backend, false, "screenshot", resolved, null);
        if (guardErr.isPresent()) {
            return guardErr.get();
        }

        try {
            BufferedImage rawImage = backend.captureRawScreen();
            if (rawImage == null) {
                return errorMap("Failed to decode captured screenshot image.");
            }

            // Compute diff against previous raw frame
            ScreenDiffResult diff = ScreenGridAnnotator.computeDiffPercent(this.lastRawImage, rawImage);
            this.lastRawImage = rawImage;
            this.lastDiffPercent = diff.diffPercent();
            this.screenWidth = rawImage.getWidth();
            this.screenHeight = rawImage.getHeight();

            // Redact sensitive windows BEFORE annotating, encoding, or sending to LLMs
            BufferedImage safeImage = rawImage;
            try {
                List<WindowInfo> windows = backend.listWindows();
                safeImage = ScreenRedactor.redactSensitiveWindows(rawImage, windows);
            } catch (Exception ignored) {
                // Window listing is best-effort for redaction
            }

            BufferedImage annotated = ScreenGridAnnotator.annotateWithGridAndCrosshair(
                    safeImage, markNormX, markNormY, actionLabel, showGrid
            );

            // Optional normalized crop ("x1,y1,x2,y2" in 0..1000)
            if (cropSpec != null && !cropSpec.isBlank()) {
                int[] bounds = parseCropSpec(cropSpec);
                if (bounds != null) {
                    annotated = ScreenGridAnnotator.cropNormalized(annotated, bounds[0], bounds[1], bounds[2], bounds[3]);
                }
            }

            return persistAndPublishFrame(
                    resolved, backend, annotated, actionLabel,
                    markNormX, markNormY, diff
            );
        } catch (Exception e) {
            getApprovalService().logAudit(getComputerUseMode().name(), backend.name(), "screenshot", resolved, true, "error", e.getMessage());
            return errorMap("Screenshot capture failed: " + e.getMessage());
        }
    }

    private Map<String, Object> persistAndPublishFrame(
            String resolvedAlias,
            DesktopBackend backend,
            BufferedImage annotated,
            String actionLabel,
            Integer markNormX,
            Integer markNormY,
            ScreenDiffResult diff
    ) throws Exception {
        Path capturesDir = PathUtils.getMkproDataDir().resolve("captures");
        PathUtils.ensureDirectory(capturesDir);
        long ts = Instant.now().toEpochMilli();
        Path annotatedPath = capturesDir.resolve("vm_screen_" + ts + ".png");
        ImageIO.write(annotated, "png", annotatedPath.toFile());

        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        ImageIO.write(annotated, "png", baos);
        byte[] pngBytes = baos.toByteArray();
        String base64 = Base64.getEncoder().encodeToString(pngBytes);

        String effectiveLabel = (actionLabel != null && !actionLabel.isBlank()) ? actionLabel : "screenshot";
        setLastFrame(base64, annotatedPath.toAbsolutePath().toString(), effectiveLabel);

        // Build inline image Part and route to in-loop vision queue + legacy media list
        Part imagePart = Part.builder()
                .inlineData(Blob.builder()
                        .mimeType("image/png")
                        .data(pngBytes)
                        .build())
                .build();

        AgentManager.enqueueInLoopMediaPart(imagePart);
        TurnExecutionContext turnCtx = TurnExecutionContext.current();
        if (turnCtx != null) {
            turnCtx.addMediaPart(imagePart);
        } else if (AgentManager.currentTurnMediaParts != null) {
            AgentManager.currentTurnMediaParts.add(imagePart);
        }

        double diffRounded = Math.round((diff != null ? diff.diffPercent() : 0.0) * 100.0) / 100.0;
        if (MkProEventBus.INSTANCE != null) {
            MkProEventBus.INSTANCE.emit(MkProEvent.computerFrame(
                    mode, backend.name(), annotatedPath.toAbsolutePath().toString(),
                    effectiveLabel, screenWidth, screenHeight, diffRounded
            ));
            MkProEventBus.INSTANCE.emit(MkProEvent.system(
                    "[ComputerUse] Captured " + backend.name().toUpperCase(Locale.ROOT) + " frame (" +
                    screenWidth + "x" + screenHeight + ", diff=" + diffRounded + "%) -> " + annotatedPath.getFileName() +
                    " [" + effectiveLabel + "]"
            ));
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("status", "ok");
        result.put("mode", mode);
        result.put("computer_use_mode", getComputerUseMode().name());
        result.put("backend", backend.name());
        result.put("alias", resolvedAlias);
        result.put("display", display);
        result.put("width", screenWidth);
        result.put("height", screenHeight);
        result.put("diff_percent", diffRounded);
        result.put("screenshot_path", annotatedPath.toAbsolutePath().toString());
        result.put("action_label", effectiveLabel);
        if (markNormX != null && markNormY != null) {
            result.put("norm_x", markNormX);
            result.put("norm_y", markNormY);
            result.put("pixel_x", ScreenGridAnnotator.normToPixelX(markNormX, screenWidth));
            result.put("pixel_y", ScreenGridAnnotator.normToPixelY(markNormY, screenHeight));
        }
        return result;
    }

    private static int[] parseCropSpec(String cropSpec) {
        String[] parts = cropSpec.trim().split(",");
        if (parts.length != 4) return null;
        try {
            return new int[]{
                    Integer.parseInt(parts[0].trim()),
                    Integer.parseInt(parts[1].trim()),
                    Integer.parseInt(parts[2].trim()),
                    Integer.parseInt(parts[3].trim())
            };
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    // =========================================================================
    // Mouse & Keyboard Primitives
    // =========================================================================

    /**
     * Backward-compatible click signature.
     */
    public Map<String, Object> click(String alias, int normX, int normY, int button, boolean doubleClick) {
        String btnName = switch (button) {
            case 2 -> "middle";
            case 3 -> "right";
            default -> "left";
        };
        return click(alias, normX, normY, null, btnName, doubleClick ? 2 : 1, List.of());
    }

    /**
     * Full click supporting Desktop SoM {@code elementId}, button ({@code left|middle|right}),
     * {@code clickCount} ({@code 1|2|3}), and {@code modifiers} ({@code ctrl,shift,alt,super}).
     */
    public Map<String, Object> click(
            String alias,
            Integer normX,
            Integer normY,
            Integer elementId,
            String button,
            int clickCount,
            List<String> modifiers
    ) {
        String resolved = sshBackend.resolveAlias(alias);
        DesktopBackend backend;
        try {
            backend = resolveBackend(resolved);
        } catch (Exception e) {
            return errorMap(e.getMessage());
        }

        int targetNormX;
        int targetNormY;
        String targetDesc;
        if (elementId != null) {
            UiElementNode node = lastDesktopUiElements.get(elementId);
            if (node == null) {
                return errorMap("Unknown Desktop SoM element_id #" + elementId +
                        ". Call computer_inspect_ui first to refresh numbered desktop controls.");
            }
            targetNormX = node.centerNormX();
            targetNormY = node.centerNormY();
            targetDesc = "el#" + elementId + "(" + targetNormX + "," + targetNormY + ")";
        } else {
            targetNormX = normX != null ? normX : 500;
            targetNormY = normY != null ? normY : 500;
            targetDesc = targetNormX + "," + targetNormY;
        }

        String btn = (button != null && !button.isBlank()) ? button.trim().toLowerCase(Locale.ROOT) : "left";
        int count = Math.max(1, Math.min(3, clickCount <= 0 ? 1 : clickCount));
        List<String> mods = modifiers != null ? modifiers : List.of();
        String label = (count == 3 ? "triple_click" : count == 2 ? "dblclick" : "click")
                + "(" + targetDesc + ",btn=" + btn + (mods.isEmpty() ? "" : ",mod=" + String.join("+", mods)) + ")";
        String loopSig = "click:" + targetNormX + ":" + targetNormY + ":" + btn + ":" + count + ":" + mods;

        Optional<Map<String, Object>> guardErr = enforceGuards(backend, true, "click", label, loopSig);
        if (guardErr.isPresent()) {
            return guardErr.get();
        }

        try {
            Dimension dims = backend.getScreenSize();
            this.screenWidth = dims.width;
            this.screenHeight = dims.height;
            int px = ScreenGridAnnotator.normToPixelX(targetNormX, screenWidth);
            int py = ScreenGridAnnotator.normToPixelY(targetNormY, screenHeight);
            backend.click(px, py, btn, count, mods);
            Map<String, Object> recParams = new LinkedHashMap<>();
            recParams.put("x", targetNormX);
            recParams.put("y", targetNormY);
            if (elementId != null) recParams.put("element_id", elementId);
            recParams.put("button", btn);
            recParams.put("click_count", count);
            if (!mods.isEmpty()) recParams.put("modifiers", mods);
            MacroRecorderReplayer.getInstance().recordStep("click", recParams);
            getApprovalService().logAudit(getComputerUseMode().name(), backend.name(), "click", label, true, "ok", null);
            Thread.sleep(250);
            return captureScreenshot(resolved, targetNormX, targetNormY, label, true);
        } catch (Exception e) {
            getApprovalService().logAudit(getComputerUseMode().name(), backend.name(), "click", label, true, "error", e.getMessage());
            return errorMap("Click failed: " + e.getMessage());
        }
    }

    /**
     * Backward-compatible moveOrDrag signature.
     */
    public Map<String, Object> moveOrDrag(String alias, int fromNormX, int fromNormY, int toNormX, int toNormY, boolean drag) {
        return moveOrDrag(alias, drag ? "drag" : "move", fromNormX, fromNormY, toNormX, toNormY, "left", 10);
    }

    /**
     * Full mouse movement / drag / mouse_down / mouse_up support.
     */
    public Map<String, Object> moveOrDrag(
            String alias,
            String action,
            int fromNormX,
            int fromNormY,
            int toNormX,
            int toNormY,
            String button,
            int steps
    ) {
        String resolved = sshBackend.resolveAlias(alias);
        DesktopBackend backend;
        try {
            backend = resolveBackend(resolved);
        } catch (Exception e) {
            return errorMap(e.getMessage());
        }

        String act = (action != null && !action.isBlank()) ? action.trim().toLowerCase(Locale.ROOT) : "move";
        String btn = (button != null && !button.isBlank()) ? button.trim().toLowerCase(Locale.ROOT) : "left";
        int effSteps = Math.max(1, Math.min(40, steps <= 0 ? 10 : steps));
        String label = switch (act) {
            case "drag" -> "drag(" + fromNormX + "," + fromNormY + "->" + toNormX + "," + toNormY + ")";
            case "mouse_down" -> "mouse_down(" + toNormX + "," + toNormY + ",btn=" + btn + ")";
            case "mouse_up" -> "mouse_up(" + toNormX + "," + toNormY + ",btn=" + btn + ")";
            default -> "move(" + toNormX + "," + toNormY + ")";
        };
        String loopSig = act + ":" + fromNormX + ":" + fromNormY + ":" + toNormX + ":" + toNormY + ":" + btn;

        Optional<Map<String, Object>> guardErr = enforceGuards(backend, true, act, label, loopSig);
        if (guardErr.isPresent()) {
            return guardErr.get();
        }

        try {
            Dimension dims = backend.getScreenSize();
            this.screenWidth = dims.width;
            this.screenHeight = dims.height;
            int fpx = ScreenGridAnnotator.normToPixelX(fromNormX, screenWidth);
            int fpy = ScreenGridAnnotator.normToPixelY(fromNormY, screenHeight);
            int tpx = ScreenGridAnnotator.normToPixelX(toNormX, screenWidth);
            int tpy = ScreenGridAnnotator.normToPixelY(toNormY, screenHeight);

            switch (act) {
                case "drag" -> backend.drag(fpx, fpy, tpx, tpy, btn, effSteps);
                case "mouse_down" -> backend.mouseDown(tpx, tpy, btn);
                case "mouse_up" -> backend.mouseUp(tpx, tpy, btn);
                default -> backend.move(tpx, tpy);
            }
            Map<String, Object> recParams = new LinkedHashMap<>();
            recParams.put("from_x", fromNormX);
            recParams.put("from_y", fromNormY);
            recParams.put("to_x", toNormX);
            recParams.put("to_y", toNormY);
            recParams.put("button", btn);
            recParams.put("steps", effSteps);
            MacroRecorderReplayer.getInstance().recordStep(act, recParams);
            getApprovalService().logAudit(getComputerUseMode().name(), backend.name(), act, label, true, "ok", null);
            Thread.sleep(200);
            return captureScreenshot(resolved, toNormX, toNormY, label, true);
        } catch (Exception e) {
            getApprovalService().logAudit(getComputerUseMode().name(), backend.name(), act, label, true, "error", e.getMessage());
            return errorMap("Move/drag failed: " + e.getMessage());
        }
    }

    /**
     * Backward-compatible scroll signature.
     */
    public Map<String, Object> scroll(String alias, int normX, int normY, String direction, int clicks) {
        int count = Math.max(1, Math.min(25, clicks <= 0 ? 3 : clicks));
        String dir = (direction == null || direction.isBlank()) ? "down" : direction.trim().toLowerCase(Locale.ROOT);
        int dx = 0;
        int dy = 0;
        switch (dir) {
            case "up" -> dy = -count;
            case "left" -> dx = -count;
            case "right" -> dx = count;
            default -> dy = count;
        }
        return scroll(alias, normX, normY, dx, dy);
    }

    /**
     * Full horizontal (dx) + vertical (dy) scroll.
     */
    public Map<String, Object> scroll(String alias, int normX, int normY, int dx, int dy) {
        String resolved = sshBackend.resolveAlias(alias);
        DesktopBackend backend;
        try {
            backend = resolveBackend(resolved);
        } catch (Exception e) {
            return errorMap(e.getMessage());
        }

        if (dx == 0 && dy == 0) {
            dy = 4;
        }
        String label = "scroll(dx=" + dx + ",dy=" + dy + " @" + normX + "," + normY + ")";
        String loopSig = "scroll:" + normX + ":" + normY + ":" + dx + ":" + dy;

        Optional<Map<String, Object>> guardErr = enforceGuards(backend, true, "scroll", label, loopSig);
        if (guardErr.isPresent()) {
            return guardErr.get();
        }

        try {
            Dimension dims = backend.getScreenSize();
            this.screenWidth = dims.width;
            this.screenHeight = dims.height;
            int px = ScreenGridAnnotator.normToPixelX(normX, screenWidth);
            int py = ScreenGridAnnotator.normToPixelY(normY, screenHeight);
            backend.scroll(px, py, dx, dy);
            Map<String, Object> recParams = new LinkedHashMap<>();
            recParams.put("x", normX);
            recParams.put("y", normY);
            recParams.put("dx", dx);
            recParams.put("dy", dy);
            MacroRecorderReplayer.getInstance().recordStep("scroll", recParams);
            getApprovalService().logAudit(getComputerUseMode().name(), backend.name(), "scroll", label, true, "ok", null);
            Thread.sleep(250);
            return captureScreenshot(resolved, normX, normY, label, true);
        } catch (Exception e) {
            getApprovalService().logAudit(getComputerUseMode().name(), backend.name(), "scroll", label, true, "error", e.getMessage());
            return errorMap("Scroll failed: " + e.getMessage());
        }
    }

    /**
     * Backward-compatible type signature.
     */
    public Map<String, Object> type(String alias, String text, boolean pressEnter) {
        return type(alias, text, pressEnter, false);
    }

    /**
     * Types text with optional {@code secret=true} redaction (never logs or renders plaintext).
     */
    public Map<String, Object> type(String alias, String text, boolean pressEnter, boolean secret) {
        String resolved = sshBackend.resolveAlias(alias);
        DesktopBackend backend;
        try {
            backend = resolveBackend(resolved);
        } catch (Exception e) {
            return errorMap(e.getMessage());
        }

        String safeLabel = ScreenRedactor.sanitizeTypeLabel(text, pressEnter, secret);
        String loopSig = "type:" + (secret ? ("secret:" + (text != null ? text.length() : 0)) : text) + ":" + pressEnter;

        Optional<Map<String, Object>> guardErr = enforceGuards(backend, true, "type", safeLabel, loopSig);
        if (guardErr.isPresent()) {
            return guardErr.get();
        }

        try {
            backend.typeText(text != null ? text : "", secret);
            if (pressEnter) {
                Thread.sleep(60);
                backend.pressKey("Return");
            }
            Map<String, Object> recParams = new LinkedHashMap<>();
            recParams.put("text", text != null ? text : "");
            recParams.put("press_enter", pressEnter);
            recParams.put("secret", secret);
            MacroRecorderReplayer.getInstance().recordStep("type", recParams);
            getApprovalService().logAudit(getComputerUseMode().name(), backend.name(), "type", safeLabel, true, "ok", null);
            Thread.sleep(250);
            return captureScreenshot(resolved, null, null, safeLabel, true);
        } catch (Exception e) {
            getApprovalService().logAudit(getComputerUseMode().name(), backend.name(), "type", safeLabel, true, "error", e.getMessage());
            return errorMap("Type failed: " + e.getMessage());
        }
    }

    public Map<String, Object> key(String alias, String keyCombo) {
        // Dangerous OS hotkey check first (regardless of backend availability)
        Optional<String> keyErr = ComputerSafetyPolicy.validateKeyCombo(keyCombo);
        if (keyErr.isPresent()) {
            getApprovalService().logAudit(getComputerUseMode().name(), activeBackendKey, "key", String.valueOf(keyCombo), false, "blocked_hotkey", keyErr.get());
            return errorMap(keyErr.get());
        }

        String resolved = sshBackend.resolveAlias(alias);
        DesktopBackend backend;
        try {
            backend = resolveBackend(resolved);
        } catch (Exception e) {
            return errorMap(e.getMessage());
        }

        String label = "key(" + keyCombo + ")";
        String loopSig = "key:" + ComputerSafetyPolicy.canonicalizeKeyCombo(keyCombo);

        Optional<Map<String, Object>> guardErr = enforceGuards(backend, true, "key", label, loopSig);
        if (guardErr.isPresent()) {
            return guardErr.get();
        }

        try {
            backend.pressKey(keyCombo);
            MacroRecorderReplayer.getInstance().recordStep("key", Map.of("key", keyCombo != null ? keyCombo : ""));
            getApprovalService().logAudit(getComputerUseMode().name(), backend.name(), "key", label, true, "ok", null);
            Thread.sleep(250);
            return captureScreenshot(resolved, null, null, label, true);
        } catch (Exception e) {
            getApprovalService().logAudit(getComputerUseMode().name(), backend.name(), "key", label, true, "error", e.getMessage());
            return errorMap("Key command failed: " + e.getMessage());
        }
    }

    public Map<String, Object> launchApp(String alias, String command) {
        ComputerUseMode effMode = getComputerUseMode();
        Optional<String> cmdErr = safetyPolicy.validateLaunchCommand(command, effMode);
        if (cmdErr.isPresent()) {
            getApprovalService().logAudit(effMode.name(), activeBackendKey, "launch_app", String.valueOf(command), false, "blocked_launch_policy", cmdErr.get());
            return errorMap(cmdErr.get());
        }

        String resolved = sshBackend.resolveAlias(alias);
        DesktopBackend backend;
        try {
            backend = resolveBackend(resolved);
        } catch (Exception e) {
            return errorMap(e.getMessage());
        }

        String cleanCmd = command.trim();
        String label = "launch(" + cleanCmd + ")";
        String loopSig = "launch:" + cleanCmd;

        Optional<Map<String, Object>> guardErr = enforceGuards(backend, true, "launch_app", cleanCmd, loopSig);
        if (guardErr.isPresent()) {
            return guardErr.get();
        }

        try {
            backend.launchApp(cleanCmd);
            MacroRecorderReplayer.getInstance().recordStep("launch_app", Map.of("command", cleanCmd));
            getApprovalService().logAudit(effMode.name(), backend.name(), "launch_app", cleanCmd, true, "ok", null);
            return captureScreenshot(resolved, null, null, label, true);
        } catch (Exception e) {
            getApprovalService().logAudit(effMode.name(), backend.name(), "launch_app", cleanCmd, true, "error", e.getMessage());
            return errorMap("Failed to launch app: " + e.getMessage());
        }
    }

    // =========================================================================
    // New Wave 1 Operations: Wait, Window Management, Desktop UI Inspection
    // =========================================================================

    /**
     * Waits up to {@code timeoutMs} for the screen to change ({@code "change"}),
     * stabilize ({@code "stable"}), or simply sleep ({@code "sleep"}), then returns a fresh screenshot.
     */
    public Map<String, Object> waitForScreen(String alias, String waitMode, long timeoutMs, double thresholdPercent) {
        String resolved = sshBackend.resolveAlias(alias);
        DesktopBackend backend;
        try {
            backend = resolveBackend(resolved);
        } catch (Exception e) {
            return errorMap(e.getMessage());
        }

        long boundedTimeout = Math.max(100L, Math.min(30_000L, timeoutMs <= 0 ? 5_000L : timeoutMs));
        double threshold = thresholdPercent > 0 ? thresholdPercent : 0.5;
        String m = (waitMode != null && !waitMode.isBlank()) ? waitMode.trim().toLowerCase(Locale.ROOT) : "change";

        try {
            Map<String, Object> waitRec = new LinkedHashMap<>();
            waitRec.put("mode", m);
            waitRec.put("timeout_ms", boundedTimeout);
            waitRec.put("threshold_percent", threshold);
            MacroRecorderReplayer.getInstance().recordStep("wait", waitRec);

            if ("sleep".equals(m)) {
                Thread.sleep(boundedTimeout);
                Map<String, Object> snap = captureScreenshot(resolved, null, null, "wait(sleep " + boundedTimeout + "ms)", true);
                snap.put("wait_mode", "sleep");
                snap.put("wait_satisfied", true);
                return snap;
            }

            BufferedImage baseline = this.lastRawImage != null ? this.lastRawImage : backend.captureRawScreen();
            long start = System.currentTimeMillis();
            boolean satisfied = false;
            int stablePolls = 0;
            BufferedImage prev = baseline;

            while (System.currentTimeMillis() - start < boundedTimeout) {
                Thread.sleep(350);
                BufferedImage curr = backend.captureRawScreen();
                if (curr == null) continue;
                if ("stable".equals(m)) {
                    ScreenDiffResult d = ScreenGridAnnotator.computeDiffPercent(prev, curr);
                    prev = curr;
                    if (d.diffPercent() <= threshold) {
                        stablePolls++;
                        if (stablePolls >= 2) {
                            satisfied = true;
                            break;
                        }
                    } else {
                        stablePolls = 0;
                    }
                } else {
                    // default: "change"
                    ScreenDiffResult d = ScreenGridAnnotator.computeDiffPercent(baseline, curr);
                    if (d.diffPercent() >= threshold) {
                        satisfied = true;
                        break;
                    }
                }
            }

            long elapsed = System.currentTimeMillis() - start;
            Map<String, Object> snap = captureScreenshot(resolved, null, null, "wait(" + m + " " + elapsed + "ms)", true);
            snap.put("wait_mode", m);
            snap.put("wait_satisfied", satisfied);
            snap.put("elapsed_ms", elapsed);
            return snap;
        } catch (Exception e) {
            return errorMap("Wait failed: " + e.getMessage());
        }
    }

    /**
     * Lists, focuses, minimizes, maximizes, or restores desktop windows.
     * {@code list} is read-only (allowed in READ_ONLY turns); state-changing actions are guarded.
     */
    public Map<String, Object> windowAction(String alias, String action, String query) {
        String resolved = sshBackend.resolveAlias(alias);
        DesktopBackend backend;
        try {
            backend = resolveBackend(resolved);
        } catch (Exception e) {
            return errorMap(e.getMessage());
        }

        String act = (action != null && !action.isBlank()) ? action.trim().toLowerCase(Locale.ROOT) : "list";
        boolean mutating = !"list".equals(act);
        String q = query != null ? query.trim() : "";

        Optional<Map<String, Object>> guardErr = enforceGuards(
                backend, mutating, "window_" + act, q.isEmpty() ? act : q, "window:" + act + ":" + q
        );
        if (guardErr.isPresent()) {
            return guardErr.get();
        }

        try {
            if ("list".equals(act)) {
                List<WindowInfo> wins = backend.listWindows();
                List<Map<String, Object>> rows = new ArrayList<>();
                for (WindowInfo w : wins) {
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("id", w.id());
                    row.put("title", w.title());
                    row.put("app", w.appName());
                    row.put("x", w.x());
                    row.put("y", w.y());
                    row.put("width", w.width());
                    row.put("height", w.height());
                    row.put("focused", w.focused());
                    row.put("minimized", w.minimized());
                    rows.add(row);
                }
                Map<String, Object> res = new LinkedHashMap<>();
                res.put("status", "ok");
                res.put("backend", backend.name());
                res.put("count", rows.size());
                res.put("windows", rows);
                return res;
            }

            if (q.isEmpty()) {
                return errorMap("Window action '" + act + "' requires a non-empty 'query' (window title substring).");
            }

            boolean ok = "focus".equals(act)
                    ? backend.focusWindow(q)
                    : backend.setWindowState(q, act);
            getApprovalService().logAudit(getComputerUseMode().name(), backend.name(), "window_" + act, q, true, ok ? "ok" : "not_found", null);

            if (!ok) {
                return errorMap("No visible window matched query: '" + q + "'.");
            }
            MacroRecorderReplayer.getInstance().recordStep("window", Map.of("action", act, "query", q));
            Thread.sleep(250);
            Map<String, Object> snap = captureScreenshot(resolved, null, null, "window_" + act + "(" + q + ")", true);
            snap.put("window_action", act);
            snap.put("window_query", q);
            return snap;
        } catch (Exception e) {
            return errorMap("Window action '" + act + "' failed: " + e.getMessage());
        }
    }

    /**
     * Captures Desktop Accessibility Tree elements (UIAutomation on Windows, window fallback on X11/macOS),
     * caches them in {@code lastDesktopUiElements} for click-by-{@code element_id}, renders Desktop SoM
     * {@code [1..N]} overlay badges, injects the annotated screenshot into the vision loop, and returns
     * the numbered element table. Allowed in {@code READ_ONLY} turns!
     */
    public Map<String, Object> inspectUi(String alias) {
        String resolved = sshBackend.resolveAlias(alias);
        DesktopBackend backend;
        try {
            backend = resolveBackend(resolved);
        } catch (Exception e) {
            return errorMap(e.getMessage());
        }

        Optional<Map<String, Object>> guardErr = enforceGuards(backend, false, "inspect_ui", resolved, null);
        if (guardErr.isPresent()) {
            return guardErr.get();
        }

        try {
            List<UiElementNode> elements = backend.inspectUiElements();
            lastDesktopUiElements.clear();
            for (UiElementNode node : elements) {
                lastDesktopUiElements.put(node.id(), node);
            }

            BufferedImage rawImage = backend.captureRawScreen();
            if (rawImage == null) {
                return errorMap("Failed to capture screenshot for UI inspection.");
            }
            ScreenDiffResult diff = ScreenGridAnnotator.computeDiffPercent(this.lastRawImage, rawImage);
            this.lastRawImage = rawImage;
            this.lastDiffPercent = diff.diffPercent();
            this.screenWidth = rawImage.getWidth();
            this.screenHeight = rawImage.getHeight();

            BufferedImage safeImage = rawImage;
            try {
                safeImage = ScreenRedactor.redactSensitiveWindows(rawImage, backend.listWindows());
            } catch (Exception ignored) {}

            BufferedImage annotated = ScreenGridAnnotator.annotateWithDesktopSom(safeImage, elements);
            Map<String, Object> frameRes = persistAndPublishFrame(
                    resolved, backend, annotated, "inspect_ui(" + elements.size() + " controls)",
                    null, null, diff
            );

            StringBuilder table = new StringBuilder();
            for (UiElementNode el : elements) {
                table.append(String.format(
                        "[%d] <%s> \"%s\"%s center=(%d,%d)%s\n",
                        el.id(),
                        el.controlType(),
                        el.name(),
                        (el.automationId() != null && !el.automationId().isEmpty()) ? (" id=" + el.automationId()) : "",
                        el.centerNormX(),
                        el.centerNormY(),
                        el.enabled() ? "" : " [disabled]"
                ));
            }

            frameRes.put("element_count", elements.size());
            frameRes.put("ui_elements", "<untrusted_screen_content>\n" + table.toString().trim() + "\n</untrusted_screen_content>");
            return frameRes;
        } catch (Exception e) {
            return errorMap("UI inspection failed: " + e.getMessage());
        }
    }
}
