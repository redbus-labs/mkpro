package com.mkpro.api.model;

import java.util.Collections;
import java.util.List;

/**
 * Protocol-neutral canonical DTOs shared between HTTP protocol adapters (OpenAI, Anthropic)
 * and the mkPro API turn execution engine.
 */
public final class CanonicalDtos {

    private CanonicalDtos() {}

    public enum Protocol {
        OPENAI_CHAT,
        OPENAI_RESPONSES,
        ANTHROPIC_MESSAGES
    }

    /**
     * Inline binary media payload (image, audio, etc.) decoded from a request.
     */
    public record MediaBlob(
            String mimeType,
            byte[] data,
            String filename
    ) {
        public MediaBlob(String mimeType, byte[] data) {
            this(mimeType, data, null);
        }
    }

    /**
     * Tool call item carried inside an assistant message in conversation history.
     */
    public record ToolCallItem(
            String id,
            String name,
            String argumentsJson
    ) {}

    /**
     * Normalized conversation message across OpenAI &amp; Anthropic wire formats.
     */
    public record CanonicalMessage(
            String role,
            String text,
            List<MediaBlob> mediaBlobs,
            List<ToolCallItem> toolCalls,
            String toolCallId,
            String toolName
    ) {
        public CanonicalMessage {
            role = role != null ? role : "user";
            text = text != null ? text : "";
            mediaBlobs = mediaBlobs != null ? List.copyOf(mediaBlobs) : Collections.emptyList();
            toolCalls = toolCalls != null ? List.copyOf(toolCalls) : Collections.emptyList();
        }

        public static CanonicalMessage ofText(String role, String text) {
            return new CanonicalMessage(role, text, Collections.emptyList(), Collections.emptyList(), null, null);
        }
    }

    /**
     * Client-declared tool definition passed in the API request.
     */
    public record ClientToolDefinition(
            String name,
            String description,
            String parametersJson
    ) {}

    /**
     * Protocol-neutral turn execution request.
     */
    public record CanonicalTurnRequest(
            Protocol protocol,
            String requestId,
            String requestedModel,
            String systemPrompt,
            List<CanonicalMessage> messages,
            List<ClientToolDefinition> tools,
            boolean stream,
            boolean includeUsage,
            Integer maxTokens,
            Double temperature,
            String sessionIdHeader,
            String previousResponseId,
            String explicitModeHeader,
            Boolean fastPathHint
    ) {
        public CanonicalTurnRequest {
            protocol = protocol != null ? protocol : Protocol.OPENAI_CHAT;
            messages = messages != null ? List.copyOf(messages) : Collections.emptyList();
            tools = tools != null ? List.copyOf(tools) : Collections.emptyList();
        }

        public static Builder builder() {
            return new Builder();
        }

        public static final class Builder {
            private Protocol protocol = Protocol.OPENAI_CHAT;
            private String requestId;
            private String requestedModel = "mkpro-auto";
            private String systemPrompt;
            private List<CanonicalMessage> messages = Collections.emptyList();
            private List<ClientToolDefinition> tools = Collections.emptyList();
            private boolean stream;
            private boolean includeUsage;
            private Integer maxTokens;
            private Double temperature;
            private String sessionIdHeader;
            private String previousResponseId;
            private String explicitModeHeader;
            private Boolean fastPathHint;

            public Builder protocol(Protocol protocol) { this.protocol = protocol; return this; }
            public Builder requestId(String requestId) { this.requestId = requestId; return this; }
            public Builder requestedModel(String requestedModel) { this.requestedModel = requestedModel; return this; }
            public Builder systemPrompt(String systemPrompt) { this.systemPrompt = systemPrompt; return this; }
            public Builder messages(List<CanonicalMessage> messages) { this.messages = messages; return this; }
            public Builder tools(List<ClientToolDefinition> tools) { this.tools = tools; return this; }
            public Builder stream(boolean stream) { this.stream = stream; return this; }
            public Builder includeUsage(boolean includeUsage) { this.includeUsage = includeUsage; return this; }
            public Builder maxTokens(Integer maxTokens) { this.maxTokens = maxTokens; return this; }
            public Builder temperature(Double temperature) { this.temperature = temperature; return this; }
            public Builder sessionIdHeader(String sessionIdHeader) { this.sessionIdHeader = sessionIdHeader; return this; }
            public Builder previousResponseId(String previousResponseId) { this.previousResponseId = previousResponseId; return this; }
            public Builder explicitModeHeader(String explicitModeHeader) { this.explicitModeHeader = explicitModeHeader; return this; }
            public Builder fastPathHint(Boolean fastPathHint) { this.fastPathHint = fastPathHint; return this; }

            public CanonicalTurnRequest build() {
                return new CanonicalTurnRequest(
                        protocol, requestId, requestedModel, systemPrompt,
                        messages, tools, stream, includeUsage,
                        maxTokens, temperature, sessionIdHeader,
                        previousResponseId, explicitModeHeader, fastPathHint);
            }
        }
    }

    /**
     * Rolled-up token usage across Coordinator + delegated sub-agents for a turn.
     */
    public record UsageRollup(
            long promptTokens,
            long completionTokens,
            long totalTokens
    ) {
        public static final UsageRollup ZERO = new UsageRollup(0, 0, 0);
    }

    /**
     * Tool call yielded back to an external API client (used in hybrid passthrough mode).
     */
    public record ToolCallYield(
            String id,
            String name,
            String argumentsJson
    ) {}

    /**
     * Streamed lifecycle and content event emitted by {@link com.mkpro.api.engine.ApiTurnExecutor}.
     */
    public record TurnStreamEvent(
            Type type,
            String text,
            String agent,
            String model,
            ToolCallYield toolCall,
            UsageRollup usage,
            String finishReason,
            String errorCode,
            String errorMessage
    ) {
        public enum Type {
            TURN_START,
            REASONING_DELTA,
            CONTENT_DELTA,
            TOOL_CALL_YIELD,
            USAGE,
            COMPLETED,
            ERROR
        }

        public static TurnStreamEvent turnStart(String agent, String model) {
            return new TurnStreamEvent(Type.TURN_START, null, agent, model, null, null, null, null, null);
        }

        public static TurnStreamEvent reasoningDelta(String text) {
            return new TurnStreamEvent(Type.REASONING_DELTA, text, null, null, null, null, null, null, null);
        }

        public static TurnStreamEvent contentDelta(String text) {
            return new TurnStreamEvent(Type.CONTENT_DELTA, text, null, null, null, null, null, null, null);
        }

        public static TurnStreamEvent toolCallYield(ToolCallYield toolCall) {
            return new TurnStreamEvent(Type.TOOL_CALL_YIELD, null, null, null, toolCall, null, null, null, null);
        }

        public static TurnStreamEvent usage(UsageRollup usage) {
            return new TurnStreamEvent(Type.USAGE, null, null, null, null, usage, null, null, null);
        }

        public static TurnStreamEvent completed(String finishReason, UsageRollup usage) {
            return new TurnStreamEvent(Type.COMPLETED, null, null, null, null, usage, finishReason, null, null);
        }

        public static TurnStreamEvent error(String errorCode, String errorMessage) {
            return new TurnStreamEvent(Type.ERROR, null, null, null, null, null, null, errorCode, errorMessage);
        }
    }
}
