package com.agentflow.agent.trace;

import com.agentflow.agent.trace.dto.TaskEpisodeResponse;
import com.agentflow.common.api.ApiResponse;
import com.agentflow.common.error.BusinessException;
import com.agentflow.common.error.ErrorCode;
import com.agentflow.user.security.AuthenticatedUser;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("${agentflow.api.prefix}")
public class TaskEpisodeController {
    private final TaskEpisodeQueryService episodes;
    public TaskEpisodeController(TaskEpisodeQueryService episodes) { this.episodes = episodes; }

    @GetMapping("/tasks/{taskId}/episode")
    public ApiResponse<TaskEpisodeResponse> episode(@AuthenticationPrincipal AuthenticatedUser user,
            @PathVariable Long taskId) {
        if (user == null || user.id() == null || user.id() <= 0) throw new BusinessException(ErrorCode.AUTH_UNAUTHENTICATED);
        if (taskId <= 0) throw new BusinessException(ErrorCode.COMMON_PARAM_INVALID);
        return ApiResponse.success("Task episode retrieved", episodes.findOwnedEpisode(user.id(), taskId));
    }
}
