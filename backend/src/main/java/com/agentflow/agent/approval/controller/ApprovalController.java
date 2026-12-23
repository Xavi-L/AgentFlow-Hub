package com.agentflow.agent.approval.controller;

import com.agentflow.agent.approval.dto.ApprovalDecisionRequest;
import com.agentflow.agent.approval.dto.ApprovalResponse;
import com.agentflow.agent.approval.service.ApprovalService;
import com.agentflow.common.api.ApiResponse;
import com.agentflow.common.api.PageRequest;
import com.agentflow.common.api.PageResult;
import com.agentflow.user.security.AuthenticatedUser;
import java.util.Objects;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Authenticated REST boundary for human-in-the-loop approval listing and decision. */
@RestController
@RequestMapping("${agentflow.api.prefix}/approvals")
public class ApprovalController {
    private final ApprovalService approvalService;

    public ApprovalController(ApprovalService approvalService) {
        this.approvalService = Objects.requireNonNull(approvalService, "approvalService must not be null");
    }

    @GetMapping
    public ApiResponse<PageResult<ApprovalResponse>> list(
            @AuthenticationPrincipal AuthenticatedUser currentUser,
            @RequestParam(value = "status", required = false) String status,
            @ModelAttribute PageRequest pageRequest
    ) {
        return ApiResponse.success("Approvals retrieved", approvalService.list(currentUser, status, pageRequest));
    }

    @GetMapping("/{approvalId}")
    public ApiResponse<ApprovalResponse> get(
            @AuthenticationPrincipal AuthenticatedUser currentUser,
            @PathVariable Long approvalId
    ) {
        return ApiResponse.success("Approval retrieved", approvalService.get(currentUser, approvalId));
    }

    @PostMapping("/{approvalId}/approve")
    public ApiResponse<ApprovalResponse> approve(
            @AuthenticationPrincipal AuthenticatedUser currentUser,
            @PathVariable Long approvalId,
            @RequestBody(required = false) ApprovalDecisionRequest request
    ) {
        String comment = request == null ? null : request.comment();
        return ApiResponse.success(
                "Approval approved",
                approvalService.approve(currentUser, approvalId, comment)
        );
    }

    @PostMapping("/{approvalId}/reject")
    public ApiResponse<ApprovalResponse> reject(
            @AuthenticationPrincipal AuthenticatedUser currentUser,
            @PathVariable Long approvalId,
            @RequestBody(required = false) ApprovalDecisionRequest request
    ) {
        String comment = request == null ? null : request.comment();
        return ApiResponse.success(
                "Approval rejected",
                approvalService.reject(currentUser, approvalId, comment)
        );
    }
}
