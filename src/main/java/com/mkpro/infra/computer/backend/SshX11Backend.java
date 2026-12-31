package com.mkpro.infra.computer.backend;

import com.mkpro.infra.computer.*;
import com.mkpro.infra.ssh.SshSessionManager;
import com.mkpro.utils.PathUtils;

import javax.imageio.ImageIO;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.*;
import java.util.List;

/**
 * Remote SSH Ubuntu Xvfb (:99) + openbox + xdotool + xclip + maim/scrot backend.
 */
public class SshX11Backend implements DesktopBackend {

    private volatile String alias = "default";
    private volatile String display = X11CommandBuilder.DEFAULT_DISPLAY;
    private volatile int width = 1280;
    private volatile int height = 800;

    public SshX11Backend() {}

    public SshX11Backend(String alias, String display, int width, int height) {
        if (alias != null && !alias.isBlank()) this.alias = alias.trim();
        this.display = X11CommandBuilder.sanitizeDisplay(display);
        if (width > 0) this.width = width;
        if (height > 0) this.height = height;
    }

    public void setAlias(String alias) {
        if (alias != null && !alias.isBlank()) {
            this.alias = alias.trim();
        }
    }

    public String getAlias() {
        return resolveAlias(this.alias);
    }

    public void setDisplay(String display) {
        this.display = X11CommandBuilder.sanitizeDisplay(display);
    }

    public String getDisplay() {
        return display;
    }

    public void setDimensions(int width, int height) {
        if (width > 0) this.width = width;
        if (height > 0) this.height = height;
    }

    public String resolveAlias(String requestedAlias) {
        if (requestedAlias != null && !requestedAlias.isBlank()) {
            return requestedAlias.trim();
        }
        if (this.alias != null && !this.alias.isBlank() && !"default".equals(this.alias)) {
            return this.alias;
        }
        SshSessionManager ssh = SshSessionManager.getInstance();
        if (ssh.hasActiveSession("default")) {
            return "default";
        }
        for (SshSessionManager.SessionInfo info : ssh.listSessions()) {
            if (info.isConnected()) {
                return info.getAlias();
            }
        }
        return "default";
    }

    @Override
    public String name() {
        return "ssh_x11";
    }

    @Override
    public boolean isAvailable() {
        return SshSessionManager.getInstance().hasActiveSession(resolveAlias(alias));
    }

    public boolean isAvailable(String targetAlias) {
        return SshSessionManager.getInstance().hasActiveSession(resolveAlias(targetAlias));
    }

    @Override
    public Dimension getScreenSize() {
        return new Dimension(width, height);
    }

    public boolean isXvfbRunning(String targetAlias) {
        String resolved = resolveAlias(targetAlias);
        SshSessionManager ssh = SshSessionManager.getInstance();
        if (!ssh.hasActiveSession(resolved)) return false;
        try {
            String disp = X11CommandBuilder.sanitizeDisplay(this.display);
            String xSocket = X11CommandBuilder.displaySocketPath(disp);
            SshSessionManager.CommandResult check = ssh.executeCommand(
                    resolved,
                    X11CommandBuilder.vmEnvPrefix(disp) + "[ -e " + xSocket + " ] && echo RUNNING || echo STOPPED",
                    10
            );
            return check.getStdout() != null && check.getStdout().contains("RUNNING");
        } catch (Exception ignored) {
            return false;
        }
    }

    /**
     * Checks/installs xvfb, openbox, xdotool, maim/scrot, xclip on the remote Ubuntu VM
     * and starts hardened Xvfb (:99, -nolisten tcp) + openbox cleanly (supporting rootless extraction).
     */
    public SshSessionManager.CommandResult initVmDesktop(String targetAlias) throws Exception {
        String resolved = resolveAlias(targetAlias);
        SshSessionManager ssh = SshSessionManager.getInstance();
        if (!ssh.hasActiveSession(resolved)) {
            throw new IllegalStateException(
                    "No active SSH session for alias '" + resolved +
                    "'. Connect via /ssh connect or ssh_connect first, switch to /computer mode docker, or opt into /computer mode local_supervised."
            );
        }
        String disp = X11CommandBuilder.sanitizeDisplay(this.display);
        String xSocket = X11CommandBuilder.displaySocketPath(disp);
        String bootstrapScript =
                X11CommandBuilder.vmEnvPrefix(disp) +
                "export DEBIAN_FRONTEND=noninteractive; " +
                "if ! command -v Xvfb >/dev/null 2>&1 || ! command -v xdotool >/dev/null 2>&1 || ! command -v maim >/dev/null 2>&1 || ! command -v openbox >/dev/null 2>&1 || ! command -v xclip >/dev/null 2>&1; then " +
                "  (sudo -n apt-get update -qq && sudo -n apt-get install -y -qq xvfb openbox xdotool maim scrot xclip x11-apps fonts-liberation) " +
                "  || (apt-get update -qq && apt-get install -y -qq xvfb openbox xdotool maim scrot xclip x11-apps fonts-liberation) || true; " +
                "fi; " +
                "if ! command -v Xvfb >/dev/null 2>&1 || ! command -v xdotool >/dev/null 2>&1 || ! command -v maim >/dev/null 2>&1; then " +
                "  mkdir -p \"$HOME/.local/mkpro_gui\" /tmp/mkpro_debs && cd /tmp/mkpro_debs; " +
                "  apt-get download xdotool libxdo3 maim libslopy7.6 libglew2.2 xclip openbox libobt2v5 libobrender32v5 xvfb 2>/dev/null || true; " +
                "  ARCH=$(dpkg --print-architecture 2>/dev/null || echo arm64); " +
                "  if [ \"$ARCH\" = \"arm64\" ] || [ \"$ARCH\" = \"aarch64\" ]; then " +
                "    MIRROR=\"http://ports.ubuntu.com/ubuntu-ports\"; ARCH=\"arm64\"; " +
                "  else " +
                "    MIRROR=\"http://archive.ubuntu.com/ubuntu\"; ARCH=\"amd64\"; " +
                "  fi; " +
                "  for spec in " +
                "    \"xdotool:universe/x/xdotool\" " +
                "    \"libxdo3:universe/x/xdotool\" " +
                "    \"maim:universe/m/maim\" " +
                "    \"libslopy7.6:universe/s/slop\" " +
                "    \"libglew2.2:universe/g/glew\" " +
                "    \"xclip:universe/x/xclip\" " +
                "    \"openbox:universe/o/openbox\" " +
                "    \"libobt2v5:universe/o/openbox\" " +
                "    \"libobrender32v5:universe/o/openbox\" " +
                "    \"xvfb:universe/x/xorg-server\"; do " +
                "    PKG=\"${spec%%:*}\"; POOL=\"${spec#*:}\"; " +
                "    if ! ls \"${PKG}_\"*.deb >/dev/null 2>&1; then " +
                "      DEB=$(curl -fsSL \"$MIRROR/pool/$POOL/\" 2>/dev/null | grep -oE \"${PKG}_[^\\\"]+_${ARCH}\\.deb\" | tail -n 1); " +
                "      [ -n \"$DEB\" ] && curl -fsSLO \"$MIRROR/pool/$POOL/$DEB\" 2>/dev/null || true; " +
                "    fi; " +
                "  done; " +
                "  for deb in /tmp/mkpro_debs/*.deb; do " +
                "    [ -f \"$deb\" ] && dpkg-deb -x \"$deb\" \"$HOME/.local/mkpro_gui\" 2>/dev/null || true; " +
                "  done; " +
                "fi; " +
                "if [ ! -e " + xSocket + " ]; then " +
                "  setsid Xvfb " + disp + " -screen 0 " + width + "x" + height + "x24 -nolisten tcp </dev/null >/tmp/mkpro_xvfb.log 2>&1 & " +
                "  sleep 1; " +
                "fi; " +
                "if ! pgrep -x openbox >/dev/null 2>&1; then " +
                "  DISPLAY=" + disp + " setsid openbox </dev/null >/tmp/mkpro_openbox.log 2>&1 & " +
                "  sleep 0.5; " +
                "fi; " +
                "[ -e " + xSocket + " ] && echo XVFB_READY || true";

        return ssh.executeCommand(resolved, bootstrapScript, 120);
    }

    private SshSessionManager.CommandResult exec(String cmd, int timeoutSeconds) throws Exception {
        String resolved = resolveAlias(alias);
        SshSessionManager ssh = SshSessionManager.getInstance();
        if (!ssh.hasActiveSession(resolved)) {
            throw new IllegalStateException("SSH session '" + resolved + "' is not connected.");
        }
        return ssh.executeCommand(resolved, cmd, timeoutSeconds);
    }

    @Override
    public void click(int px, int py, String button, int clickCount, List<String> modifiers) throws Exception {
        exec(X11CommandBuilder.buildClickCommand(display, px, py, button, clickCount, modifiers), 15);
    }

    @Override
    public void mouseDown(int px, int py, String button) throws Exception {
        exec(X11CommandBuilder.buildMouseDownCommand(display, px, py, button), 15);
    }

    @Override
    public void mouseUp(int px, int py, String button) throws Exception {
        exec(X11CommandBuilder.buildMouseUpCommand(display, px, py, button), 15);
    }

    @Override
    public void move(int px, int py) throws Exception {
        exec(X11CommandBuilder.buildMoveOrDragCommand(display, px, py, px, py, false), 15);
    }

    @Override
    public void drag(int x1, int y1, int x2, int y2, String button, int steps) throws Exception {
        exec(X11CommandBuilder.buildSteppedDragCommand(display, x1, y1, x2, y2, button, steps), 20);
    }

    @Override
    public void scroll(int px, int py, int dx, int dy) throws Exception {
        exec(X11CommandBuilder.buildScrollDeltaCommand(display, px, py, dx, dy), 15);
    }

    @Override
    public void typeText(String text, boolean secret) throws Exception {
        exec(X11CommandBuilder.buildTypeCommand(display, text, false, secret), 20);
    }

    @Override
    public void pressKey(String keyCombo) throws Exception {
        exec(X11CommandBuilder.buildKeyCommand(display, keyCombo), 15);
    }

    @Override
    public void keyDown(String key) throws Exception {
        exec(X11CommandBuilder.buildKeyDownCommand(display, key), 15);
    }

    @Override
    public void keyUp(String key) throws Exception {
        exec(X11CommandBuilder.buildKeyUpCommand(display, key), 15);
    }

    @Override
    public CursorPos getCursorPosition() throws Exception {
        SshSessionManager.CommandResult res = exec(X11CommandBuilder.buildCursorLocationCommand(display), 10);
        return X11CommandBuilder.parseCursorLocation(res.getStdout(), width, height);
    }

    @Override
    public BufferedImage captureRawScreen() throws Exception {
        String resolved = resolveAlias(alias);
        SshSessionManager ssh = SshSessionManager.getInstance();
        if (!ssh.hasActiveSession(resolved)) {
            throw new IllegalStateException("SSH session '" + resolved + "' is not connected.");
        }
        String remoteTmp = "/tmp/mkpro_vm_screen.png";
        String captureCmd = X11CommandBuilder.buildCaptureCommand(display, remoteTmp);
        SshSessionManager.CommandResult cmdRes = ssh.executeCommand(resolved, captureCmd, 20);
        if (!cmdRes.isSuccess()) {
            initVmDesktop(resolved);
            ssh.executeCommand(resolved, captureCmd, 20);
        }

        Path capturesDir = PathUtils.getMkproDataDir().resolve("captures");
        PathUtils.ensureDirectory(capturesDir);
        Path rawPath = capturesDir.resolve("ssh_raw_" + Instant.now().toEpochMilli() + ".png");
        try {
            ssh.downloadFile(resolved, remoteTmp, rawPath.toAbsolutePath().toString());
            BufferedImage img = ImageIO.read(rawPath.toFile());
            if (img != null) {
                this.width = img.getWidth();
                this.height = img.getHeight();
            }
            return img;
        } finally {
            try { Files.deleteIfExists(rawPath); } catch (Exception ignored) {}
        }
    }

    @Override
    public List<WindowInfo> listWindows() throws Exception {
        SshSessionManager.CommandResult res = exec(X11CommandBuilder.buildListWindowsCommand(display), 15);
        return X11CommandBuilder.parseWindowListOutput(res.getStdout());
    }

    @Override
    public boolean focusWindow(String query) throws Exception {
        SshSessionManager.CommandResult res = exec(X11CommandBuilder.buildFocusWindowCommand(display, query), 15);
        return res.getStdout() != null && res.getStdout().contains("FOCUSED:");
    }

    @Override
    public boolean setWindowState(String query, String state) throws Exception {
        SshSessionManager.CommandResult res = exec(X11CommandBuilder.buildWindowStateCommand(display, query, state), 15);
        return res.getStdout() != null && res.getStdout().contains("OK:");
    }

    @Override
    public List<UiElementNode> inspectUiElements() throws Exception {
        // Window-level accessible element fallback on headless X11
        List<WindowInfo> windows = listWindows();
        List<UiElementNode> nodes = new ArrayList<>();
        int id = 1;
        for (WindowInfo w : windows) {
            if (w.width() <= 0 || w.height() <= 0) continue;
            nodes.add(new UiElementNode(
                    id++,
                    w.title(),
                    "Window",
                    w.id(),
                    w.x(), w.y(), w.width(), w.height(),
                    ScreenGridAnnotator.pixelToNormX(w.x(), width),
                    ScreenGridAnnotator.pixelToNormY(w.y(), height),
                    Math.max(1, ScreenGridAnnotator.pixelToNormX(w.width(), width)),
                    Math.max(1, ScreenGridAnnotator.pixelToNormY(w.height(), height)),
                    true
            ));
        }
        return nodes;
    }

    @Override
    public void launchApp(String command) throws Exception {
        exec(X11CommandBuilder.buildLaunchAppCommand(display, command), 15);
    }
}
