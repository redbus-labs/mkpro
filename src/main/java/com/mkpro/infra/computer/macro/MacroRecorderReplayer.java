package com.mkpro.infra.computer.macro;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.mkpro.infra.computer.ComputerSafetyPolicy;
import com.mkpro.infra.computer.VmDesktopSandbox;
import com.mkpro.utils.PathUtils;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Records executed Computer Use actions into reusable JSON macros under
 * {@code <mkpro-data-dir>/macros/<safeName>.json} and replays them with {@code {{var}}}
 * template substitution, kill-switch &amp; safety policy enforcement on every step, and a
 * post-replay verification screenshot.
 */
public class MacroRecorderReplayer {

    private static final ObjectMapper JSON = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);
    private static final Pattern VAR_PATTERN = Pattern.compile("\\{\\{\\s*([a-zA-Z0-9_.-]+)\\s*}}");
    private static final long MAX_RECORDED_STEP_DELAY_MS = 5_000L;
    private static final long MAX_REPLAY_STEP_DELAY_MS = 2_000L;

    public static final MacroRecorderReplayer INSTANCE = new MacroRecorderReplayer();

    public static MacroRecorderReplayer getInstance() {
        return INSTANCE;
    }

    private final Path customMacrosDir;
    private final Object recordLock = new Object();
    private final AtomicBoolean replaying = new AtomicBoolean(false);

    private volatile boolean recording = false;
    private volatile String activeName = "";
    private volatile String activeDescription = "";
    private volatile long lastRecordedStepMs = 0L;
    private final List<ComputerMacro.MacroStep> activeSteps = new ArrayList<>();

    public MacroRecorderReplayer() {
        this(null);
    }

    public MacroRecorderReplayer(Path customMacrosDir) {
        this.customMacrosDir = customMacrosDir;
    }

    public Path getMacrosDir() {
        if (customMacrosDir != null) {
            try {
                Files.createDirectories(customMacrosDir);
            } catch (IOException ignored) {}
            return customMacrosDir;
        }
        Path dir = PathUtils.getMkproDataDir().resolve("macros");
        PathUtils.ensureDirectory(dir);
        return dir;
    }

    public static String sanitizeMacroName(String rawName) {
        if (rawName == null || rawName.isBlank()) {
            return "macro_" + Instant.now().toEpochMilli();
        }
        String cleaned = rawName.trim()
                .replace("..", "_")
                .replaceAll("[^a-zA-Z0-9._-]", "_")
                .replaceAll("_+", "_");
        if (cleaned.startsWith(".") || cleaned.isEmpty()) {
            cleaned = "macro_" + cleaned;
        }
        if (cleaned.endsWith(".json")) {
            cleaned = cleaned.substring(0, cleaned.length() - 5);
        }
        return cleaned.isEmpty() ? "macro" : cleaned;
    }

    public boolean isRecording() {
        return recording;
    }

    public String getActiveMacroName() {
        return activeName;
    }

    public int getRecordedStepCount() {
        synchronized (recordLock) {
            return activeSteps.size();
        }
    }

    /**
     * Starts recording Computer Use actions into an in-memory buffer until {@link #stopRecording()}.
     */
    public Map<String, Object> startRecording(String name, String description) {
        String safeName = sanitizeMacroName(name);
        synchronized (recordLock) {
            this.activeSteps.clear();
            this.activeName = safeName;
            this.activeDescription = description != null ? description.trim() : "";
            this.lastRecordedStepMs = 0L;
            this.recording = true;
        }
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("status", "ok");
        res.put("recording", true);
        res.put("name", safeName);
        res.put("description", this.activeDescription);
        res.put("message", "Started recording macro '" + safeName + "'.");
        return res;
    }

    /**
     * Captures a single executed GUI step when recording is active (no-op during replay or when idle).
     * Automatically redacts plaintext values when {@code secret=true} so raw secrets are never persisted.
     */
    public void recordStep(String action, Map<String, Object> params) {
        if (!recording || replaying.get() || action == null || action.isBlank()) {
            return;
        }
        Map<String, Object> sanitizedParams = new LinkedHashMap<>();
        boolean isSecret = false;
        if (params != null) {
            Object sec = params.get("secret");
            isSecret = Boolean.TRUE.equals(sec) || "true".equalsIgnoreCase(String.valueOf(sec));
            for (Map.Entry<String, Object> entry : params.entrySet()) {
                if (entry.getKey() == null || entry.getValue() == null) continue;
                if (isSecret && "text".equalsIgnoreCase(entry.getKey())) {
                    sanitizedParams.put("text", "{{secret}}");
                } else {
                    sanitizedParams.put(entry.getKey(), entry.getValue());
                }
            }
        }

        synchronized (recordLock) {
            if (!recording) return;
            long now = System.currentTimeMillis();
            long delay = (lastRecordedStepMs == 0L) ? 0L : Math.min(MAX_RECORDED_STEP_DELAY_MS, Math.max(0L, now - lastRecordedStepMs));
            lastRecordedStepMs = now;
            activeSteps.add(new ComputerMacro.MacroStep(action, sanitizedParams, delay));
        }
    }

    /**
     * Stops recording, persists the macro JSON to {@code <macrosDir>/<safeName>.json},
     * and returns metadata including file path and recorded step count.
     */
    public Map<String, Object> stopRecording() {
        ComputerMacro macro;
        synchronized (recordLock) {
            if (!recording) {
                Map<String, Object> err = new LinkedHashMap<>();
                err.put("status", "error");
                err.put("error", "No macro recording is currently active.");
                return err;
            }
            macro = new ComputerMacro(
                    activeName,
                    activeDescription,
                    Instant.now().toString(),
                    List.copyOf(activeSteps)
            );
            recording = false;
            activeSteps.clear();
            activeName = "";
            activeDescription = "";
            lastRecordedStepMs = 0L;
        }

        try {
            Path target = saveMacro(macro);
            Map<String, Object> res = new LinkedHashMap<>();
            res.put("status", "ok");
            res.put("recording", false);
            res.put("name", macro.name());
            res.put("description", macro.description());
            res.put("createdAt", macro.createdAt());
            res.put("stepCount", macro.steps().size());
            res.put("path", target.toAbsolutePath().toString());
            res.put("macro", macro);
            return res;
        } catch (IOException e) {
            Map<String, Object> err = new LinkedHashMap<>();
            err.put("status", "error");
            err.put("error", "Failed to save macro '" + macro.name() + "': " + e.getMessage());
            return err;
        }
    }

    public Path saveMacro(ComputerMacro macro) throws IOException {
        Objects.requireNonNull(macro, "macro");
        String safeName = sanitizeMacroName(macro.name());
        Path dir = getMacrosDir();
        Files.createDirectories(dir);
        Path target = dir.resolve(safeName + ".json");
        String json = JSON.writeValueAsString(macro);
        Files.writeString(target, json, StandardCharsets.UTF_8);
        return target;
    }

    public Optional<ComputerMacro> loadMacro(String name) {
        if (name == null || name.isBlank()) {
            return Optional.empty();
        }
        String safeName = sanitizeMacroName(name);
        Path target = getMacrosDir().resolve(safeName + ".json");
        if (!Files.exists(target) || !Files.isRegularFile(target)) {
            return Optional.empty();
        }
        try {
            String raw = Files.readString(target, StandardCharsets.UTF_8);
            return Optional.of(JSON.readValue(raw, ComputerMacro.class));
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    public List<Map<String, Object>> listMacros() {
        List<Map<String, Object>> list = new ArrayList<>();
        Path dir = getMacrosDir();
        if (!Files.exists(dir)) {
            return list;
        }
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir, "*.json")) {
            List<Path> files = new ArrayList<>();
            stream.forEach(files::add);
            files.sort(Comparator.comparing(p -> p.getFileName().toString()));
            for (Path p : files) {
                try {
                    ComputerMacro m = JSON.readValue(Files.readString(p, StandardCharsets.UTF_8), ComputerMacro.class);
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("name", m.name());
                    row.put("description", m.description());
                    row.put("createdAt", m.createdAt());
                    row.put("stepCount", m.steps().size());
                    row.put("path", p.toAbsolutePath().toString());
                    list.add(row);
                } catch (Exception ignored) {
                    // Skip unreadable/corrupted JSON files
                }
            }
        } catch (IOException ignored) {}
        return list;
    }

    /**
     * Substitutes {@code {{varName}}} placeholders inside a string using the supplied variables map.
     */
    public static String substituteVariables(String input, Map<String, String> variables) {
        if (input == null || input.isEmpty() || variables == null || variables.isEmpty()) {
            return input;
        }
        Matcher matcher = VAR_PATTERN.matcher(input);
        StringBuilder sb = new StringBuilder();
        while (matcher.find()) {
            String key = matcher.group(1);
            String replacement = variables.get(key);
            if (replacement != null) {
                matcher.appendReplacement(sb, Matcher.quoteReplacement(replacement));
            } else {
                matcher.appendReplacement(sb, Matcher.quoteReplacement(matcher.group(0)));
            }
        }
        matcher.appendTail(sb);
        return sb.toString();
    }

    public static Map<String, Object> substituteParams(Map<String, Object> params, Map<String, String> variables) {
        if (params == null || params.isEmpty()) {
            return Collections.emptyMap();
        }
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : params.entrySet()) {
            Object v = e.getValue();
            if (v instanceof String s) {
                out.put(e.getKey(), substituteVariables(s, variables));
            } else if (v instanceof Collection<?> col) {
                List<Object> items = new ArrayList<>();
                for (Object item : col) {
                    items.add(item instanceof String s ? substituteVariables(s, variables) : item);
                }
                out.put(e.getKey(), items);
            } else {
                out.put(e.getKey(), v);
            }
        }
        return out;
    }

    public static Map<String, String> parseVariablesJson(String variablesJson) {
        if (variablesJson == null || variablesJson.isBlank()) {
            return Collections.emptyMap();
        }
        try {
            Map<String, Object> raw = JSON.readValue(variablesJson, new TypeReference<Map<String, Object>>() {});
            Map<String, String> out = new LinkedHashMap<>();
            for (Map.Entry<String, Object> e : raw.entrySet()) {
                if (e.getKey() != null && e.getValue() != null) {
                    out.put(e.getKey(), String.valueOf(e.getValue()));
                }
            }
            return out;
        } catch (Exception e) {
            return Collections.emptyMap();
        }
    }

    /**
     * Replays a saved macro against {@code sandbox} on the default alias.
     */
    public Map<String, Object> replay(String name, VmDesktopSandbox sandbox, Map<String, String> variables) {
        return replay(name, "default", sandbox, variables);
    }

    /**
     * Replays a saved macro step-by-step with {@code {{var}}} substitution, enforcing kill-switch
     * and {@link ComputerSafetyPolicy} on every step, and capturing a post-replay screenshot.
     */
    public Map<String, Object> replay(String name, String alias, VmDesktopSandbox sandbox, Map<String, String> variables) {
        if (sandbox == null) {
            return errorMap("Sandbox instance is required for macro replay.");
        }
        Optional<ComputerMacro> opt = loadMacro(name);
        if (opt.isEmpty()) {
            return errorMap("Macro not found: '" + name + "'.");
        }
        ComputerMacro macro = opt.get();
        String effAlias = (alias != null && !alias.isBlank()) ? alias.trim() : "default";
        Map<String, String> vars = variables != null ? variables : Collections.emptyMap();

        if (!replaying.compareAndSet(false, true)) {
            return errorMap("Another macro replay is already in progress.");
        }

        int executed = 0;
        try {
            for (int i = 0; i < macro.steps().size(); i++) {
                ComputerMacro.MacroStep step = macro.steps().get(i);

                // Kill-switch check on EVERY step before execution
                try {
                    sandbox.getKillSwitch().assertReady();
                } catch (IllegalStateException ex) {
                    Map<String, Object> err = errorMap("Macro replay halted at step " + (i + 1) + ": " + ex.getMessage());
                    err.put("macro", macro.name());
                    err.put("steps_executed", executed);
                    err.put("failed_step", i + 1);
                    return err;
                }

                // Per-turn API approval policy check on every step
                Optional<String> turnErr = ComputerSafetyPolicy.checkTurnApprovalPolicy(true, "macro:" + macro.name() + "#" + (i + 1) + ":" + step.action());
                if (turnErr.isPresent()) {
                    Map<String, Object> err = errorMap(turnErr.get());
                    err.put("macro", macro.name());
                    err.put("steps_executed", executed);
                    err.put("failed_step", i + 1);
                    return err;
                }

                if (step.delayMs() > 0) {
                    long sleepMs = Math.min(MAX_REPLAY_STEP_DELAY_MS, step.delayMs());
                    try {
                        Thread.sleep(sleepMs);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        return errorMap("Macro replay interrupted at step " + (i + 1) + ".");
                    }
                    // Re-check kill-switch after waiting
                    try {
                        sandbox.getKillSwitch().assertReady();
                    } catch (IllegalStateException ex) {
                        Map<String, Object> err = errorMap("Macro replay halted at step " + (i + 1) + ": " + ex.getMessage());
                        err.put("macro", macro.name());
                        err.put("steps_executed", executed);
                        err.put("failed_step", i + 1);
                        return err;
                    }
                }

                Map<String, Object> resolvedParams = substituteParams(step.params(), vars);
                Map<String, Object> stepResult = dispatchStep(step.action(), resolvedParams, effAlias, sandbox);
                if ("error".equals(stepResult.get("status"))) {
                    Map<String, Object> err = new LinkedHashMap<>(stepResult);
                    err.put("macro", macro.name());
                    err.put("steps_executed", executed);
                    err.put("failed_step", i + 1);
                    err.put("failed_action", step.action());
                    return err;
                }
                executed++;
            }

            // Capture post-replay verification screenshot
            Map<String, Object> postShot = sandbox.captureScreenshot(
                    effAlias, null, null, "macro_replay(" + macro.name() + ")", true
            );
            Map<String, Object> out = new LinkedHashMap<>(postShot);
            out.put("macro", macro.name());
            out.put("steps_executed", executed);
            out.put("total_steps", macro.steps().size());
            if (!"error".equals(postShot.get("status"))) {
                out.put("status", "ok");
            }
            return out;
        } finally {
            replaying.set(false);
        }
    }

    private Map<String, Object> dispatchStep(String action, Map<String, Object> p, String alias, VmDesktopSandbox sandbox) {
        String act = action != null ? action.trim().toLowerCase(Locale.ROOT) : "";
        return switch (act) {
            case "click" -> {
                Integer x = asOptInt(p.get("x"));
                Integer y = asOptInt(p.get("y"));
                Integer elId = asOptInt(p.get("element_id"));
                String btn = asString(p.get("button"), "left");
                int count = asInt(p.get("click_count"), 1);
                List<String> mods = asStringList(p.get("modifiers"));
                yield sandbox.click(alias, x, y, elId, btn, count, mods);
            }
            case "move", "hover", "drag", "mouse_down", "mouse_up" -> {
                int toX = asInt(p.get("to_x"), asInt(p.get("x"), 500));
                int toY = asInt(p.get("to_y"), asInt(p.get("y"), 500));
                int fromX = asInt(p.get("from_x"), toX);
                int fromY = asInt(p.get("from_y"), toY);
                String btn = asString(p.get("button"), "left");
                int steps = asInt(p.get("steps"), 10);
                yield sandbox.moveOrDrag(alias, act, fromX, fromY, toX, toY, btn, steps);
            }
            case "scroll" -> {
                int x = asInt(p.get("x"), 500);
                int y = asInt(p.get("y"), 500);
                int dx = asInt(p.get("dx"), 0);
                int dy = asInt(p.get("dy"), 0);
                yield sandbox.scroll(alias, x, y, dx, dy);
            }
            case "type" -> {
                String text = asString(p.get("text"), "");
                boolean pressEnter = asBool(p.get("press_enter"), false);
                boolean secret = asBool(p.get("secret"), false);
                yield sandbox.type(alias, text, pressEnter, secret);
            }
            case "key" -> {
                String key = asString(p.get("key"), "Return");
                yield sandbox.key(alias, key);
            }
            case "launch_app", "launch" -> {
                String cmd = asString(p.get("command"), "");
                yield sandbox.launchApp(alias, cmd);
            }
            case "wait" -> {
                String mode = asString(p.get("mode"), "change");
                long timeoutMs = asLong(p.get("timeout_ms"), 3_000L);
                double threshold = asDouble(p.get("threshold_percent"), 0.5);
                yield sandbox.waitForScreen(alias, mode, timeoutMs, threshold);
            }
            case "window" -> {
                String winAct = asString(p.get("action"), "focus");
                String query = asString(p.get("query"), "");
                yield sandbox.windowAction(alias, winAct, query);
            }
            default -> errorMap("Unsupported macro step action: '" + act + "'.");
        };
    }

    private static Map<String, Object> errorMap(String message) {
        Map<String, Object> err = new LinkedHashMap<>();
        err.put("status", "error");
        err.put("error", message != null ? message : "Unknown macro error");
        return err;
    }

    private static Integer asOptInt(Object v) {
        if (v instanceof Number n) return n.intValue();
        if (v instanceof String s && !s.isBlank()) {
            try { return Integer.parseInt(s.trim()); } catch (NumberFormatException ignored) {}
        }
        return null;
    }

    private static int asInt(Object v, int def) {
        Integer i = asOptInt(v);
        return i != null ? i : def;
    }

    private static long asLong(Object v, long def) {
        if (v instanceof Number n) return n.longValue();
        if (v instanceof String s && !s.isBlank()) {
            try { return Long.parseLong(s.trim()); } catch (NumberFormatException ignored) {}
        }
        return def;
    }

    private static double asDouble(Object v, double def) {
        if (v instanceof Number n) return n.doubleValue();
        if (v instanceof String s && !s.isBlank()) {
            try { return Double.parseDouble(s.trim()); } catch (NumberFormatException ignored) {}
        }
        return def;
    }

    private static boolean asBool(Object v, boolean def) {
        if (v instanceof Boolean b) return b;
        if (v instanceof String s) return "true".equalsIgnoreCase(s.trim()) || "1".equals(s.trim());
        return def;
    }

    private static String asString(Object v, String def) {
        if (v == null) return def;
        return String.valueOf(v);
    }

    private static List<String> asStringList(Object v) {
        if (v == null) return List.of();
        List<String> out = new ArrayList<>();
        if (v instanceof Collection<?> col) {
            for (Object o : col) {
                if (o != null && !String.valueOf(o).isBlank()) out.add(String.valueOf(o).trim());
            }
        } else {
            String s = String.valueOf(v).trim();
            if (!s.isEmpty()) {
                for (String tok : s.split("[,+]")) {
                    if (!tok.trim().isEmpty()) out.add(tok.trim());
                }
            }
        }
        return out;
    }
}
