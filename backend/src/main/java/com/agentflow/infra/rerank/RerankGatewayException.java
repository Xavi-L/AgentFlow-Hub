package com.agentflow.infra.rerank;

/** Stable, sanitized rerank failure without leaking endpoint URLs, credentials, or provider bodies. */
public final class RerankGatewayException extends RuntimeException {
    public RerankGatewayException(String message) {
        super(message);
    }

    public String errorCode() {
        return "RERANK_PROVIDER_FAILED";
    }
}
