package com.agentflow.agent.task.service;

import com.agentflow.agent.conversation.model.AgentConversation;
import com.agentflow.agent.conversation.repository.AgentConversationMapper;
import com.agentflow.agent.conversation.service.AgentConversationService;
import com.agentflow.agent.conversation.service.ConversationContextBuilder;
import com.agentflow.agent.task.recovery.TaskExecutionAdmission;
import com.agentflow.agent.configversion.AgentConfigVersionTransactions;
import com.agentflow.agent.configversion.ConfigCanonicalJson;
import com.agentflow.agent.snapshot.AgentTaskExecutionSnapshot;
import com.agentflow.agent.snapshot.AgentTaskExecutionSnapshot.ConversationContextSnapshot;
import com.agentflow.agent.snapshot.AgentTaskSnapshotResolver;
import com.agentflow.agent.task.dispatch.AfterCommitTaskDispatchCoordinator;
import com.agentflow.agent.task.model.AgentTask;
import com.agentflow.agent.task.model.TaskEventType;
import com.agentflow.agent.task.model.TaskStatus;
import com.agentflow.agent.task.model.TokenUsageQuality;
import com.agentflow.agent.task.repository.AgentTaskMapper;
import com.agentflow.common.error.BusinessException;
import com.agentflow.common.error.ErrorCode;
import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Objects;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** Owns the one repeatable-read transaction that freezes and inserts a new task. */
@Service
public class AgentTaskCreationTransactionService {
    private final TaskExecutionAdmission admission;
    private final AgentConfigVersionTransactions configurations;
    private final AgentTaskSnapshotResolver snapshotResolver;
    private final AgentTaskMapper taskMapper;
    private final TaskEventAppender eventAppender;
    private final AfterCommitTaskDispatchCoordinator dispatchCoordinator;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    private final AgentConversationMapper conversationMapper;
    private final ConversationContextBuilder conversationContextBuilder;

    public AgentTaskCreationTransactionService(
            AgentTaskSnapshotResolver snapshotResolver,
            AgentTaskMapper taskMapper,
            TaskEventAppender eventAppender,
            AfterCommitTaskDispatchCoordinator dispatchCoordinator,
            ObjectMapper objectMapper,
            Clock clock,
            TaskExecutionAdmission admission,
            AgentConfigVersionTransactions configurations
    ) {
        this(snapshotResolver, taskMapper, eventAppender, dispatchCoordinator, objectMapper, clock,
                admission, configurations, null, null);
    }

    @Autowired
    public AgentTaskCreationTransactionService(
            AgentTaskSnapshotResolver snapshotResolver,
            AgentTaskMapper taskMapper,
            TaskEventAppender eventAppender,
            AfterCommitTaskDispatchCoordinator dispatchCoordinator,
            ObjectMapper objectMapper,
            Clock clock,
            TaskExecutionAdmission admission,
            AgentConfigVersionTransactions configurations,
            AgentConversationMapper conversationMapper,
            ConversationContextBuilder conversationContextBuilder
    ) {
        this.configurations = Objects.requireNonNull(configurations);
        this.admission = Objects.requireNonNull(admission, "admission must not be null");
        this.snapshotResolver = Objects.requireNonNull(snapshotResolver, "snapshotResolver must not be null");
        this.taskMapper = Objects.requireNonNull(taskMapper, "taskMapper must not be null");
        this.eventAppender = Objects.requireNonNull(eventAppender, "eventAppender must not be null");
        this.dispatchCoordinator = Objects.requireNonNull(
                dispatchCoordinator,
                "dispatchCoordinator must not be null"
        );
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.conversationMapper = conversationMapper;
        this.conversationContextBuilder = conversationContextBuilder;
    }

    @Transactional(isolation = Isolation.REPEATABLE_READ)
    public AgentTask createNew(CreateAgentTaskCommand command, String requestFingerprint) {
        admission.requireReady();
        AgentConversation conversation = null;
        Integer turnIndex = null;
        if (command.conversationId() != null) {
            if (conversationMapper == null || conversationContextBuilder == null) {
                throw new IllegalStateException("Conversation components are not configured");
            }
            conversation = conversationMapper.selectVisibleOwnedByIdAndAgentForUpdate(
                    command.conversationId(),
                    command.userId(),
                    command.agentId()
            );
            if (conversation == null) {
                throw new BusinessException(ErrorCode.CONVERSATION_NOT_FOUND, "Conversation not found");
            }
            if (!AgentConversationService.STATUS_ACTIVE.equals(conversation.getStatus())) {
                throw new BusinessException(ErrorCode.CONVERSATION_ARCHIVED, "Conversation is archived");
            }
            if (taskMapper.countActiveByConversationId(conversation.getId()) > 0) {
                throw new BusinessException(
                        ErrorCode.CONVERSATION_TASK_IN_PROGRESS,
                        "Conversation already has an active task in progress"
                );
            }
            int previousTurns = conversation.getTurnCount() == null ? 0 : conversation.getTurnCount();
            turnIndex = previousTurns + 1;
        }

        var version = configurations.selectForTask(command.userId(), command.agentId(), command.configVersionId());
        AgentTaskExecutionSnapshot snapshot = snapshotResolver.resolveConfiguration(command.userId(), command.agentId(),
                configurations.configuration(version));
        requireMatchingSnapshot(command, snapshot);

        int reservedFinal = reservedFinalTokens(snapshot.agent().maxTotalTokens());
        if (conversation != null) {
            List<AgentTask> recentCompleted = taskMapper.selectRecentCompletedByConversationId(
                    conversation.getId(),
                    conversationContextBuilder.maxHistoryTurns()
            );
            long totalCompleted = taskMapper.countCompletedByConversationId(conversation.getId());
            ConversationContextSnapshot contextSnapshot = conversationContextBuilder.build(
                    conversation.getId(),
                    turnIndex,
                    recentCompleted,
                    totalCompleted,
                    snapshot.agent().maxTotalTokens(),
                    reservedFinal
            );
            snapshot = snapshot.withConversationContext(contextSnapshot);
        }

        OffsetDateTime createdAt = OffsetDateTime.now(clock);
        AgentTask task = new AgentTask();
        task.setId(IdWorker.getId());
        task.setUserId(command.userId());
        task.setAgentId(command.agentId());
        task.setConversationId(conversation == null ? null : conversation.getId());
        task.setTurnIndex(turnIndex);
        task.setConfigVersionId(version.getId());
        task.setConfigHash(version.getConfigHash());
        task.setHashAlgorithmVersion(version.getHashAlgorithmVersion());
        task.setEffectiveConfigHash(ConfigCanonicalJson.effectiveConfigHash(objectMapper.valueToTree(snapshot)));
        task.setClientRequestId(command.clientRequestId());
        task.setRequestFingerprint(requestFingerprint);
        task.setStatus(TaskStatus.QUEUED.name());
        task.setUserInput(command.userInput());
        task.setExecutionSnapshot(toJson(snapshot));
        task.setMaxDecisionTurns(snapshot.agent().maxDecisionTurns());
        task.setMaxToolCalls(snapshot.agent().maxToolCalls());
        task.setMaxTotalTokens(snapshot.agent().maxTotalTokens());
        task.setReservedFinalTokens(reservedFinal);
        task.setDecisionTurnsUsed(0);
        task.setToolCallsUsed(0);
        task.setInputTokens(0);
        task.setOutputTokens(0);
        task.setTotalTokens(0);
        task.setTokenUsageQuality(TokenUsageQuality.UNKNOWN.name());
        task.setCitations("[]");
        task.setLastEventSequence(0L);
        task.setCreatedAt(createdAt);
        task.setUpdatedAt(createdAt);
        task.setVersion(0);

        if (taskMapper.insertTask(task) != 1) {
            throw new IllegalStateException("Expected exactly one Agent task to be inserted");
        }
        if (conversation != null) {
            String nextTitle = conversation.getTitle();
            if ((conversation.getTurnCount() == null || conversation.getTurnCount() == 0)
                    && AgentConversationService.DEFAULT_TITLE.equals(nextTitle)) {
                nextTitle = ConversationContextBuilder.deriveTitleFromInput(command.userInput(), nextTitle);
            }
            OffsetDateTime conversationUpdatedAt = conversation.getUpdatedAt() != null
                    && createdAt.isBefore(conversation.getUpdatedAt())
                    ? conversation.getUpdatedAt()
                    : createdAt;
            if (conversationMapper.recordNewTurn(
                    conversation.getId(),
                    command.userId(),
                    command.agentId(),
                    nextTitle,
                    turnIndex,
                    task.getId(),
                    conversationUpdatedAt
            ) != 1) {
                throw new IllegalStateException("Expected exactly one conversation turn update");
            }
        }
        ObjectNode payload = objectMapper.createObjectNode();
        payload.put("status", TaskStatus.QUEUED.name());
        task.setLastEventSequence(eventAppender.append(task.getId(), TaskEventType.TASK_CREATED, payload));
        dispatchCoordinator.dispatchAfterCommit(task.getId());
        return task;
    }

    static int reservedFinalTokens(int maxTotalTokens) {
        return Math.min(2048, Math.max(1, maxTotalTokens / 4));
    }

    private static void requireMatchingSnapshot(
            CreateAgentTaskCommand command,
            AgentTaskExecutionSnapshot snapshot
    ) {
        Objects.requireNonNull(snapshot, "snapshot must not be null");
        if (!Long.toString(command.agentId()).equals(snapshot.agent().agentId())
                || !"ACTIVE".equals(snapshot.agent().status())) {
            throw new IllegalStateException("Resolved execution snapshot does not match the task command");
        }
    }

    private String toJson(AgentTaskExecutionSnapshot snapshot) {
        try {
            return objectMapper.writeValueAsString(snapshot);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Execution snapshot could not be serialized", ex);
        }
    }
}
