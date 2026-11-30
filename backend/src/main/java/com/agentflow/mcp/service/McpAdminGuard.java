package com.agentflow.mcp.service;

import com.agentflow.common.error.BusinessException;
import com.agentflow.common.error.ErrorCode;
import com.agentflow.user.security.AuthenticatedUser;

/**
 * Service-layer RBAC and identifier guard for the ADMIN-only MCP management surface. The web
 * security layer already rejects unauthenticated callers; this guard is the mandatory second
 * check so a misconfigured path rule cannot silently expose MCP administration.
 */
public final class McpAdminGuard {

    private static final String ADMIN_ROLE = "ADMIN";

    private McpAdminGuard() {
    }

    public static void requireAdmin(AuthenticatedUser currentUser) {
        if (currentUser == null || !ADMIN_ROLE.equals(currentUser.role())) {
            throw new BusinessException(ErrorCode.AUTH_ACCESS_DENIED);
        }
    }

    public static void requirePositiveId(Long id, String name) {
        if (id == null || id <= 0) {
            throw new BusinessException(
                    ErrorCode.COMMON_PARAM_INVALID,
                    name + " must be a positive integer"
            );
        }
    }
}
