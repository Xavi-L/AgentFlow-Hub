package com.agentflow.mcp.controller;

import com.agentflow.common.api.ApiResponse;
import com.agentflow.mcp.dto.McpToolView;
import com.agentflow.mcp.service.McpToolGovernanceService;
import com.agentflow.user.security.AuthenticatedUser;
import java.util.Objects;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** ADMIN-only review endpoints for synchronized MCP tools. */
@RestController
@RequestMapping("${agentflow.api.prefix}/tools")
public class McpToolAdminController {

    private final McpToolGovernanceService mcpToolGovernanceService;

    public McpToolAdminController(McpToolGovernanceService mcpToolGovernanceService) {
        this.mcpToolGovernanceService = Objects.requireNonNull(
                mcpToolGovernanceService,
                "mcpToolGovernanceService must not be null"
        );
    }

    @PostMapping("/{toolId}/enable")
    public ApiResponse<McpToolView> enable(
            @AuthenticationPrincipal AuthenticatedUser currentUser,
            @PathVariable Long toolId
    ) {
        return ApiResponse.success(
                "MCP tool enabled",
                mcpToolGovernanceService.enableMcpTool(currentUser, toolId)
        );
    }

    @PostMapping("/{toolId}/disable")
    public ApiResponse<McpToolView> disable(
            @AuthenticationPrincipal AuthenticatedUser currentUser,
            @PathVariable Long toolId
    ) {
        return ApiResponse.success(
                "MCP tool disabled",
                mcpToolGovernanceService.disableMcpTool(currentUser, toolId)
        );
    }

    @PostMapping("/{toolId}/accept-drift")
    public ApiResponse<McpToolView> acceptDrift(
            @AuthenticationPrincipal AuthenticatedUser currentUser,
            @PathVariable Long toolId
    ) {
        return ApiResponse.success(
                "MCP tool drift accepted",
                mcpToolGovernanceService.acceptDrift(currentUser, toolId)
        );
    }
}
