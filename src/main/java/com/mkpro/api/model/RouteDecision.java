package com.mkpro.api.model;

import com.mkpro.api.ApiGatewayConfig;

/**
 * Outcome of {@link VirtualModelRouter#route} describing which execution path,
 * agent target, and gateway mode should handle an incoming API request.
 */
public record RouteDecision(
        TargetKind targetKind,
        String targetAgent,
        ApiGatewayConfig.GatewayMode executionMode,
        String resolvedModelId,
        String reason
) {
    public enum TargetKind {
        /** Full mkPro Coordinator multi-agent orchestrator. */
        COORDINATOR,
        /** Direct dispatch to a specific specialist sub-agent (e.g. mkpro-coder). */
        SPECIALIST,
        /** Direct single-shot BaseLlm invocation bypassing sub-agent orchestration overhead. */
        FAST_UTILITY,
        /** Hybrid client-tool pass-through yielding client-declared tool calls back to the caller. */
        HYBRID_PASSTHROUGH
    }
}
