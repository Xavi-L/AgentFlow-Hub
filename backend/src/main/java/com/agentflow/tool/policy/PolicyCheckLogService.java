package com.agentflow.tool.policy;

import com.agentflow.tool.policy.model.PolicyCheckLogRecord;
import com.agentflow.tool.policy.repository.PolicyCheckLogMapper;
import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.Objects;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Persists ToolPolicy evaluation audit entries independently or within an atomic caller transaction. */
@Service
public class PolicyCheckLogService {
    private final PolicyCheckLogMapper mapper;
    private final ObjectMapper objectMapper;
    private final Clock clock;

    public PolicyCheckLogService(
            PolicyCheckLogMapper mapper,
            ObjectMapper objectMapper,
            Clock clock
    ) {
        this.mapper = Objects.requireNonNull(mapper, "mapper must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Long recordIndependent(
            long taskId,
            long stepId,
            long toolId,
            String toolCode,
            ToolPolicyEvaluation evaluation
    ) {
        return insertRow(taskId, stepId, toolId, toolCode, evaluation, OffsetDateTime.now(clock));
    }

    /** Joins the caller's existing transaction (e.g. atomic WAITING_APPROVAL suspension). */
    @Transactional(propagation = Propagation.MANDATORY)
    public Long recordInCurrentTransaction(
            long taskId,
            long stepId,
            long toolId,
            String toolCode,
            ToolPolicyEvaluation evaluation,
            OffsetDateTime createdAt
    ) {
        return insertRow(taskId, stepId, toolId, toolCode, evaluation, createdAt);
    }

    private Long insertRow(
            long taskId,
            long stepId,
            long toolId,
            String toolCode,
            ToolPolicyEvaluation evaluation,
            OffsetDateTime createdAt
    ) {
        Objects.requireNonNull(evaluation, "evaluation must not be null");
        Objects.requireNonNull(createdAt, "createdAt must not be null");
        PolicyCheckLogRecord record = new PolicyCheckLogRecord();
        record.setId(IdWorker.getId());
        record.setTaskId(taskId);
        record.setStepId(stepId);
        record.setToolId(toolId);
        record.setToolCode(toolCode);
        record.setPolicyVersion(evaluation.policyVersion());
        record.setDecision(evaluation.decision().name());
        record.setPolicyCodesJson(serializeCodes(evaluation));
        record.setSafeReason(evaluation.safeReason());
        record.setInputFingerprint(evaluation.inputFingerprint());
        record.setCreatedAt(createdAt);
        if (mapper.insertLog(record) != 1) {
            throw new IllegalStateException("Expected exactly one policy_check_log row to be inserted");
        }
        return record.getId();
    }

    private String serializeCodes(ToolPolicyEvaluation evaluation) {
        try {
            return objectMapper.writeValueAsString(evaluation.policyCodes());
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Policy codes could not be serialized", ex);
        }
    }
}
