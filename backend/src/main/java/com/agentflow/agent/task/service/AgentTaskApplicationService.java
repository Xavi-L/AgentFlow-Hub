package com.agentflow.agent.task.service;

import com.agentflow.agent.task.recovery.TaskExecutionAdmission;
import com.agentflow.agent.task.model.AgentTask;
import com.agentflow.common.error.BusinessException;
import com.agentflow.common.error.ErrorCode;
import java.util.Objects;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.CannotSerializeTransactionException;
import org.springframework.stereotype.Service;

/** Non-transactional idempotency orchestrator around the isolated creation transaction. */
@Service
public class AgentTaskApplicationService {
    private static final int MAX_CLIENT_REQUEST_ID_LENGTH = 128;

    private final TaskExecutionAdmission admission;
    private final TaskRequestFingerprint fingerprintFactory;
    private final AgentTaskQueryService queryService;
    private final AgentTaskCreationTransactionService creationTransactionService;

    public AgentTaskApplicationService(
            TaskRequestFingerprint fingerprintFactory,
            AgentTaskQueryService queryService,
            AgentTaskCreationTransactionService creationTransactionService,
            TaskExecutionAdmission admission
    ) {
        this.admission = Objects.requireNonNull(admission, "admission must not be null");
        this.fingerprintFactory = Objects.requireNonNull(
                fingerprintFactory,
                "fingerprintFactory must not be null"
        );
        this.queryService = Objects.requireNonNull(queryService, "queryService must not be null");
        this.creationTransactionService = Objects.requireNonNull(
                creationTransactionService,
                "creationTransactionService must not be null"
        );
    }

    public AgentTask createTask(CreateAgentTaskCommand command) {
        return createTaskWithResult(command).task();
    }

    /** The outcome follows the winning INSERT, never the task's asynchronous status. */
    public CreateAgentTaskResult createTaskWithResult(CreateAgentTaskCommand command) {
        admission.requireReady();
        validate(command);
        String fingerprint = fingerprintFactory.calculate(
                command.agentId(),
                command.userInput(),
                command.configVersionId(),
                command.conversationId()
        ).sha256();

        AgentTask existing = queryService.findByUserAndClientRequestId(
                command.userId(),
                command.clientRequestId()
        );
        if (existing != null) {
            return new CreateAgentTaskResult(sameRequestOrConflict(existing, fingerprint), false);
        }

        for (int attempt = 0; ; attempt++) {
          try {
            return new CreateAgentTaskResult(creationTransactionService.createNew(command, fingerprint), true);
          } catch (CannotSerializeTransactionException ex) {
            AgentTask winner = queryService.findByUserAndClientRequestId(command.userId(), command.clientRequestId());
            if (winner != null) return new CreateAgentTaskResult(sameRequestOrConflict(winner, fingerprint), false);
            if (command.conversationId() != null && queryService.hasActiveTaskInConversation(command.conversationId())) {
                throw new BusinessException(
                        ErrorCode.CONVERSATION_TASK_IN_PROGRESS,
                        "Conversation already has an active task in progress"
                );
            }
            if (attempt >= 2) throw ex;
          } catch (DataIntegrityViolationException ex) {
            // The failed PostgreSQL transaction has already unwound through its proxy here.
            // Recovery must use AgentTaskQueryService's independent REQUIRES_NEW transaction.
            AgentTask concurrentWinner = queryService.findByUserAndClientRequestId(
                    command.userId(),
                    command.clientRequestId()
            );
            if (concurrentWinner != null) {
                return new CreateAgentTaskResult(sameRequestOrConflict(concurrentWinner, fingerprint), false);
            }
            if (command.conversationId() != null
                    && (isConversationActiveConstraintViolation(ex)
                    || queryService.hasActiveTaskInConversation(command.conversationId()))) {
                throw new BusinessException(
                        ErrorCode.CONVERSATION_TASK_IN_PROGRESS,
                        "Conversation already has an active task in progress"
                );
            }
            throw ex;
          }
        }
    }

    private static boolean isConversationActiveConstraintViolation(Throwable throwable) {
        Throwable cursor = throwable;
        while (cursor != null) {
            String message = cursor.getMessage();
            if (message != null && message.contains("uk_agent_task_conversation_active")) {
                return true;
            }
            cursor = cursor.getCause();
        }
        return false;
    }

    private static AgentTask sameRequestOrConflict(AgentTask existing, String fingerprint) {
        if (fingerprint.equals(existing.getRequestFingerprint())) {
            return existing;
        }
        throw new BusinessException(
                ErrorCode.TASK_IDEMPOTENCY_CONFLICT,
                "clientRequestId was already used for a different Agent task request"
        );
    }

    private static void validate(CreateAgentTaskCommand command) {
        if (command == null) {
            throw invalid("command must not be null");
        }
        if (command.userId() <= 0) {
            throw invalid("userId must be positive");
        }
        if (command.agentId() <= 0) {
            throw invalid("agentId must be positive");
        }
        if (command.configVersionId() != null && command.configVersionId() <= 0) {
            throw invalid("configVersionId must be positive");
        }
        if (command.conversationId() != null && command.conversationId() <= 0) {
            throw invalid("conversationId must be positive");
        }
        if (command.clientRequestId() == null
                || command.clientRequestId().isBlank()
                || command.clientRequestId().indexOf('\0') >= 0
                || command.clientRequestId().length() > MAX_CLIENT_REQUEST_ID_LENGTH) {
            throw invalid("clientRequestId must contain 1 to 128 non-NUL characters");
        }
        if (command.userInput() == null || command.userInput().isBlank()
                || command.userInput().indexOf('\0') >= 0) {
            throw invalid("userInput must not be blank or contain NUL");
        }
    }

    private static BusinessException invalid(String message) {
        return new BusinessException(ErrorCode.COMMON_PARAM_INVALID, message);
    }
}
