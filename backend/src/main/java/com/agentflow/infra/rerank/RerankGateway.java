package com.agentflow.infra.rerank;

/** Narrow optional boundary for cross-encoder reranking of bounded Top-M fused candidates. */
public interface RerankGateway {
    /** True only when deployment has explicitly enabled and configured a rerank provider. */
    boolean isConfigured();

    /** Configured model label for Trace observability, or null when unconfigured. */
    String modelName();

    /** Reranks bounded candidates; fails closed with RerankGatewayException on any error. */
    RerankResult rerank(RerankRequest request);
}
