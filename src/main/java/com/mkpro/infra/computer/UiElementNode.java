package com.mkpro.infra.computer;

/**
 * Immutable node representing an accessible desktop UI control discovered via
 * OS accessibility APIs (e.g. Windows UIAutomation) for Desktop Set-of-Mark interaction.
 */
public record UiElementNode(
        int id,
        String name,
        String controlType,
        String automationId,
        int x,
        int y,
        int width,
        int height,
        int normX,
        int normY,
        int normWidth,
        int normHeight,
        boolean enabled
) {
    /**
     * Normalized [0..1000] center X coordinate of this UI control.
     */
    public int centerNormX() {
        return Math.max(0, Math.min(1000, normX + normWidth / 2));
    }

    /**
     * Normalized [0..1000] center Y coordinate of this UI control.
     */
    public int centerNormY() {
        return Math.max(0, Math.min(1000, normY + normHeight / 2));
    }
}
