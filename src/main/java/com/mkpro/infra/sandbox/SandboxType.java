package com.mkpro.infra.sandbox;

import java.util.Locale;

/**
 * Supported sandbox runtime types for Multi-Sandbox Fleet Management.
 */
public enum SandboxType {
    SSH_VM,
    DOCKER,
    LOCAL;

    /**
     * Parses a sandbox type string case-insensitively. Defaults to {@link #SSH_VM} when null/blank or unrecognized.
     */
    public static SandboxType parse(String value) {
        return parse(value, SSH_VM);
    }

    /**
     * Parses a sandbox type string case-insensitively with an explicit fallback.
     */
    public static SandboxType parse(String value, SandboxType fallback) {
        SandboxType def = fallback != null ? fallback : SSH_VM;
        if (value == null || value.isBlank()) {
            return def;
        }
        String norm = value.trim().toLowerCase(Locale.ROOT).replace('-', '_').replace(' ', '_');
        return switch (norm) {
            case "ssh", "ssh_vm", "sshvm", "vm", "ssh_x11" -> SSH_VM;
            case "docker", "container", "docker_x11", "docker_vm" -> DOCKER;
            case "local", "host", "localhost" -> LOCAL;
            default -> {
                try {
                    yield SandboxType.valueOf(norm.toUpperCase(Locale.ROOT));
                } catch (IllegalArgumentException e) {
                    yield def;
                }
            }
        };
    }
}
