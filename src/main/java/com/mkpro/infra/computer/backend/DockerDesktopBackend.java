package com.mkpro.infra.computer.backend;

import com.mkpro.infra.computer.*;
import com.mkpro.utils.PathUtils;

import javax.imageio.ImageIO;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.*;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Zero-SSH isolated local Linux GUI container backend using Docker
 * ({@code docker exec -e DISPLAY=:99 <container> ...}) with the exact same shell-safe
 * X11 command builders as {@link SshX11Backend}.
 */
public class DockerDesktopBackend implements DesktopBackend {

    public static final String DEFAULT_IMAGE = "dorowu/ubuntu-desktop-lxde-vnc";
    public static final String DEFAULT_CONTAINER = "mkpro-desktop";

    private volatile String containerName = DEFAULT_CONTAINER;
    private volatile String imageName = DEFAULT_IMAGE;
    private volatile String display = X11CommandBuilder.DEFAULT_DISPLAY;
    private volatile int width = 1280;
    private volatile int height = 800;

    public DockerDesktopBackend() {}

    public DockerDesktopBackend(String containerName, String display) {
        setContainerName(containerName);
        setDisplay(display);
    }

    public DockerDesktopBackend(String containerName, String imageName, String display) {
        setContainerName(containerName);
        if (imageName != null && !imageName.isBlank()) {
            setImageName(imageName);
        }
        setDisplay(display);
    }

    public String getContainerName() {
        return containerName;
    }

    public void setContainerName(String name) {
        if (name != null && !name.isBlank() && name.trim().matches("^[a-zA-Z0-9][a-zA-Z0-9_.-]*$")) {
            this.containerName = name.trim();
        }
    }

    public String getImageName() {
        return imageName;
    }

    public void setImageName(String image) {
        if (image != null && !image.isBlank() && image.trim().matches("^[a-zA-Z0-9][a-zA-Z0-9_./:@-]*$")) {
            this.imageName = image.trim();
        }
    }

    public String getDisplay() {
        return display;
    }

    public void setDisplay(String display) {
        this.display = X11CommandBuilder.sanitizeDisplay(display);
    }

    /**
     * Builds the docker exec argv list for deterministic unit testing and execution.
     */
    public static List<String> buildDockerExecArgs(String containerName, String display, String shellCommand) {
        String safeContainer = (containerName != null && containerName.matches("^[a-zA-Z0-9][a-zA-Z0-9_.-]*$"))
                ? containerName : DEFAULT_CONTAINER;
        String safeDisp = X11CommandBuilder.sanitizeDisplay(display);
        return List.of(
                "docker", "exec",
                "-e", "DISPLAY=" + safeDisp,
                safeContainer,
                "bash", "-lc", shellCommand
        );
    }

    /**
     * Initializes or starts the isolated Docker desktop container and ensures Xvfb + xdotool + maim/scrot are ready.
     */
    public Map<String, Object> initDockerDesktop(String image, String container) {
        if (image != null && !image.isBlank()) {
            setImageName(image);
        }
        if (container != null && !container.isBlank()) {
            setContainerName(container);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        try {
            ProcOutput ver = runProcess(List.of("docker", "version", "--format", "{{.Server.Version}}"), 10);
            if (ver.exitCode != 0) {
                result.put("status", "error");
                result.put("error", "Docker daemon is not reachable: " + ver.stderr.trim());
                return result;
            }

            // Check if container exists
            ProcOutput inspect = runProcess(List.of("docker", "inspect", "-f", "{{.State.Running}}", this.containerName), 10);
            if (inspect.exitCode == 0) {
                if (!"true".equalsIgnoreCase(inspect.stdout.trim())) {
                    ProcOutput start = runProcess(List.of("docker", "start", this.containerName), 30);
                    if (start.exitCode != 0) {
                        result.put("status", "error");
                        result.put("error", "Failed to start existing container '" + this.containerName + "': " + start.stderr.trim());
                        return result;
                    }
                }
            } else {
                // Start a fresh isolated container
                List<String> runCmd = List.of(
                        "docker", "run", "-d",
                        "--name", this.containerName,
                        "--shm-size=512m",
                        "-e", "RESOLUTION=" + width + "x" + height,
                        this.imageName
                );
                ProcOutput run = runProcess(runCmd, 180);
                if (run.exitCode != 0) {
                    result.put("status", "error");
                    result.put("error", "Failed to launch Docker desktop container '" + this.containerName +
                            "' from image '" + this.imageName + "': " + run.stderr.trim());
                    return result;
                }
            }

            // Ensure Xvfb on configured display & xdotool/maim/xclip are present
            String disp = X11CommandBuilder.sanitizeDisplay(this.display);
            String xSocket = X11CommandBuilder.displaySocketPath(disp);
            String setupCmd =
                    "export DEBIAN_FRONTEND=noninteractive; " +
                    "if ! command -v xdotool >/dev/null 2>&1 || ! command -v xclip >/dev/null 2>&1 || (! command -v maim >/dev/null 2>&1 && ! command -v scrot >/dev/null 2>&1); then " +
                    "  (apt-get update -qq && apt-get install -y -qq xvfb openbox xdotool scrot xclip) || true; " +
                    "fi; " +
                    "if [ ! -e " + xSocket + " ]; then " +
                    "  if [ -e /tmp/.X11-unix/X1 ] && [ '" + disp + "' = ':99' ]; then " +
                    "    setsid Xvfb :99 -screen 0 " + width + "x" + height + "x24 -nolisten tcp </dev/null >/tmp/mkpro_xvfb.log 2>&1 & sleep 1; " +
                    "  else " +
                    "    setsid Xvfb " + disp + " -screen 0 " + width + "x" + height + "x24 -nolisten tcp </dev/null >/tmp/mkpro_xvfb.log 2>&1 & sleep 1; " +
                    "  fi; " +
                    "fi; " +
                    "if ! pgrep -x openbox >/dev/null 2>&1; then " +
                    "  DISPLAY=" + disp + " setsid openbox </dev/null >/tmp/mkpro_openbox.log 2>&1 & sleep 0.5; " +
                    "fi; " +
                    "[ -e " + xSocket + " ] && echo DOCKER_DESKTOP_READY || echo X11_PENDING";

            ProcOutput setup = execInContainer(setupCmd, 120);
            result.put("status", "ok");
            result.put("backend", name());
            result.put("container", this.containerName);
            result.put("image", this.imageName);
            result.put("display", disp);
            result.put("width", width);
            result.put("height", height);
            result.put("ready", setup.stdout.contains("DOCKER_DESKTOP_READY"));
            result.put("stdout", setup.stdout.trim());
            return result;
        } catch (Exception e) {
            result.put("status", "error");
            result.put("error", "Docker desktop init failed: " + e.getMessage());
            return result;
        }
    }

    @Override
    public String name() {
        return "docker_x11";
    }

    @Override
    public boolean isAvailable() {
        try {
            ProcOutput inspect = runProcess(List.of("docker", "inspect", "-f", "{{.State.Running}}", this.containerName), 5);
            return inspect.exitCode == 0 && "true".equalsIgnoreCase(inspect.stdout.trim());
        } catch (Exception ignored) {
            return false;
        }
    }

    /**
     * Checks whether the configured X11 display socket is ready inside the running container.
     */
    public boolean isDisplayReady() {
        try {
            String disp = X11CommandBuilder.sanitizeDisplay(this.display);
            String xSocket = X11CommandBuilder.displaySocketPath(disp);
            ProcOutput out = execInContainer("[ -e " + xSocket + " ] && echo READY || echo STOPPED", 5);
            return out.exitCode == 0 && out.stdout != null && out.stdout.contains("READY");
        } catch (Exception ignored) {
            return false;
        }
    }

    /**
     * Stops the Docker container if running. Returns true if stopped cleanly.
     */
    public boolean stopContainer() {
        try {
            if (!isAvailable()) {
                return false;
            }
            ProcOutput out = runProcess(List.of("docker", "stop", this.containerName), 15);
            return out.exitCode == 0;
        } catch (Exception ignored) {
            return false;
        }
    }

    @Override
    public Dimension getScreenSize() {
        return new Dimension(width, height);
    }

    private ProcOutput execInContainer(String shellCommand, int timeoutSec) throws Exception {
        List<String> argv = buildDockerExecArgs(containerName, display, shellCommand);
        ProcOutput out = runProcess(argv, timeoutSec);
        if (out.exitCode != 0 && out.stderr != null && out.stderr.toLowerCase(Locale.ROOT).contains("no such container")) {
            throw new IllegalStateException("Docker container '" + containerName +
                    "' is not running. Run /computer init docker first.");
        }
        return out;
    }

    @Override
    public void click(int px, int py, String button, int clickCount, List<String> modifiers) throws Exception {
        execInContainer(X11CommandBuilder.buildClickCommand(display, px, py, button, clickCount, modifiers), 15);
    }

    @Override
    public void mouseDown(int px, int py, String button) throws Exception {
        execInContainer(X11CommandBuilder.buildMouseDownCommand(display, px, py, button), 15);
    }

    @Override
    public void mouseUp(int px, int py, String button) throws Exception {
        execInContainer(X11CommandBuilder.buildMouseUpCommand(display, px, py, button), 15);
    }

    @Override
    public void move(int px, int py) throws Exception {
        execInContainer(X11CommandBuilder.buildMoveOrDragCommand(display, px, py, px, py, false), 15);
    }

    @Override
    public void drag(int x1, int y1, int x2, int y2, String button, int steps) throws Exception {
        execInContainer(X11CommandBuilder.buildSteppedDragCommand(display, x1, y1, x2, y2, button, steps), 20);
    }

    @Override
    public void scroll(int px, int py, int dx, int dy) throws Exception {
        execInContainer(X11CommandBuilder.buildScrollDeltaCommand(display, px, py, dx, dy), 15);
    }

    @Override
    public void typeText(String text, boolean secret) throws Exception {
        execInContainer(X11CommandBuilder.buildTypeCommand(display, text, false, secret), 20);
    }

    @Override
    public void pressKey(String keyCombo) throws Exception {
        execInContainer(X11CommandBuilder.buildKeyCommand(display, keyCombo), 15);
    }

    @Override
    public void keyDown(String key) throws Exception {
        execInContainer(X11CommandBuilder.buildKeyDownCommand(display, key), 15);
    }

    @Override
    public void keyUp(String key) throws Exception {
        execInContainer(X11CommandBuilder.buildKeyUpCommand(display, key), 15);
    }

    @Override
    public CursorPos getCursorPosition() throws Exception {
        ProcOutput res = execInContainer(X11CommandBuilder.buildCursorLocationCommand(display), 10);
        return X11CommandBuilder.parseCursorLocation(res.stdout, width, height);
    }

    @Override
    public BufferedImage captureRawScreen() throws Exception {
        String remoteTmp = "/tmp/mkpro_docker_screen.png";
        ProcOutput cap = execInContainer(X11CommandBuilder.buildCaptureCommand(display, remoteTmp), 20);
        if (cap.exitCode != 0) {
            throw new IllegalStateException("Docker screen capture failed: " + cap.stderr.trim());
        }

        Path capturesDir = PathUtils.getMkproDataDir().resolve("captures");
        PathUtils.ensureDirectory(capturesDir);
        Path localTmp = capturesDir.resolve("docker_raw_" + Instant.now().toEpochMilli() + ".png");
        try {
            ProcOutput cp = runProcess(List.of("docker", "cp", containerName + ":" + remoteTmp, localTmp.toAbsolutePath().toString()), 15);
            if (cp.exitCode != 0) {
                throw new IllegalStateException("Failed to copy screenshot from Docker container: " + cp.stderr.trim());
            }
            BufferedImage img = ImageIO.read(localTmp.toFile());
            if (img != null) {
                this.width = img.getWidth();
                this.height = img.getHeight();
            }
            return img;
        } finally {
            try { Files.deleteIfExists(localTmp); } catch (Exception ignored) {}
        }
    }

    @Override
    public List<WindowInfo> listWindows() throws Exception {
        ProcOutput res = execInContainer(X11CommandBuilder.buildListWindowsCommand(display), 15);
        return X11CommandBuilder.parseWindowListOutput(res.stdout);
    }

    @Override
    public boolean focusWindow(String query) throws Exception {
        ProcOutput res = execInContainer(X11CommandBuilder.buildFocusWindowCommand(display, query), 15);
        return res.stdout != null && res.stdout.contains("FOCUSED:");
    }

    @Override
    public boolean setWindowState(String query, String state) throws Exception {
        ProcOutput res = execInContainer(X11CommandBuilder.buildWindowStateCommand(display, query, state), 15);
        return res.stdout != null && res.stdout.contains("OK:");
    }

    @Override
    public List<UiElementNode> inspectUiElements() throws Exception {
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
        execInContainer(X11CommandBuilder.buildLaunchAppCommand(display, command), 15);
    }

    private record ProcOutput(int exitCode, String stdout, String stderr) {}

    private static ProcOutput runProcess(List<String> argv, int timeoutSec) throws Exception {
        ProcessBuilder pb = new ProcessBuilder(argv);
        Process proc = pb.start();
        ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
        ByteArrayOutputStream errBuf = new ByteArrayOutputStream();

        Thread tOut = new Thread(() -> copyStream(proc.getInputStream(), outBuf));
        Thread tErr = new Thread(() -> copyStream(proc.getErrorStream(), errBuf));
        tOut.setDaemon(true);
        tErr.setDaemon(true);
        tOut.start();
        tErr.start();

        boolean finished = proc.waitFor(timeoutSec, TimeUnit.SECONDS);
        if (!finished) {
            proc.destroyForcibly();
            throw new IllegalStateException("Docker command timed out after " + timeoutSec + "s");
        }
        tOut.join(2000);
        tErr.join(2000);
        return new ProcOutput(
                proc.exitValue(),
                outBuf.toString(StandardCharsets.UTF_8),
                errBuf.toString(StandardCharsets.UTF_8)
        );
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
