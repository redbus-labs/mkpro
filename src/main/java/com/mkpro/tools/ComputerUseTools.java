package com.mkpro.tools;

import com.google.adk.tools.BaseTool;
import com.google.adk.tools.ToolContext;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.genai.types.FunctionDeclaration;
import com.google.genai.types.Schema;
import com.mkpro.infra.computer.VmDesktopSandbox;
import com.mkpro.infra.computer.macro.MacroRecorderReplayer;
import com.mkpro.infra.sandbox.SandboxManager;
import io.reactivex.rxjava3.core.Single;

import java.util.*;

/**
 * ComputerUseTools exposes normalized [0..1000] & Desktop Set-of-Mark GUI automation tools
 * backed by {@link VmDesktopSandbox} (SSH X11 VM, Docker Desktop container, or explicit opt-in Local Desktop):
 * - computer_init_vm
 * - computer_screenshot
 * - computer_click
 * - computer_move_or_drag
 * - computer_type
 * - computer_key
 * - computer_scroll
 * - computer_launch_app
 * - computer_wait
 * - computer_window
 * - computer_inspect_ui
 */
public class ComputerUseTools {

    private static final VmDesktopSandbox sandbox = VmDesktopSandbox.getInstance();

    private static int getIntArg(Map<String, Object> args, String key, int defaultValue) {
        Object val = args.get(key);
        if (val instanceof Number) {
            return ((Number) val).intValue();
        }
        if (val instanceof String) {
            try {
                return Integer.parseInt(((String) val).trim());
            } catch (NumberFormatException ignored) {}
        }
        return defaultValue;
    }

    private static Integer getOptionalIntArg(Map<String, Object> args, String key) {
        Object val = args.get(key);
        if (val instanceof Number n) {
            return n.intValue();
        }
        if (val instanceof String s && !s.isBlank()) {
            try {
                return Integer.parseInt(s.trim());
            } catch (NumberFormatException ignored) {}
        }
        return null;
    }

    private static double getDoubleArg(Map<String, Object> args, String key, double defaultValue) {
        Object val = args.get(key);
        if (val instanceof Number n) {
            return n.doubleValue();
        }
        if (val instanceof String s && !s.isBlank()) {
            try {
                return Double.parseDouble(s.trim());
            } catch (NumberFormatException ignored) {}
        }
        return defaultValue;
    }

    private static boolean getBoolArg(Map<String, Object> args, String key, boolean defaultValue) {
        Object val = args.get(key);
        if (val instanceof Boolean) {
            return (Boolean) val;
        }
        if (val instanceof String) {
            String s = ((String) val).trim().toLowerCase(Locale.ROOT);
            return "true".equals(s) || "1".equals(s) || "yes".equals(s);
        }
        return defaultValue;
    }

    private static String getStringArg(Map<String, Object> args, String key, String defaultValue) {
        Object val = args.get(key);
        if (val == null) return defaultValue;
        String s = String.valueOf(val).trim();
        return s.isEmpty() ? defaultValue : s;
    }

    private static String getAliasArg(Map<String, Object> args) {
        String sandboxArg = getStringArg(args, "sandbox", null);
        if (sandboxArg != null) {
            return sandboxArg;
        }
        String alias = getStringArg(args, "alias", null);
        if (alias != null) {
            return alias;
        }
        String sessionAlias = getStringArg(args, "sessionAlias", null);
        if (sessionAlias != null) {
            return sessionAlias;
        }
        return SandboxManager.getInstance().resolveSandboxId(null);
    }

    private static String parseButtonArg(Map<String, Object> args) {
        Object raw = args.get("button");
        if (raw == null) return "left";
        if (raw instanceof Number n) {
            return switch (n.intValue()) {
                case 2 -> "middle";
                case 3 -> "right";
                default -> "left";
            };
        }
        String s = String.valueOf(raw).trim().toLowerCase(Locale.ROOT);
        return switch (s) {
            case "2", "middle", "center" -> "middle";
            case "3", "right" -> "right";
            default -> "left";
        };
    }

    private static List<String> parseModifiersArg(Map<String, Object> args) {
        Object raw = args.get("modifiers");
        if (raw == null) return List.of();
        List<String> out = new ArrayList<>();
        if (raw instanceof Collection<?> col) {
            for (Object o : col) {
                if (o != null && !String.valueOf(o).isBlank()) {
                    out.add(String.valueOf(o).trim());
                }
            }
            return out;
        }
        String str = String.valueOf(raw).trim();
        if (str.isEmpty()) return List.of();
        for (String token : str.split("[,+]")) {
            String t = token.trim();
            if (!t.isEmpty()) out.add(t);
        }
        return out;
    }

    public static BaseTool createInitVmTool() {
        return new BaseTool(
                "computer_init_vm",
                "Initializes the isolated remote Ubuntu VM virtual desktop (Xvfb :99 + Openbox + xdotool + maim/scrot + xclip) over SSH, or an isolated Docker desktop container when backend='docker'."
        ) {
            @Override
            public Optional<FunctionDeclaration> declaration() {
                return Optional.of(FunctionDeclaration.builder()
                        .name(name())
                        .description(description())
                        .parameters(Schema.builder()
                                .type("OBJECT")
                                .properties(ImmutableMap.<String, Schema>builder()
                                        .put("sandbox", Schema.builder().type("STRING").description("Target sandbox ID (optional; defaults to active sandbox).").build())
                                        .put("alias", Schema.builder().type("STRING").description("SSH session alias (optional; defaults to active sandbox).").build())
                                        .put("backend", Schema.builder().type("STRING").description("Optional backend: 'ssh' (default) or 'docker'.").build())
                                        .put("image", Schema.builder().type("STRING").description("Optional Docker image when backend='docker'.").build())
                                        .put("container", Schema.builder().type("STRING").description("Optional Docker container name when backend='docker'.").build())
                                        .build())
                                .build())
                        .build());
            }

            @Override
            public Single<Map<String, Object>> runAsync(Map<String, Object> args, ToolContext toolContext) {
                return Single.fromCallable(() -> {
                    String backend = getStringArg(args, "backend", "ssh").toLowerCase(Locale.ROOT);
                    if ("docker".equals(backend)) {
                        return sandbox.initDockerDesktop(
                                getStringArg(args, "image", null),
                                getStringArg(args, "container", null)
                        );
                    }
                    return sandbox.initVmDesktop(getAliasArg(args));
                });
            }
        };
    }

    public static BaseTool createScreenshotTool() {
        return new BaseTool(
                "computer_screenshot",
                "Captures a screenshot of the active desktop, overlays a 0..1000 normalized coordinate grid, optionally crops to normalized bounds 'x1,y1,x2,y2', injects the image into the Vision loop, and returns diff_percent and resolution."
        ) {
            @Override
            public Optional<FunctionDeclaration> declaration() {
                return Optional.of(FunctionDeclaration.builder()
                        .name(name())
                        .description(description())
                        .parameters(Schema.builder()
                                .type("OBJECT")
                                .properties(ImmutableMap.<String, Schema>builder()
                                        .put("sandbox", Schema.builder().type("STRING").description("Target sandbox ID (optional; defaults to active sandbox).").build())
                                        .put("alias", Schema.builder().type("STRING").description("SSH session alias (optional; defaults to active sandbox).").build())
                                        .put("show_grid", Schema.builder().type("BOOLEAN").description("Whether to draw the 0..1000 coordinate grid overlay (default: true).").build())
                                        .put("crop", Schema.builder().type("STRING").description("Optional normalized crop box 'x1,y1,x2,y2' in [0..1000] to zoom into a region.").build())
                                        .build())
                                .build())
                        .build());
            }

            @Override
            public Single<Map<String, Object>> runAsync(Map<String, Object> args, ToolContext toolContext) {
                return Single.fromCallable(() -> {
                    boolean showGrid = getBoolArg(args, "show_grid", true);
                    String crop = getStringArg(args, "crop", null);
                    return sandbox.captureScreenshot(getAliasArg(args), null, null, "screenshot", showGrid, crop);
                });
            }
        };
    }

    public static BaseTool createClickTool() {
        return new BaseTool(
                "computer_click",
                "Clicks at normalized coordinates (x, y) in [0..1000] OR at a Desktop Set-of-Mark element_id [1..N] (from computer_inspect_ui), supporting left/middle/right button, 1/2/3 click_count, and modifier keys (e.g. 'ctrl,shift'). Automatically captures an annotated verification screenshot."
        ) {
            @Override
            public Optional<FunctionDeclaration> declaration() {
                return Optional.of(FunctionDeclaration.builder()
                        .name(name())
                        .description(description())
                        .parameters(Schema.builder()
                                .type("OBJECT")
                                .properties(ImmutableMap.<String, Schema>builder()
                                        .put("x", Schema.builder().type("INTEGER").description("Normalized X coordinate in [0..1000] (optional if element_id is given).").build())
                                        .put("y", Schema.builder().type("INTEGER").description("Normalized Y coordinate in [0..1000] (optional if element_id is given).").build())
                                        .put("element_id", Schema.builder().type("INTEGER").description("Optional Desktop Set-of-Mark badge ID [1..N] from computer_inspect_ui.").build())
                                        .put("button", Schema.builder().type("STRING").description("Mouse button: 'left' (default), 'middle', 'right' (or 1, 2, 3).").build())
                                        .put("click_count", Schema.builder().type("INTEGER").description("Number of clicks: 1 (default), 2 (double), or 3 (triple).").build())
                                        .put("double_click", Schema.builder().type("BOOLEAN").description("Legacy alias for click_count=2 (default: false).").build())
                                        .put("modifiers", Schema.builder().type("STRING").description("Optional comma-separated modifier keys to hold during click (e.g., 'ctrl,shift', 'alt').").build())
                                        .put("sandbox", Schema.builder().type("STRING").description("Target sandbox ID (optional; defaults to active sandbox).").build())
                                        .put("alias", Schema.builder().type("STRING").description("SSH session alias (optional; defaults to active sandbox).").build())
                                        .build())
                                .build())
                        .build());
            }

            @Override
            public Single<Map<String, Object>> runAsync(Map<String, Object> args, ToolContext toolContext) {
                return Single.fromCallable(() -> {
                    Integer elementId = getOptionalIntArg(args, "element_id");
                    Integer x = getOptionalIntArg(args, "x");
                    Integer y = getOptionalIntArg(args, "y");
                    String button = parseButtonArg(args);
                    boolean doubleClick = getBoolArg(args, "double_click", false);
                    int clickCount = getIntArg(args, "click_count", doubleClick ? 2 : 1);
                    List<String> modifiers = parseModifiersArg(args);
                    return sandbox.click(getAliasArg(args), x, y, elementId, button, clickCount, modifiers);
                });
            }
        };
    }

    public static BaseTool createMoveOrDragTool() {
        return new BaseTool(
                "computer_move_or_drag",
                "Moves/hovers the mouse cursor, performs a smooth stepped drag from (from_x, from_y) to (to_x, to_y), or holds/releases a mouse button (mouse_down/mouse_up) in normalized [0..1000] coordinates."
        ) {
            @Override
            public Optional<FunctionDeclaration> declaration() {
                return Optional.of(FunctionDeclaration.builder()
                        .name(name())
                        .description(description())
                        .parameters(Schema.builder()
                                .type("OBJECT")
                                .properties(ImmutableMap.<String, Schema>builder()
                                        .put("action", Schema.builder().type("STRING").description("Action: 'move' (default), 'hover', 'drag', 'mouse_down', or 'mouse_up'.").build())
                                        .put("from_x", Schema.builder().type("INTEGER").description("Starting normalized X in [0..1000] (used when dragging).").build())
                                        .put("from_y", Schema.builder().type("INTEGER").description("Starting normalized Y in [0..1000] (used when dragging).").build())
                                        .put("to_x", Schema.builder().type("INTEGER").description("Target normalized X in [0..1000].").build())
                                        .put("to_y", Schema.builder().type("INTEGER").description("Target normalized Y in [0..1000].").build())
                                        .put("drag", Schema.builder().type("BOOLEAN").description("Legacy alias for action='drag'.").build())
                                        .put("button", Schema.builder().type("STRING").description("Mouse button for drag/mouse_down/mouse_up: 'left' (default), 'middle', 'right'.").build())
                                        .put("steps", Schema.builder().type("INTEGER").description("Number of smooth interpolation steps for drag (default: 10).").build())
                                        .put("sandbox", Schema.builder().type("STRING").description("Target sandbox ID (optional; defaults to active sandbox).").build())
                                        .put("alias", Schema.builder().type("STRING").description("SSH session alias (optional; defaults to active sandbox).").build())
                                        .build())
                                .required(ImmutableList.of("to_x", "to_y"))
                                .build())
                        .build());
            }

            @Override
            public Single<Map<String, Object>> runAsync(Map<String, Object> args, ToolContext toolContext) {
                return Single.fromCallable(() -> {
                    int toX = getIntArg(args, "to_x", 500);
                    int toY = getIntArg(args, "to_y", 500);
                    int fromX = getIntArg(args, "from_x", toX);
                    int fromY = getIntArg(args, "from_y", toY);
                    boolean drag = getBoolArg(args, "drag", false);
                    String action = getStringArg(args, "action", drag ? "drag" : "move");
                    String button = parseButtonArg(args);
                    int steps = getIntArg(args, "steps", 10);
                    return sandbox.moveOrDrag(getAliasArg(args), action, fromX, fromY, toX, toY, button, steps);
                });
            }
        };
    }

    public static BaseTool createTypeTool() {
        return new BaseTool(
                "computer_type",
                "Types arbitrary text into the currently focused element on the desktop, optionally pressing Enter afterwards. Set secret=true for passwords/tokens so plaintext is never logged or overlaid on screenshots."
        ) {
            @Override
            public Optional<FunctionDeclaration> declaration() {
                return Optional.of(FunctionDeclaration.builder()
                        .name(name())
                        .description(description())
                        .parameters(Schema.builder()
                                .type("OBJECT")
                                .properties(ImmutableMap.<String, Schema>builder()
                                        .put("text", Schema.builder().type("STRING").description("The text string to type.").build())
                                        .put("press_enter", Schema.builder().type("BOOLEAN").description("Whether to press Return/Enter after typing (default: false).").build())
                                        .put("secret", Schema.builder().type("BOOLEAN").description("If true, redacts typed text from logs, overlays, and audit trails (default: false).").build())
                                        .put("sandbox", Schema.builder().type("STRING").description("Target sandbox ID (optional; defaults to active sandbox).").build())
                                        .put("alias", Schema.builder().type("STRING").description("SSH session alias (optional; defaults to active sandbox).").build())
                                        .build())
                                .required(ImmutableList.of("text"))
                                .build())
                        .build());
            }

            @Override
            public Single<Map<String, Object>> runAsync(Map<String, Object> args, ToolContext toolContext) {
                return Single.fromCallable(() -> {
                    String text = args.get("text") != null ? String.valueOf(args.get("text")) : "";
                    boolean pressEnter = getBoolArg(args, "press_enter", false);
                    boolean secret = getBoolArg(args, "secret", false);
                    return sandbox.type(getAliasArg(args), text, pressEnter, secret);
                });
            }
        };
    }

    public static BaseTool createKeyTool() {
        return new BaseTool(
                "computer_key",
                "Sends a keyboard key or safe shortcut combination (e.g., 'Return', 'Escape', 'Tab', 'BackSpace', 'ctrl+l', 'ctrl+c') to the desktop, then captures a screenshot. Dangerous OS hotkeys are blocked."
        ) {
            @Override
            public Optional<FunctionDeclaration> declaration() {
                return Optional.of(FunctionDeclaration.builder()
                        .name(name())
                        .description(description())
                        .parameters(Schema.builder()
                                .type("OBJECT")
                                .properties(ImmutableMap.of(
                                        "key", Schema.builder().type("STRING").description("Key or combo such as 'Return', 'Escape', 'Tab', 'ctrl+l', 'ctrl+shift+i'.").build(),
                                        "sandbox", Schema.builder().type("STRING").description("Target sandbox ID (optional; defaults to active sandbox).").build(),
                                        "alias", Schema.builder().type("STRING").description("SSH session alias (optional; defaults to active sandbox).").build()
                                ))
                                .required(ImmutableList.of("key"))
                                .build())
                        .build());
            }

            @Override
            public Single<Map<String, Object>> runAsync(Map<String, Object> args, ToolContext toolContext) {
                return Single.fromCallable(() -> {
                    String keyCombo = args.get("key") != null ? String.valueOf(args.get("key")) : "Return";
                    return sandbox.key(getAliasArg(args), keyCombo);
                });
            }
        };
    }

    public static BaseTool createScrollTool() {
        return new BaseTool(
                "computer_scroll",
                "Scrolls horizontally (dx) and/or vertically (dy) at normalized coordinates (x, y) in [0..1000] (also accepts direction='up'|'down'|'left'|'right' + clicks), then captures a verification screenshot."
        ) {
            @Override
            public Optional<FunctionDeclaration> declaration() {
                return Optional.of(FunctionDeclaration.builder()
                        .name(name())
                        .description(description())
                        .parameters(Schema.builder()
                                .type("OBJECT")
                                .properties(ImmutableMap.<String, Schema>builder()
                                        .put("x", Schema.builder().type("INTEGER").description("Normalized X coordinate in [0..1000] (default: 500).").build())
                                        .put("y", Schema.builder().type("INTEGER").description("Normalized Y coordinate in [0..1000] (default: 500).").build())
                                        .put("dx", Schema.builder().type("INTEGER").description("Horizontal scroll clicks (negative=left, positive=right).").build())
                                        .put("dy", Schema.builder().type("INTEGER").description("Vertical scroll clicks (negative=up, positive=down).").build())
                                        .put("direction", Schema.builder().type("STRING").description("Legacy scroll direction: 'down' (default), 'up', 'left', 'right'.").build())
                                        .put("clicks", Schema.builder().type("INTEGER").description("Legacy number of scroll wheel clicks (default: 4).").build())
                                        .put("sandbox", Schema.builder().type("STRING").description("Target sandbox ID (optional; defaults to active sandbox).").build())
                                        .put("alias", Schema.builder().type("STRING").description("SSH session alias (optional; defaults to active sandbox).").build())
                                        .build())
                                .build())
                        .build());
            }

            @Override
            public Single<Map<String, Object>> runAsync(Map<String, Object> args, ToolContext toolContext) {
                return Single.fromCallable(() -> {
                    int x = getIntArg(args, "x", 500);
                    int y = getIntArg(args, "y", 500);
                    Integer dx = getOptionalIntArg(args, "dx");
                    Integer dy = getOptionalIntArg(args, "dy");
                    if (dx != null || dy != null) {
                        return sandbox.scroll(getAliasArg(args), x, y, dx != null ? dx : 0, dy != null ? dy : 0);
                    }
                    String direction = getStringArg(args, "direction", "down");
                    int clicks = getIntArg(args, "clicks", 4);
                    return sandbox.scroll(getAliasArg(args), x, y, direction, clicks);
                });
            }
        };
    }

    public static BaseTool createLaunchAppTool() {
        return new BaseTool(
                "computer_launch_app",
                "Launches an allowlisted GUI application cleanly on the active desktop (without shell metacharacters) and captures a screenshot."
        ) {
            @Override
            public Optional<FunctionDeclaration> declaration() {
                return Optional.of(FunctionDeclaration.builder()
                        .name(name())
                        .description(description())
                        .parameters(Schema.builder()
                                .type("OBJECT")
                                .properties(ImmutableMap.of(
                                        "command", Schema.builder().type("STRING").description("Application command to launch (e.g., 'notepad', 'calc', 'chromium-browser --no-sandbox https://example.com').").build(),
                                        "sandbox", Schema.builder().type("STRING").description("Target sandbox ID (optional; defaults to active sandbox).").build(),
                                        "alias", Schema.builder().type("STRING").description("SSH session alias (optional; defaults to active sandbox).").build()
                                ))
                                .required(ImmutableList.of("command"))
                                .build())
                        .build());
            }

            @Override
            public Single<Map<String, Object>> runAsync(Map<String, Object> args, ToolContext toolContext) {
                return Single.fromCallable(() -> {
                    String cmd = args.get("command") != null ? String.valueOf(args.get("command")) : "";
                    return sandbox.launchApp(getAliasArg(args), cmd);
                });
            }
        };
    }

    public static BaseTool createWaitTool() {
        return new BaseTool(
                "computer_wait",
                "Waits up to timeout_ms (default 5000) for the screen diff_percent to change ('change'), stabilize ('stable'), or sleep ('sleep'), then captures and returns a fresh screenshot."
        ) {
            @Override
            public Optional<FunctionDeclaration> declaration() {
                return Optional.of(FunctionDeclaration.builder()
                        .name(name())
                        .description(description())
                        .parameters(Schema.builder()
                                .type("OBJECT")
                                .properties(ImmutableMap.<String, Schema>builder()
                                        .put("mode", Schema.builder().type("STRING").description("Wait mode: 'change' (default), 'stable', or 'sleep'.").build())
                                        .put("timeout_ms", Schema.builder().type("INTEGER").description("Maximum wait duration in milliseconds (default: 5000, max: 30000).").build())
                                        .put("threshold_percent", Schema.builder().type("NUMBER").description("Pixel diff percentage threshold (default: 0.5).").build())
                                        .put("sandbox", Schema.builder().type("STRING").description("Target sandbox ID (optional; defaults to active sandbox).").build())
                                        .put("alias", Schema.builder().type("STRING").description("SSH session alias (optional; defaults to active sandbox).").build())
                                        .build())
                                .build())
                        .build());
            }

            @Override
            public Single<Map<String, Object>> runAsync(Map<String, Object> args, ToolContext toolContext) {
                return Single.fromCallable(() -> {
                    String mode = getStringArg(args, "mode", "change");
                    long timeoutMs = getIntArg(args, "timeout_ms", 5000);
                    double threshold = getDoubleArg(args, "threshold_percent", 0.5);
                    return sandbox.waitForScreen(getAliasArg(args), mode, timeoutMs, threshold);
                });
            }
        };
    }

    public static BaseTool createWindowTool() {
        return new BaseTool(
                "computer_window",
                "Lists or manages desktop windows: action='list' (read-only), 'focus', 'minimize', 'maximize', or 'restore' matching window title substring 'query'."
        ) {
            @Override
            public Optional<FunctionDeclaration> declaration() {
                return Optional.of(FunctionDeclaration.builder()
                        .name(name())
                        .description(description())
                        .parameters(Schema.builder()
                                .type("OBJECT")
                                .properties(ImmutableMap.<String, Schema>builder()
                                        .put("action", Schema.builder().type("STRING").description("Window action: 'list', 'focus', 'minimize', 'maximize', or 'restore'.").build())
                                        .put("query", Schema.builder().type("STRING").description("Window title substring to match (required for focus/minimize/maximize/restore).").build())
                                        .put("sandbox", Schema.builder().type("STRING").description("Target sandbox ID (optional; defaults to active sandbox).").build())
                                        .put("alias", Schema.builder().type("STRING").description("SSH session alias (optional; defaults to active sandbox).").build())
                                        .build())
                                .required(ImmutableList.of("action"))
                                .build())
                        .build());
            }

            @Override
            public Single<Map<String, Object>> runAsync(Map<String, Object> args, ToolContext toolContext) {
                return Single.fromCallable(() -> {
                    String action = getStringArg(args, "action", "list");
                    String query = getStringArg(args, "query", "");
                    return sandbox.windowAction(getAliasArg(args), action, query);
                });
            }
        };
    }

    public static BaseTool createInspectUiTool() {
        return new BaseTool(
                "computer_inspect_ui",
                "Inspects the active desktop Accessibility Tree (Windows UIAutomation, etc.), draws numbered Desktop Set-of-Mark [1..N] badges onto the screenshot, injects it into the Vision loop, and returns the clickable element table for computer_click(element_id=N)."
        ) {
            @Override
            public Optional<FunctionDeclaration> declaration() {
                return Optional.of(FunctionDeclaration.builder()
                        .name(name())
                        .description(description())
                        .parameters(Schema.builder()
                                .type("OBJECT")
                                .properties(ImmutableMap.of(
                                        "sandbox", Schema.builder().type("STRING").description("Target sandbox ID (optional; defaults to active sandbox).").build(),
                                        "alias", Schema.builder().type("STRING").description("SSH session alias (optional; defaults to active sandbox).").build()
                                ))
                                .build())
                        .build());
            }

            @Override
            public Single<Map<String, Object>> runAsync(Map<String, Object> args, ToolContext toolContext) {
                return Single.fromCallable(() -> sandbox.inspectUi(getAliasArg(args)));
            }
        };
    }

    public static BaseTool createMacroTool() {
        return new BaseTool(
                "computer_macro",
                "Records, lists, or replays reusable Computer Use GUI macros with {{var}} substitution. Actions: 'record_start', 'record_stop', 'list', or 'replay'."
        ) {
            @Override
            public Optional<FunctionDeclaration> declaration() {
                return Optional.of(FunctionDeclaration.builder()
                        .name(name())
                        .description(description())
                        .parameters(Schema.builder()
                                .type("OBJECT")
                                .properties(ImmutableMap.<String, Schema>builder()
                                        .put("action", Schema.builder().type("STRING").description("Macro action: 'record_start', 'record_stop', 'list', or 'replay'.").build())
                                        .put("name", Schema.builder().type("STRING").description("Macro name (required for record_start and replay).").build())
                                        .put("description", Schema.builder().type("STRING").description("Optional description for record_start.").build())
                                        .put("variables_json", Schema.builder().type("STRING").description("Optional JSON object of {{var}} key-value substitutions for replay (e.g., '{\"user\":\"alice\"}').").build())
                                        .put("sandbox", Schema.builder().type("STRING").description("Target sandbox ID (optional; defaults to active sandbox).").build())
                                        .put("alias", Schema.builder().type("STRING").description("SSH session alias (optional; defaults to active sandbox).").build())
                                        .build())
                                .required(ImmutableList.of("action"))
                                .build())
                        .build());
            }

            @Override
            public Single<Map<String, Object>> runAsync(Map<String, Object> args, ToolContext toolContext) {
                return Single.fromCallable(() -> {
                    String action = getStringArg(args, "action", "list").toLowerCase(Locale.ROOT);
                    String name = getStringArg(args, "name", "");
                    String desc = getStringArg(args, "description", "");
                    String varsJson = getStringArg(args, "variables_json", "");
                    String alias = getAliasArg(args);
                    MacroRecorderReplayer recorder = MacroRecorderReplayer.getInstance();

                    return switch (action) {
                        case "record_start" -> recorder.startRecording(name, desc);
                        case "record_stop" -> recorder.stopRecording();
                        case "list" -> {
                            Map<String, Object> out = new LinkedHashMap<>();
                            out.put("status", "ok");
                            out.put("recording", recorder.isRecording());
                            out.put("active_macro", recorder.getActiveMacroName());
                            out.put("recorded_steps", recorder.getRecordedStepCount());
                            out.put("macros", recorder.listMacros());
                            yield out;
                        }
                        case "replay" -> {
                            Map<String, String> vars = MacroRecorderReplayer.parseVariablesJson(varsJson);
                            yield recorder.replay(name, alias, sandbox, vars);
                        }
                        default -> Map.of("status", "error", "error", "Unknown computer_macro action: '" + action + "'. Use record_start, record_stop, list, or replay.");
                    };
                });
            }
        };
    }

    public static List<BaseTool> createSuite() {
        return List.of(
                createInitVmTool(),
                createScreenshotTool(),
                createClickTool(),
                createMoveOrDragTool(),
                createTypeTool(),
                createKeyTool(),
                createScrollTool(),
                createLaunchAppTool(),
                createWaitTool(),
                createWindowTool(),
                createInspectUiTool(),
                createMacroTool()
        );
    }
}
