package com.mkpro.events;

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

/**
 * A typed event emitted by mkpro components (routing, maker, streaming, etc).
 * Consumed by sinks (terminal, websocket, SSE, logging).
 */
public class MkProEvent {

    public enum Type {
        ROUTING_DECISION,    // Markov fast-route success
        ROUTING_BELOW,       // Markov below threshold, using Coordinator
        ROUTING_INACTIVE,    // Markov not enough observations
        ROUTING_KEYWORDS,    // YAML routing_keywords direct match
        MAKER_THOUGHT,       // Maker reasoning (CONTINUE/RETRY/ESCALATE/COMPLETE)
        MAKER_GOAL,          // New goal created
        MAKER_COMPLETE,      // Goal completed
        STREAM_START,        // Agent starts responding
        STREAM_CHUNK,        // Text chunk
        STREAM_TOOL_CHUNK,   // Tool execution chunk
        STREAM_ERROR,        // Live stream error
        STREAM_END,          // Response complete
        DELEGATION,          // Coordinator delegated to agent
        STEP_START,          // Step execution started
        STEP_COMPLETE,       // Step execution completed
        SYSTEM,              // System messages
        GOAL_UPDATE,         // Goal status changed
        KNOWLEDGE_UPDATE,    // Scheduler refreshed a topic
        EDIT_PROPOSAL,       // File edit awaiting approval (carries EditProposal)
        EDIT_APPROVED,       // Edit was approved
        EDIT_REJECTED,       // Edit was rejected
        COMPUTER_ACTION_PROPOSAL, // Local computer action awaiting explicit approval
        COMPUTER_ACTION_APPROVED, // Computer action approved
        COMPUTER_ACTION_REJECTED, // Computer action rejected or timed out
        COMPUTER_FRAME,           // New captured desktop/browser frame metadata
        COMPUTER_CONTROL_STATE    // Kill-switch / pause / mode control state transition
    }

    private final Type type;
    private final Map<String, String> data;
    private final long timestamp;
    private EditProposal editProposal; // Only set for EDIT_PROPOSAL events

    public MkProEvent(Type type, Map<String, String> data) {
        this.type = type;
        this.data = data != null ? data : Collections.emptyMap();
        this.timestamp = System.currentTimeMillis();
    }

    public Type getType() { return type; }
    public Map<String, String> getData() { return data; }
    public long getTimestamp() { return timestamp; }
    public EditProposal getEditProposal() { return editProposal; }

    public String get(String key) {
        return data.getOrDefault(key, "");
    }

    public String get(String key, String defaultValue) {
        return data.getOrDefault(key, defaultValue);
    }

    // Convenience factory methods
    public static MkProEvent routing(String agent, String confidence, String category) {
        return new MkProEvent(Type.ROUTING_DECISION, Map.of(
            "agent", agent, "confidence", confidence, "category", category));
    }

    public static MkProEvent routingBelow(String agent, String confidence) {
        return new MkProEvent(Type.ROUTING_BELOW, Map.of(
            "agent", agent, "confidence", confidence));
    }

    public static MkProEvent routingInactive(String observations) {
        return new MkProEvent(Type.ROUTING_INACTIVE, Map.of("observations", observations));
    }

    public static MkProEvent routingKeywords(String agent) {
        return new MkProEvent(Type.ROUTING_KEYWORDS, Map.of("agent", agent));
    }

    public static MkProEvent makerThought(String action, String reason) {
        return new MkProEvent(Type.MAKER_THOUGHT, Map.of(
            "action", action, "reason", reason));
    }

    public static MkProEvent makerGoal(String goal) {
        return new MkProEvent(Type.MAKER_GOAL, Map.of("goal", goal));
    }

    public static MkProEvent makerComplete(String goal) {
        return new MkProEvent(Type.MAKER_COMPLETE, Map.of("goal", goal));
    }

    public static MkProEvent system(String message) {
        return new MkProEvent(Type.SYSTEM, Map.of("message", message));
    }

    public static MkProEvent streamStart(String agent, String model) {
        return new MkProEvent(Type.STREAM_START, Map.of("agent", agent, "model", model != null ? model : ""));
    }

    public static MkProEvent streamChunk(String text) {
        return new MkProEvent(Type.STREAM_CHUNK, Map.of("text", text));
    }

    public static MkProEvent streamToolChunk(String sessionId, String agentName, String toolName, String jsonDelta) {
        Map<String, String> map = new HashMap<>();
        map.put("sessionId", sessionId != null ? sessionId : "");
        map.put("agent", agentName != null ? agentName : "");
        map.put("toolName", toolName != null ? toolName : "");
        map.put("jsonDelta", jsonDelta != null ? jsonDelta : "");
        return new MkProEvent(Type.STREAM_TOOL_CHUNK, Collections.unmodifiableMap(map));
    }

    public static MkProEvent streamError(String sessionId, String agentName, String errorMessage) {
        Map<String, String> map = new HashMap<>();
        map.put("sessionId", sessionId != null ? sessionId : "");
        map.put("agent", agentName != null ? agentName : "");
        map.put("error", errorMessage != null ? errorMessage : "");
        map.put("errorMessage", errorMessage != null ? errorMessage : "");
        return new MkProEvent(Type.STREAM_ERROR, Collections.unmodifiableMap(map));
    }

    public static MkProEvent streamEnd() {
        return new MkProEvent(Type.STREAM_END, Map.of());
    }

    public static MkProEvent delegation(String agent) {
        return delegation(agent, "", "active", "");
    }

    public static MkProEvent delegation(String agent, String reason, String status) {
        return delegation(agent, reason, status, "");
    }

    public static MkProEvent delegation(String agent, String reason, String status, String stepId) {
        return delegation(agent, reason, status, stepId, "");
    }

    public static MkProEvent delegation(String agent, String reason, String status, String stepId, String title) {
        Map<String, String> map = new HashMap<>();
        map.put("agent", agent != null ? agent : "");
        map.put("reason", reason != null ? reason : "");
        map.put("status", status != null ? status : "active");
        map.put("stepId", stepId != null ? stepId : "");
        if (title != null && !title.isEmpty()) {
            map.put("title", title);
        }
        return new MkProEvent(Type.DELEGATION, Collections.unmodifiableMap(map));
    }

    public static MkProEvent stepStart(String stepId, String title, String agent) {
        return stepStart(stepId, title, agent, "");
    }

    public static MkProEvent stepStart(String stepId, String title, String agent, String description) {
        Map<String, String> map = new HashMap<>();
        map.put("stepId", stepId != null ? stepId : "");
        map.put("title", title != null ? title : "");
        map.put("agent", agent != null ? agent : "");
        if (description != null && !description.isEmpty()) {
            map.put("description", description);
        }
        return new MkProEvent(Type.STEP_START, Collections.unmodifiableMap(map));
    }

    public static MkProEvent stepComplete(String stepId, String title, String status) {
        return stepComplete(stepId, title, status, "");
    }

    public static MkProEvent stepComplete(String stepId, String title, String status, String result) {
        Map<String, String> map = new HashMap<>();
        map.put("stepId", stepId != null ? stepId : "");
        map.put("title", title != null ? title : "");
        map.put("status", status != null ? status : "completed");
        if (result != null && !result.isEmpty()) {
            map.put("result", result);
        }
        return new MkProEvent(Type.STEP_COMPLETE, Collections.unmodifiableMap(map));
    }

    public static MkProEvent editProposal(EditProposal proposal) {
        MkProEvent event = new MkProEvent(Type.EDIT_PROPOSAL, Map.of(
            "id", proposal.getId(), "path", proposal.getFilePath()));
        event.editProposal = proposal;
        return event;
    }

    public static MkProEvent editApproved(String proposalId, String path) {
        return new MkProEvent(Type.EDIT_APPROVED, Map.of("id", proposalId, "path", path));
    }

    public static MkProEvent editRejected(String proposalId, String path) {
        return new MkProEvent(Type.EDIT_REJECTED, Map.of("id", proposalId, "path", path));
    }

    public static MkProEvent computerActionProposal(String id, String mode, String backend, String action, String target) {
        Map<String, String> map = new HashMap<>();
        map.put("id", id != null ? id : "");
        map.put("mode", mode != null ? mode : "");
        map.put("backend", backend != null ? backend : "");
        map.put("action", action != null ? action : "");
        map.put("target", target != null ? target : "");
        return new MkProEvent(Type.COMPUTER_ACTION_PROPOSAL, Collections.unmodifiableMap(map));
    }

    public static MkProEvent computerActionApproved(String id, String action) {
        Map<String, String> map = new HashMap<>();
        map.put("id", id != null ? id : "");
        map.put("action", action != null ? action : "");
        return new MkProEvent(Type.COMPUTER_ACTION_APPROVED, Collections.unmodifiableMap(map));
    }

    public static MkProEvent computerActionRejected(String id, String action, String reason) {
        Map<String, String> map = new HashMap<>();
        map.put("id", id != null ? id : "");
        map.put("action", action != null ? action : "");
        map.put("reason", reason != null ? reason : "");
        return new MkProEvent(Type.COMPUTER_ACTION_REJECTED, Collections.unmodifiableMap(map));
    }

    public static MkProEvent computerFrame(String mode, String backend, String screenshotPath, String action,
                                           int width, int height, double diffPercent) {
        return computerFrame(null, mode, backend, screenshotPath, action, width, height, diffPercent);
    }

    public static MkProEvent computerFrame(String sandboxId, String mode, String backend, String screenshotPath,
                                           String action, int width, int height, double diffPercent) {
        Map<String, String> map = new HashMap<>();
        String sid = (sandboxId != null && !sandboxId.isBlank()) ? sandboxId.trim() : "default";
        map.put("sandboxId", sid);
        map.put("sandbox_id", sid);
        map.put("mode", mode != null ? mode : "");
        map.put("backend", backend != null ? backend : "");
        map.put("screenshotPath", screenshotPath != null ? screenshotPath : "");
        map.put("action", action != null ? action : "");
        map.put("width", String.valueOf(width));
        map.put("height", String.valueOf(height));
        map.put("diffPercent", String.format(java.util.Locale.ROOT, "%.2f", diffPercent));
        return new MkProEvent(Type.COMPUTER_FRAME, Collections.unmodifiableMap(map));
    }

    public static MkProEvent computerControlState(String state, String reason) {
        Map<String, String> map = new HashMap<>();
        map.put("state", state != null ? state : "");
        map.put("reason", reason != null ? reason : "");
        return new MkProEvent(Type.COMPUTER_CONTROL_STATE, Collections.unmodifiableMap(map));
    }
}