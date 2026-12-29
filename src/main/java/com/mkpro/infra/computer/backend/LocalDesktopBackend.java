package com.mkpro.infra.computer.backend;

import com.mkpro.infra.computer.*;
import com.mkpro.utils.PathUtils;

import java.awt.*;
import java.awt.datatransfer.Clipboard;
import java.awt.datatransfer.StringSelection;
import java.awt.datatransfer.Transferable;
import java.awt.event.InputEvent;
import java.awt.event.KeyEvent;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Cross-platform DPI-aware local desktop backend backed by {@link Robot}, with:
 * <ul>
 *   <li>Latched 8px screen-corner emergency failsafe via {@link ComputerUseKillSwitch}</li>
 *   <li>Full mouse primitives (left/middle/right, 1/2/3 clicks, modifiers, mouse_down/up, stepped drag, horizontal/vertical scroll)</li>
 *   <li>Clipboard save & restore around Unicode typing (and cleanup when {@code secret=true})</li>
 *   <li>Native Windows support: injection-safe PowerShell Win32 window management + UIAutomationClient Desktop Set-of-Mark</li>
 *   <li>macOS ({@code osascript}) and Linux ({@code xdotool}) fallbacks</li>
 * </ul>
 */
public class LocalDesktopBackend implements DesktopBackend {

    private final ComputerUseKillSwitch killSwitch;

    public LocalDesktopBackend(ComputerUseKillSwitch killSwitch) {
        this.killSwitch = killSwitch != null ? killSwitch : ComputerUseKillSwitch.getInstance();
    }

    @Override
    public String name() {
        return "local";
    }

    @Override
    public boolean isAvailable() {
        return !GraphicsEnvironment.isHeadless();
    }

    @Override
    public Dimension getScreenSize() {
        if (GraphicsEnvironment.isHeadless()) {
            return new Dimension(1280, 800);
        }
        try {
            Rectangle bounds = GraphicsEnvironment.getLocalGraphicsEnvironment()
                    .getDefaultScreenDevice()
                    .getDefaultConfiguration()
                    .getBounds();
            if (bounds != null && bounds.width > 0 && bounds.height > 0) {
                return new Dimension(bounds.width, bounds.height);
            }
        } catch (Exception ignored) {}
        return Toolkit.getDefaultToolkit().getScreenSize();
    }

    private void ensureReadyAndCheckCorner() {
        if (GraphicsEnvironment.isHeadless()) {
            throw new IllegalStateException("Local desktop environment is headless.");
        }
        killSwitch.assertReady();
        PointerInfo info = MouseInfo.getPointerInfo();
        if (info != null) {
            Point p = info.getLocation();
            Dimension d = getScreenSize();
            killSwitch.checkCornerFailsafe(p.x, p.y, d.width, d.height);
        }
    }

    private static int mouseMask(String button) {
        if (button == null || button.isBlank()) return InputEvent.BUTTON1_DOWN_MASK;
        return switch (button.trim().toLowerCase(Locale.ROOT)) {
            case "2", "middle", "center" -> InputEvent.BUTTON2_DOWN_MASK;
            case "3", "right" -> InputEvent.BUTTON3_DOWN_MASK;
            default -> InputEvent.BUTTON1_DOWN_MASK;
        };
    }

    @Override
    public void click(int px, int py, String button, int clickCount, List<String> modifiers) throws Exception {
        ensureReadyAndCheckCorner();
        Robot robot = new Robot();
        int mask = mouseMask(button);
        int count = Math.max(1, Math.min(3, clickCount <= 0 ? 1 : clickCount));
        List<Integer> modCodes = mapModifierCodes(modifiers);

        robot.mouseMove(px, py);
        robot.delay(50);

        for (int code : modCodes) {
            robot.keyPress(code);
            robot.delay(20);
        }
        try {
            for (int i = 0; i < count; i++) {
                robot.mousePress(mask);
                robot.delay(35);
                robot.mouseRelease(mask);
                if (i + 1 < count) robot.delay(75);
            }
        } finally {
            for (int i = modCodes.size() - 1; i >= 0; i--) {
                robot.keyRelease(modCodes.get(i));
                robot.delay(20);
            }
        }
    }

    @Override
    public void mouseDown(int px, int py, String button) throws Exception {
        ensureReadyAndCheckCorner();
        Robot robot = new Robot();
        robot.mouseMove(px, py);
        robot.delay(40);
        robot.mousePress(mouseMask(button));
    }

    @Override
    public void mouseUp(int px, int py, String button) throws Exception {
        ensureReadyAndCheckCorner();
        Robot robot = new Robot();
        robot.mouseMove(px, py);
        robot.delay(40);
        robot.mouseRelease(mouseMask(button));
    }

    @Override
    public void move(int px, int py) throws Exception {
        ensureReadyAndCheckCorner();
        Robot robot = new Robot();
        robot.mouseMove(px, py);
    }

    @Override
    public void drag(int x1, int y1, int x2, int y2, String button, int steps) throws Exception {
        ensureReadyAndCheckCorner();
        Robot robot = new Robot();
        int mask = mouseMask(button);
        int effectiveSteps = Math.max(1, Math.min(40, steps <= 0 ? 12 : steps));

        robot.mouseMove(x1, y1);
        robot.delay(60);
        robot.mousePress(mask);
        robot.delay(60);
        try {
            for (int i = 1; i <= effectiveSteps; i++) {
                ensureReadyAndCheckCorner();
                double t = (double) i / effectiveSteps;
                int ix = (int) Math.round(x1 + (x2 - x1) * t);
                int iy = (int) Math.round(y1 + (y2 - y1) * t);
                robot.mouseMove(ix, iy);
                robot.delay(15);
            }
        } finally {
            robot.delay(50);
            robot.mouseRelease(mask);
        }
    }

    @Override
    public void scroll(int px, int py, int dx, int dy) throws Exception {
        ensureReadyAndCheckCorner();
        Robot robot = new Robot();
        robot.mouseMove(px, py);
        robot.delay(40);
        if (dy != 0) {
            int clamped = Math.max(-25, Math.min(25, dy));
            robot.mouseWheel(clamped);
        }
        if (dx != 0) {
            // Standard cross-platform horizontal scroll via Shift + wheel
            int clamped = Math.max(-25, Math.min(25, dx));
            robot.keyPress(KeyEvent.VK_SHIFT);
            robot.delay(20);
            try {
                robot.mouseWheel(clamped);
            } finally {
                robot.delay(20);
                robot.keyRelease(KeyEvent.VK_SHIFT);
            }
        }
    }

    @Override
    public void typeText(String text, boolean secret) throws Exception {
        ensureReadyAndCheckCorner();
        String safeText = text != null ? text : "";
        Robot robot = new Robot();

        // Preserve host clipboard so typing doesn't clobber the user's clipboard
        Clipboard clipboard = Toolkit.getDefaultToolkit().getSystemClipboard();
        Transferable previousClipboard = null;
        try {
            previousClipboard = clipboard.getContents(null);
        } catch (Exception ignored) {}

        try {
            StringSelection selection = new StringSelection(safeText);
            clipboard.setContents(selection, selection);
            int modKey = PathUtils.isMac() ? KeyEvent.VK_META : KeyEvent.VK_CONTROL;
            robot.keyPress(modKey);
            robot.keyPress(KeyEvent.VK_V);
            robot.delay(40);
            robot.keyRelease(KeyEvent.VK_V);
            robot.keyRelease(modKey);
            robot.delay(80);
        } finally {
            try {
                if (previousClipboard != null) {
                    clipboard.setContents(previousClipboard, null);
                } else if (secret) {
                    StringSelection empty = new StringSelection("");
                    clipboard.setContents(empty, empty);
                }
            } catch (Exception ignored) {}
        }
    }

    @Override
    public void pressKey(String keyCombo) throws Exception {
        ensureReadyAndCheckCorner();
        if (keyCombo == null || keyCombo.isBlank()) return;
        Robot robot = new Robot();
        String[] parts = keyCombo.trim().split("\\+");
        List<Integer> codes = new ArrayList<>();
        for (String part : parts) {
            int code = mapKeyCode(part.trim());
            if (code != KeyEvent.VK_UNDEFINED) {
                codes.add(code);
            }
        }
        for (int code : codes) {
            robot.keyPress(code);
            robot.delay(25);
        }
        for (int i = codes.size() - 1; i >= 0; i--) {
            robot.keyRelease(codes.get(i));
            robot.delay(25);
        }
    }

    @Override
    public void keyDown(String key) throws Exception {
        ensureReadyAndCheckCorner();
        int code = mapKeyCode(key);
        if (code != KeyEvent.VK_UNDEFINED) {
            new Robot().keyPress(code);
        }
    }

    @Override
    public void keyUp(String key) throws Exception {
        ensureReadyAndCheckCorner();
        int code = mapKeyCode(key);
        if (code != KeyEvent.VK_UNDEFINED) {
            new Robot().keyRelease(code);
        }
    }

    @Override
    public CursorPos getCursorPosition() throws Exception {
        if (GraphicsEnvironment.isHeadless()) {
            return new CursorPos(0, 0, 0, 0);
        }
        PointerInfo info = MouseInfo.getPointerInfo();
        Dimension d = getScreenSize();
        if (info == null) {
            return new CursorPos(0, 0, 0, 0);
        }
        Point p = info.getLocation();
        return new CursorPos(
                p.x, p.y,
                ScreenGridAnnotator.pixelToNormX(p.x, d.width),
                ScreenGridAnnotator.pixelToNormY(p.y, d.height)
        );
    }

    @Override
    public BufferedImage captureRawScreen() throws Exception {
        if (GraphicsEnvironment.isHeadless()) {
            throw new IllegalStateException("Local environment is headless.");
        }
        Dimension screenSize = getScreenSize();
        Robot robot = new Robot();
        return robot.createScreenCapture(new Rectangle(0, 0, screenSize.width, screenSize.height));
    }

    // =========================================================================
    // Window Management & Native Accessibility (Windows / macOS / Linux)
    // =========================================================================

    @Override
    public List<WindowInfo> listWindows() throws Exception {
        if (PathUtils.isWindows()) {
            return listWindowsWindows();
        } else if (PathUtils.isMac()) {
            return listWindowsMac();
        } else {
            return listWindowsLinux();
        }
    }

    @Override
    public boolean focusWindow(String query) throws Exception {
        ensureReadyAndCheckCorner();
        if (query == null || query.isBlank()) return false;
        if (PathUtils.isWindows()) {
            return runWindowsWindowControl(query, "focus");
        } else if (PathUtils.isMac()) {
            return focusWindowMac(query);
        } else {
            return runLinuxWindowCmd(X11CommandBuilder.buildFocusWindowCommand(localLinuxDisplay(), query), "FOCUSED:");
        }
    }

    @Override
    public boolean setWindowState(String query, String state) throws Exception {
        ensureReadyAndCheckCorner();
        if (query == null || query.isBlank()) return false;
        String normState = (state != null && !state.isBlank()) ? state.trim().toLowerCase(Locale.ROOT) : "restore";
        if (PathUtils.isWindows()) {
            return runWindowsWindowControl(query, normState);
        } else if (PathUtils.isMac()) {
            return setWindowStateMac(query, normState);
        } else {
            return runLinuxWindowCmd(X11CommandBuilder.buildWindowStateCommand(localLinuxDisplay(), query, normState), "OK:");
        }
    }

    private static String localLinuxDisplay() {
        String disp = System.getenv("DISPLAY");
        return (disp == null || disp.isBlank()) ? ":0" : disp.trim();
    }

    @Override
    public List<UiElementNode> inspectUiElements() throws Exception {
        if (PathUtils.isWindows()) {
            return inspectUiElementsWindows();
        }
        // Fallback: expose visible windows as UI elements on macOS/Linux
        Dimension d = getScreenSize();
        List<WindowInfo> wins = listWindows();
        List<UiElementNode> nodes = new ArrayList<>();
        int id = 1;
        for (WindowInfo w : wins) {
            if (w.minimized() || w.width() <= 0 || w.height() <= 0) continue;
            nodes.add(new UiElementNode(
                    id++, w.title(), "Window", w.id(),
                    w.x(), w.y(), w.width(), w.height(),
                    ScreenGridAnnotator.pixelToNormX(w.x(), d.width),
                    ScreenGridAnnotator.pixelToNormY(w.y(), d.height),
                    Math.max(1, ScreenGridAnnotator.pixelToNormX(w.width(), d.width)),
                    Math.max(1, ScreenGridAnnotator.pixelToNormY(w.height(), d.height)),
                    true
            ));
        }
        return nodes;
    }

    @Override
    public void launchApp(String command) throws Exception {
        ensureReadyAndCheckCorner();
        List<String> tokens = tokenizeCommand(command);
        if (tokens.isEmpty()) {
            throw new IllegalArgumentException("Empty launch command");
        }
        if (PathUtils.isWindows()) {
            try {
                new ProcessBuilder(tokens).start();
            } catch (Exception directFailed) {
                List<String> startCmd = new ArrayList<>();
                startCmd.add("cmd.exe");
                startCmd.add("/c");
                startCmd.add("start");
                startCmd.add("");
                startCmd.addAll(tokens);
                new ProcessBuilder(startCmd).start();
            }
        } else {
            new ProcessBuilder(tokens).start();
        }
        Thread.sleep(900);
    }

    public static List<String> tokenizeCommand(String command) {
        List<String> tokens = new ArrayList<>();
        if (command == null || command.isBlank()) return tokens;
        StringBuilder cur = new StringBuilder();
        boolean inDouble = false;
        boolean inSingle = false;
        for (int i = 0; i < command.length(); i++) {
            char c = command.charAt(i);
            if (c == '"' && !inSingle) {
                inDouble = !inDouble;
            } else if (c == '\'' && !inDouble) {
                inSingle = !inSingle;
            } else if (Character.isWhitespace(c) && !inDouble && !inSingle) {
                if (!cur.isEmpty()) {
                    tokens.add(cur.toString());
                    cur.setLength(0);
                }
            } else {
                cur.append(c);
            }
        }
        if (!cur.isEmpty()) {
            tokens.add(cur.toString());
        }
        return tokens;
    }

    // =========================================================================
    // Native Windows PowerShell Win32 & UIAutomation Helpers (Injection-Safe)
    // =========================================================================

    private static final String PS_LIST_WINDOWS_SCRIPT =
            "Add-Type @'\n" +
            "using System;\n" +
            "using System.Runtime.InteropServices;\n" +
            "using System.Text;\n" +
            "using System.Collections.Generic;\n" +
            "public class MkProWin32 {\n" +
            "  public delegate bool EnumWindowsProc(IntPtr hWnd, IntPtr lParam);\n" +
            "  [StructLayout(LayoutKind.Sequential)] public struct RECT { public int Left, Top, Right, Bottom; }\n" +
            "  [DllImport(\"user32.dll\")] public static extern bool EnumWindows(EnumWindowsProc lpEnumFunc, IntPtr lParam);\n" +
            "  [DllImport(\"user32.dll\")] public static extern bool IsWindowVisible(IntPtr hWnd);\n" +
            "  [DllImport(\"user32.dll\")] public static extern bool IsIconic(IntPtr hWnd);\n" +
            "  [DllImport(\"user32.dll\")] public static extern IntPtr GetForegroundWindow();\n" +
            "  [DllImport(\"user32.dll\", CharSet=CharSet.Unicode)] public static extern int GetWindowText(IntPtr hWnd, StringBuilder lpString, int nMaxCount);\n" +
            "  [DllImport(\"user32.dll\")] public static extern int GetWindowTextLength(IntPtr hWnd);\n" +
            "  [DllImport(\"user32.dll\")] public static extern bool GetWindowRect(IntPtr hWnd, out RECT lpRect);\n" +
            "  [DllImport(\"user32.dll\")] public static extern uint GetWindowThreadProcessId(IntPtr hWnd, out uint pid);\n" +
            "  public static List<string> List() {\n" +
            "    var rows = new List<string>();\n" +
            "    IntPtr fg = GetForegroundWindow();\n" +
            "    EnumWindows((h, l) => {\n" +
            "      if (!IsWindowVisible(h)) return true;\n" +
            "      int len = GetWindowTextLength(h);\n" +
            "      if (len <= 0) return true;\n" +
            "      var sb = new StringBuilder(len + 1);\n" +
            "      GetWindowText(h, sb, sb.Capacity);\n" +
            "      string title = sb.ToString().Replace('|',' ').Replace('\\r',' ').Replace('\\n',' ').Trim();\n" +
            "      if (string.IsNullOrEmpty(title)) return true;\n" +
            "      RECT r; GetWindowRect(h, out r);\n" +
            "      int w = r.Right - r.Left; int ht = r.Bottom - r.Top;\n" +
            "      if (w <= 0 || ht <= 0) return true;\n" +
            "      uint pid; GetWindowThreadProcessId(h, out pid);\n" +
            "      string proc = \"\";\n" +
            "      try { proc = System.Diagnostics.Process.GetProcessById((int)pid).ProcessName; } catch {}\n" +
            "      int foc = (h == fg) ? 1 : 0;\n" +
            "      int min = IsIconic(h) ? 1 : 0;\n" +
            "      rows.Add(h.ToInt64() + \"|\" + title + \"|\" + proc + \"|\" + r.Left + \"|\" + r.Top + \"|\" + w + \"|\" + ht + \"|\" + foc + \"|\" + min);\n" +
            "      return rows.Count < 60;\n" +
            "    }, IntPtr.Zero);\n" +
            "    return rows;\n" +
            "  }\n" +
            "}\n" +
            "'@\n" +
            "[MkProWin32]::List() | ForEach-Object { Write-Output $_ }";

    private static final String PS_WINDOW_CONTROL_SCRIPT =
            "Add-Type @'\n" +
            "using System;\n" +
            "using System.Runtime.InteropServices;\n" +
            "using System.Text;\n" +
            "public class MkProWinCtrl {\n" +
            "  public delegate bool EnumWindowsProc(IntPtr hWnd, IntPtr lParam);\n" +
            "  [DllImport(\"user32.dll\")] public static extern bool EnumWindows(EnumWindowsProc lpEnumFunc, IntPtr lParam);\n" +
            "  [DllImport(\"user32.dll\")] public static extern bool IsWindowVisible(IntPtr hWnd);\n" +
            "  [DllImport(\"user32.dll\", CharSet=CharSet.Unicode)] public static extern int GetWindowText(IntPtr hWnd, StringBuilder lpString, int nMaxCount);\n" +
            "  [DllImport(\"user32.dll\")] public static extern int GetWindowTextLength(IntPtr hWnd);\n" +
            "  [DllImport(\"user32.dll\")] public static extern bool SetForegroundWindow(IntPtr hWnd);\n" +
            "  [DllImport(\"user32.dll\")] public static extern bool ShowWindow(IntPtr hWnd, int nCmdShow);\n" +
            "  public static bool Act(string q, string action) {\n" +
            "    IntPtr target = IntPtr.Zero;\n" +
            "    EnumWindows((h, l) => {\n" +
            "      if (!IsWindowVisible(h)) return true;\n" +
            "      int len = GetWindowTextLength(h);\n" +
            "      if (len <= 0) return true;\n" +
            "      var sb = new StringBuilder(len + 1);\n" +
            "      GetWindowText(h, sb, sb.Capacity);\n" +
            "      if (sb.ToString().IndexOf(q, StringComparison.OrdinalIgnoreCase) >= 0) {\n" +
            "        target = h; return false;\n" +
            "      }\n" +
            "      return true;\n" +
            "    }, IntPtr.Zero);\n" +
            "    if (target == IntPtr.Zero) return false;\n" +
            "    if (action == \"minimize\") return ShowWindow(target, 6);\n" +
            "    if (action == \"maximize\") { ShowWindow(target, 3); SetForegroundWindow(target); return true; }\n" +
            "    if (action == \"restore\") { ShowWindow(target, 9); SetForegroundWindow(target); return true; }\n" +
            "    ShowWindow(target, 9); SetForegroundWindow(target); return true;\n" +
            "  }\n" +
            "}\n" +
            "'@\n" +
            "$q = $env:MKPRO_WIN_QUERY\n" +
            "$a = $env:MKPRO_WIN_STATE\n" +
            "if ([MkProWinCtrl]::Act($q, $a)) { Write-Output 'OK' } else { Write-Output 'NOT_FOUND' }";

    private static final String PS_INSPECT_UI_SCRIPT =
            "Add-Type -AssemblyName UIAutomationClient\n" +
            "Add-Type -AssemblyName UIAutomationTypes\n" +
            "Add-Type @'\n" +
            "using System;\n" +
            "using System.Runtime.InteropServices;\n" +
            "public class MkProFg { [DllImport(\"user32.dll\")] public static extern IntPtr GetForegroundWindow(); }\n" +
            "'@\n" +
            "$hwnd = [MkProFg]::GetForegroundWindow()\n" +
            "$root = $null\n" +
            "if ($hwnd -ne [IntPtr]::Zero) {\n" +
            "  try { $root = [System.Windows.Automation.AutomationElement]::FromHandle($hwnd) } catch {}\n" +
            "}\n" +
            "if ($null -eq $root) { $root = [System.Windows.Automation.AutomationElement]::RootElement }\n" +
            "$allowed = @('Button','Edit','ComboBox','CheckBox','RadioButton','MenuItem','TabItem','Hyperlink','ListItem','TreeItem','Document','Text','Window')\n" +
            "$cond = [System.Windows.Automation.Condition]::TrueCondition\n" +
            "$elements = $root.FindAll([System.Windows.Automation.TreeScope]::Descendants, $cond)\n" +
            "$count = 0\n" +
            "foreach ($el in $elements) {\n" +
            "  if ($count -ge 60) { break }\n" +
            "  try {\n" +
            "    $cur = $el.Current\n" +
            "    if ($cur.IsOffscreen) { continue }\n" +
            "    $rect = $cur.BoundingRectangle\n" +
            "    if ([double]::IsInfinity($rect.Width) -or [double]::IsNaN($rect.Width) -or $rect.Width -lt 6 -or $rect.Height -lt 6) { continue }\n" +
            "    $ctype = $cur.ControlType.ProgrammaticName -replace '^ControlType\\.', ''\n" +
            "    if ($allowed -notcontains $ctype) { continue }\n" +
            "    $name = ($cur.Name -replace '[\\r\\n|]', ' ').Trim()\n" +
            "    $aid = ($cur.AutomationId -replace '[\\r\\n|]', ' ').Trim()\n" +
            "    if ([string]::IsNullOrEmpty($name) -and [string]::IsNullOrEmpty($aid) -and $ctype -eq 'Text') { continue }\n" +
            "    $en = if ($cur.IsEnabled) { 1 } else { 0 }\n" +
            "    $count++\n" +
            "    Write-Output (\"{0}|{1}|{2}|{3}|{4}|{5}|{6}|{7}|{8}\" -f $count, $name, $ctype, $aid, [int]$rect.Left, [int]$rect.Top, [int]$rect.Width, [int]$rect.Height, $en)\n" +
            "  } catch {}\n" +
            "}";

    private List<WindowInfo> listWindowsWindows() throws Exception {
        String out = runPowerShellEncoded(PS_LIST_WINDOWS_SCRIPT, Map.of(), 12);
        List<WindowInfo> list = new ArrayList<>();
        for (String line : out.split("\\R")) {
            String t = line.trim();
            if (t.isEmpty()) continue;
            String[] p = t.split("\\|", -1);
            if (p.length < 9) continue;
            try {
                list.add(new WindowInfo(
                        p[0].trim(),
                        p[1].trim(),
                        p[2].trim(),
                        Integer.parseInt(p[3].trim()),
                        Integer.parseInt(p[4].trim()),
                        Integer.parseInt(p[5].trim()),
                        Integer.parseInt(p[6].trim()),
                        "1".equals(p[7].trim()),
                        "1".equals(p[8].trim())
                ));
            } catch (NumberFormatException ignored) {}
        }
        return list;
    }

    private boolean runWindowsWindowControl(String query, String state) throws Exception {
        Map<String, String> env = new HashMap<>();
        env.put("MKPRO_WIN_QUERY", query);
        env.put("MKPRO_WIN_STATE", state);
        String out = runPowerShellEncoded(PS_WINDOW_CONTROL_SCRIPT, env, 12);
        return out.contains("OK");
    }

    private List<UiElementNode> inspectUiElementsWindows() throws Exception {
        Dimension screen = getScreenSize();
        String out = runPowerShellEncoded(PS_INSPECT_UI_SCRIPT, Map.of(), 18);
        List<UiElementNode> nodes = new ArrayList<>();
        for (String line : out.split("\\R")) {
            String t = line.trim();
            if (t.isEmpty()) continue;
            String[] p = t.split("\\|", -1);
            if (p.length < 9) continue;
            try {
                int id = Integer.parseInt(p[0].trim());
                String name = p[1].trim();
                String controlType = p[2].trim();
                String automationId = p[3].trim();
                int x = Integer.parseInt(p[4].trim());
                int y = Integer.parseInt(p[5].trim());
                int w = Integer.parseInt(p[6].trim());
                int h = Integer.parseInt(p[7].trim());
                boolean enabled = "1".equals(p[8].trim());
                nodes.add(new UiElementNode(
                        id, name, controlType, automationId,
                        x, y, w, h,
                        ScreenGridAnnotator.pixelToNormX(x, screen.width),
                        ScreenGridAnnotator.pixelToNormY(y, screen.height),
                        Math.max(1, ScreenGridAnnotator.pixelToNormX(w, screen.width)),
                        Math.max(1, ScreenGridAnnotator.pixelToNormY(h, screen.height)),
                        enabled
                ));
            } catch (NumberFormatException ignored) {}
        }
        return nodes;
    }

    /**
     * Runs PowerShell safely using UTF-16LE Base64 {@code -EncodedCommand} and environment variables
     * so untrusted query strings are never interpolated into script code.
     */
    private static String runPowerShellEncoded(String script, Map<String, String> extraEnv, int timeoutSec) throws Exception {
        String encoded = Base64.getEncoder().encodeToString(script.getBytes(StandardCharsets.UTF_16LE));
        ProcessBuilder pb = new ProcessBuilder(
                "powershell.exe", "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass",
                "-EncodedCommand", encoded
        );
        if (extraEnv != null) {
            pb.environment().putAll(extraEnv);
        }
        return runProcessStdout(pb, timeoutSec);
    }

    // =========================================================================
    // macOS & Linux Local Fallbacks
    // =========================================================================

    private List<WindowInfo> listWindowsMac() throws Exception {
        String appleScript =
                "tell application \"System Events\"\n" +
                "  set out to \"\"\n" +
                "  repeat with p in (every application process whose visible is true)\n" +
                "    set pname to name of p\n" +
                "    set isFoc to frontmost of p\n" +
                "    try\n" +
                "      repeat with w in windows of p\n" +
                "        set wname to name of w\n" +
                "        set pos to position of w\n" +
                "        set sz to size of w\n" +
                "        set out to out & pname & \"|\" & wname & \"|\" & (item 1 of pos) & \"|\" & (item 2 of pos) & \"|\" & (item 1 of sz) & \"|\" & (item 2 of sz) & \"|\" & isFoc & linefeed\n" +
                "      end repeat\n" +
                "    end try\n" +
                "  end repeat\n" +
                "  return out\n" +
                "end tell";
        ProcessBuilder pb = new ProcessBuilder("osascript", "-e", appleScript);
        String out = runProcessStdout(pb, 10);
        List<WindowInfo> list = new ArrayList<>();
        int idx = 1;
        for (String line : out.split("\\R")) {
            String[] p = line.split("\\|", -1);
            if (p.length < 7) continue;
            try {
                list.add(new WindowInfo(
                        String.valueOf(idx++), p[1].trim(), p[0].trim(),
                        Integer.parseInt(p[2].trim()), Integer.parseInt(p[3].trim()),
                        Integer.parseInt(p[4].trim()), Integer.parseInt(p[5].trim()),
                        "true".equalsIgnoreCase(p[6].trim()), false
                ));
            } catch (NumberFormatException ignored) {}
        }
        return list;
    }

    private boolean focusWindowMac(String query) throws Exception {
        String script = "on run argv\n" +
                "  set q to item 1 of argv\n" +
                "  tell application \"System Events\"\n" +
                "    repeat with p in (every application process whose visible is true)\n" +
                "      if (name of p) contains q then\n" +
                "        set frontmost of p to true\n" +
                "        return \"OK\"\n" +
                "      end if\n" +
                "    end repeat\n" +
                "  end tell\n" +
                "  return \"NOT_FOUND\"\n" +
                "end run";
        String out = runProcessStdout(new ProcessBuilder("osascript", "-e", script, query), 10);
        return out.contains("OK");
    }

    private boolean setWindowStateMac(String query, String state) throws Exception {
        if ("focus".equals(state) || "restore".equals(state)) {
            return focusWindowMac(query);
        }
        String script = "on run argv\n" +
                "  set q to item 1 of argv\n" +
                "  tell application \"System Events\"\n" +
                "    repeat with p in (every application process whose visible is true)\n" +
                "      if (name of p) contains q then\n" +
                "        set visible of p to " + ("minimize".equals(state) ? "false" : "true") + "\n" +
                "        return \"OK\"\n" +
                "      end if\n" +
                "    end repeat\n" +
                "  end tell\n" +
                "  return \"NOT_FOUND\"\n" +
                "end run";
        String out = runProcessStdout(new ProcessBuilder("osascript", "-e", script, query), 10);
        return out.contains("OK");
    }

    private List<WindowInfo> listWindowsLinux() throws Exception {
        String disp = System.getenv("DISPLAY");
        if (disp == null || disp.isBlank()) disp = ":0";
        String cmd = X11CommandBuilder.buildListWindowsCommand(disp);
        String out = runProcessStdout(new ProcessBuilder("bash", "-lc", cmd), 10);
        return X11CommandBuilder.parseWindowListOutput(out);
    }

    private boolean runLinuxWindowCmd(String cmd, String successToken) throws Exception {
        String out = runProcessStdout(new ProcessBuilder("bash", "-lc", cmd), 10);
        return out.contains(successToken);
    }

    private static String runProcessStdout(ProcessBuilder pb, int timeoutSec) throws Exception {
        Process proc = pb.start();
        ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
        Thread t = new Thread(() -> {
            try (InputStream in = proc.getInputStream()) {
                byte[] buf = new byte[4096];
                int r;
                while ((r = in.read(buf)) != -1) outBuf.write(buf, 0, r);
            } catch (Exception ignored) {}
        });
        t.setDaemon(true);
        t.start();
        boolean done = proc.waitFor(timeoutSec, TimeUnit.SECONDS);
        if (!done) {
            proc.destroyForcibly();
            return "";
        }
        t.join(1500);
        return outBuf.toString(StandardCharsets.UTF_8);
    }

    // =========================================================================
    // Key Code Mapping
    // =========================================================================

    private static List<Integer> mapModifierCodes(List<String> modifiers) {
        if (modifiers == null || modifiers.isEmpty()) return Collections.emptyList();
        List<Integer> codes = new ArrayList<>();
        for (String m : modifiers) {
            if (m == null || m.isBlank()) continue;
            int code = mapKeyCode(m.trim());
            if (code != KeyEvent.VK_UNDEFINED) codes.add(code);
        }
        return codes;
    }

    private static int mapKeyCode(String key) {
        if (key == null || key.isEmpty()) return KeyEvent.VK_UNDEFINED;
        String lower = key.toLowerCase(Locale.ROOT);
        return switch (lower) {
            case "enter", "return" -> KeyEvent.VK_ENTER;
            case "esc", "escape" -> KeyEvent.VK_ESCAPE;
            case "tab" -> KeyEvent.VK_TAB;
            case "space" -> KeyEvent.VK_SPACE;
            case "backspace" -> KeyEvent.VK_BACK_SPACE;
            case "delete", "del" -> KeyEvent.VK_DELETE;
            case "up" -> KeyEvent.VK_UP;
            case "down" -> KeyEvent.VK_DOWN;
            case "left" -> KeyEvent.VK_LEFT;
            case "right" -> KeyEvent.VK_RIGHT;
            case "home" -> KeyEvent.VK_HOME;
            case "end" -> KeyEvent.VK_END;
            case "pageup", "pgup" -> KeyEvent.VK_PAGE_UP;
            case "pagedown", "pgdn" -> KeyEvent.VK_PAGE_DOWN;
            case "ctrl", "control" -> KeyEvent.VK_CONTROL;
            case "alt" -> KeyEvent.VK_ALT;
            case "shift" -> KeyEvent.VK_SHIFT;
            case "super", "meta", "cmd", "win" -> PathUtils.isWindows() ? KeyEvent.VK_WINDOWS : KeyEvent.VK_META;
            case "f1" -> KeyEvent.VK_F1;
            case "f2" -> KeyEvent.VK_F2;
            case "f3" -> KeyEvent.VK_F3;
            case "f4" -> KeyEvent.VK_F4;
            case "f5" -> KeyEvent.VK_F5;
            case "f6" -> KeyEvent.VK_F6;
            case "f7" -> KeyEvent.VK_F7;
            case "f8" -> KeyEvent.VK_F8;
            case "f9" -> KeyEvent.VK_F9;
            case "f10" -> KeyEvent.VK_F10;
            case "f11" -> KeyEvent.VK_F11;
            case "f12" -> KeyEvent.VK_F12;
            default -> (lower.length() == 1)
                    ? KeyEvent.getExtendedKeyCodeForChar(lower.charAt(0))
                    : KeyEvent.VK_UNDEFINED;
        };
    }
}
