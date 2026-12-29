package com.mkpro.infra.computer;

import java.util.Locale;

/**
 * Execution safety mode for Computer Use automation.
 *
 * <ul>
 *   <li>{@link #VM_ONLY} (default): Strictly executes on isolated VM (SSH X11) or Docker X11 container.
 *       NEVER silently falls back to controlling the local host desktop.</li>
 *   <li>{@link #LOCAL_SUPERVISED}: Local host desktop control permitted only with explicit fail-closed
 *       human approval for every mutating action.</li>
 *   <li>{@link #LOCAL_AUTONOMOUS}: Explicit opt-in autonomous local host control with optional TTL
 *       expiration and GUI application allowlist enforcement.</li>
 * </ul>
 */
public enum ComputerUseMode {
    VM_ONLY,
    LOCAL_SUPERVISED,
    LOCAL_AUTONOMOUS;

    public boolean isLocal() {
        return this == LOCAL_SUPERVISED || this == LOCAL_AUTONOMOUS;
    }

    public boolean requiresApproval() {
        return this == LOCAL_SUPERVISED;
    }

    public static ComputerUseMode parse(String value) {
        return parse(value, VM_ONLY);
    }

    public static ComputerUseMode parse(String value, ComputerUseMode fallback) {
        ComputerUseMode def = fallback != null ? fallback : VM_ONLY;
        if (value == null || value.isBlank()) {
            return def;
        }
        String norm = value.trim().toLowerCase(Locale.ROOT).replace('-', '_').replace(' ', '_');
        return switch (norm) {
            case "vm", "vm_only", "vmonly", "ssh", "docker", "sandbox" -> VM_ONLY;
            case "local", "local_supervised", "localsupervised", "supervised" -> LOCAL_SUPERVISED;
            case "local_autonomous", "localautonomous", "autonomous", "auto" -> LOCAL_AUTONOMOUS;
            default -> def;
        };
    }
}
