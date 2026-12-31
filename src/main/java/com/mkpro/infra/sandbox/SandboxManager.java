package com.mkpro.infra.sandbox;

import com.mkpro.CentralMemory;
import com.mkpro.api.engine.TurnExecutionContext;
import com.mkpro.infra.computer.ComputerUseMode;
import com.mkpro.infra.computer.DesktopBackend;
import com.mkpro.infra.computer.backend.DockerDesktopBackend;
import com.mkpro.infra.computer.backend.X11CommandBuilder;
import com.mkpro.infra.ssh.AuthType;
import com.mkpro.infra.ssh.SshSessionManager;
import com.mkpro.security.ShellExecutor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.awt.*;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.List;
import java.util.concurrent.*;

/**
 * Central coordinator for Multi-Sandbox Fleet Management.
 *
 * <p>Manages {@link SandboxRegistry} profiles, isolated {@link SandboxRuntime} instances via
 * {@link DesktopBackendPool}, active sandbox routing, per-sandbox shell execution, concurrent
 * virtual-thread fleet fan-out ({@link #execOnMany}), and concurrent health probing ({@link #checkAllHealth}).
 */
public class SandboxManager {

    private static final Logger logger = LoggerFactory.getLogger(SandboxManager.class);

    private static final SandboxManager INSTANCE = new SandboxManager();

    public static SandboxManager getInstance() {
        return INSTANCE;
    }

    /**
     * Standardized execution result returned by {@link #exec} and {@link #execOnMany}.
     */
    public record SandboxExecResult(
            String sandboxId,
            SandboxType type,
            int exitCode,
            String stdout,
            String stderr,
            long durationMs,
            String error
    ) {
        public SandboxExecResult {
            sandboxId = sandboxId != null ? sandboxId : "default";
            type = type != null ? type : SandboxType.SSH_VM;
            stdout = stdout != null ? stdout : "";
            stderr = stderr != null ? stderr : "";
            error = error != null ? error : "";
        }

        public boolean isSuccess() {
            return exitCode == 0 && error.isBlank();
        }

        public Map<String, Object> toMap() {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("sandbox_id", sandboxId);
            map.put("type", type.name());
            map.put("success", isSuccess());
            map.put("exit_code", exitCode);
            map.put("stdout", stdout);
            map.put("stderr", stderr);
            map.put("duration_ms", durationMs);
            if (!error.isBlank()) {
                map.put("error", error);
            }
            return map;
        }
    }

    private final SandboxRegistry registry;
    private final DesktopBackendPool backendPool;
    private final SshSessionManager sshSessionManager;
    private final boolean allowGlobalCentralMemoryFallback;
    private volatile CentralMemory centralMemory;
    private final ConcurrentHashMap<String, SandboxRuntime> runtimes = new ConcurrentHashMap<>();
    private volatile String activeSandboxId = "default";

    private SandboxManager() {
        this(new SandboxRegistry(), new DesktopBackendPool(), SshSessionManager.getInstance(), null, true);
    }

    /**
     * Testable constructor with explicit dependencies.
     */
    public SandboxManager(SandboxRegistry registry,
                          DesktopBackendPool backendPool,
                          SshSessionManager sshSessionManager,
                          CentralMemory centralMemory) {
        this(registry, backendPool, sshSessionManager, centralMemory, false);
    }

    private SandboxManager(SandboxRegistry registry,
                           DesktopBackendPool backendPool,
                           SshSessionManager sshSessionManager,
                           CentralMemory centralMemory,
                           boolean allowGlobalCentralMemoryFallback) {
        this.registry = Objects.requireNonNull(registry, "registry must not be null");
        this.backendPool = backendPool != null ? backendPool : new DesktopBackendPool();
        this.sshSessionManager = sshSessionManager != null ? sshSessionManager : SshSessionManager.getInstance();
        this.centralMemory = centralMemory;
        this.allowGlobalCentralMemoryFallback = allowGlobalCentralMemoryFallback;
        if (centralMemory != null) {
            this.registry.setCentralMemory(centralMemory);
        }
    }

    /**
     * Initializes the registry, migrates any legacy {@code ssh_sandbox_config} entry idempotently,
     * and asynchronously auto-connects profiles with {@code autoConnect == true} without blocking startup.
     */
    public void initialize(CentralMemory cm) {
        if (cm != null) {
            this.centralMemory = cm;
            this.registry.setCentralMemory(cm);
        }
        try {
            this.registry.load();
            this.registry.migrateLegacyDefault(resolveCentralMemory());
            String savedActive = this.registry.getSavedActiveSandboxId();
            if (savedActive != null && !savedActive.isBlank()) {
                this.activeSandboxId = savedActive;
            }
        } catch (Exception e) {
            logger.warn("SandboxManager initialization warning: {}", e.getMessage());
        }

        // Auto-connect flagged profiles asynchronously on virtual threads (never blocks startup)
        List<SandboxProfile> autoTargets = new ArrayList<>();
        for (SandboxProfile profile : this.registry.listProfiles()) {
            if (profile.isAutoConnect() && profile.getType() != SandboxType.LOCAL) {
                autoTargets.add(profile);
            }
        }
        if (!autoTargets.isEmpty()) {
            for (SandboxProfile target : autoTargets) {
                Thread.ofVirtual()
                        .name("sandbox-autoconnect-" + target.getId())
                        .start(() -> {
                            try {
                                if (isConnected(target.getId())) {
                                    return;
                                }
                                System.out.println("\u001b[34m[Sandbox] Auto-connecting '" + target.getId()
                                        + "' (" + target.getType() + ": " + target.getEndpointSummary() + ")...\u001b[0m");
                                connect(target.getId());
                                System.out.println("\u001b[32m[Sandbox] Auto-connected '" + target.getId() + "' successfully.\u001b[0m");
                            } catch (Exception e) {
                                System.out.println("\u001b[33m[Sandbox] Auto-connect skipped/failed for '" + target.getId()
                                        + "': " + e.getMessage() + "\u001b[0m");
                            }
                        });
            }
        }
    }

    private CentralMemory resolveCentralMemory() {
        if (this.centralMemory != null) {
            return this.centralMemory;
        }
        if (!allowGlobalCentralMemoryFallback) {
            return null;
        }
        try {
            return CentralMemory.getInstance();
        } catch (Exception ignored) {
            return null;
        }
    }

    public SandboxRegistry getRegistry() {
        return registry;
    }

    public DesktopBackendPool getBackendPool() {
        return backendPool;
    }

    public SshSessionManager getSshSessionManager() {
        return sshSessionManager;
    }

    public String getActiveSandboxId() {
        String id = this.activeSandboxId;
        return (id != null && !id.isBlank()) ? id : "default";
    }

    public void setActiveSandboxId(String id) {
        if (id == null || id.isBlank()) {
            this.activeSandboxId = "default";
            return;
        }
        String valid = SandboxProfile.validateId(id);
        this.activeSandboxId = valid;
        try {
            if (registry.getProfile(valid).isPresent()) {
                registry.setSavedActiveSandboxId(valid);
            }
        } catch (Exception ignored) {}
    }

    /**
     * Resolves the effective sandbox ID according to precedence:
     * <ol>
     *   <li>Explicit non-blank {@code explicitAlias}</li>
     *   <li>Per-turn {@link TurnExecutionContext#current()} sandbox ID (if bound)</li>
     *   <li>{@link #activeSandboxId}</li>
     *   <li>{@code "default"}</li>
     * </ol>
     */
    public String resolveSandboxId(String explicitAlias) {
        if (explicitAlias != null && !explicitAlias.isBlank()) {
            return explicitAlias.trim();
        }
        TurnExecutionContext turnCtx = TurnExecutionContext.current();
        if (turnCtx != null && turnCtx.getSandboxId() != null && !turnCtx.getSandboxId().isBlank()) {
            return turnCtx.getSandboxId().trim();
        }
        String active = this.activeSandboxId;
        if (active != null && !active.isBlank()) {
            return active.trim();
        }
        return "default";
    }

    /**
     * Returns or creates the isolated {@link SandboxRuntime} for {@code sandboxId},
     * synchronizing its profile and backend if the profile changed in {@link SandboxRegistry}.
     */
    public SandboxRuntime getOrCreateRuntime(String sandboxId) {
        String id = resolveSandboxId(sandboxId);
        SandboxProfile profile = resolveProfileOrSynthetic(id);
        DesktopBackend backend = backendPool.getOrCreate(profile);

        return runtimes.compute(id, (key, existing) -> {
            if (existing == null) {
                ComputerUseMode initialMode = profile.getType() == SandboxType.LOCAL
                        ? ComputerUseMode.LOCAL_SUPERVISED
                        : ComputerUseMode.VM_ONLY;
                DesktopSessionState state = new DesktopSessionState(profile.getDisplay(), initialMode);
                return new SandboxRuntime(profile, backend, state);
            }
            existing.updateProfileAndBackend(profile, backend);
            return existing;
        });
    }

    /**
     * Evicts a cached runtime and backend (e.g., after profile deletion or reconfiguration).
     */
    public void evictRuntime(String sandboxId) {
        if (sandboxId == null || sandboxId.isBlank()) {
            return;
        }
        String key = sandboxId.trim();
        runtimes.remove(key);
        backendPool.evict(key);
    }

    private SandboxProfile resolveProfileOrSynthetic(String id) {
        Optional<SandboxProfile> saved = registry.getProfile(id);
        if (saved.isPresent()) {
            return saved.get();
        }
        if ("local".equalsIgnoreCase(id)) {
            return SandboxProfile.builtInLocal();
        }
        SandboxProfile synthetic = new SandboxProfile(SandboxProfile.sanitizeId(id), SandboxType.SSH_VM);
        synthetic.setName(id);
        return synthetic;
    }

    /**
     * Connects to the specified sandbox using its saved {@link SandboxProfile} and encrypted vault credentials.
     */
    public Map<String, Object> connect(String sandboxId) throws Exception {
        String id = resolveSandboxId(sandboxId);
        SandboxProfile profile = registry.getProfile(id)
                .orElseThrow(() -> new IllegalArgumentException(
                        "No sandbox profile found for '" + id + "'. Add it first with /sandbox add ssh|docker ..."
                ));

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("sandbox_id", id);
        result.put("type", profile.getType().name());

        switch (profile.getType()) {
            case LOCAL -> {
                getOrCreateRuntime(id);
                result.put("status", "ok");
                result.put("connected", true);
                result.put("message", "Local sandbox '" + id + "' is ready.");
                return result;
            }
            case DOCKER -> {
                SandboxRuntime runtime = getOrCreateRuntime(id);
                DockerDesktopBackend dockerBackend = (DockerDesktopBackend) runtime.getBackend();
                if (dockerBackend.isAvailable()) {
                    result.put("status", "ok");
                    result.put("connected", true);
                    result.put("container", dockerBackend.getContainerName());
                    result.put("display", dockerBackend.getDisplay());
                    result.put("message", "Docker sandbox '" + id + "' is already running.");
                    return result;
                }
                Map<String, Object> initRes = dockerBackend.initDockerDesktop(
                        profile.getDockerImage(), profile.getEffectiveContainerName());
                if (!"ok".equals(initRes.get("status"))) {
                    throw new IllegalStateException(String.valueOf(
                            initRes.getOrDefault("error", "Failed to start Docker sandbox '" + id + "'")));
                }
                result.putAll(initRes);
                result.put("sandbox_id", id);
                result.put("connected", true);
                return result;
            }
            case SSH_VM -> {
                if (profile.getHost().isBlank() || profile.getUsername().isBlank()) {
                    throw new IllegalArgumentException(
                            "SSH sandbox '" + id + "' is missing host or username.");
                }
                CentralMemory cm = resolveCentralMemory();
                SandboxSecretBundle secrets = cm != null ? cm.getSandboxSecrets(id) : null;
                String password = secrets != null ? secrets.password() : "";
                String passphrase = secrets != null ? secrets.passphrase() : "";
                String keyContent = secrets != null ? secrets.privateKeyContent() : "";
                String keyPath = profile.getPrivateKeyPath();

                // Support env:VAR_NAME secret references without storing secrets in YAML
                if (password.isBlank() && profile.getSecretRef().startsWith("env:")) {
                    String envVar = profile.getSecretRef().substring("env:".length()).trim();
                    if (!envVar.isBlank()) {
                        String envVal = System.getenv(envVar);
                        if (envVal != null && !envVal.isBlank()) {
                            password = envVal;
                        }
                    }
                }

                AuthType authType = profile.getAuthType();
                if ((authType == AuthType.PASSWORD || authType == null) && password.isBlank()) {
                    if (!keyPath.isBlank()) {
                        authType = AuthType.KEY_FILE;
                    } else if (!keyContent.isBlank()) {
                        authType = AuthType.KEY_CONTENT;
                    }
                }

                SshSessionManager.SshSessionEntry entry = sshSessionManager.connect(
                        profile.getHost(),
                        profile.getPort(),
                        profile.getUsername(),
                        password,
                        keyPath,
                        keyContent,
                        passphrase,
                        authType,
                        id,
                        profile.isAutoConnect(),
                        false // Do not overwrite legacy single-host ssh_sandbox_config
                );
                getOrCreateRuntime(id);
                result.put("status", "ok");
                result.put("connected", entry.isConnected());
                result.put("endpoint", entry.getUsername() + "@" + entry.getHost() + ":" + entry.getPort());
                return result;
            }
        }
        return result;
    }

    /**
     * Disconnects the specified sandbox.
     */
    public boolean disconnect(String sandboxId) {
        String id = resolveSandboxId(sandboxId);
        Optional<SandboxProfile> opt = registry.getProfile(id);
        SandboxType type = opt.map(SandboxProfile::getType)
                .orElse("local".equalsIgnoreCase(id) ? SandboxType.LOCAL : SandboxType.SSH_VM);

        return switch (type) {
            case LOCAL -> true;
            case DOCKER -> {
                DesktopBackend backend = backendPool.get(id);
                if (backend instanceof DockerDesktopBackend ddb) {
                    yield ddb.stopContainer();
                }
                if (opt.isPresent()) {
                    DockerDesktopBackend ddb = new DockerDesktopBackend(
                            opt.get().getEffectiveContainerName(),
                            opt.get().getDockerImage(),
                            opt.get().getDisplay());
                    yield ddb.stopContainer();
                }
                yield false;
            }
            case SSH_VM -> sshSessionManager.disconnect(id);
        };
    }

    /**
     * Disconnects all active SSH sandbox sessions cleanly.
     */
    public void disconnectAll() {
        sshSessionManager.disconnectAll();
    }

    /**
     * Checks whether the specified sandbox currently has an active connection / running container.
     */
    public boolean isConnected(String sandboxId) {
        String id = resolveSandboxId(sandboxId);
        Optional<SandboxProfile> opt = registry.getProfile(id);
        SandboxType type = opt.map(SandboxProfile::getType)
                .orElse("local".equalsIgnoreCase(id) ? SandboxType.LOCAL : SandboxType.SSH_VM);

        return switch (type) {
            case LOCAL -> true;
            case DOCKER -> {
                DesktopBackend b = opt.map(backendPool::getOrCreate).orElseGet(() -> backendPool.get(id));
                yield b != null && b.isAvailable();
            }
            case SSH_VM -> sshSessionManager.hasActiveSession(id);
        };
    }

    /**
     * Executes a shell command on a single sandbox, applying {@link SandboxProfile#getDefaultWorkdir()}
     * when configured.
     */
    public SandboxExecResult exec(String sandboxId, String command, int timeoutSec) {
        String id = resolveSandboxId(sandboxId);
        SandboxProfile profile = resolveProfileOrSynthetic(id);
        SandboxType type = profile.getType();
        int effTimeout = timeoutSec > 0 ? timeoutSec : 30;
        String workdir = profile.getDefaultWorkdir();
        long start = System.currentTimeMillis();

        try {
            return switch (type) {
                case LOCAL -> {
                    ShellExecutor executor = new ShellExecutor(effTimeout, 100 * 1024);
                    ShellExecutor.ExecutionResult res = executor.execute(command, workdir.isBlank() ? null : workdir);
                    String err = res.isTimedOut() ? "Command timed out after " + effTimeout + "s" : "";
                    yield new SandboxExecResult(
                            id, SandboxType.LOCAL, res.getExitCode(),
                            res.getStdout(), res.getStderr(), res.getDurationMs(), err
                    );
                }
                case DOCKER -> {
                    String effectiveCmd = applyUnixWorkdir(workdir, command);
                    List<String> argv = DockerDesktopBackend.buildDockerExecArgs(
                            profile.getEffectiveContainerName(), profile.getDisplay(), effectiveCmd);
                    yield runLocalProcess(id, SandboxType.DOCKER, argv, effTimeout);
                }
                case SSH_VM -> {
                    String effectiveCmd = applyUnixWorkdir(workdir, command);
                    SshSessionManager.CommandResult res = sshSessionManager.executeCommand(id, effectiveCmd, effTimeout);
                    yield new SandboxExecResult(
                            id, SandboxType.SSH_VM, res.getExitCode(),
                            res.getStdout(), res.getStderr(), res.getDurationMs(), ""
                    );
                }
            };
        } catch (Exception e) {
            long elapsed = System.currentTimeMillis() - start;
            return new SandboxExecResult(id, type, -1, "", "", elapsed,
                    e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
        }
    }

    /**
     * Resolves a fleet selector ({@code "all"}, {@code "tag:<tag>"}, or comma-separated IDs
     * {@code "box-a,box-b"}) into an ordered, deduplicated list of sandbox IDs.
     */
    public List<String> resolveSelector(String selector) {
        if (selector == null || selector.isBlank()) {
            return List.of(getActiveSandboxId());
        }
        String trimmed = selector.trim();
        LinkedHashSet<String> ids = new LinkedHashSet<>();

        if ("all".equalsIgnoreCase(trimmed)) {
            for (SandboxProfile p : registry.listProfiles()) {
                ids.add(p.getId());
            }
            return new ArrayList<>(ids);
        }

        if (trimmed.toLowerCase(Locale.ROOT).startsWith("tag:")) {
            String tag = trimmed.substring("tag:".length()).trim();
            for (SandboxProfile p : registry.findByTag(tag)) {
                ids.add(p.getId());
            }
            return new ArrayList<>(ids);
        }

        for (String part : trimmed.split(",")) {
            String id = part.trim();
            if (!id.isEmpty()) {
                ids.add(id);
            }
        }
        return new ArrayList<>(ids);
    }

    /**
     * Executes a shell command concurrently across multiple sandboxes selected by {@code selector}
     * ({@code "all"}, {@code "tag:<tag>"}, or comma-separated IDs {@code "box-a,box-b"}) using
     * Java 21 virtual threads.
     */
    public Map<String, SandboxExecResult> execOnMany(String selector, String command, int timeoutSec) {
        List<String> targets = resolveSelector(selector);
        Map<String, SandboxExecResult> results = new LinkedHashMap<>();
        if (targets.isEmpty()) {
            return results;
        }

        TurnExecutionContext parentCtx = TurnExecutionContext.snapshot();
        Map<String, Future<SandboxExecResult>> futures = new LinkedHashMap<>();

        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (String targetId : targets) {
                futures.put(targetId, executor.submit(() -> {
                    TurnExecutionContext prev = TurnExecutionContext.attach(parentCtx);
                    try {
                        return exec(targetId, command, timeoutSec);
                    } finally {
                        TurnExecutionContext.detach(prev);
                    }
                }));
            }

            long waitSec = Math.max(10L, (timeoutSec > 0 ? timeoutSec : 30L) + 15L);
            for (Map.Entry<String, Future<SandboxExecResult>> entry : futures.entrySet()) {
                String targetId = entry.getKey();
                try {
                    results.put(targetId, entry.getValue().get(waitSec, TimeUnit.SECONDS));
                } catch (Exception e) {
                    SandboxType type = resolveProfileOrSynthetic(targetId).getType();
                    results.put(targetId, new SandboxExecResult(
                            targetId, type, -1, "", "", 0L,
                            "Execution failed: " + (e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName())
                    ));
                }
            }
        }
        return results;
    }

    /**
     * Probes a single sandbox for connection status, reachability, round-trip latency, and X11 display readiness.
     */
    public SandboxHealth checkHealth(String sandboxId) {
        String id = resolveSandboxId(sandboxId);
        SandboxProfile profile = resolveProfileOrSynthetic(id);
        SandboxType type = profile.getType();
        long start = System.currentTimeMillis();

        try {
            return switch (type) {
                case LOCAL -> {
                    boolean displayReady = !GraphicsEnvironment.isHeadless();
                    long latency = System.currentTimeMillis() - start;
                    yield new SandboxHealth(
                            id, SandboxType.LOCAL, true, true, latency, displayReady,
                            displayReady ? "Local host ready" : "Local host ready (headless)",
                            System.currentTimeMillis()
                    );
                }
                case DOCKER -> {
                    DockerDesktopBackend ddb = (DockerDesktopBackend) backendPool.getOrCreate(profile);
                    boolean running = ddb.isAvailable();
                    long latency = System.currentTimeMillis() - start;
                    if (!running) {
                        yield new SandboxHealth(
                                id, SandboxType.DOCKER, false, false, latency, false,
                                "Docker container '" + ddb.getContainerName() + "' is not running",
                                System.currentTimeMillis()
                        );
                    }
                    boolean displayReady = ddb.isDisplayReady();
                    yield new SandboxHealth(
                            id, SandboxType.DOCKER, true, true, latency, displayReady,
                            displayReady ? "Container running & display ready" : "Container running (X11 display not started)",
                            System.currentTimeMillis()
                    );
                }
                case SSH_VM -> {
                    boolean connected = sshSessionManager.hasActiveSession(id);
                    if (!connected) {
                        long latency = System.currentTimeMillis() - start;
                        yield new SandboxHealth(
                                id, SandboxType.SSH_VM, false, false, latency, false,
                                "SSH session disconnected",
                                System.currentTimeMillis()
                        );
                    }
                    String disp = X11CommandBuilder.sanitizeDisplay(profile.getDisplay());
                    String xSocket = X11CommandBuilder.displaySocketPath(disp);
                    SshSessionManager.CommandResult probe = sshSessionManager.executeCommand(
                            id,
                            "echo MKPRO_PING && ([ -e " + xSocket + " ] && echo DISP_READY || echo DISP_DOWN)",
                            5
                    );
                    long latency = System.currentTimeMillis() - start;
                    String out = probe.getStdout() != null ? probe.getStdout() : "";
                    boolean reachable = probe.isSuccess() && out.contains("MKPRO_PING");
                    boolean displayReady = out.contains("DISP_READY");
                    String msg = reachable
                            ? (displayReady ? "SSH reachable & display " + disp + " ready" : "SSH reachable (display " + disp + " not running)")
                            : "SSH probe failed (exit=" + probe.getExitCode() + ")";
                    yield new SandboxHealth(
                            id, SandboxType.SSH_VM, true, reachable, latency, displayReady, msg,
                            System.currentTimeMillis()
                    );
                }
            };
        } catch (Exception e) {
            long latency = System.currentTimeMillis() - start;
            return new SandboxHealth(
                    id, type, false, false, latency, false,
                    e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName(),
                    System.currentTimeMillis()
            );
        }
    }

    /**
     * Probes all registered sandboxes concurrently on Java 21 virtual threads.
     */
    public List<SandboxHealth> checkAllHealth() {
        List<SandboxProfile> profiles = registry.listProfiles();
        List<SandboxHealth> results = new ArrayList<>();
        if (profiles.isEmpty()) {
            return results;
        }

        List<Future<SandboxHealth>> futures = new ArrayList<>();
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (SandboxProfile p : profiles) {
                futures.add(executor.submit(() -> checkHealth(p.getId())));
            }
            for (int i = 0; i < profiles.size(); i++) {
                SandboxProfile p = profiles.get(i);
                try {
                    results.add(futures.get(i).get(15, TimeUnit.SECONDS));
                } catch (Exception e) {
                    results.add(new SandboxHealth(
                            p.getId(), p.getType(), false, false, 0L, false,
                            "Health probe failed: " + e.getMessage(),
                            System.currentTimeMillis()
                    ));
                }
            }
        }
        return results;
    }

    /**
     * Wraps a Unix command with {@code cd '<workdir>' && <cmd>} when a default workdir is configured.
     */
    public static String applyUnixWorkdir(String workdir, String command) {
        if (workdir == null || workdir.isBlank()) {
            return command;
        }
        String escaped = workdir.trim().replace("'", "'\"'\"'");
        return "cd '" + escaped + "' && " + command;
    }

    private static SandboxExecResult runLocalProcess(String sandboxId, SandboxType type, List<String> argv, int timeoutSec) {
        long start = System.currentTimeMillis();
        try {
            ProcessBuilder pb = new ProcessBuilder(argv);
            Process proc = pb.start();
            ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
            ByteArrayOutputStream errBuf = new ByteArrayOutputStream();

            Thread tOut = Thread.ofVirtual().start(() -> copyStream(proc.getInputStream(), outBuf));
            Thread tErr = Thread.ofVirtual().start(() -> copyStream(proc.getErrorStream(), errBuf));

            boolean finished = proc.waitFor(timeoutSec, TimeUnit.SECONDS);
            if (!finished) {
                proc.destroyForcibly();
                tOut.join(2000);
                tErr.join(2000);
                return new SandboxExecResult(
                        sandboxId, type, -1,
                        outBuf.toString(StandardCharsets.UTF_8),
                        errBuf.toString(StandardCharsets.UTF_8),
                        System.currentTimeMillis() - start,
                        "Command timed out after " + timeoutSec + "s"
                );
            }
            tOut.join(2000);
            tErr.join(2000);
            return new SandboxExecResult(
                    sandboxId, type, proc.exitValue(),
                    outBuf.toString(StandardCharsets.UTF_8),
                    errBuf.toString(StandardCharsets.UTF_8),
                    System.currentTimeMillis() - start,
                    ""
            );
        } catch (Exception e) {
            return new SandboxExecResult(
                    sandboxId, type, -1, "", "",
                    System.currentTimeMillis() - start,
                    e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName()
            );
        }
    }

    private static void copyStream(InputStream in, ByteArrayOutputStream out) {
        try {
            byte[] buf = new byte[4096];
            int r;
            while ((r = in.read(buf)) != -1) {
                out.write(buf, 0, r);
            }
        } catch (Exception ignored) {}
    }
}
