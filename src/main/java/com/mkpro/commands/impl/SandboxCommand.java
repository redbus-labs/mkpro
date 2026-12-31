package com.mkpro.commands.impl;

import com.mkpro.commands.Command;
import com.mkpro.core.MkProContext;
import com.mkpro.infra.computer.backend.DockerDesktopBackend;
import com.mkpro.infra.sandbox.*;
import com.mkpro.infra.ssh.AuthType;

import java.io.PrintWriter;
import java.util.*;

import static com.mkpro.ui.AnsiColors.*;

/**
 * {@code /sandbox} CLI command for Multi-Sandbox Fleet Management:
 * <ul>
 *   <li>{@code /sandbox} or {@code /sandbox list}</li>
 *   <li>{@code /sandbox add ssh <id> <host> <user> [--port 22] [--key <path>] [--password <pwd>] [--display :99] [--workdir <dir>] [--tags a,b] [--autoconnect]}</li>
 *   <li>{@code /sandbox add docker <id> [--image <imgName>] [--container <name>] [--display :99] [--workdir <dir>] [--tags a,b] [--autoconnect]}</li>
 *   <li>{@code /sandbox use <id>}</li>
 *   <li>{@code /sandbox connect <id|all>}</li>
 *   <li>{@code /sandbox disconnect <id|all>}</li>
 *   <li>{@code /sandbox remove <id>}</li>
 *   <li>{@code /sandbox health [id]}</li>
 *   <li>{@code /sandbox exec <id|all|tag:...> <command...>}</li>
 * </ul>
 */
public class SandboxCommand implements Command {

    private final SandboxManager sandboxManager;

    public SandboxCommand() {
        this(SandboxManager.getInstance());
    }

    public SandboxCommand(SandboxManager sandboxManager) {
        this.sandboxManager = sandboxManager != null ? sandboxManager : SandboxManager.getInstance();
    }

    @Override
    public void execute(String[] args, MkProContext context) throws Exception {
        PrintWriter writer = (context != null && context.getTerminal() != null)
                ? context.getTerminal().writer()
                : new PrintWriter(System.out, true);

        if (args == null || args.length == 0
                || "list".equalsIgnoreCase(args[0])
                || "ls".equalsIgnoreCase(args[0])
                || "status".equalsIgnoreCase(args[0])) {
            handleList(writer);
            return;
        }

        String sub = args[0].trim().toLowerCase(Locale.ROOT);
        switch (sub) {
            case "add" -> handleAdd(args, writer);
            case "use" -> handleUse(args, writer);
            case "connect" -> handleConnect(args, writer);
            case "disconnect" -> handleDisconnect(args, writer);
            case "remove", "rm", "delete" -> handleRemove(args, writer);
            case "health" -> handleHealth(args, writer);
            case "exec" -> handleExec(args, writer);
            case "help" -> printUsage(writer);
            default -> {
                writer.println(YELLOW + "Unknown /sandbox subcommand: " + sub + RESET);
                printUsage(writer);
            }
        }
        writer.flush();
    }

    private void handleList(PrintWriter writer) {
        List<SandboxProfile> profiles = sandboxManager.getRegistry().listProfiles();
        String activeId = sandboxManager.getActiveSandboxId();

        writer.println(BOLD + CYAN + "Managed Sandboxes (" + profiles.size() + ") — Active: '" + activeId + "'" + RESET);
        writer.println(String.format("  %-2s %-18s %-8s %-32s %-18s %-12s",
                " ", "ID", "TYPE", "HOST / CONTAINER", "TAGS", "STATUS"));
        writer.println("  " + "-".repeat(96));

        for (SandboxProfile p : profiles) {
            boolean isActive = p.getId().equalsIgnoreCase(activeId);
            boolean connected = sandboxManager.isConnected(p.getId());
            String marker = isActive ? BRIGHT_GREEN + "*" + RESET : " ";
            String tags = p.getTags().isEmpty() ? "-" : String.join(",", p.getTags());
            String statusText = connected
                    ? GREEN + (p.getType() == SandboxType.LOCAL ? "READY" : "CONNECTED") + RESET
                    : DIM + "DISCONNECTED" + RESET;

            writer.println(String.format("  %s  %-18s %-8s %-32s %-18s %s",
                    marker,
                    truncate(p.getId(), 18),
                    p.getType().name(),
                    truncate(p.getEndpointSummary(), 32),
                    truncate(tags, 18),
                    statusText));
        }
        writer.println(DIM + "Use /sandbox help for add/use/connect/disconnect/remove/health/exec subcommands." + RESET);
        writer.flush();
    }

    private void handleAdd(String[] args, PrintWriter writer) {
        if (args.length < 3) {
            writer.println(YELLOW + "Usage:" + RESET);
            writer.println("  /sandbox add ssh <id> <host> <user> [--port 22] [--key <path>] [--password <pwd>] [--display :99] [--workdir <dir>] [--tags a,b] [--autoconnect]");
            writer.println("  /sandbox add docker <id> [--image <imgName>] [--container <name>] [--display :99] [--workdir <dir>] [--tags a,b] [--autoconnect]");
            return;
        }

        String kind = args[1].trim().toLowerCase(Locale.ROOT);
        if ("ssh".equals(kind) || "ssh_vm".equals(kind) || "vm".equals(kind)) {
            if (args.length < 5) {
                writer.println(YELLOW + "Usage: /sandbox add ssh <id> <host> <user> [--port 22] [--key <path>] [--password <pwd>] [--display :99] [--workdir <dir>] [--tags a,b] [--autoconnect]" + RESET);
                return;
            }
            try {
                String id = SandboxProfile.validateId(args[2]);
                String host = args[3].trim();
                String user = args[4].trim();

                SandboxProfile profile = new SandboxProfile(id, SandboxType.SSH_VM);
                profile.setHost(host);
                profile.setUsername(user);
                profile.setPort(22);

                String password = "";
                String passphrase = "";
                String keyPath = "";

                for (int i = 5; i < args.length; i++) {
                    String tok = args[i];
                    String flag = tok;
                    String inlineVal = null;
                    int eq = tok.indexOf('=');
                    if (eq > 0 && tok.startsWith("--")) {
                        flag = tok.substring(0, eq);
                        inlineVal = tok.substring(eq + 1);
                    }
                    switch (flag.toLowerCase(Locale.ROOT)) {
                        case "--port" -> {
                            String v = inlineVal != null ? inlineVal : nextVal(args, ++i, "--port");
                            profile.setPort(Integer.parseInt(v));
                        }
                        case "--key", "--private-key" -> {
                            keyPath = inlineVal != null ? inlineVal : nextVal(args, ++i, "--key");
                            profile.setPrivateKeyPath(keyPath);
                        }
                        case "--password", "--pass" -> {
                            password = inlineVal != null ? inlineVal : nextVal(args, ++i, "--password");
                        }
                        case "--passphrase" -> {
                            passphrase = inlineVal != null ? inlineVal : nextVal(args, ++i, "--passphrase");
                        }
                        case "--display" -> {
                            String v = inlineVal != null ? inlineVal : nextVal(args, ++i, "--display");
                            profile.setDisplay(v);
                        }
                        case "--workdir" -> {
                            String v = inlineVal != null ? inlineVal : nextVal(args, ++i, "--workdir");
                            profile.setDefaultWorkdir(v);
                        }
                        case "--tags" -> {
                            String v = inlineVal != null ? inlineVal : nextVal(args, ++i, "--tags");
                            profile.setTags(parseCsvTags(v));
                        }
                        case "--name" -> {
                            String v = inlineVal != null ? inlineVal : nextVal(args, ++i, "--name");
                            profile.setName(v);
                        }
                        case "--notes" -> {
                            String v = inlineVal != null ? inlineVal : nextVal(args, ++i, "--notes");
                            profile.setNotes(v);
                        }
                        case "--secret-ref" -> {
                            String v = inlineVal != null ? inlineVal : nextVal(args, ++i, "--secret-ref");
                            profile.setSecretRef(v);
                        }
                        case "--autoconnect", "--auto-connect" -> profile.setAutoConnect(true);
                        default -> writer.println(YELLOW + "Ignoring unrecognized option: " + tok + RESET);
                    }
                }

                if (!keyPath.isBlank()) {
                    profile.setAuthType(AuthType.KEY_FILE);
                } else {
                    profile.setAuthType(AuthType.PASSWORD);
                }

                SandboxSecretBundle secrets = (!password.isBlank() || !passphrase.isBlank())
                        ? new SandboxSecretBundle(password, passphrase, "")
                        : null;

                sandboxManager.getRegistry().upsertProfile(profile, secrets);
                sandboxManager.evictRuntime(id);
                writer.println(GREEN + "Saved SSH sandbox '" + id + "' (" + profile.getEndpointSummary()
                        + ", auth=" + profile.getAuthType()
                        + (profile.isAutoConnect() ? ", autoconnect=on" : "") + ")." + RESET);
            } catch (Exception e) {
                writer.println(RED + "Failed to add SSH sandbox: " + e.getMessage() + RESET);
            }
            return;
        }

        if ("docker".equals(kind)) {
            try {
                String id = SandboxProfile.validateId(args[2]);
                SandboxProfile profile = new SandboxProfile(id, SandboxType.DOCKER);
                profile.setDockerImage(DockerDesktopBackend.DEFAULT_IMAGE);
                profile.setContainerName("mkpro-" + id);

                for (int i = 3; i < args.length; i++) {
                    String tok = args[i];
                    String flag = tok;
                    String inlineVal = null;
                    int eq = tok.indexOf('=');
                    if (eq > 0 && tok.startsWith("--")) {
                        flag = tok.substring(0, eq);
                        inlineVal = tok.substring(eq + 1);
                    }
                    switch (flag.toLowerCase(Locale.ROOT)) {
                        case "--image" -> {
                            String v = inlineVal != null ? inlineVal : nextVal(args, ++i, "--image");
                            profile.setDockerImage(v);
                        }
                        case "--container" -> {
                            String v = inlineVal != null ? inlineVal : nextVal(args, ++i, "--container");
                            profile.setContainerName(v);
                        }
                        case "--display" -> {
                            String v = inlineVal != null ? inlineVal : nextVal(args, ++i, "--display");
                            profile.setDisplay(v);
                        }
                        case "--workdir" -> {
                            String v = inlineVal != null ? inlineVal : nextVal(args, ++i, "--workdir");
                            profile.setDefaultWorkdir(v);
                        }
                        case "--tags" -> {
                            String v = inlineVal != null ? inlineVal : nextVal(args, ++i, "--tags");
                            profile.setTags(parseCsvTags(v));
                        }
                        case "--name" -> {
                            String v = inlineVal != null ? inlineVal : nextVal(args, ++i, "--name");
                            profile.setName(v);
                        }
                        case "--notes" -> {
                            String v = inlineVal != null ? inlineVal : nextVal(args, ++i, "--notes");
                            profile.setNotes(v);
                        }
                        case "--autoconnect", "--auto-connect" -> profile.setAutoConnect(true);
                        default -> writer.println(YELLOW + "Ignoring unrecognized option: " + tok + RESET);
                    }
                }

                sandboxManager.getRegistry().upsertProfile(profile, null);
                sandboxManager.evictRuntime(id);
                writer.println(GREEN + "Saved Docker sandbox '" + id + "' (container=" + profile.getEffectiveContainerName()
                        + ", image=" + profile.getDockerImage()
                        + ", display=" + profile.getDisplay() + ")." + RESET);
            } catch (Exception e) {
                writer.println(RED + "Failed to add Docker sandbox: " + e.getMessage() + RESET);
            }
            return;
        }

        writer.println(RED + "Unsupported sandbox type '" + kind + "'. Expected 'ssh' or 'docker'." + RESET);
    }

    private void handleUse(String[] args, PrintWriter writer) {
        if (args.length < 2) {
            writer.println(YELLOW + "Usage: /sandbox use <id>" + RESET);
            writer.println("Current active sandbox: " + BOLD + sandboxManager.getActiveSandboxId() + RESET);
            return;
        }
        String id = args[1].trim();
        Optional<SandboxProfile> prof = sandboxManager.getRegistry().getProfile(id);
        if (prof.isEmpty()) {
            writer.println(RED + "Unknown sandbox '" + id + "'. Run /sandbox list to see available sandboxes." + RESET);
            return;
        }
        sandboxManager.setActiveSandboxId(prof.get().getId());
        writer.println(GREEN + "Active default sandbox switched to '" + prof.get().getId()
                + "' (" + prof.get().getType() + ": " + prof.get().getEndpointSummary() + ")." + RESET);
    }

    private void handleConnect(String[] args, PrintWriter writer) {
        if (args.length < 2) {
            writer.println(YELLOW + "Usage: /sandbox connect <id|all>" + RESET);
            return;
        }
        String target = args[1].trim();
        List<String> ids = "all".equalsIgnoreCase(target)
                ? sandboxManager.getRegistry().listProfiles().stream().map(SandboxProfile::getId).toList()
                : List.of(target);

        for (String id : ids) {
            try {
                writer.println(BLUE + "[Sandbox] Connecting '" + id + "'..." + RESET);
                writer.flush();
                Map<String, Object> res = sandboxManager.connect(id);
                writer.println(GREEN + "[Sandbox] Connected '" + id + "' (" + res.getOrDefault("type", "")
                        + (res.containsKey("endpoint") ? ": " + res.get("endpoint") : "") + ")." + RESET);
            } catch (Exception e) {
                writer.println(RED + "[Sandbox] Failed to connect '" + id + "': " + e.getMessage() + RESET);
            }
        }
    }

    private void handleDisconnect(String[] args, PrintWriter writer) {
        if (args.length < 2) {
            writer.println(YELLOW + "Usage: /sandbox disconnect <id|all>" + RESET);
            return;
        }
        String target = args[1].trim();
        if ("all".equalsIgnoreCase(target)) {
            sandboxManager.disconnectAll();
            for (SandboxProfile p : sandboxManager.getRegistry().listProfiles()) {
                if (p.getType() == SandboxType.DOCKER) {
                    sandboxManager.disconnect(p.getId());
                }
            }
            writer.println(GREEN + "[Sandbox] Disconnected all active sandboxes." + RESET);
            return;
        }

        boolean ok = sandboxManager.disconnect(target);
        if (ok) {
            writer.println(GREEN + "[Sandbox] Disconnected '" + target + "'." + RESET);
        } else {
            writer.println(YELLOW + "[Sandbox] '" + target + "' was not connected." + RESET);
        }
    }

    private void handleRemove(String[] args, PrintWriter writer) {
        if (args.length < 2) {
            writer.println(YELLOW + "Usage: /sandbox remove <id>" + RESET);
            return;
        }
        String id = args[1].trim();
        try {
            sandboxManager.disconnect(id);
            boolean removed = sandboxManager.getRegistry().removeProfile(id);
            sandboxManager.evictRuntime(id);
            if (removed) {
                if (id.equalsIgnoreCase(sandboxManager.getActiveSandboxId())) {
                    sandboxManager.setActiveSandboxId("default");
                }
                writer.println(GREEN + "[Sandbox] Removed sandbox '" + id + "' and purged its vault secrets." + RESET);
            } else if ("local".equalsIgnoreCase(id)) {
                writer.println(YELLOW + "[Sandbox] Built-in 'local' sandbox cannot be removed." + RESET);
            } else {
                writer.println(YELLOW + "[Sandbox] No saved sandbox found with id '" + id + "'." + RESET);
            }
        } catch (Exception e) {
            writer.println(RED + "[Sandbox] Failed to remove '" + id + "': " + e.getMessage() + RESET);
        }
    }

    private void handleHealth(String[] args, PrintWriter writer) {
        List<SandboxHealth> checks;
        if (args.length >= 2 && !args[1].isBlank()) {
            checks = List.of(sandboxManager.checkHealth(args[1].trim()));
        } else {
            checks = sandboxManager.checkAllHealth();
        }

        writer.println(BOLD + CYAN + "Sandbox Health Report (" + checks.size() + "):" + RESET);
        writer.println(String.format("  %-18s %-8s %-10s %-10s %-10s %-10s %s",
                "ID", "TYPE", "CONNECTED", "REACHABLE", "LATENCY", "DISPLAY", "MESSAGE"));
        writer.println("  " + "-".repeat(96));

        for (SandboxHealth h : checks) {
            String connStr = h.connected() ? GREEN + "YES" + RESET : RED + "NO" + RESET;
            String reachStr = h.reachable() ? GREEN + "YES" + RESET : RED + "NO" + RESET;
            String dispStr = h.displayReady() ? GREEN + "READY" + RESET : YELLOW + "DOWN" + RESET;
            writer.println(String.format("  %-18s %-8s %-19s %-19s %-10s %-19s %s",
                    truncate(h.sandboxId(), 18),
                    h.type().name(),
                    connStr,
                    reachStr,
                    h.latencyMs() + "ms",
                    dispStr,
                    h.message()));
        }
    }

    private void handleExec(String[] args, PrintWriter writer) {
        if (args.length < 3) {
            writer.println(YELLOW + "Usage: /sandbox exec <id|all|tag:...> <command...>" + RESET);
            return;
        }
        String selector = args[1].trim();
        String command = String.join(" ", Arrays.copyOfRange(args, 2, args.length)).trim();
        if (command.isEmpty()) {
            writer.println(YELLOW + "Usage: /sandbox exec <id|all|tag:...> <command...>" + RESET);
            return;
        }

        boolean multi = "all".equalsIgnoreCase(selector)
                || selector.toLowerCase(Locale.ROOT).startsWith("tag:")
                || selector.contains(",");

        if (multi) {
            Map<String, SandboxManager.SandboxExecResult> results = sandboxManager.execOnMany(selector, command, 30);
            if (results.isEmpty()) {
                writer.println(YELLOW + "No sandboxes matched selector '" + selector + "'." + RESET);
                return;
            }
            for (SandboxManager.SandboxExecResult r : results.values()) {
                printExecResult(writer, r, command);
            }
        } else {
            SandboxManager.SandboxExecResult r = sandboxManager.exec(selector, command, 30);
            printExecResult(writer, r, command);
        }
    }

    private void printExecResult(PrintWriter writer, SandboxManager.SandboxExecResult r, String command) {
        writer.println(BLUE + "[" + r.sandboxId() + " (" + r.type() + ")] $ " + command + RESET);
        if (!r.stdout().isEmpty()) {
            writer.print(r.stdout());
            if (!r.stdout().endsWith("\n")) writer.println();
        }
        if (!r.stderr().isEmpty()) {
            writer.print(RED + r.stderr() + RESET);
            if (!r.stderr().endsWith("\n")) writer.println();
        }
        if (!r.error().isBlank()) {
            writer.println(RED + "[" + r.sandboxId() + "] Error: " + r.error() + RESET);
        } else if (r.isSuccess()) {
            writer.println(GREEN + "[" + r.sandboxId() + "] Exit code: 0 (" + r.durationMs() + "ms)" + RESET);
        } else {
            writer.println(YELLOW + "[" + r.sandboxId() + "] Exit code: " + r.exitCode() + " (" + r.durationMs() + "ms)" + RESET);
        }
    }

    private void printUsage(PrintWriter writer) {
        writer.println(BOLD + CYAN + "Multi-Sandbox Fleet Commands (/sandbox):" + RESET);
        writer.println("  /sandbox [list]                                           - List all saved sandboxes and status");
        writer.println("  /sandbox add ssh <id> <host> <user> [options]             - Register an SSH VM sandbox");
        writer.println("      Options: --port 22 --key <path> --password <pwd> --display :99 --workdir <dir> --tags a,b --autoconnect");
        writer.println("  /sandbox add docker <id> [options]                        - Register a Docker desktop sandbox");
        writer.println("      Options: --image <img> --container <name> --display :99 --workdir <dir> --tags a,b --autoconnect");
        writer.println("  /sandbox use <id>                                         - Switch active default sandbox");
        writer.println("  /sandbox connect <id|all>                                 - Connect sandbox(es)");
        writer.println("  /sandbox disconnect <id|all>                              - Disconnect sandbox(es)");
        writer.println("  /sandbox remove <id>                                      - Remove sandbox profile & purge secrets");
        writer.println("  /sandbox health [id]                                      - Probe connectivity, latency & X11 display");
        writer.println("  /sandbox exec <id|all|tag:...> <command...>               - Run command on one or many sandboxes concurrently");
        writer.flush();
    }

    private static String nextVal(String[] args, int idx, String flag) {
        if (idx >= args.length) {
            throw new IllegalArgumentException("Missing value for option " + flag);
        }
        return args[idx];
    }

    private static List<String> parseCsvTags(String csv) {
        if (csv == null || csv.isBlank()) return Collections.emptyList();
        List<String> tags = new ArrayList<>();
        for (String part : csv.split(",")) {
            String t = part.trim();
            if (!t.isEmpty()) tags.add(t);
        }
        return tags;
    }

    private static String truncate(String text, int max) {
        if (text == null) return "";
        if (text.length() <= max) return text;
        return text.substring(0, Math.max(1, max - 1)) + "…";
    }

    @Override
    public String getName() {
        return "sandbox";
    }

    @Override
    public String getDescription() {
        return "Manage multi-sandbox fleet (/sandbox list, add ssh|docker, use, connect, disconnect, remove, health, exec)";
    }
}
