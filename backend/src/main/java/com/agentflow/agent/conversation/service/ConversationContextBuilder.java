package com.agentflow.agent.conversation.service;

import com.agentflow.agent.engine.TaskExecutionProperties;
import com.agentflow.agent.engine.TaskTokenEstimator;
import com.agentflow.agent.snapshot.AgentTaskExecutionSnapshot.ConversationContextSnapshot;
import com.agentflow.agent.snapshot.AgentTaskExecutionSnapshot.ConversationTurnSnapshot;
import com.agentflow.agent.task.model.AgentTask;
import com.agentflow.agent.task.model.TaskStatus;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

/**
 * Deterministic, bounded sliding-window builder for V1.1-B conversation history snapshots.
 * Excludes non-COMPLETED turns, redacts credentials and hidden thinking tags, and enforces
 * independent turn and token budgets without invoking any LLM.
 */
@Component
public class ConversationContextBuilder {
    public static final String WINDOW_POLICY_VERSION = "conversation-window-v1";
    private static final int TURN_FRAMING_TOKENS = 24;
    private static final int MIN_TURN_CONTENT_TOKENS = 48;
    private static final int MIN_EFFECTIVE_TOKENS = 64;
    private static final Pattern HIDDEN_THINKING = Pattern.compile(
            "(?is)<(?:think|analysis|reasoning)>.*?(?:</(?:think|analysis|reasoning)>|$)"
    );
    private static final Pattern RAW_CREDENTIAL = Pattern.compile(
            "(?i)\\bBearer\\s+[A-Za-z0-9._~+/=-]+|\\bsk-[A-Za-z0-9_-]{12,}|\\beyJ[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+"
    );
    private static final Pattern KEY_VALUE_CREDENTIAL = Pattern.compile(
            "(?im)\\b(?:[A-Z0-9]+[_-])*(?:authorization|proxy[-_ ]authorization|cookie|set[-_ ]cookie|"
                    + "api[-_ ]?key|x[-_ ]api[-_ ]key|password|secret|client[-_ ]secret|"
                    + "access[-_ ]token|refresh[-_ ]token)\\b\\s*[:=][^\\r\\n]*"
    );

    private final TaskExecutionProperties executionProperties;

    public ConversationContextBuilder(TaskExecutionProperties executionProperties) {
        this.executionProperties = Objects.requireNonNull(
                executionProperties,
                "executionProperties must not be null"
        );
    }

    public int maxHistoryTurns() {
        return executionProperties.getMaxConversationHistoryTurns();
    }

    public ConversationContextSnapshot build(
            long conversationId,
            int currentTurnIndex,
            List<AgentTask> recentCompletedCandidates,
            long totalCompletedTurns,
            int agentMaxTotalTokens,
            int reservedFinalTokens
    ) {
        if (conversationId <= 0) {
            throw new IllegalArgumentException("conversationId must be positive");
        }
        if (currentTurnIndex < 1) {
            throw new IllegalArgumentException("currentTurnIndex must be >= 1");
        }
        int maxTurns = executionProperties.getMaxConversationHistoryTurns();
        int effectiveMaxTokens = resolveEffectiveMaxTokens(
                executionProperties.getMaxConversationHistoryTokens(),
                agentMaxTotalTokens,
                reservedFinalTokens
        );

        List<AgentTask> eligible = new ArrayList<>();
        if (recentCompletedCandidates != null) {
            for (AgentTask task : recentCompletedCandidates) {
                if (isEligibleCompletedTurn(task, currentTurnIndex)) {
                    eligible.add(task);
                }
            }
        }
        eligible.sort(Comparator.comparing(AgentTask::getTurnIndex).reversed());

        List<ConversationTurnSnapshot> selectedDesc = new ArrayList<>();
        int usedTokens = 0;
        int considered = 0;
        for (AgentTask turn : eligible) {
            if (considered >= maxTurns) {
                break;
            }
            considered++;
            String safeInput = sanitizeText(turn.getUserInput());
            String safeAnswer = sanitizeText(turn.getFinalAnswer());
            if (safeInput.isBlank() || safeAnswer.isBlank()) {
                continue;
            }
            int remaining = effectiveMaxTokens - usedTokens - TURN_FRAMING_TOKENS;
            if (remaining < MIN_TURN_CONTENT_TOKENS) {
                break;
            }
            int inputCost = TaskTokenEstimator.textTokens(safeInput);
            int answerCost = TaskTokenEstimator.textTokens(safeAnswer);
            if (inputCost + answerCost <= remaining) {
                selectedDesc.add(new ConversationTurnSnapshot(
                        turn.getId().toString(),
                        turn.getTurnIndex(),
                        safeInput,
                        safeAnswer
                ));
                usedTokens += TURN_FRAMING_TOKENS + inputCost + answerCost;
            } else if (selectedDesc.isEmpty()) {
                int inputBudget = Math.min(inputCost, Math.max(16, (remaining * 35) / 100));
                int answerBudget = Math.max(16, remaining - inputBudget);
                if (answerCost < answerBudget) {
                    inputBudget = Math.min(inputCost, Math.max(16, remaining - answerCost));
                    answerBudget = answerCost;
                }
                String boundedInput = truncateUtf8(safeInput, inputBudget);
                String boundedAnswer = truncateUtf8(safeAnswer, answerBudget);
                selectedDesc.add(new ConversationTurnSnapshot(
                        turn.getId().toString(),
                        turn.getTurnIndex(),
                        boundedInput,
                        boundedAnswer
                ));
                usedTokens += TURN_FRAMING_TOKENS
                        + TaskTokenEstimator.textTokens(boundedInput)
                        + TaskTokenEstimator.textTokens(boundedAnswer);
                break;
            } else {
                break;
            }
        }

        Collections.reverse(selectedDesc);
        long completedBaseline = Math.max(totalCompletedTurns, eligible.size());
        int omittedTurnCount = (int) Math.max(0L, completedBaseline - selectedDesc.size());
        return new ConversationContextSnapshot(
                Long.toString(conversationId),
                currentTurnIndex,
                WINDOW_POLICY_VERSION,
                maxTurns,
                effectiveMaxTokens,
                omittedTurnCount,
                selectedDesc
        );
    }

    public static String sanitizeText(String raw) {
        if (raw == null) {
            return "";
        }
        String withoutNul = raw.replace("\0", "");
        String withoutThinking = HIDDEN_THINKING.matcher(withoutNul).replaceAll("[REDACTED]");
        String withoutRawCreds = RAW_CREDENTIAL.matcher(withoutThinking).replaceAll("[REDACTED]");
        String withoutKvCreds = KEY_VALUE_CREDENTIAL.matcher(withoutRawCreds).replaceAll("[REDACTED]");
        return withoutKvCreds.trim();
    }

    public static String deriveTitleFromInput(String userInput, String fallbackTitle) {
        String safe = sanitizeText(userInput).replaceAll("\\s+", " ").trim();
        if (safe.isEmpty()) {
            return fallbackTitle;
        }
        return truncateCodePoints(safe, 60);
    }

    static int resolveEffectiveMaxTokens(int configuredMaxTokens, int agentMaxTotalTokens, int reservedFinalTokens) {
        // conversationHistory is included in both decision and final prompts; preserve headroom for
        // base runtime rules, knowledge evidence, tool observations, and the frozen final reserve.
        int nonFinalBudget = Math.max(MIN_EFFECTIVE_TOKENS, agentMaxTotalTokens - reservedFinalTokens);
        int estimatedBasePromptOverhead = 4200;
        int headroomShare = nonFinalBudget > estimatedBasePromptOverhead
                ? (nonFinalBudget - estimatedBasePromptOverhead) / 3
                : Math.min(256, nonFinalBudget / 6);
        int budgetShare = Math.min(nonFinalBudget / 4, Math.max(MIN_EFFECTIVE_TOKENS, headroomShare));
        return Math.max(MIN_EFFECTIVE_TOKENS, Math.min(configuredMaxTokens, budgetShare));
    }

    private static boolean isEligibleCompletedTurn(AgentTask task, int currentTurnIndex) {
        if (task == null || task.getId() == null || task.getTurnIndex() == null) {
            return false;
        }
        if (task.getTurnIndex() < 1 || task.getTurnIndex() >= currentTurnIndex) {
            return false;
        }
        if (task.getStatus() != null && !TaskStatus.COMPLETED.name().equals(task.getStatus())) {
            return false;
        }
        return task.getUserInput() != null && !task.getUserInput().isBlank()
                && task.getFinalAnswer() != null && !task.getFinalAnswer().isBlank();
    }

    static String truncateUtf8(String value, int maxBytes) {
        if (value.getBytes(StandardCharsets.UTF_8).length <= maxBytes) {
            return value;
        }
        if (maxBytes <= 3) {
            return "...";
        }
        StringBuilder out = new StringBuilder();
        int bytes = 0;
        for (int offset = 0; offset < value.length(); ) {
            int codePoint = value.codePointAt(offset);
            String ch = new String(Character.toChars(codePoint));
            int len = ch.getBytes(StandardCharsets.UTF_8).length;
            if (bytes + len > maxBytes - 3) {
                break;
            }
            out.append(ch);
            bytes += len;
            offset += Character.charCount(codePoint);
        }
        return out.append("...").toString();
    }

    private static String truncateCodePoints(String value, int maxCodePoints) {
        if (value.codePointCount(0, value.length()) <= maxCodePoints) {
            return value;
        }
        int end = value.offsetByCodePoints(0, Math.max(1, maxCodePoints - 1));
        return value.substring(0, end) + "…";
    }
}
