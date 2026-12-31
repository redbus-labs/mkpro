package com.mkpro.events;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.mkpro.infra.computer.ComputerUseKillSwitch;
import com.mkpro.infra.computer.VmDesktopSandbox;
import com.mkpro.web.WebChatServer;

/**
 * WebSocket sink — formats MkProEvents as JSON and broadcasts to connected web clients.
 * Uses the existing WebChatServer broadcast infrastructure.
 */
public class WebSocketSink implements MkProEventListener {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final WebChatServer webChatServer;

    public WebSocketSink(WebChatServer webChatServer) {
        this.webChatServer = webChatServer;
    }

    @Override
    public void onEvent(MkProEvent event) {
        if (webChatServer == null) return;

        switch (event.getType()) {
            case ROUTING_DECISION -> {
                webChatServer.broadcastRouting("Direct-route → " + event.get("agent") +
                    " (" + event.get("confidence") + "% confidence, category: " + event.get("category") + ")");
            }
            case ROUTING_BELOW -> {
                webChatServer.broadcastRouting("Router: " + event.get("agent") +
                    " " + event.get("confidence") + "% — orchestrating via Coordinator");
            }
            case ROUTING_INACTIVE -> {
                webChatServer.broadcastRouting("Markov: inactive (" + event.get("observations") +
                    " obs, need 20+)");
            }
            case ROUTING_KEYWORDS -> {
                webChatServer.broadcastRouting("Fast-route → " + event.get("agent") +
                    " (YAML routing_keywords match)");
            }
            case MAKER_THOUGHT -> {
                webChatServer.broadcastMaker("[Maker] " + event.get("action") + ": " + event.get("reason"));
            }
            case MAKER_GOAL -> {
                webChatServer.broadcastMaker("[Maker] New goal: \"" + event.get("goal") + "\"");
            }
            case MAKER_COMPLETE -> {
                webChatServer.broadcastMaker("[Maker] ✓ Goal completed: \"" + event.get("goal") + "\"");
            }
            case STREAM_START -> {
                webChatServer.broadcastStreamStart(event.get("agent"), event.get("model"));
            }
            case STREAM_CHUNK -> {
                webChatServer.broadcastStreamChunk(event.get("text"));
            }
            case STREAM_TOOL_CHUNK -> {
                webChatServer.broadcastToolChunk(event.get("toolName"), event.get("jsonDelta"));
            }
            case STREAM_ERROR -> {
                webChatServer.broadcastStreamError(event.get("error"));
            }
            case STREAM_END -> {
                webChatServer.broadcastStreamEnd();
            }
            case DELEGATION -> {
                webChatServer.broadcastDelegation(
                    event.get("agent"),
                    event.get("reason"),
                    event.get("status", "active"),
                    event.get("stepId"),
                    event.get("title")
                );
            }
            case STEP_START -> {
                webChatServer.broadcastStepStart(
                    event.get("stepId"),
                    event.get("title"),
                    event.get("agent"),
                    event.get("description")
                );
            }
            case STEP_COMPLETE -> {
                webChatServer.broadcastStepComplete(
                    event.get("stepId"),
                    event.get("title"),
                    event.get("status", "completed"),
                    event.get("result")
                );
            }
            case SYSTEM -> {
                webChatServer.broadcastSystem(event.get("message"));
            }
            case EDIT_PROPOSAL -> {
                EditProposal proposal = event.getEditProposal();
                if (proposal != null) {
                    // Send structured diff to web UI
                    ObjectNode msg = MAPPER.createObjectNode();
                    msg.put("type", "edit_proposal");
                    msg.put("id", proposal.getId());
                    msg.put("path", proposal.getFilePath());
                    msg.put("isNewFile", proposal.isNewFile());

                    ArrayNode diffArray = msg.putArray("diff");
                    for (EditProposal.DiffLine line : proposal.getDiffLines()) {
                        ObjectNode dl = diffArray.addObject();
                        dl.put("type", line.getType().name());
                        dl.put("text", line.getText());
                        dl.put("line", line.getLineNumber());
                    }

                    webChatServer.broadcast(msg);
                }
            }
            case EDIT_APPROVED -> {
                ObjectNode msg = MAPPER.createObjectNode();
                msg.put("type", "edit_approved");
                msg.put("id", event.get("id"));
                msg.put("path", event.get("path"));
                webChatServer.broadcast(msg);
            }
            case EDIT_REJECTED -> {
                ObjectNode msg = MAPPER.createObjectNode();
                msg.put("type", "edit_rejected");
                msg.put("id", event.get("id"));
                msg.put("path", event.get("path"));
                webChatServer.broadcast(msg);
            }
            case COMPUTER_FRAME -> {
                ObjectNode msg = MAPPER.createObjectNode();
                msg.put("type", "computer_frame");
                String sandboxId = event.get("sandboxId");
                if (sandboxId == null || sandboxId.isBlank()) {
                    sandboxId = event.get("sandbox_id");
                }
                if (sandboxId == null || sandboxId.isBlank()) {
                    sandboxId = com.mkpro.infra.sandbox.SandboxManager.getInstance().getActiveSandboxId();
                }
                String frameB64 = "";
                try {
                    String b64 = VmDesktopSandbox.INSTANCE.getLastFrameBase64(sandboxId);
                    if (b64 == null || b64.isEmpty()) {
                        b64 = VmDesktopSandbox.INSTANCE.getLastFrameBase64();
                    }
                    if (b64 != null) frameB64 = b64;
                } catch (Exception ignored) {}
                msg.put("sandbox_id", sandboxId);
                msg.put("frame_base64", frameB64);
                msg.put("action", event.get("action"));
                double diffPct = 0.0;
                try {
                    String dStr = event.get("diffPercent");
                    if (dStr != null && !dStr.isBlank()) diffPct = Double.parseDouble(dStr);
                } catch (NumberFormatException ignored) {}
                msg.put("diff_percent", diffPct);
                msg.put("mode", event.get("mode"));
                msg.put("backend", event.get("backend"));
                msg.put("width", event.get("width"));
                msg.put("height", event.get("height"));
                msg.put("ts", event.getTimestamp());
                webChatServer.broadcast(msg);
            }
            case COMPUTER_CONTROL_STATE -> {
                ObjectNode msg = MAPPER.createObjectNode();
                msg.put("type", "computer_control_state");
                boolean tripped = false;
                boolean paused = false;
                String modeName = "";
                try {
                    ComputerUseKillSwitch ks = VmDesktopSandbox.INSTANCE.getKillSwitch();
                    tripped = ks.isTripped();
                    paused = ks.isPaused();
                    modeName = VmDesktopSandbox.INSTANCE.getComputerUseMode().name();
                } catch (Exception ignored) {}
                msg.put("state", event.get("state"));
                msg.put("tripped", tripped);
                msg.put("paused", paused);
                msg.put("mode", modeName);
                msg.put("reason", event.get("reason"));
                msg.put("ts", event.getTimestamp());
                webChatServer.broadcast(msg);
            }
            case COMPUTER_ACTION_PROPOSAL -> {
                ObjectNode msg = MAPPER.createObjectNode();
                msg.put("type", "computer_action_proposal");
                msg.put("id", event.get("id"));
                msg.put("mode", event.get("mode"));
                msg.put("backend", event.get("backend"));
                msg.put("action", event.get("action"));
                msg.put("target", event.get("target"));
                String target = event.get("target");
                String summary = event.get("action") + (target != null && !target.isBlank() ? "(" + target + ")" : "");
                msg.put("summary", summary);
                msg.put("ts", event.getTimestamp());
                webChatServer.broadcast(msg);
            }
            case COMPUTER_ACTION_APPROVED -> {
                ObjectNode msg = MAPPER.createObjectNode();
                msg.put("type", "computer_action_approved");
                msg.put("id", event.get("id"));
                msg.put("action", event.get("action"));
                msg.put("resolution", "approved");
                msg.put("ts", event.getTimestamp());
                webChatServer.broadcast(msg);
            }
            case COMPUTER_ACTION_REJECTED -> {
                ObjectNode msg = MAPPER.createObjectNode();
                msg.put("type", "computer_action_rejected");
                msg.put("id", event.get("id"));
                msg.put("action", event.get("action"));
                msg.put("reason", event.get("reason"));
                msg.put("resolution", "rejected");
                msg.put("ts", event.getTimestamp());
                webChatServer.broadcast(msg);
            }
            default -> {
                // Not handled by WebSocket sink
            }
        }
    }
}