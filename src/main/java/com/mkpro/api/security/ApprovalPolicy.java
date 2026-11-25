package com.mkpro.api.security;

import java.util.Locale;

/**
 * Policy governing how headless API turns handle file edit proposals submitted to
 * {@link com.mkpro.events.EditApprovalService}.
 */
public enum ApprovalPolicy {
    /** Automatically approve edit proposals without interactive terminal/web prompts. */
    AUTO_APPROVE,
    /** Reject all write/edit proposals so the API turn remains strictly read-only. */
    READ_ONLY,
    /** Immediately reject edit proposals so write attempts fail fast. */
    FAIL_FAST;

    /**
     * Safely parses a string into an {@link ApprovalPolicy}, falling back to {@code fallback}
     * if the input is null, blank, or unrecognized.
     */
    public static ApprovalPolicy parse(String value, ApprovalPolicy fallback) {
        ApprovalPolicy defaultPolicy = fallback != null ? fallback : AUTO_APPROVE;
        if (value == null || value.isBlank()) {
            return defaultPolicy;
        }
        String normalized = value.trim().toLowerCase(Locale.ROOT).replace('-', '_').replace(' ', '_');
        return switch (normalized) {
            case "auto", "auto_approve", "autoapprove", "approve" -> AUTO_APPROVE;
            case "read", "read_only", "readonly", "ro" -> READ_ONLY;
            case "fail", "fail_fast", "failfast", "deny", "reject" -> FAIL_FAST;
            default -> defaultPolicy;
        };
    }

    /**
     * Safely parses a string into an {@link ApprovalPolicy}, defaulting to {@link #AUTO_APPROVE}.
     */
    public static ApprovalPolicy parse(String value) {
        return parse(value, AUTO_APPROVE);
    }
}
