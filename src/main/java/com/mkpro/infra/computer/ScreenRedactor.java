package com.mkpro.infra.computer;

import java.awt.*;
import java.awt.image.BufferedImage;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Redacts sensitive information from Computer Use overlays, audit logs, and screenshots
 * before images or action summaries are persisted or sent to LLMs.
 */
public final class ScreenRedactor {

    private static final List<String> SENSITIVE_TITLE_KEYWORDS = List.of(
            "1password",
            "bitwarden",
            "keepass",
            "lastpass",
            "keychain",
            "credential",
            "sign in",
            "password",
            "bank",
            "authenticator",
            ".env"
    );

    private ScreenRedactor() {}

    /**
     * Produces a safe overlay/log label for typed text.
     * When {@code secret == true}, NEVER reveals any characters of {@code text},
     * logging {@code type(<N> chars)} instead.
     */
    public static String sanitizeTypeLabel(String text, boolean pressEnter, boolean secret) {
        String safeText = text != null ? text : "";
        if (secret) {
            return "type(" + safeText.length() + " chars)" + (pressEnter ? "+Enter" : "");
        }
        String sanitized = safeText.replace('\r', ' ').replace('\n', ' ');
        String preview = sanitized.length() > 20 ? sanitized.substring(0, 20) + "..." : sanitized;
        return "type(\"" + preview + "\"" + (pressEnter ? "+Enter" : "") + ")";
    }

    /**
     * Returns true if the given window title matches any sensitive credential/financial/secret pattern.
     */
    public static boolean isSensitiveWindowTitle(String title) {
        if (title == null || title.isBlank()) {
            return false;
        }
        String lower = title.toLowerCase(Locale.ROOT);
        for (String keyword : SENSITIVE_TITLE_KEYWORDS) {
            if (lower.contains(keyword)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Finds bounding rectangles of all non-minimized windows whose titles match sensitive keywords
     * and masks them on a copy of {@code image} with a solid black rectangle + {@code [REDACTED]} label.
     * If no windows match, returns the original image unchanged.
     */
    public static BufferedImage redactSensitiveWindows(BufferedImage image, List<WindowInfo> windows) {
        if (image == null || windows == null || windows.isEmpty()) {
            return image;
        }
        List<Rectangle> sensitiveRects = new ArrayList<>();
        for (WindowInfo win : windows) {
            if (win == null || win.minimized()) continue;
            if (win.width() <= 0 || win.height() <= 0) continue;
            if (isSensitiveWindowTitle(win.title()) || isSensitiveWindowTitle(win.appName())) {
                sensitiveRects.add(new Rectangle(win.x(), win.y(), win.width(), win.height()));
            }
        }
        if (sensitiveRects.isEmpty()) {
            return image;
        }
        return redactRectangles(image, sensitiveRects);
    }

    /**
     * Paints a solid black box + high-contrast {@code [REDACTED]} label over each rectangle
     * on a copy of {@code src}.
     */
    public static BufferedImage redactRectangles(BufferedImage src, List<Rectangle> rectangles) {
        if (src == null || rectangles == null || rectangles.isEmpty()) {
            return src;
        }
        int w = src.getWidth();
        int h = src.getHeight();
        BufferedImage copy = new BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = copy.createGraphics();
        try {
            g.drawImage(src, 0, 0, null);
            g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            Font font = new Font(Font.MONOSPACED, Font.BOLD, 16);
            g.setFont(font);
            FontMetrics fm = g.getFontMetrics();
            String tag = "[REDACTED]";
            int tagW = fm.stringWidth(tag);
            int tagH = fm.getAscent();

            for (Rectangle rect : rectangles) {
                if (rect == null || rect.width <= 0 || rect.height <= 0) continue;
                int rx = Math.max(0, Math.min(w - 1, rect.x));
                int ry = Math.max(0, Math.min(h - 1, rect.y));
                int rw = Math.min(w - rx, rect.width - Math.max(0, -rect.x));
                int rh = Math.min(h - ry, rect.height - Math.max(0, -rect.y));
                if (rw <= 0 || rh <= 0) continue;

                g.setColor(Color.BLACK);
                g.fillRect(rx, ry, rw, rh);

                g.setColor(new Color(220, 40, 40));
                g.setStroke(new BasicStroke(2.0f));
                g.drawRect(rx, ry, Math.max(1, rw - 1), Math.max(1, rh - 1));

                if (rw >= tagW + 8 && rh >= tagH + 8) {
                    int tx = rx + (rw - tagW) / 2;
                    int ty = ry + (rh + tagH) / 2 - 2;
                    g.setColor(Color.WHITE);
                    g.drawString(tag, tx, ty);
                }
            }
        } finally {
            g.dispose();
        }
        return copy;
    }
}
