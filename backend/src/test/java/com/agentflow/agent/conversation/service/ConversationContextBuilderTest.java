package com.agentflow.agent.conversation.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.agentflow.agent.engine.TaskExecutionProperties;
import com.agentflow.agent.snapshot.AgentTaskExecutionSnapshot.ConversationContextSnapshot;
import com.agentflow.agent.task.model.AgentTask;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;

class ConversationContextBuilderTest {

    @Test
    void shouldIncludeOnlyCompletedPriorTurnsInAscendingOrderAndRespectTurnLimit() {
        TaskExecutionProperties props = new TaskExecutionProperties();
        props.setMaxConversationHistoryTurns(2);
        props.setMaxConversationHistoryTokens(2048);
        ConversationContextBuilder builder = new ConversationContextBuilder(props);

        List<AgentTask> candidates = List.of(
                turn(101L, 1, "COMPLETED", "Turn 1 question", "Turn 1 answer"),
                turn(102L, 2, "FAILED", "Turn 2 failed", "Should never appear"),
                turn(103L, 3, "COMPLETED", "Turn 3 question", "Turn 3 answer"),
                turn(104L, 4, "CANCELLED", "Turn 4 cancelled", "Should never appear"),
                turn(105L, 5, "COMPLETED", "Turn 5 question", "Turn 5 answer"),
                turn(106L, 6, "COMPLETED", "Future turn", "Should be excluded")
        );

        ConversationContextSnapshot context = builder.build(9001L, 6, candidates, 3L, 8000, 2000);

        assertThat(context.conversationId()).isEqualTo("9001");
        assertThat(context.turnIndex()).isEqualTo(6);
        assertThat(context.windowPolicyVersion()).isEqualTo(ConversationContextBuilder.WINDOW_POLICY_VERSION);
        assertThat(context.maxHistoryTurns()).isEqualTo(2);
        assertThat(context.maxHistoryTokens()).isEqualTo(600);
        assertThat(context.omittedTurnCount()).isEqualTo(1);
        assertThat(context.historyTurns()).hasSize(2);
        assertThat(context.historyTurns().get(0).turnIndex()).isEqualTo(3);
        assertThat(context.historyTurns().get(1).turnIndex()).isEqualTo(5);
    }

    @Test
    void shouldEnforceTokenBudgetAndDeterministicallyTruncateOversizedNewestTurn() {
        TaskExecutionProperties props = new TaskExecutionProperties();
        props.setMaxConversationHistoryTurns(6);
        props.setMaxConversationHistoryTokens(256);
        ConversationContextBuilder builder = new ConversationContextBuilder(props);

        String longAnswer = "A".repeat(500);
        ConversationContextSnapshot context = builder.build(
                9002L,
                3,
                List.of(
                        turn(201L, 1, "COMPLETED", "Earlier question", "Earlier answer"),
                        turn(202L, 2, "COMPLETED", "Latest question", longAnswer)
                ),
                2L,
                8000,
                2000
        );

        assertThat(context.maxHistoryTokens()).isEqualTo(256);
        assertThat(context.historyTurns()).hasSize(1);
        assertThat(context.historyTurns().getFirst().turnIndex()).isEqualTo(2);
        assertThat(context.historyTurns().getFirst().finalAnswer()).endsWith("...");
        int bytes = context.historyTurns().getFirst().userInput().getBytes(StandardCharsets.UTF_8).length
                + context.historyTurns().getFirst().finalAnswer().getBytes(StandardCharsets.UTF_8).length;
        assertThat(bytes).isLessThanOrEqualTo(256 - 24);
        assertThat(context.omittedTurnCount()).isEqualTo(1);
    }

    @Test
    void shouldCapHistoryTokensBelowAgentBudgetShareSoFinalReserveIsProtected() {
        TaskExecutionProperties props = new TaskExecutionProperties();
        props.setMaxConversationHistoryTurns(6);
        props.setMaxConversationHistoryTokens(8192);
        ConversationContextBuilder builder = new ConversationContextBuilder(props);

        ConversationContextSnapshot context = builder.build(9003L, 1, List.of(), 0L, 1024, 256);
        // nonFinal = 768 <= 4200 -> headroomShare = min(256, 768/6) = 128
        assertThat(context.maxHistoryTokens()).isEqualTo(128);
        assertThat(context.historyTurns()).isEmpty();
        assertThat(context.omittedTurnCount()).isEqualTo(0);
    }

    @Test
    void shouldRedactCredentialsAndHiddenThinkingTags() {
        TaskExecutionProperties props = new TaskExecutionProperties();
        ConversationContextBuilder builder = new ConversationContextBuilder(props);

        ConversationContextSnapshot context = builder.build(
                9004L,
                2,
                List.of(turn(
                        301L,
                        1,
                        "COMPLETED",
                        "Check order with Bearer secretToken123 and api_key=my-secret-value",
                        "<think>private chain</think>Please provide orderNo. sk-1234567890abcdef"
                )),
                1L,
                8000,
                2000
        );

        assertThat(context.historyTurns()).hasSize(1);
        String userInput = context.historyTurns().getFirst().userInput();
        String finalAnswer = context.historyTurns().getFirst().finalAnswer();
        assertThat(userInput).doesNotContain("secretToken123", "my-secret-value");
        assertThat(finalAnswer).doesNotContain("private chain", "sk-1234567890abcdef");
        assertThat(finalAnswer).contains("Please provide orderNo.");
    }

    @Test
    void shouldDeriveSafeBoundedTitleFromFirstTurnInput() {
        String longTitle = ConversationContextBuilder.deriveTitleFromInput(
                "  <think>secret</think> 帮我排查   支付失败原因 " + "详情".repeat(50),
                "新会话"
        );
        assertThat(longTitle).doesNotContain("secret");
        assertThat(longTitle.codePointCount(0, longTitle.length())).isLessThanOrEqualTo(60);
        assertThat(ConversationContextBuilder.deriveTitleFromInput("   ", "新会话")).isEqualTo("新会话");
    }

    private static AgentTask turn(long id, int turnIndex, String status, String input, String answer) {
        AgentTask task = new AgentTask();
        task.setId(id);
        task.setTurnIndex(turnIndex);
        task.setStatus(status);
        task.setUserInput(input);
        task.setFinalAnswer(answer);
        return task;
    }
}
