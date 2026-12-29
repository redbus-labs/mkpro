package com.mkpro.infra.computer;

import java.awt.*;
import java.awt.image.BufferedImage;
import java.util.List;

/**
 * Pluggable desktop execution backend contract for Computer Use.
 *
 * <p>Implementations include:
 * <ul>
 *   <li>{@link com.mkpro.infra.computer.backend.SshX11Backend} — Remote Ubuntu Xvfb (:99) via SSH</li>
 *   <li>{@link com.mkpro.infra.computer.backend.DockerDesktopBackend} — Isolated local Docker X11 GUI container</li>
 *   <li>{@link com.mkpro.infra.computer.backend.LocalDesktopBackend} — Local host DPI-aware Robot + OS accessibility</li>
 * </ul>
 */
public interface DesktopBackend {

    /**
     * Short backend identifier (e.g., {@code "ssh_x11"}, {@code "docker_x11"}, {@code "local"}).
     */
    String name();

    /**
     * Returns true if the backend is currently reachable and ready to accept commands.
     */
    boolean isAvailable();

    /**
     * Returns the current desktop pixel dimensions.
     */
    Dimension getScreenSize();

    void click(int px, int py, String button, int clickCount, List<String> modifiers) throws Exception;

    void mouseDown(int px, int py, String button) throws Exception;

    void mouseUp(int px, int py, String button) throws Exception;

    void move(int px, int py) throws Exception;

    void drag(int x1, int y1, int x2, int y2, String button, int steps) throws Exception;

    void scroll(int px, int py, int dx, int dy) throws Exception;

    void typeText(String text, boolean secret) throws Exception;

    void pressKey(String keyCombo) throws Exception;

    void keyDown(String key) throws Exception;

    void keyUp(String key) throws Exception;

    CursorPos getCursorPosition() throws Exception;

    BufferedImage captureRawScreen() throws Exception;

    List<WindowInfo> listWindows() throws Exception;

    boolean focusWindow(String query) throws Exception;

    /**
     * Changes window state: {@code "minimize"}, {@code "maximize"}, or {@code "restore"}.
     */
    boolean setWindowState(String query, String state) throws Exception;

    /**
     * Inspects visible accessible UI controls for Desktop Set-of-Mark interaction.
     */
    List<UiElementNode> inspectUiElements() throws Exception;

    void launchApp(String command) throws Exception;
}
