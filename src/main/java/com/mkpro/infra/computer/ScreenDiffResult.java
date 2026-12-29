package com.mkpro.infra.computer;

/**
 * Result of comparing two desktop frames to detect visual state transitions.
 */
public record ScreenDiffResult(
        double diffPercent,
        int changedPixels,
        int totalPixels,
        int minX,
        int minY,
        int maxX,
        int maxY
) {
    public boolean hasChange() {
        return changedPixels > 0;
    }

    public static ScreenDiffResult empty() {
        return new ScreenDiffResult(0.0, 0, 0, -1, -1, -1, -1);
    }
}
