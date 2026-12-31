package com.mkpro.tools;

import static com.mkpro.ui.AnsiColors.*;

import com.google.adk.tools.BaseTool;
import com.google.adk.tools.ToolContext;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.genai.types.FunctionDeclaration;
import com.google.genai.types.Schema;
import com.mkpro.api.engine.TurnExecutionContext;
import com.mkpro.api.security.ApprovalPolicy;
import com.mkpro.infra.sandbox.SandboxHealth;
import com.mkpro.infra.sandbox.SandboxManager;
import com.mkpro.infra.sandbox.SandboxProfile;
import com.mkpro.infra.sandbox.SandboxType;
import io.reactivex.rxjava3.core.Single;

import java.util.*;

/**
 * SandboxTools exposes Multi-Sandbox Fleet Management as 6 ADK {@link BaseTool}s:
 * <ul>
 *   <li>{@code sandbox_list} — list saved sandboxes with connection/active status</li>
 *   <li>{@code sandbox_connect} — connect a saved SSH VM, Docker, or Local sandbox</li>
 *   <li>{@code sandbox_disconnect} — disconnect a sandbox</li>
 *   <li>{@code sandbox_use} — switch the active default sandbox</li>
 *   <li>{@code sandbox_exec} — execute commands on one sandbox or fan-out across {@code all}, {@code tag:<tag>}, or comma-separated IDs</li>
 *   <li>{@code sandbox_health} — check connectivity, latency, and X11 display readiness</li>
 * </ul>
 */
public class SandboxTools {

    private static String firstNonBlank(Map<String, Object> args, String... keys) {
        if (args == null) return null;
        for (String key : keys) {
            Object val = args.get(key);
            if (val != null) {
                String s = String.valueOf(val).trim();
                if (!s.isEmpty()) {
                    return s;
                }
            }
        }
        return null;
    }

    private static int getIntArg(Map<String, Object> args, int defaultVal, String... keys) {
        if (args == null) return defaultVal;
        for (String key : keys) {
            Object val = args.get(key);
            if (val instanceof Number n) {
                return n.intValue();
            }
            if (val instanceof String s && !s.isBlank()) {
                try {
                    return Integer.parseInt(s.trim());
                } catch (NumberFormatException ignored) {}
            }
        }
        return defaultVal;
    }

    public static BaseTool createListTool() {
        return createListTool(SandboxManager.getInstance());
    }

    public static BaseTool createListTool(SandboxManager manager) {
        final SandboxManager mgr = manager != null ? manager : SandboxManager.getInstance();
        return new BaseTool(
                "sandbox_list",
                "Lists all configured sandboxes (SSH VMs, Docker containers, and built-in local) with ID, name, type, host/container, tags, connection status, and active marker."
        ) {
            @Override
            public Optional<FunctionDeclaration> declaration() {
                return Optional.of(FunctionDeclaration.builder()
                        .name(name())
                        .description(description())
                        .parameters(Schema.builder()
                                .type("OBJECT")
                                .properties(Collections.emptyMap())
                                .build())
                        .build());
            }

            @Override
            public Single<Map<String, Object>> runAsync(Map<String, Object> args, ToolContext toolContext) {
                return Single.fromCallable(() -> {
                    String activeId = mgr.getActiveSandboxId();
                    List<SandboxProfile> profiles = mgr.getRegistry().listProfiles();
                    List<Map<String, Object>> items = new ArrayList<>();
                    for (SandboxProfile p : profiles) {
                        Map<String, Object> row = new LinkedHashMap<>();
                        row.put("id", p.getId());
                        row.put("name", p.getName());
                        row.put("type", p.getType().name());
                        if (p.getType() == SandboxType.SSH_VM) {
                            row.put("host", p.getHost());
                            row.put("port", p.getPort());
                            row.put("username", p.getUsername());
                        } else if (p.getType() == SandboxType.DOCKER) {
                            row.put("container", p.getEffectiveContainerName());
                            row.put("docker_image", p.getDockerImage());
                        } else {
                            row.put("host", "localhost");
                        }
                        row.put("endpoint", p.getEndpointSummary());
                        row.put("display", p.getDisplay());
                        row.put("workdir", p.getDefaultWorkdir());
                        row.put("tags", new ArrayList<>(p.getTags()));
                        row.put("connected", mgr.isConnected(p.getId()));
                        row.put("active", p.getId().equals(activeId));
                        items.add(row);
                    }
                    Map<String, Object> resp = new LinkedHashMap<>();
                    resp.put("status", "ok");
                    resp.put("active_sandbox", activeId);
                    resp.put("count", items.size());
                    resp.put("sandboxes", items);
                    return resp;
                });
            }
        };
    }

    public static BaseTool createConnectTool() {
        return createConnectTool(SandboxManager.getInstance());
    }

    public static BaseTool createConnectTool(SandboxManager manager) {
        final SandboxManager mgr = manager != null ? manager : SandboxManager.getInstance();
        return new BaseTool(
                "sandbox_connect",
                "Connects to a configured sandbox (SSH VM, Docker container, or local) by ID using its saved profile and encrypted vault credentials."
        ) {
            @Override
            public Optional<FunctionDeclaration> declaration() {
                return Optional.of(FunctionDeclaration.builder()
                        .name(name())
                        .description(description())
                        .parameters(Schema.builder()
                                .type("OBJECT")
                                .properties(ImmutableMap.of(
                                        "sandbox", Schema.builder().type("STRING").description("Sandbox ID to connect (defaults to active sandbox).").build(),
                                        "id", Schema.builder().type("STRING").description("Alias for 'sandbox' ID.").build()
                                ))
                                .build())
                        .build());
            }

            @Override
            public Single<Map<String, Object>> runAsync(Map<String, Object> args, ToolContext toolContext) {
                return Single.fromCallable(() -> {
                    String target = firstNonBlank(args, "sandbox", "id");
                    String resolved = mgr.resolveSandboxId(target);
                    System.out.println(ANSI_BLUE + "[Sandbox] Connecting '" + resolved + "'..." + ANSI_RESET);
                    try {
                        Map<String, Object> res = mgr.connect(resolved);
                        System.out.println(ANSI_GREEN + "[Sandbox] Connected '" + resolved + "'" + ANSI_RESET);
                        return res;
                    } catch (Exception e) {
                        String err = "Failed to connect sandbox '" + resolved + "': " + e.getMessage();
                        System.err.println(ANSI_RED + "[Sandbox] " + err + ANSI_RESET);
                        return Map.of("status", "error", "sandbox_id", resolved, "error", err);
                    }
                });
            }
        };
    }

    public static BaseTool createDisconnectTool() {
        return createDisconnectTool(SandboxManager.getInstance());
    }

    public static BaseTool createDisconnectTool(SandboxManager manager) {
        final SandboxManager mgr = manager != null ? manager : SandboxManager.getInstance();
        return new BaseTool(
                "sandbox_disconnect",
                "Disconnects an active sandbox session or stops a Docker desktop sandbox by ID."
        ) {
            @Override
            public Optional<FunctionDeclaration> declaration() {
                return Optional.of(FunctionDeclaration.builder()
                        .name(name())
                        .description(description())
                        .parameters(Schema.builder()
                                .type("OBJECT")
                                .properties(ImmutableMap.of(
                                        "sandbox", Schema.builder().type("STRING").description("Sandbox ID to disconnect (defaults to active sandbox).").build(),
                                        "id", Schema.builder().type("STRING").description("Alias for 'sandbox' ID.").build()
                                ))
                                .build())
                        .build());
            }

            @Override
            public Single<Map<String, Object>> runAsync(Map<String, Object> args, ToolContext toolContext) {
                return Single.fromCallable(() -> {
                    String target = firstNonBlank(args, "sandbox", "id");
                    String resolved = mgr.resolveSandboxId(target);
                    try {
                        boolean disconnected = mgr.disconnect(resolved);
                        Map<String, Object> resp = new LinkedHashMap<>();
                        resp.put("status", "ok");
                        resp.put("sandbox_id", resolved);
                        resp.put("disconnected", disconnected);
                        resp.put("message", disconnected
                                ? "Sandbox '" + resolved + "' disconnected."
                                : "Sandbox '" + resolved + "' was not connected.");
                        System.out.println(ANSI_BLUE + "[Sandbox] " + resp.get("message") + ANSI_RESET);
                        return resp;
                    } catch (Exception e) {
                        return Map.of("status", "error", "sandbox_id", resolved,
                                "error", "Failed to disconnect '" + resolved + "': " + e.getMessage());
                    }
                });
            }
        };
    }

    public static BaseTool createUseTool() {
        return createUseTool(SandboxManager.getInstance());
    }

    public static BaseTool createUseTool(SandboxManager manager) {
        final SandboxManager mgr = manager != null ? manager : SandboxManager.getInstance();
        return new BaseTool(
                "sandbox_use",
                "Switches the active default sandbox used when tools omit an explicit sandbox ID."
        ) {
            @Override
            public Optional<FunctionDeclaration> declaration() {
                return Optional.of(FunctionDeclaration.builder()
                        .name(name())
                        .description(description())
                        .parameters(Schema.builder()
                                .type("OBJECT")
                                .properties(ImmutableMap.of(
                                        "sandbox", Schema.builder().type("STRING").description("Sandbox ID to make active.").build(),
                                        "id", Schema.builder().type("STRING").description("Alias for 'sandbox' ID.").build()
                                ))
                                .build())
                        .build());
            }

            @Override
            public Single<Map<String, Object>> runAsync(Map<String, Object> args, ToolContext toolContext) {
                return Single.fromCallable(() -> {
                    String target = firstNonBlank(args, "sandbox", "id");
                    if (target == null || target.isBlank()) {
                        return Map.of("status", "error", "error", "Parameter 'sandbox' (or 'id') is required.");
                    }
                    try {
                        String validId = SandboxProfile.validateId(target);
                        Optional<SandboxProfile> profile = mgr.getRegistry().getProfile(validId);
                        if (profile.isEmpty()) {
                            return Map.of(
                                    "status", "error",
                                    "error", "Unknown sandbox '" + validId + "'. Call sandbox_list to see registered sandboxes."
                            );
                        }
                        mgr.setActiveSandboxId(validId);
                        Map<String, Object> resp = new LinkedHashMap<>();
                        resp.put("status", "ok");
                        resp.put("active_sandbox", mgr.getActiveSandboxId());
                        resp.put("type", profile.get().getType().name());
                        resp.put("connected", mgr.isConnected(validId));
                        resp.put("message", "Active default sandbox switched to '" + validId + "'.");
                        return resp;
                    } catch (IllegalArgumentException e) {
                        return Map.of("status", "error", "error", e.getMessage());
                    }
                });
            }
        };
    }

    public static BaseTool createExecTool() {
        return createExecTool(SandboxManager.getInstance());
    }

    public static BaseTool createExecTool(SandboxManager manager) {
        final SandboxManager mgr = manager != null ? manager : SandboxManager.getInstance();
        return new BaseTool(
                "sandbox_exec",
                "Executes a shell command on a single sandbox (<id>) or concurrently across multiple sandboxes using 'all', 'tag:<tag>', or comma-separated IDs (e.g. 'box-a,box-b'). Defaults to the active sandbox."
        ) {
            @Override
            public Optional<FunctionDeclaration> declaration() {
                return Optional.of(FunctionDeclaration.builder()
                        .name(name())
                        .description(description())
                        .parameters(Schema.builder()
                                .type("OBJECT")
                                .properties(ImmutableMap.<String, Schema>builder()
                                        .put("command", Schema.builder().type("STRING").description("Shell command to execute.").build())
                                        .put("target", Schema.builder().type("STRING").description("Target sandbox ID, 'all', 'tag:<tag>', or comma-separated IDs (default: active sandbox).").build())
                                        .put("sandbox", Schema.builder().type("STRING").description("Optional alias for 'target'.").build())
                                        .put("timeout_seconds", Schema.builder().type("INTEGER").description("Execution timeout in seconds (default: 30).").build())
                                        .build())
                                .required(ImmutableList.of("command"))
                                .build())
                        .build());
            }

            @Override
            public Single<Map<String, Object>> runAsync(Map<String, Object> args, ToolContext toolContext) {
                return Single.fromCallable(() -> {
                    TurnExecutionContext turnCtx = TurnExecutionContext.current();
                    if (turnCtx != null && turnCtx.getApprovalPolicy() == ApprovalPolicy.READ_ONLY) {
                        return Map.of(
                                "status", "blocked",
                                "error", "Blocked by API READ_ONLY policy: sandbox command execution is disabled in READ_ONLY mode"
                        );
                    }

                    String command = firstNonBlank(args, "command");
                    if (command == null || command.isBlank()) {
                        return Map.of("status", "error", "error", "Parameter 'command' is required.");
                    }

                    String target = firstNonBlank(args, "target", "sandbox", "id");
                    int timeout = getIntArg(args, 30, "timeout_seconds", "timeoutSeconds");
                    if (timeout <= 0) timeout = 30;

                    boolean isMulti = target != null && (
                            "all".equalsIgnoreCase(target)
                                    || target.toLowerCase(Locale.ROOT).startsWith("tag:")
                                    || target.contains(",")
                    );

                    if (isMulti) {
                        System.out.println(ANSI_BLUE + "[Sandbox:" + target + "] $ " + command + ANSI_RESET);
                        Map<String, SandboxManager.SandboxExecResult> batch = mgr.execOnMany(target, command, timeout);
                        Map<String, Object> formatted = new LinkedHashMap<>();
                        boolean allOk = !batch.isEmpty();
                        for (Map.Entry<String, SandboxManager.SandboxExecResult> e : batch.entrySet()) {
                            formatted.put(e.getKey(), e.getValue().toMap());
                            if (!e.getValue().isSuccess()) {
                                allOk = false;
                            }
                        }
                        Map<String, Object> resp = new LinkedHashMap<>();
                        resp.put("status", allOk ? "ok" : "partial");
                        resp.put("target", target);
                        resp.put("count", formatted.size());
                        resp.put("results", formatted);
                        return resp;
                    }

                    String resolvedId = mgr.resolveSandboxId(target);
                    System.out.println(ANSI_BLUE + "[Sandbox:" + resolvedId + "] $ " + command + ANSI_RESET);
                    SandboxManager.SandboxExecResult res = mgr.exec(resolvedId, command, timeout);
                    Map<String, Object> resp = new LinkedHashMap<>();
                    resp.put("status", res.isSuccess() ? "ok" : "error");
                    resp.putAll(res.toMap());
                    resp.put("results", Map.of(resolvedId, res.toMap()));
                    return resp;
                });
            }
        };
    }

    public static BaseTool createHealthTool() {
        return createHealthTool(SandboxManager.getInstance());
    }

    public static BaseTool createHealthTool(SandboxManager manager) {
        final SandboxManager mgr = manager != null ? manager : SandboxManager.getInstance();
        return new BaseTool(
                "sandbox_health",
                "Checks connectivity, reachability, latency, and X11 display readiness of a single sandbox (when 'sandbox' is specified) or all registered sandboxes concurrently (when omitted)."
        ) {
            @Override
            public Optional<FunctionDeclaration> declaration() {
                return Optional.of(FunctionDeclaration.builder()
                        .name(name())
                        .description(description())
                        .parameters(Schema.builder()
                                .type("OBJECT")
                                .properties(ImmutableMap.of(
                                        "sandbox", Schema.builder().type("STRING").description("Optional sandbox ID to probe; omit to probe all sandboxes.").build(),
                                        "id", Schema.builder().type("STRING").description("Alias for 'sandbox' ID.").build()
                                ))
                                .build())
                        .build());
            }

            @Override
            public Single<Map<String, Object>> runAsync(Map<String, Object> args, ToolContext toolContext) {
                return Single.fromCallable(() -> {
                    String target = firstNonBlank(args, "sandbox", "id");
                    Map<String, Object> resp = new LinkedHashMap<>();
                    resp.put("status", "ok");
                    resp.put("active_sandbox", mgr.getActiveSandboxId());

                    if (target != null && !target.isBlank()) {
                        SandboxHealth health = mgr.checkHealth(target);
                        resp.put("health", health.toMap());
                        resp.put("sandboxes", List.of(health.toMap()));
                        return resp;
                    }

                    List<SandboxHealth> all = mgr.checkAllHealth();
                    List<Map<String, Object>> list = new ArrayList<>();
                    for (SandboxHealth h : all) {
                        list.add(h.toMap());
                    }
                    resp.put("count", list.size());
                    resp.put("sandboxes", list);
                    return resp;
                });
            }
        };
    }

    /**
     * Returns the full 6-tool Sandbox Fleet Management suite.
     */
    public static List<BaseTool> createSuite() {
        return createSuite(SandboxManager.getInstance());
    }

    /**
     * Returns the full 6-tool Sandbox Fleet Management suite bound to a specific {@link SandboxManager}.
     */
    public static List<BaseTool> createSuite(SandboxManager manager) {
        return List.of(
                createListTool(manager),
                createConnectTool(manager),
                createDisconnectTool(manager),
                createUseTool(manager),
                createExecTool(manager),
                createHealthTool(manager)
        );
    }
}
