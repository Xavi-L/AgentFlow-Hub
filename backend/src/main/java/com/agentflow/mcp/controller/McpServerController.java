package com.agentflow.mcp.controller;

import com.agentflow.common.api.ApiResponse;
import com.agentflow.common.api.PageRequest;
import com.agentflow.common.api.PageResult;
import com.agentflow.mcp.dto.CreateMcpServerRequest;
import com.agentflow.mcp.dto.McpServerView;
import com.agentflow.mcp.dto.McpSyncResult;
import com.agentflow.mcp.dto.McpToolView;
import com.agentflow.mcp.dto.UpdateMcpServerRequest;
import com.agentflow.mcp.service.McpServerService;
import com.agentflow.mcp.service.McpToolGovernanceService;
import com.agentflow.mcp.service.McpToolSyncService;
import com.agentflow.user.security.AuthenticatedUser;
import jakarta.validation.Valid;
import java.util.List;
import java.util.Objects;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** ADMIN-only HTTP boundary for controlled MCP server management and synchronization. */
@RestController
@RequestMapping("${agentflow.api.prefix}/mcp-servers")
public class McpServerController {

    private final McpServerService mcpServerService;
    private final McpToolSyncService mcpToolSyncService;
    private final McpToolGovernanceService mcpToolGovernanceService;

    public McpServerController(
            McpServerService mcpServerService,
            McpToolSyncService mcpToolSyncService,
            McpToolGovernanceService mcpToolGovernanceService
    ) {
        this.mcpServerService = Objects.requireNonNull(
                mcpServerService,
                "mcpServerService must not be null"
        );
        this.mcpToolSyncService = Objects.requireNonNull(
                mcpToolSyncService,
                "mcpToolSyncService must not be null"
        );
        this.mcpToolGovernanceService = Objects.requireNonNull(
                mcpToolGovernanceService,
                "mcpToolGovernanceService must not be null"
        );
    }

    @GetMapping
    public ApiResponse<PageResult<McpServerView>> list(
            @AuthenticationPrincipal AuthenticatedUser currentUser,
            @ModelAttribute PageRequest pageRequest,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String keyword
    ) {
        return ApiResponse.success(
                "MCP servers retrieved",
                mcpServerService.list(currentUser, pageRequest, status, keyword)
        );
    }

    @PostMapping
    public ResponseEntity<ApiResponse<McpServerView>> register(
            @AuthenticationPrincipal AuthenticatedUser currentUser,
            @Valid @RequestBody CreateMcpServerRequest request
    ) {
        McpServerView server = mcpServerService.register(currentUser, request);
        return ResponseEntity
                .status(HttpStatus.CREATED)
                .body(ApiResponse.success("MCP server registered", server));
    }

    @GetMapping("/{serverId}")
    public ApiResponse<McpServerView> get(
            @AuthenticationPrincipal AuthenticatedUser currentUser,
            @PathVariable Long serverId
    ) {
        return ApiResponse.success(
                "MCP server retrieved",
                mcpServerService.getById(currentUser, serverId)
        );
    }

    @PutMapping("/{serverId}")
    public ApiResponse<McpServerView> update(
            @AuthenticationPrincipal AuthenticatedUser currentUser,
            @PathVariable Long serverId,
            @Valid @RequestBody UpdateMcpServerRequest request
    ) {
        return ApiResponse.success(
                "MCP server updated",
                mcpServerService.update(currentUser, serverId, request)
        );
    }

    @PostMapping("/{serverId}/enable")
    public ApiResponse<McpServerView> enable(
            @AuthenticationPrincipal AuthenticatedUser currentUser,
            @PathVariable Long serverId
    ) {
        return ApiResponse.success(
                "MCP server enabled",
                mcpServerService.enable(currentUser, serverId)
        );
    }

    @PostMapping("/{serverId}/disable")
    public ApiResponse<McpServerView> disable(
            @AuthenticationPrincipal AuthenticatedUser currentUser,
            @PathVariable Long serverId
    ) {
        return ApiResponse.success(
                "MCP server disabled",
                mcpServerService.disable(currentUser, serverId)
        );
    }

    @PostMapping("/{serverId}/sync")
    public ApiResponse<McpSyncResult> sync(
            @AuthenticationPrincipal AuthenticatedUser currentUser,
            @PathVariable Long serverId
    ) {
        return ApiResponse.success(
                "MCP server synchronized",
                mcpToolSyncService.sync(currentUser, serverId)
        );
    }

    @GetMapping("/{serverId}/tools")
    public ApiResponse<List<McpToolView>> listTools(
            @AuthenticationPrincipal AuthenticatedUser currentUser,
            @PathVariable Long serverId
    ) {
        return ApiResponse.success(
                "MCP server tools retrieved",
                mcpToolGovernanceService.listServerTools(currentUser, serverId)
        );
    }
}
