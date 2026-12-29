package com.mkpro.infra.computer;

import com.mkpro.api.engine.TurnExecutionContext;
import com.mkpro.api.security.ApprovalPolicy;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * Enforces Computer Use & Browser Use security guardrails:
 * <ul>
 *   <li>Dangerous OS hotkey blocking</li>
 *   <li>URL scheme validation (rejects file://, javascript:, data:, vbscript:)</li>
 *   <li>App launch command injection filtering & local GUI app allowlist</li>
 *   <li>Per-turn {@link TurnExecutionContext} {@link ApprovalPolicy} enforcement</li>
 *   <li>Sliding-window action rate limiter (default 60 actions/min)</li>
 *   <li>Identical-action loop detector (default halt after 6 identical consecutive actions)</li>
 *   <li>Optional TTL expiration for {@link ComputerUseMode#LOCAL_AUTONOMOUS}</li>
 * </ul>
 */
public class ComputerSafetyPolicy {

    public static final int DEFAULT_MAX_ACTIONS_PER_MINUTE = 60;
    public static final int DEFAULT_MAX_IDENTICAL_ACTIONS = 6;
    private static final long RATE_WINDOW_MS = 60_000L;

    /**
     * Canonicalized blocked OS hotkeys (sorted modifiers + normalized key).
     */
    private static final Set<String> BLOCKED_HOTKEYS = Set.of(
            "alt+ctrl+del",
            "alt+ctrl+f1",
            "alt+ctrl+f2",
            "alt+ctrl+f3",
            "alt+ctrl+f4",
            "alt+ctrl+f5",
            "alt+ctrl+f6",
            "alt+ctrl+f7",
            "alt+ctrl+t",
            "alt+f4",
            "ctrl+esc+shift",
            "l+super",
            "r+super",
            "space+super",
            "super+x"
    );

    private static final Pattern SHELL_METACHARS = Pattern.compile("[;&|`><\\r\\n]|\\$\\(");

    private static final Set<String> DEFAULT_LOCAL_ALLOWLIST = Set.of(
            "notepad", "notepad.exe",
            "calc", "calc.exe",
            "chrome", "chrome.exe", "google-chrome", "chromium", "chromium-browser",
            "msedge", "msedge.exe",
            "firefox", "firefox.exe",
            "code", "code.exe", "code.cmd",
            "explorer", "explorer.exe",
            "xterm", "xcalc", "xeyes",
            "libreoffice", "soffice", "soffice.exe",
            "gedit", "gnome-calculator", "nautilus",
            "textedit", "calculator", "safari", "open"
    );

    public static final ComputerSafetyPolicy INSTANCE = new ComputerSafetyPolicy();

    public static ComputerSafetyPolicy getInstance() {
        return INSTANCE;
    }

    private final Set<String> localAppAllowlist = ConcurrentHashMap.newKeySet();
    private final Deque<Long> actionTimestamps = new ArrayDeque<>();
    private final int maxActionsPerMinute;
    private final int maxIdenticalActions;

    private String lastActionSignature = null;
    private int consecutiveIdenticalCount = 0;

    private volatile long localAutonomousExpiresAtMs = 0L;

    public ComputerSafetyPolicy() {
        this(DEFAULT_MAX_ACTIONS_PER_MINUTE, DEFAULT_MAX_IDENTICAL_ACTIONS);
    }

    public ComputerSafetyPolicy(int maxActionsPerMinute, int maxIdenticalActions) {
        this.maxActionsPerMinute = Math.max(1, maxActionsPerMinute);
        this.maxIdenticalActions = Math.max(2, maxIdenticalActions);
        if (DEFAULT_LOCAL_ALLOWLIST != null) {
            this.localAppAllowlist.addAll(DEFAULT_LOCAL_ALLOWLIST);
        }
    }

    // =========================================================================
    // 1. Dangerous OS Hotkey Blocking
    // =========================================================================

    public static String canonicalizeKeyCombo(String raw) {
        if (raw == null || raw.isBlank()) return "";
        String[] parts = raw.trim().toLowerCase(Locale.ROOT).split("\\+");
        List<String> normalized = new ArrayList<>();
        for (String p : parts) {
            String k = p.trim();
            if (k.isEmpty()) continue;
            switch (k) {
                case "control" -> normalized.add("ctrl");
                case "delete" -> normalized.add("del");
                case "escape" -> normalized.add("esc");
                case "win", "windows", "meta", "cmd", "command", "super_l", "super_r" -> normalized.add("super");
                default -> normalized.add(k);
            }
        }
        Collections.sort(normalized);
        return String.join("+", normalized);
    }

    public static boolean isDangerousHotkey(String keyCombo) {
        String canonical = canonicalizeKeyCombo(keyCombo);
        return !canonical.isEmpty() && BLOCKED_HOTKEYS.contains(canonical);
    }

    /**
     * Validates a key combination. Returns an Optional error message if blocked.
     */
    public static Optional<String> validateKeyCombo(String keyCombo) {
        if (keyCombo == null || keyCombo.isBlank()) {
            return Optional.of("Key combination cannot be empty.");
        }
        if (isDangerousHotkey(keyCombo)) {
            return Optional.of("Blocked dangerous OS hotkey: '" + keyCombo.trim() + "'.");
        }
        return Optional.empty();
    }

    // =========================================================================
    // 2. URL Validation
    // =========================================================================

    /**
     * Validates a browser URL. Rejects file://, javascript:, data:, vbscript: and any
     * non-(http://, https://, about:blank) scheme.
     *
     * @return empty Optional if allowed, or an error description if rejected.
     */
    public static Optional<String> validateUrl(String url) {
        if (url == null || url.isBlank()) {
            return Optional.of("URL cannot be empty.");
        }
        // Strip leading/trailing whitespace and embedded ASCII control characters
        String cleaned = url.replaceAll("[\\x00-\\x1F\\x7F]", "").trim();
        String lower = cleaned.toLowerCase(Locale.ROOT);

        if ("about:blank".equals(lower)) {
            return Optional.empty();
        }
        if (lower.startsWith("file:") || lower.startsWith("javascript:")
                || lower.startsWith("data:") || lower.startsWith("vbscript:")) {
            return Optional.of("Blocked unsafe URL scheme in '" + cleaned + "'. Only http://, https://, and about:blank are allowed.");
        }
        if (lower.startsWith("http://") || lower.startsWith("https://")) {
            return Optional.empty();
        }
        return Optional.of("Unsupported URL scheme in '" + cleaned + "'. Only http://, https://, and about:blank are allowed.");
    }

    // =========================================================================
    // 3. Launch Command Validation & Local App Allowlist
    // =========================================================================

    public void addAllowedApp(String executableName) {
        if (executableName != null && !executableName.isBlank()) {
            localAppAllowlist.add(executableName.trim().toLowerCase(Locale.ROOT));
        }
    }

    public Set<String> getAllowedApps() {
        return Collections.unmodifiableSet(localAppAllowlist);
    }

    /**
     * Validates a GUI launch command against shell metacharacter injection and (in local modes)
     * the configured GUI app allowlist.
     */
    public Optional<String> validateLaunchCommand(String command, ComputerUseMode mode) {
        if (command == null || command.isBlank()) {
            return Optional.of("Application launch command cannot be empty.");
        }
        String trimmed = command.trim();
        if (SHELL_METACHARS.matcher(trimmed).find()) {
            return Optional.of("Blocked launch command containing shell metacharacters (;, &&, ||, |, `, $(, >, <): " + trimmed);
        }

        ComputerUseMode effectiveMode = mode != null ? mode : ComputerUseMode.VM_ONLY;
        if (effectiveMode.isLocal()) {
            String exe = extractExecutableBaseName(trimmed);
            if (exe.isEmpty() || !localAppAllowlist.contains(exe.toLowerCase(Locale.ROOT))) {
                return Optional.of("Blocked local launch of non-allowlisted application '" + exe +
                        "'. Allowed local apps: " + new TreeSet<>(localAppAllowlist));
            }
        }
        return Optional.empty();
    }

    public static String extractExecutableBaseName(String command) {
        if (command == null || command.isBlank()) return "";
        String trimmed = command.trim();
        String firstToken;
        if (trimmed.startsWith("\"")) {
            int endQuote = trimmed.indexOf('"', 1);
            firstToken = endQuote > 1 ? trimmed.substring(1, endQuote) : trimmed.substring(1);
        } else if (trimmed.startsWith("'")) {
            int endQuote = trimmed.indexOf('\'', 1);
            firstToken = endQuote > 1 ? trimmed.substring(1, endQuote) : trimmed.substring(1);
        } else {
            int space = trimmed.indexOf(' ');
            firstToken = space > 0 ? trimmed.substring(0, space) : trimmed;
        }
        int slash = Math.max(firstToken.lastIndexOf('/'), firstToken.lastIndexOf('\\'));
        return slash >= 0 ? firstToken.substring(slash + 1) : firstToken;
    }

    // =========================================================================
    // 4. Per-Turn API ApprovalPolicy Enforcement
    // =========================================================================

    /**
     * Checks {@link TurnExecutionContext#current()} for READ_ONLY / FAIL_FAST restrictions.
     * Read-only operations ({@code mutating == false}) remain permitted in READ_ONLY turns.
     */
    public static Optional<String> checkTurnApprovalPolicy(boolean mutating, String actionDescription) {
        if (!mutating) {
            return Optional.empty();
        }
        TurnExecutionContext ctx = TurnExecutionContext.current();
        if (ctx == null) {
            return Optional.empty();
        }
        ApprovalPolicy policy = ctx.getApprovalPolicy();
        if (policy == ApprovalPolicy.READ_ONLY || policy == ApprovalPolicy.FAIL_FAST) {
            return Optional.of("Blocked by API " + policy.name() + " policy: " +
                    (actionDescription != null ? actionDescription : "mutating GUI action"));
        }
        return Optional.empty();
    }

    // =========================================================================
    // 5. Rate Limiter & Identical-Action Loop Detector
    // =========================================================================

    /**
     * Records a mutating action timestamp and enforces the sliding-window rate limit.
     */
    public synchronized Optional<String> recordAndCheckRateLimit() {
        long now = System.currentTimeMillis();
        while (!actionTimestamps.isEmpty() && (now - actionTimestamps.peekFirst()) >= RATE_WINDOW_MS) {
            actionTimestamps.pollFirst();
        }
        if (actionTimestamps.size() >= maxActionsPerMinute) {
            return Optional.of("Rate limit exceeded: maximum " + maxActionsPerMinute +
                    " computer actions per minute reached. Pausing to prevent runaway automation.");
        }
        actionTimestamps.addLast(now);
        return Optional.empty();
    }

    /**
     * Tracks consecutive identical action signatures and halts after {@code maxIdenticalActions} (default 6).
     */
    public synchronized Optional<String> checkLoopDetector(String actionSignature) {
        if (actionSignature == null || actionSignature.isBlank()) {
            return Optional.empty();
        }
        if (actionSignature.equals(lastActionSignature)) {
            consecutiveIdenticalCount++;
            if (consecutiveIdenticalCount >= maxIdenticalActions) {
                return Optional.of("Identical-action loop detected: '" + actionSignature +
                        "' repeated " + consecutiveIdenticalCount +
                        " consecutive times (limit=" + maxIdenticalActions + "). Halting to avoid infinite loop.");
            }
        } else {
            lastActionSignature = actionSignature;
            consecutiveIdenticalCount = 1;
        }
        return Optional.empty();
    }

    public synchronized void resetRuntimeCounters() {
        actionTimestamps.clear();
        lastActionSignature = null;
        consecutiveIdenticalCount = 0;
    }

    public synchronized int getConsecutiveIdenticalCount() {
        return consecutiveIdenticalCount;
    }

    // =========================================================================
    // 6. Optional Local Autonomous TTL
    // =========================================================================

    public void setLocalAutonomousTtlMs(long ttlMs) {
        if (ttlMs <= 0) {
            this.localAutonomousExpiresAtMs = 0L;
        } else {
            this.localAutonomousExpiresAtMs = System.currentTimeMillis() + ttlMs;
        }
    }

    public boolean isLocalAutonomousExpired() {
        long exp = this.localAutonomousExpiresAtMs;
        return exp > 0L && System.currentTimeMillis() > exp;
    }
}
