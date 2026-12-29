package com.mkpro.infra.computer.macro;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Immutable, Jackson-serializable representation of a recorded Computer Use macro.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record ComputerMacro(
        @JsonProperty("name") String name,
        @JsonProperty("description") String description,
        @JsonProperty("createdAt") String createdAt,
        @JsonProperty("steps") List<MacroStep> steps
) {
    @JsonCreator
    public ComputerMacro {
        name = (name != null && !name.isBlank()) ? name.trim() : "untitled_macro";
        description = description != null ? description.trim() : "";
        createdAt = (createdAt != null && !createdAt.isBlank()) ? createdAt : Instant.now().toString();
        steps = steps != null ? List.copyOf(steps) : Collections.emptyList();
    }

    /**
     * Single recorded GUI action step with parameter map and relative delay in milliseconds.
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record MacroStep(
            @JsonProperty("action") String action,
            @JsonProperty("params") Map<String, Object> params,
            @JsonProperty("delayMs") long delayMs
    ) {
        @JsonCreator
        public MacroStep {
            action = (action != null && !action.isBlank()) ? action.trim().toLowerCase() : "wait";
            if (params == null || params.isEmpty()) {
                params = Collections.emptyMap();
            } else {
                Map<String, Object> copy = new LinkedHashMap<>(params);
                params = Collections.unmodifiableMap(copy);
            }
            delayMs = Math.max(0L, delayMs);
        }
    }
}
