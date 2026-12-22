package com.agentflow.agent.conversation.controller;

import com.agentflow.agent.conversation.dto.ConversationDetailResponse;
import com.agentflow.agent.conversation.dto.ConversationSummaryResponse;
import com.agentflow.agent.conversation.dto.CreateConversationRequest;
import com.agentflow.agent.conversation.dto.UpdateConversationRequest;
import com.agentflow.agent.conversation.service.AgentConversationService;
import com.agentflow.agent.task.dto.AgentTaskResponse;
import com.agentflow.agent.task.dto.CreateAgentTaskRequest;
import com.agentflow.agent.task.service.AgentTaskRestService;
import com.agentflow.agent.task.service.AgentTaskRestService.CreateTaskResponse;
import com.agentflow.common.api.ApiResponse;
import com.agentflow.common.api.PageRequest;
import com.agentflow.common.api.PageResult;
import com.agentflow.common.error.BusinessException;
import com.agentflow.common.error.ErrorCode;
import com.agentflow.user.security.AuthenticatedUser;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** V1.1-B HTTP boundary for owner-scoped multi-turn conversations. */
@RestController
@RequestMapping("${agentflow.api.prefix}")
public class AgentConversationController {
    private final AgentConversationService conversationService;
    private final AgentTaskRestService taskRestService;

    public AgentConversationController(
            AgentConversationService conversationService,
            AgentTaskRestService taskRestService
    ) {
        this.conversationService = conversationService;
        this.taskRestService = taskRestService;
    }

    @PostMapping("/agents/{agentId}/conversations")
    public ResponseEntity<ApiResponse<ConversationSummaryResponse>> create(
            @AuthenticationPrincipal AuthenticatedUser currentUser,
            @PathVariable Long agentId,
            @RequestBody(required = false) CreateConversationRequest request
    ) {
        ConversationSummaryResponse created = conversationService.create(currentUser, agentId, request);
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(ApiResponse.success("Conversation created", created));
    }

    @GetMapping("/agents/{agentId}/conversations")
    public ApiResponse<PageResult<ConversationSummaryResponse>> listByAgent(
            @AuthenticationPrincipal AuthenticatedUser currentUser,
            @PathVariable Long agentId,
            @ModelAttribute PageRequest pageRequest
    ) {
        return ApiResponse.success(conversationService.listByAgent(currentUser, agentId, pageRequest));
    }

    @GetMapping("/conversations/{conversationId}")
    public ApiResponse<ConversationDetailResponse> get(
            @AuthenticationPrincipal AuthenticatedUser currentUser,
            @PathVariable Long conversationId
    ) {
        return ApiResponse.success(
                "Conversation retrieved",
                conversationService.getDetail(currentUser, conversationId)
        );
    }

    @PatchMapping("/conversations/{conversationId}")
    public ApiResponse<ConversationSummaryResponse> update(
            @AuthenticationPrincipal AuthenticatedUser currentUser,
            @PathVariable Long conversationId,
            @RequestBody UpdateConversationRequest request
    ) {
        return ApiResponse.success(
                "Conversation updated",
                conversationService.update(currentUser, conversationId, request)
        );
    }

    @DeleteMapping("/conversations/{conversationId}")
    public ApiResponse<Void> delete(
            @AuthenticationPrincipal AuthenticatedUser currentUser,
            @PathVariable Long conversationId
    ) {
        conversationService.softDelete(currentUser, conversationId);
        return ApiResponse.success("Conversation deleted", null);
    }

    @PostMapping("/conversations/{conversationId}/tasks")
    public ResponseEntity<ApiResponse<AgentTaskResponse>> createTask(
            @AuthenticationPrincipal AuthenticatedUser currentUser,
            @PathVariable Long conversationId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @Valid @RequestBody CreateAgentTaskRequest request
    ) {
        if (request == null) {
            throw new BusinessException(ErrorCode.COMMON_PARAM_INVALID, "request must not be null");
        }
        if (request.conversationId() != null && !request.conversationId().equals(conversationId)) {
            throw new BusinessException(
                    ErrorCode.COMMON_PARAM_INVALID,
                    "conversationId in body does not match path conversationId"
            );
        }
        long agentId = conversationService.resolveOwnedAgentId(currentUser, conversationId);
        CreateTaskResponse result = taskRestService.create(
                currentUser,
                agentId,
                idempotencyKey,
                new CreateAgentTaskRequest(request.userInput(), request.configVersionId(), conversationId)
        );
        return ResponseEntity.status(result.created() ? HttpStatus.CREATED : HttpStatus.OK)
                .body(ApiResponse.success(
                        result.created() ? "Task created" : "Task reused",
                        result.task()
                ));
    }
}
