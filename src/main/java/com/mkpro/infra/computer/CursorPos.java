package com.mkpro.infra.computer;

/**
 * Immutable mouse cursor position in both pixel and normalized [0..1000] coordinates.
 */
public record CursorPos(
        int x,
        int y,
        int normX,
        int normY
) {}
