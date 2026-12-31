package com.mkpro.infra.sandbox;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Immutable health probe snapshot for a managed sandbox.
 */
public record SandboxHealth(
        String sandboxId,
        SandboxType type,
        boolean connected,
        boolean reachable,
        long latencyMs,
        boolean displayReady,
        String message,
        long checkedAtMs
) {
    public SandboxHealth {
        sandboxId = sandboxId != null ? sandboxId : "default";
        type = type != null ? type : SandboxType.SSH_VM;
        message = message != null ? message : "";
    }

    public Map<String, Object> toMap() {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("sandbox_id", sandboxId);
        map.put("type", type.name());
        map.put("connected", connected);
        map.put("reachable", reachable);
        map.put("latency_ms", latencyMs);
        map.put("display_ready", displayReady);
        map.put("message", message);
        map.put("checked_at_ms", checkedAtMs);
        return map;
    }
}
