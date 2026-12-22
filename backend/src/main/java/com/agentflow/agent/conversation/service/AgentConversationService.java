package com.agentflow.agent.conversation.service;

import com.agentflow.agent.conversation.dto.ConversationDetailResponse;
import com.agentflow.agent.conversation.dto.ConversationSummaryResponse;
import com.agentflow.agent.conversation.dto.ConversationTurnResponse;
import com.agentflow.agent.conversation.dto.CreateConversationRequest;
import com.agentflow.agent.conversation.dto.UpdateConversationRequest;
import com.agentflow.agent.conversation.model.AgentConversation;
import com.agentflow.agent.conversation.repository.AgentConversationMapper;
import com.agentflow.agent.model.AgentApp;
import com.agentflow.agent.repository.AgentAppMapper;
import com.agentflow.agent.task.dto.SafeTaskPayloadProjector;
import com.agentflow.agent.task.model.AgentTask;
import com.agentflow.agent.task.model.TaskStatus;
import com.agentflow.agent.task.repository.AgentTaskMapper;
import com.agentflow.common.api.PageRequest;
import com.agentflow.common.api.PageResult;
import com.agentflow.common.error.BusinessException;
import com.agentflow.common.error.ErrorCode;
import com.agentflow.user.security.AuthenticatedUser;
import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Objects;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Owner-scoped CRUD and detail reads for V1.1-B multi-turn conversations. */
@Service
public class AgentConversationService {
    public static final String DEFAULT_TITLE = "新会话";
    public static final String STATUS_ACTIVE = "ACTIVE";
    public static final String STATUS_ARCHIVED = "ARCHIVED";
    private static final int MAX_TITLE_LENGTH = 128;

    private final AgentAppMapper agentAppMapper;
    private final AgentConversationMapper conversationMapper;
    private final AgentTaskMapper taskMapper;
    private final SafeTaskPayloadProjector payloadProjector;
    private final Clock clock;

    public AgentConversationService(
            AgentAppMapper agentAppMapper,
            AgentConversationMapper conversationMapper,
            AgentTaskMapper taskMapper,
            SafeTaskPayloadProjector payloadProjector,
            Clock clock
    ) {
        this.agentAppMapper = Objects.requireNonNull(agentAppMapper, "agentAppMapper must not be null");
        this.conversationMapper = Objects.requireNonNull(conversationMapper, "conversationMapper must not be null");
        this.taskMapper = Objects.requireNonNull(taskMapper, "taskMapper must not be null");
        this.payloadProjector = Objects.requireNonNull(payloadProjector, "payloadProjector must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    @Transactional
    public ConversationSummaryResponse create(
            AuthenticatedUser currentUser,
            Long agentId,
            CreateConversationRequest request
    ) {
        long userId = ownerId(currentUser);
        positiveId(agentId, "agentId");
        AgentApp agent = agentAppMapper.selectVisibleOwnedById(agentId, userId);
        if (agent == null) {
            throw new BusinessException(ErrorCode.COMMON_NOT_FOUND, "Agent not found");
        }
        if (!STATUS_ACTIVE.equals(agent.getStatus())) {
            throw new BusinessException(ErrorCode.AGENT_DISABLED, "Agent is disabled");
        }
        String title = resolveInitialTitle(request == null ? null : request.title());
        OffsetDateTime now = OffsetDateTime.now(clock);
        AgentConversation conversation = new AgentConversation();
        conversation.setId(IdWorker.getId());
        conversation.setUserId(userId);
        conversation.setAgentId(agentId);
        conversation.setTitle(title);
        conversation.setStatus(STATUS_ACTIVE);
        conversation.setTurnCount(0);
        conversation.setLastTaskId(null);
        conversation.setCreatedAt(now);
        conversation.setUpdatedAt(now);
        conversation.setDeletedAt(null);
        if (conversationMapper.insertConversation(conversation) != 1) {
            throw new IllegalStateException("Expected exactly one conversation to be inserted");
        }
        return ConversationSummaryResponse.from(conversation, null);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW, readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public PageResult<ConversationSummaryResponse> listByAgent(
            AuthenticatedUser currentUser,
            Long agentId,
            PageRequest pageRequest
    ) {
        long userId = ownerId(currentUser);
        positiveId(agentId, "agentId");
        AgentApp agent = agentAppMapper.selectVisibleOwnedById(agentId, userId);
        if (agent == null) {
            throw new BusinessException(ErrorCode.COMMON_NOT_FOUND, "Agent not found");
        }
        PageRequest page = pageRequest == null ? new PageRequest() : pageRequest;
        long offset = (long) (page.getPage() - 1) * page.getPageSize();
        List<ConversationSummaryResponse> items = conversationMapper
                .selectVisibleOwnedPageByAgent(userId, agentId, page.getPageSize(), offset)
                .stream()
                .map(conversation -> ConversationSummaryResponse.from(
                        conversation,
                        taskMapper.selectActiveTaskIdByConversationId(conversation.getId())
                ))
                .toList();
        long total = conversationMapper.countVisibleOwnedByAgent(userId, agentId);
        return PageResult.of(items, page.getPage(), page.getPageSize(), total);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW, readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public ConversationDetailResponse getDetail(AuthenticatedUser currentUser, Long conversationId) {
        long userId = ownerId(currentUser);
        positiveId(conversationId, "conversationId");
        AgentConversation conversation = conversationMapper.selectVisibleOwnedById(conversationId, userId);
        if (conversation == null) {
            throw new BusinessException(ErrorCode.CONVERSATION_NOT_FOUND, "Conversation not found");
        }
        List<AgentTask> turnRows = taskMapper.selectConversationTurns(conversationId, userId);
        Long activeTaskId = null;
        for (AgentTask row : turnRows) {
            if (TaskStatus.QUEUED.name().equals(row.getStatus())
                    || TaskStatus.RUNNING.name().equals(row.getStatus())) {
                activeTaskId = row.getId();
                break;
            }
        }
        List<ConversationTurnResponse> turns = turnRows.stream()
                .map(row -> new ConversationTurnResponse(
                        row.getId().toString(),
                        row.getTurnIndex(),
                        row.getStatus(),
                        row.getPhase(),
                        row.getTerminationReason(),
                        row.getUserInput(),
                        row.getFinalAnswer(),
                        payloadProjector.parse(row.getCitations() == null ? "[]" : row.getCitations()),
                        row.getErrorCode(),
                        payloadProjector.projectErrorMessage(row.getErrorMessage()),
                        row.getCreatedAt(),
                        row.getCompletedAt()
                ))
                .toList();
        return new ConversationDetailResponse(
                conversation.getId().toString(),
                conversation.getAgentId().toString(),
                conversation.getTitle(),
                conversation.getStatus(),
                conversation.getTurnCount() == null ? 0 : conversation.getTurnCount(),
                conversation.getLastTaskId() == null ? null : conversation.getLastTaskId().toString(),
                activeTaskId != null,
                activeTaskId == null ? null : activeTaskId.toString(),
                conversation.getCreatedAt(),
                conversation.getUpdatedAt(),
                turns
        );
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW, readOnly = true)
    public long resolveOwnedAgentId(AuthenticatedUser currentUser, Long conversationId) {
        long userId = ownerId(currentUser);
        positiveId(conversationId, "conversationId");
        AgentConversation conversation = conversationMapper.selectVisibleOwnedById(conversationId, userId);
        if (conversation == null) {
            throw new BusinessException(ErrorCode.CONVERSATION_NOT_FOUND, "Conversation not found");
        }
        return conversation.getAgentId();
    }

    @Transactional
    public ConversationSummaryResponse update(
            AuthenticatedUser currentUser,
            Long conversationId,
            UpdateConversationRequest request
    ) {
        long userId = ownerId(currentUser);
        positiveId(conversationId, "conversationId");
        if (request == null || (!request.titlePresent() && !request.statusPresent())) {
            throw new BusinessException(ErrorCode.COMMON_PARAM_INVALID, "At least one of title or status is required");
        }
        String validatedTitle = request.titlePresent() ? validateTitle(request.title()) : null;
        String validatedStatus = request.statusPresent() ? validateStatus(request.status()) : null;

        AgentConversation conversation = conversationMapper.selectVisibleOwnedByIdForUpdate(conversationId, userId);
        if (conversation == null) {
            throw new BusinessException(ErrorCode.CONVERSATION_NOT_FOUND, "Conversation not found");
        }
        String nextTitle = validatedTitle != null ? validatedTitle : conversation.getTitle();
        String nextStatus = validatedStatus != null ? validatedStatus : conversation.getStatus();
        OffsetDateTime updatedAt = OffsetDateTime.now(clock);
        if (conversation.getUpdatedAt() != null && updatedAt.isBefore(conversation.getUpdatedAt())) {
            updatedAt = conversation.getUpdatedAt();
        }
        if (conversationMapper.updateOwnedMetadata(conversationId, userId, nextTitle, nextStatus, updatedAt) != 1) {
            throw new BusinessException(ErrorCode.CONVERSATION_NOT_FOUND, "Conversation not found");
        }
        conversation.setTitle(nextTitle);
        conversation.setStatus(nextStatus);
        conversation.setUpdatedAt(updatedAt);
        Long activeTaskId = taskMapper.selectActiveTaskIdByConversationId(conversationId);
        return ConversationSummaryResponse.from(conversation, activeTaskId);
    }

    @Transactional
    public void softDelete(AuthenticatedUser currentUser, Long conversationId) {
        long userId = ownerId(currentUser);
        positiveId(conversationId, "conversationId");
        OffsetDateTime deletedAt = OffsetDateTime.now(clock);
        if (conversationMapper.softDeleteOwned(conversationId, userId, deletedAt) != 1) {
            throw new BusinessException(ErrorCode.CONVERSATION_NOT_FOUND, "Conversation not found");
        }
    }

    private static String resolveInitialTitle(String rawTitle) {
        if (rawTitle == null) {
            return DEFAULT_TITLE;
        }
        return validateTitle(rawTitle);
    }

    private static String validateTitle(String rawTitle) {
        if (rawTitle == null || rawTitle.isBlank() || rawTitle.indexOf('\0') >= 0) {
            throw new BusinessException(ErrorCode.COMMON_PARAM_INVALID, "title must not be blank or contain NUL");
        }
        String normalized = rawTitle.trim();
        if (normalized.length() > MAX_TITLE_LENGTH) {
            throw new BusinessException(
                    ErrorCode.COMMON_PARAM_INVALID,
                    "title must be at most " + MAX_TITLE_LENGTH + " characters"
            );
        }
        return normalized;
    }

    private static String validateStatus(String rawStatus) {
        if (!STATUS_ACTIVE.equals(rawStatus) && !STATUS_ARCHIVED.equals(rawStatus)) {
            throw new BusinessException(ErrorCode.COMMON_PARAM_INVALID, "status must be ACTIVE or ARCHIVED");
        }
        return rawStatus;
    }

    private static long ownerId(AuthenticatedUser user) {
        if (user == null || user.id() == null || user.id() <= 0) {
            throw new BusinessException(ErrorCode.AUTH_UNAUTHENTICATED, "Authentication required");
        }
        return user.id();
    }

    private static void positiveId(Long id, String label) {
        if (id == null || id <= 0) {
            throw new BusinessException(ErrorCode.COMMON_PARAM_INVALID, label + " must be positive");
        }
    }
}
