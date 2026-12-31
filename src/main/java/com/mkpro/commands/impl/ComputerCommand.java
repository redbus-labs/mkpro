package com.mkpro.commands.impl;

import com.mkpro.commands.Command;
import com.mkpro.core.MkProContext;
import com.mkpro.infra.computer.VmDesktopSandbox;
import com.mkpro.infra.sandbox.SandboxManager;
import com.mkpro.tools.BrowserUseTools;

import java.io.PrintWriter;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static com.mkpro.ui.AnsiColors.*;

/**
 * /computer CLI command for Production Computer Use & Browser Use:
 * - /computer status
 * - /computer init [alias | docker [image] [container]]
 * - /computer mode <vm|docker|local_supervised|local_autonomous>
 * - /computer screenshot [alias]
 * - /computer click <x> <y> [alias]
 * - /computer type <text>
 * - /computer key <combo>
 * - /computer launch <command>
 * - /computer windows [alias]
 * - /computer inspect [alias]
 * - /computer stop
 * - /computer pause
 * - /computer resume
 * - /computer open <url>
 */
public class ComputerCommand implements Command {

    @Override
    public void execute(String[] args, MkProContext context) throws Exception {
        PrintWriter writer = (context != null && context.getTerminal() != null)
                ? context.getTerminal().writer()
                : new PrintWriter(System.out, true);
        VmDesktopSandbox sandbox = VmDesktopSandbox.getInstance();
        String defaultSandboxId = SandboxManager.getInstance().getActiveSandboxId();

        if (args == null || args.length == 0 || "status".equalsIgnoreCase(args[0])) {
            String alias = (args != null && args.length > 1) ? args[1] : defaultSandboxId;
            Map<String, Object> st = sandbox.getStatus(alias);
            writer.println(BOLD + CYAN + "Computer Use & Desktop Sandbox Status:" + RESET);
            writer.println("  Active Sandbox:     " + BRIGHT_GREEN + st.get("active_sandbox") + RESET +
                    " (target=" + st.get("sandbox_id") + ")");
            writer.println("  Mode:               " + BRIGHT_GREEN + st.get("mode") + RESET +
                    " (" + st.get("computerUseMode") + ", backend=" + st.get("backend") + ")");
            writer.println("  SSH Alias:          " + st.get("alias") + " (SSH connected: " + st.get("sshConnected") + ")");
            writer.println("  Docker Running:     " + (Boolean.TRUE.equals(st.get("dockerRunning")) ? GREEN + "YES" : DIM + "NO") + RESET);
            writer.println("  X11 Display:        " + st.get("display") + " (" + st.get("width") + "x" + st.get("height") + ")");
            writer.println("  Xvfb Running:       " + (Boolean.TRUE.equals(st.get("xvfbRunning")) ? GREEN + "YES" : YELLOW + "NO") + RESET);
            writer.println("  Kill-Switch:        " + (Boolean.TRUE.equals(st.get("killSwitchTripped"))
                    ? RED + "TRIPPED (" + st.get("killSwitchReason") + ")"
                    : (Boolean.TRUE.equals(st.get("paused")) ? YELLOW + "PAUSED" : GREEN + "READY")) + RESET);
            writer.println("  Last Action:        " + st.get("lastAction") + " (diff=" + st.get("lastDiffPercent") + "%)");
            writer.println("  Last Screenshot:    " + (st.get("lastScreenshotPath") != null && !String.valueOf(st.get("lastScreenshotPath")).isEmpty()
                    ? st.get("lastScreenshotPath") : DIM + "(none)" + RESET));
            writer.println(DIM + "Subcommands: /computer init [alias|docker] | /computer mode <vm|docker|local_supervised|local_autonomous> | /computer screenshot | /computer windows | /computer inspect | /computer stop | /computer pause | /computer resume | /computer click <x> <y> | /computer type <text> | /computer key <combo> | /computer launch <cmd> | /computer open <url>" + RESET);
            writer.flush();
            return;
        }

        String sub = args[0].trim().toLowerCase(Locale.ROOT);

        switch (sub) {
            case "init": {
                if (args.length > 1 && "docker".equalsIgnoreCase(args[1])) {
                    String image = args.length > 2 ? args[2] : null;
                    String container = args.length > 3 ? args[3] : null;
                    writer.println(BLUE + "[ComputerUse] Initializing isolated Docker Linux desktop container..." + RESET);
                    writer.flush();
                    Map<String, Object> res = sandbox.initDockerDesktop(image, container);
                    if ("ok".equals(res.get("status"))) {
                        writer.println(GREEN + "[ComputerUse] Docker Desktop ready: container=" + res.get("container") +
                                " display=" + res.get("display") + " (ready=" + res.get("ready") + ")" + RESET);
                    } else {
                        writer.println(RED + "[ComputerUse] " + res.getOrDefault("error", "Docker initialization failed") + RESET);
                    }
                    writer.flush();
                    return;
                }
                String alias = args.length > 1 ? args[1] : defaultSandboxId;
                writer.println(BLUE + "[ComputerUse] Initializing remote VM X11 desktop (:99, 1280x800) on alias '" + alias + "'..." + RESET);
                writer.flush();
                Map<String, Object> res = sandbox.initVmDesktop(alias);
                if ("ok".equals(res.get("status"))) {
                    writer.println(GREEN + "[ComputerUse] VM Desktop ready on display " + res.get("display") +
                            " (Xvfb running: " + res.get("xvfbRunning") + ")" + RESET);
                } else {
                    writer.println(RED + "[ComputerUse] " + res.getOrDefault("error", "Initialization failed") + RESET);
                }
                writer.flush();
                return;
            }
            case "mode": {
                if (args.length < 2) {
                    writer.println("Current mode: " + BOLD + sandbox.getMode() + RESET +
                            " (" + sandbox.getComputerUseMode() + ") — Usage: /computer mode <vm|docker|local_supervised|local_autonomous>");
                } else {
                    String m = args[1].trim().toLowerCase(Locale.ROOT).replace('-', '_');
                    if (!List.of("vm", "vm_only", "docker", "local", "local_supervised", "local_autonomous").contains(m)) {
                        writer.println(RED + "Invalid mode '" + m + "'. Choose: vm, docker, local_supervised, or local_autonomous." + RESET);
                    } else {
                        sandbox.setMode(m);
                        writer.println(GREEN + "[ComputerUse] Mode set to: " + sandbox.getMode().toUpperCase(Locale.ROOT) +
                                " (policy=" + sandbox.getComputerUseMode() + ")" + RESET);
                    }
                }
                writer.flush();
                return;
            }
            case "stop": {
                String reason = args.length > 1
                        ? String.join(" ", Arrays.copyOfRange(args, 1, args.length))
                        : "Stopped via /computer stop";
                sandbox.getKillSwitch().trip(reason);
                writer.println(RED + "[ComputerUse] EMERGENCY KILL-SWITCH TRIPPED: " + reason +
                        ". Run /computer resume to re-enable." + RESET);
                writer.flush();
                return;
            }
            case "pause": {
                sandbox.getKillSwitch().pause();
                writer.println(YELLOW + "[ComputerUse] Computer Use PAUSED. Run /computer resume to continue." + RESET);
                writer.flush();
                return;
            }
            case "resume": {
                sandbox.getKillSwitch().resume();
                sandbox.getSafetyPolicy().resetRuntimeCounters();
                writer.println(GREEN + "[ComputerUse] Kill-switch & pause cleared. Computer Use READY." + RESET);
                writer.flush();
                return;
            }
            case "windows": {
                String alias = args.length > 1 ? args[1] : defaultSandboxId;
                Map<String, Object> res = sandbox.windowAction(alias, "list", "");
                if ("ok".equals(res.get("status"))) {
                    writer.println(BOLD + CYAN + "[ComputerUse] Visible Windows (" + res.get("count") + "):" + RESET);
                    @SuppressWarnings("unchecked")
                    List<Map<String, Object>> wins = (List<Map<String, Object>>) res.get("windows");
                    if (wins != null) {
                        for (Map<String, Object> w : wins) {
                            String foc = Boolean.TRUE.equals(w.get("focused")) ? GREEN + " *FOCUSED*" + RESET : "";
                            writer.println("  [" + w.get("id") + "] " + w.get("title") +
                                    " (" + w.get("width") + "x" + w.get("height") + " @" + w.get("x") + "," + w.get("y") + ")" + foc);
                        }
                    }
                } else {
                    writer.println(RED + "[ComputerUse] " + res.getOrDefault("error", "Failed to list windows") + RESET);
                }
                writer.flush();
                return;
            }
            case "inspect": {
                String alias = args.length > 1 ? args[1] : defaultSandboxId;
                Map<String, Object> res = sandbox.inspectUi(alias);
                if ("ok".equals(res.get("status"))) {
                    writer.println(GREEN + "[ComputerUse] Desktop UI Inspected (" + res.get("element_count") +
                            " controls) -> " + res.get("screenshot_path") + RESET);
                    if (res.get("ui_elements") != null) {
                        writer.println(res.get("ui_elements"));
                    }
                } else {
                    writer.println(RED + "[ComputerUse] " + res.getOrDefault("error", "UI inspection failed") + RESET);
                }
                writer.flush();
                return;
            }
            case "screenshot":
            case "snap": {
                String alias = args.length > 1 ? args[1] : defaultSandboxId;
                Map<String, Object> res = sandbox.captureScreenshot(alias, null, null, "cli_screenshot", true);
                if ("ok".equals(res.get("status"))) {
                    writer.println(GREEN + "[ComputerUse] Screenshot saved: " + res.get("screenshot_path") +
                            " (" + res.get("width") + "x" + res.get("height") + ", diff=" + res.get("diff_percent") + "%)" + RESET);
                } else {
                    writer.println(RED + "[ComputerUse] " + res.getOrDefault("error", "Screenshot failed") + RESET);
                }
                writer.flush();
                return;
            }
            case "click": {
                if (args.length < 3) {
                    writer.println(YELLOW + "Usage: /computer click <normX 0..1000> <normY 0..1000> [alias]" + RESET);
                    writer.flush();
                    return;
                }
                int x = Integer.parseInt(args[1]);
                int y = Integer.parseInt(args[2]);
                String alias = args.length > 3 ? args[3] : defaultSandboxId;
                Map<String, Object> res = sandbox.click(alias, x, y, 1, false);
                if ("ok".equals(res.get("status"))) {
                    writer.println(GREEN + "[ComputerUse] Clicked (" + x + "," + y + ") -> " + res.get("screenshot_path") + RESET);
                } else {
                    writer.println(RED + "[ComputerUse] " + res.getOrDefault("error", "Click failed") + RESET);
                }
                writer.flush();
                return;
            }
            case "type": {
                if (args.length < 2) {
                    writer.println(YELLOW + "Usage: /computer type <text>" + RESET);
                    writer.flush();
                    return;
                }
                String text = String.join(" ", Arrays.copyOfRange(args, 1, args.length));
                Map<String, Object> res = sandbox.type(defaultSandboxId, text, false);
                if ("ok".equals(res.get("status"))) {
                    writer.println(GREEN + "[ComputerUse] Typed text -> " + res.get("screenshot_path") + RESET);
                } else {
                    writer.println(RED + "[ComputerUse] " + res.getOrDefault("error", "Type failed") + RESET);
                }
                writer.flush();
                return;
            }
            case "key": {
                if (args.length < 2) {
                    writer.println(YELLOW + "Usage: /computer key <keyCombo> (e.g., Return, Escape, ctrl+l)" + RESET);
                    writer.flush();
                    return;
                }
                Map<String, Object> res = sandbox.key(defaultSandboxId, args[1]);
                if ("ok".equals(res.get("status"))) {
                    writer.println(GREEN + "[ComputerUse] Sent key '" + args[1] + "' -> " + res.get("screenshot_path") + RESET);
                } else {
                    writer.println(RED + "[ComputerUse] " + res.getOrDefault("error", "Key failed") + RESET);
                }
                writer.flush();
                return;
            }
            case "launch": {
                if (args.length < 2) {
                    writer.println(YELLOW + "Usage: /computer launch <command>" + RESET);
                    writer.flush();
                    return;
                }
                String cmd = String.join(" ", Arrays.copyOfRange(args, 1, args.length));
                Map<String, Object> res = sandbox.launchApp(defaultSandboxId, cmd);
                if ("ok".equals(res.get("status"))) {
                    writer.println(GREEN + "[ComputerUse] Launched '" + cmd + "' -> " + res.get("screenshot_path") + RESET);
                } else {
                    writer.println(RED + "[ComputerUse] " + res.getOrDefault("error", "Launch failed") + RESET);
                }
                writer.flush();
                return;
            }
            case "open": {
                if (args.length < 2) {
                    writer.println(YELLOW + "Usage: /computer open <url>" + RESET);
                    writer.flush();
                    return;
                }
                String url = args[1];
                Map<String, Object> res = BrowserUseTools.createOpenTool()
                        .runAsync(Map.of("url", url), null)
                        .blockingGet();
                if ("ok".equals(res.get("status"))) {
                    writer.println(GREEN + "[BrowserUse] Opened " + res.get("url") + " (" +
                            res.getOrDefault("element_count", 0) + " SoM elements) -> " + res.get("screenshot_path") + RESET);
                } else {
                    writer.println(RED + "[BrowserUse] " + res.getOrDefault("error", "Open failed") + RESET);
                }
                writer.flush();
                return;
            }
            default: {
                writer.println(YELLOW + "Unknown subcommand: " + sub + RESET);
                writer.println("Usage: /computer [status|init|mode|windows|inspect|stop|pause|resume|screenshot|click|type|key|launch|open]");
                writer.flush();
            }
        }
    }

    @Override
    public String getName() {
        return "computer";
    }

    @Override
    public String getDescription() {
        return "Manage VM/Docker/Local Computer Use & Set-of-Mark Browser Use (/computer status, /computer mode, /computer windows, /computer inspect, /computer stop|pause|resume)";
    }
}
