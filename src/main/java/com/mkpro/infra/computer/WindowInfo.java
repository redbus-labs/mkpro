package com.mkpro.infra.computer;

/**
 * Immutable metadata describing a visible desktop window.
 */
public record WindowInfo(
        String id,
        String title,
        String appName,
        int x,
        int y,
        int width,
        int height,
        boolean focused,
        boolean minimized
) {}
