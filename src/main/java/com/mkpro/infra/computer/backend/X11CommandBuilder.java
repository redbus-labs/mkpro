package com.mkpro.infra.computer.backend;

import com.mkpro.infra.computer.CursorPos;
import com.mkpro.infra.computer.ScreenGridAnnotator;
import com.mkpro.infra.computer.WindowInfo;

import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * Pure static, shell-safe X11 command builders shared by {@link SshX11Backend}
 * and {@link DockerDesktopBackend} (and delegated to by {@link com.mkpro.infra.computer.VmDesktopSandbox}).
 */
public final class X11CommandBuilder {

    public static final String DEFAULT_DISPLAY = ":99";

    public static final String VM_GUI_ENV_EXPORTS =
            "export PATH=\"$HOME/.local/mkpro_gui/usr/bin:$PATH\"; " +
            "export LD_LIBRARY_PATH=\"$HOME/.local/mkpro_gui/usr/lib/aarch64-linux-gnu:$HOME/.local/mkpro_gui/usr/lib/x86_64-linux-gnu:$LD_LIBRARY_PATH\"; ";

    private X11CommandBuilder() {}

    public static String sanitizeDisplay(String display) {
        if (display == null || display.isBlank()) return DEFAULT_DISPLAY;
        String clean = display.trim();
        if (!clean.matches("^:[0-9]+(\\.[0-9]+)?$")) {
            return DEFAULT_DISPLAY;
        }
        return clean;
    }

    public static String displaySocketPath(String display) {
        String disp = sanitizeDisplay(display);
        String dispNum = disp.startsWith(":") ? disp.substring(1).replaceAll("\\..*$", "") : "99";
        return "/tmp/.X11-unix/X" + dispNum;
    }

    public static String vmEnvPrefix(String display) {
        String disp = sanitizeDisplay(display);
        return VM_GUI_ENV_EXPORTS + "export DISPLAY=" + disp + "; ";
    }

    public static int parseX11MouseButton(String button) {
        if (button == null || button.isBlank()) return 1;
        String b = button.trim().toLowerCase(Locale.ROOT);
        return switch (b) {
            case "1", "left" -> 1;
            case "2", "middle", "center" -> 2;
            case "3", "right" -> 3;
            default -> 1;
        };
    }

    /**
     * Legacy-compatible click command builder (button 1..3, single or double click).
     */
    public static String buildClickCommand(String display, int px, int py, int button, boolean doubleClick) {
        String disp = sanitizeDisplay(display);
        int btn = (button >= 1 && button <= 3) ? button : 1;
        String clickPart = doubleClick
                ? ("click --repeat 2 --delay 80 " + btn)
                : ("click " + btn);
        return vmEnvPrefix(disp) + String.format("DISPLAY=%s xdotool mousemove --sync %d %d %s", disp, px, py, clickPart);
    }

    /**
     * Full click command builder supporting button (left/middle/right), clickCount (1/2/3), and modifiers.
     */
    public static String buildClickCommand(String display, int px, int py, String button, int clickCount, List<String> modifiers) {
        String disp = sanitizeDisplay(display);
        int btn = parseX11MouseButton(button);
        int count = Math.max(1, Math.min(3, clickCount <= 0 ? 1 : clickCount));
        List<String> normMods = normalizeModifiers(modifiers);

        if (normMods.isEmpty()) {
            String clickPart = (count > 1)
                    ? ("click --repeat " + count + " --delay 80 " + btn)
                    : ("click " + btn);
            return vmEnvPrefix(disp) + String.format("DISPLAY=%s xdotool mousemove --sync %d %d %s", disp, px, py, clickPart);
        }

        StringBuilder sb = new StringBuilder();
        sb.append(vmEnvPrefix(disp));
        sb.append(String.format("DISPLAY=%s xdotool mousemove --sync %d %d", disp, px, py));
        for (String mod : normMods) {
            sb.append(" keydown ").append(shellSingleQuote(mod));
        }
        if (count > 1) {
            sb.append(" click --repeat ").append(count).append(" --delay 80 ").append(btn);
        } else {
            sb.append(" click ").append(btn);
        }
        for (int i = normMods.size() - 1; i >= 0; i--) {
            sb.append(" keyup ").append(shellSingleQuote(normMods.get(i)));
        }
        return sb.toString();
    }

    public static String buildMouseDownCommand(String display, int px, int py, String button) {
        String disp = sanitizeDisplay(display);
        int btn = parseX11MouseButton(button);
        return vmEnvPrefix(disp) + String.format("DISPLAY=%s xdotool mousemove --sync %d %d mousedown %d", disp, px, py, btn);
    }

    public static String buildMouseUpCommand(String display, int px, int py, String button) {
        String disp = sanitizeDisplay(display);
        int btn = parseX11MouseButton(button);
        return vmEnvPrefix(disp) + String.format("DISPLAY=%s xdotool mousemove --sync %d %d mouseup %d", disp, px, py, btn);
    }

    public static String buildMoveOrDragCommand(String display, int fromPx, int fromPy, int toPx, int toPy, boolean drag) {
        String disp = sanitizeDisplay(display);
        if (!drag) {
            return vmEnvPrefix(disp) + String.format("DISPLAY=%s xdotool mousemove --sync %d %d", disp, toPx, toPy);
        }
        return vmEnvPrefix(disp) + String.format(
                "DISPLAY=%s xdotool mousemove --sync %d %d mousedown 1 sleep 0.08 mousemove --sync %d %d sleep 0.08 mouseup 1",
                disp, fromPx, fromPy, toPx, toPy
        );
    }

    /**
     * Smooth interpolated stepped drag command for sliders, window bars, and canvas drags.
     */
    public static String buildSteppedDragCommand(String display, int x1, int y1, int x2, int y2, String button, int steps) {
        String disp = sanitizeDisplay(display);
        int btn = parseX11MouseButton(button);
        int effectiveSteps = Math.max(1, Math.min(40, steps <= 0 ? 10 : steps));
        StringBuilder sb = new StringBuilder();
        sb.append(vmEnvPrefix(disp));
        sb.append(String.format("DISPLAY=%s xdotool mousemove --sync %d %d mousedown %d sleep 0.06", disp, x1, y1, btn));
        for (int i = 1; i <= effectiveSteps; i++) {
            double t = (double) i / effectiveSteps;
            int ix = (int) Math.round(x1 + (x2 - x1) * t);
            int iy = (int) Math.round(y1 + (y2 - y1) * t);
            sb.append(String.format(" mousemove --sync %d %d sleep 0.015", ix, iy));
        }
        sb.append(String.format(" sleep 0.05 mouseup %d", btn));
        return sb.toString();
    }

    public static String buildTypeCommand(String display, String text, boolean pressEnter) {
        return buildTypeCommand(display, text, pressEnter, false);
    }

    public static String buildTypeCommand(String display, String text, boolean pressEnter, boolean secret) {
        String disp = sanitizeDisplay(display);
        String safeText = text != null ? text : "";
        String b64 = Base64.getEncoder().encodeToString(safeText.getBytes(StandardCharsets.UTF_8));
        String enterSuffix = pressEnter ? " && DISPLAY=" + disp + " xdotool key Return" : "";
        String clearClipSuffix = secret
                ? "; (printf '' | DISPLAY=" + disp + " xclip -selection clipboard 2>/dev/null || true)"
                : "";
        return vmEnvPrefix(disp) + String.format(
                "(printf '%%s' '%s' | base64 -d | DISPLAY=%s xclip -selection clipboard && DISPLAY=%s xdotool key --clearmodifiers ctrl+v)" +
                " || (DISPLAY=%s xdotool type --clearmodifiers --delay 12 -- \"$(printf '%%s' '%s' | base64 -d)\")%s%s",
                b64, disp, disp, disp, b64, enterSuffix, clearClipSuffix
        );
    }

    public static String buildKeyCommand(String display, String keyCombo) {
        String disp = sanitizeDisplay(display);
        String normalized = normalizeXdotoolKeyCombo(keyCombo);
        return vmEnvPrefix(disp) + String.format("DISPLAY=%s xdotool key --clearmodifiers %s", disp, shellSingleQuote(normalized));
    }

    public static String buildKeyDownCommand(String display, String key) {
        String disp = sanitizeDisplay(display);
        String normalized = normalizeXdotoolKeyCombo(key);
        return vmEnvPrefix(disp) + String.format("DISPLAY=%s xdotool keydown %s", disp, shellSingleQuote(normalized));
    }

    public static String buildKeyUpCommand(String display, String key) {
        String disp = sanitizeDisplay(display);
        String normalized = normalizeXdotoolKeyCombo(key);
        return vmEnvPrefix(disp) + String.format("DISPLAY=%s xdotool keyup %s", disp, shellSingleQuote(normalized));
    }

    public static String buildScrollCommand(String display, int px, int py, String direction, int clicks) {
        String disp = sanitizeDisplay(display);
        int count = Math.max(1, Math.min(25, clicks));
        int btn = 5; // default down
        if (direction != null) {
            String d = direction.trim().toLowerCase(Locale.ROOT);
            if ("up".equals(d)) btn = 4;
            else if ("down".equals(d)) btn = 5;
            else if ("left".equals(d)) btn = 6;
            else if ("right".equals(d)) btn = 7;
        }
        return vmEnvPrefix(disp) + String.format("DISPLAY=%s xdotool mousemove --sync %d %d click --repeat %d --delay 40 %d",
                disp, px, py, count, btn);
    }

    /**
     * Full horizontal (dx: negative=left/btn 6, positive=right/btn 7) and vertical (dy: negative=up/btn 4, positive=down/btn 5) scroll command.
     */
    public static String buildScrollDeltaCommand(String display, int px, int py, int dx, int dy) {
        String disp = sanitizeDisplay(display);
        StringBuilder sb = new StringBuilder();
        sb.append(vmEnvPrefix(disp));
        sb.append(String.format("DISPLAY=%s xdotool mousemove --sync %d %d", disp, px, py));
        if (dy != 0) {
            int btn = dy < 0 ? 4 : 5;
            int count = Math.max(1, Math.min(25, Math.abs(dy)));
            sb.append(String.format(" click --repeat %d --delay 40 %d", count, btn));
        }
        if (dx != 0) {
            int btn = dx < 0 ? 6 : 7;
            int count = Math.max(1, Math.min(25, Math.abs(dx)));
            sb.append(String.format(" click --repeat %d --delay 40 %d", count, btn));
        }
        return sb.toString();
    }

    public static String buildCursorLocationCommand(String display) {
        String disp = sanitizeDisplay(display);
        return vmEnvPrefix(disp) + "DISPLAY=" + disp + " xdotool getmouselocation --shell 2>/dev/null || true";
    }

    public static String buildListWindowsCommand(String display) {
        String disp = sanitizeDisplay(display);
        return vmEnvPrefix(disp) +
                "ACTIVE=$(DISPLAY=" + disp + " xdotool getactivewindow 2>/dev/null || echo ''); " +
                "for wid in $(DISPLAY=" + disp + " xdotool search --onlyvisible --name '' 2>/dev/null | head -n 40); do " +
                "  TITLE=$(DISPLAY=" + disp + " xdotool getwindowname \"$wid\" 2>/dev/null | tr '\\n\\r|' '   '); " +
                "  [ -z \"$TITLE\" ] && continue; " +
                "  GEOM=$(DISPLAY=" + disp + " xdotool getwindowgeometry --shell \"$wid\" 2>/dev/null); " +
                "  X=$(echo \"$GEOM\" | awk -F= '/^X=/{print $2}'); " +
                "  Y=$(echo \"$GEOM\" | awk -F= '/^Y=/{print $2}'); " +
                "  W=$(echo \"$GEOM\" | awk -F= '/^WIDTH=/{print $2}'); " +
                "  H=$(echo \"$GEOM\" | awk -F= '/^HEIGHT=/{print $2}'); " +
                "  FOC=0; [ \"$wid\" = \"$ACTIVE\" ] && FOC=1; " +
                "  echo \"$wid|$TITLE|${X:-0}|${Y:-0}|${W:-0}|${H:-0}|$FOC\"; " +
                "done";
    }

    public static String buildFocusWindowCommand(String display, String query) {
        String disp = sanitizeDisplay(display);
        String qB64 = Base64.getEncoder().encodeToString((query != null ? query : "").getBytes(StandardCharsets.UTF_8));
        return vmEnvPrefix(disp) +
                "Q=$(printf '%s' '" + qB64 + "' | base64 -d); " +
                "WID=$(DISPLAY=" + disp + " xdotool search --onlyvisible --name \"$Q\" 2>/dev/null | head -n 1); " +
                "if [ -n \"$WID\" ]; then DISPLAY=" + disp + " xdotool windowactivate --sync \"$WID\" && echo FOCUSED:$WID; else echo NOT_FOUND; fi";
    }

    public static String buildWindowStateCommand(String display, String query, String state) {
        String disp = sanitizeDisplay(display);
        String qB64 = Base64.getEncoder().encodeToString((query != null ? query : "").getBytes(StandardCharsets.UTF_8));
        String st = state != null ? state.trim().toLowerCase(Locale.ROOT) : "restore";
        String actionSnippet = switch (st) {
            case "minimize" -> "DISPLAY=" + disp + " xdotool windowminimize \"$WID\" && echo OK:$WID";
            case "maximize" ->
                    "(command -v wmctrl >/dev/null 2>&1 && DISPLAY=" + disp + " wmctrl -ir \"$WID\" -b add,maximized_vert,maximized_horz) " +
                    "|| (DISPLAY=" + disp + " xdotool windowactivate --sync \"$WID\" key alt+F10) && echo OK:$WID";
            default ->
                    "(command -v wmctrl >/dev/null 2>&1 && DISPLAY=" + disp + " wmctrl -ir \"$WID\" -b remove,maximized_vert,maximized_horz 2>/dev/null || true); " +
                    "DISPLAY=" + disp + " xdotool windowactivate --sync \"$WID\" && echo OK:$WID";
        };
        return vmEnvPrefix(disp) +
                "Q=$(printf '%s' '" + qB64 + "' | base64 -d); " +
                "WID=$(DISPLAY=" + disp + " xdotool search --name \"$Q\" 2>/dev/null | head -n 1); " +
                "if [ -n \"$WID\" ]; then " + actionSnippet + "; else echo NOT_FOUND; fi";
    }

    public static String buildCaptureCommand(String display, String remoteTmp) {
        String disp = sanitizeDisplay(display);
        String path = shellSingleQuote(remoteTmp);
        return vmEnvPrefix(disp) + String.format(
                "DISPLAY=%s maim %s 2>/dev/null || DISPLAY=%s scrot -o %s 2>/dev/null || DISPLAY=%s import -window root %s",
                disp, path, disp, path, disp, path
        );
    }

    public static String buildLaunchAppCommand(String display, String command) {
        String disp = sanitizeDisplay(display);
        String cleanCmd = command.trim().replaceAll("&\\s*$", "").trim();
        return vmEnvPrefix(disp) + String.format(
                "DISPLAY=%s setsid %s </dev/null >/tmp/mkpro_app.log 2>&1 & sleep 1",
                disp, cleanCmd
        );
    }

    public static CursorPos parseCursorLocation(String stdout, int screenW, int screenH) {
        int x = 0, y = 0;
        if (stdout != null) {
            for (String line : stdout.split("\\R")) {
                String t = line.trim();
                if (t.startsWith("X=")) {
                    try { x = Integer.parseInt(t.substring(2).trim()); } catch (NumberFormatException ignored) {}
                } else if (t.startsWith("Y=")) {
                    try { y = Integer.parseInt(t.substring(2).trim()); } catch (NumberFormatException ignored) {}
                }
            }
        }
        return new CursorPos(x, y, ScreenGridAnnotator.pixelToNormX(x, screenW), ScreenGridAnnotator.pixelToNormY(y, screenH));
    }

    public static List<WindowInfo> parseWindowListOutput(String stdout) {
        List<WindowInfo> out = new ArrayList<>();
        if (stdout == null || stdout.isBlank()) return out;
        for (String line : stdout.split("\\R")) {
            String t = line.trim();
            if (t.isEmpty()) continue;
            String[] parts = t.split("\\|", -1);
            if (parts.length < 7) continue;
            try {
                String id = parts[0].trim();
                String title = parts[1].trim();
                int x = Integer.parseInt(parts[2].trim());
                int y = Integer.parseInt(parts[3].trim());
                int w = Integer.parseInt(parts[4].trim());
                int h = Integer.parseInt(parts[5].trim());
                boolean focused = "1".equals(parts[6].trim());
                out.add(new WindowInfo(id, title, "", x, y, w, h, focused, false));
            } catch (NumberFormatException ignored) {}
        }
        return out;
    }

    private static List<String> normalizeModifiers(List<String> modifiers) {
        if (modifiers == null || modifiers.isEmpty()) return Collections.emptyList();
        List<String> out = new ArrayList<>();
        for (String m : modifiers) {
            if (m == null || m.isBlank()) continue;
            String norm = normalizeSingleXdotoolKey(m.trim());
            if (!norm.isEmpty()) out.add(norm);
        }
        return out;
    }

    public static String normalizeXdotoolKeyCombo(String raw) {
        if (raw == null || raw.isBlank()) return "Return";
        String[] parts = raw.trim().split("\\+");
        List<String> mapped = new ArrayList<>();
        for (String p : parts) {
            String k = p.trim();
            if (k.isEmpty()) continue;
            String norm = normalizeSingleXdotoolKey(k);
            if (!norm.isEmpty()) {
                mapped.add(norm);
            }
        }
        return mapped.isEmpty() ? "Return" : String.join("+", mapped);
    }

    private static String normalizeSingleXdotoolKey(String k) {
        String lower = k.toLowerCase(Locale.ROOT);
        return switch (lower) {
            case "enter", "return" -> "Return";
            case "esc", "escape" -> "Escape";
            case "tab" -> "Tab";
            case "space" -> "space";
            case "backspace" -> "BackSpace";
            case "delete", "del" -> "Delete";
            case "up" -> "Up";
            case "down" -> "Down";
            case "left" -> "Left";
            case "right" -> "Right";
            case "home" -> "Home";
            case "end" -> "End";
            case "pageup", "pgup" -> "Prior";
            case "pagedown", "pgdn" -> "Next";
            case "ctrl", "control" -> "ctrl";
            case "alt" -> "alt";
            case "shift" -> "shift";
            case "super", "win", "meta", "cmd" -> "super";
            default -> k.replaceAll("[^a-zA-Z0-9_]", "");
        };
    }

    public static String shellSingleQuote(String s) {
        if (s == null) return "''";
        return "'" + s.replace("'", "'\"'\"'") + "'";
    }
}
