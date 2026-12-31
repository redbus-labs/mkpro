package com.mkpro.infra.sandbox;

import com.mkpro.infra.computer.ComputerUseMode;
import com.mkpro.infra.computer.UiElementNode;
import com.mkpro.infra.computer.backend.X11CommandBuilder;

import java.awt.image.BufferedImage;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Isolated per-sandbox desktop session state extracted from {@link com.mkpro.infra.computer.VmDesktopSandbox}.
 * Prevents concurrent sandboxes from overwriting each other's screenshots, diffs, dimensions, or SoM IDs.
 */
public class DesktopSessionState {

    public static final int DEFAULT_WIDTH = 1280;
    public static final int DEFAULT_HEIGHT = 800;

    private volatile BufferedImage lastRawImage = null;
    private volatile String lastFrameBase64 = "";
    private volatile String lastScreenshotPath = "";
    private volatile String lastAction = "idle";
    private volatile double lastDiffPercent = 0.0;
    private volatile long lastUpdatedEpochMs = 0L;
    private volatile int screenWidth = DEFAULT_WIDTH;
    private volatile int screenHeight = DEFAULT_HEIGHT;
    private volatile String display = X11CommandBuilder.DEFAULT_DISPLAY;
    private final Map<Integer, UiElementNode> lastDesktopUiElements = new ConcurrentHashMap<>();
    private volatile ComputerUseMode mode = ComputerUseMode.VM_ONLY;

    public DesktopSessionState() {}

    public DesktopSessionState(String display, ComputerUseMode mode) {
        setDisplay(display);
        if (mode != null) {
            this.mode = mode;
        }
    }

    public BufferedImage getLastRawImage() {
        return lastRawImage;
    }

    public void setLastRawImage(BufferedImage lastRawImage) {
        this.lastRawImage = lastRawImage;
    }

    public String getLastFrameBase64() {
        return lastFrameBase64 != null ? lastFrameBase64 : "";
    }

    public void setLastFrameBase64(String lastFrameBase64) {
        this.lastFrameBase64 = lastFrameBase64 != null ? lastFrameBase64 : "";
    }

    public String getLastScreenshotPath() {
        return lastScreenshotPath != null ? lastScreenshotPath : "";
    }

    public void setLastScreenshotPath(String lastScreenshotPath) {
        this.lastScreenshotPath = lastScreenshotPath != null ? lastScreenshotPath : "";
    }

    public String getLastAction() {
        return lastAction != null ? lastAction : "idle";
    }

    public void setLastAction(String lastAction) {
        this.lastAction = lastAction != null ? lastAction : "idle";
    }

    public double getLastDiffPercent() {
        return lastDiffPercent;
    }

    public void setLastDiffPercent(double lastDiffPercent) {
        this.lastDiffPercent = lastDiffPercent;
    }

    public long getLastUpdatedEpochMs() {
        return lastUpdatedEpochMs;
    }

    public void setLastUpdatedEpochMs(long lastUpdatedEpochMs) {
        this.lastUpdatedEpochMs = lastUpdatedEpochMs;
    }

    public int getScreenWidth() {
        return screenWidth > 0 ? screenWidth : DEFAULT_WIDTH;
    }

    public void setScreenWidth(int screenWidth) {
        if (screenWidth > 0) {
            this.screenWidth = screenWidth;
        }
    }

    public int getScreenHeight() {
        return screenHeight > 0 ? screenHeight : DEFAULT_HEIGHT;
    }

    public void setScreenHeight(int screenHeight) {
        if (screenHeight > 0) {
            this.screenHeight = screenHeight;
        }
    }

    public String getDisplay() {
        return X11CommandBuilder.sanitizeDisplay(display);
    }

    public void setDisplay(String display) {
        this.display = X11CommandBuilder.sanitizeDisplay(display);
    }

    public Map<Integer, UiElementNode> getLastDesktopUiElements() {
        return Collections.unmodifiableMap(lastDesktopUiElements);
    }

    public UiElementNode getUiElement(int elementId) {
        return lastDesktopUiElements.get(elementId);
    }

    public void replaceUiElements(List<UiElementNode> elements) {
        lastDesktopUiElements.clear();
        if (elements != null) {
            for (UiElementNode node : elements) {
                if (node != null) {
                    lastDesktopUiElements.put(node.id(), node);
                }
            }
        }
    }

    public ComputerUseMode getMode() {
        return mode != null ? mode : ComputerUseMode.VM_ONLY;
    }

    public void setMode(ComputerUseMode mode) {
        if (mode != null) {
            this.mode = mode;
        }
    }

    public synchronized void updateFrame(String base64, String screenshotPath, String action) {
        if (base64 != null) {
            this.lastFrameBase64 = base64;
        }
        if (screenshotPath != null) {
            this.lastScreenshotPath = screenshotPath;
        }
        if (action != null) {
            this.lastAction = action;
        }
        this.lastUpdatedEpochMs = System.currentTimeMillis();
    }
}
