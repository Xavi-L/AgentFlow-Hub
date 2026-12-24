package com.agentflow.agent.rag;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class LexicalQueryBuilderTest {

    @Test
    void extractsExactErrorCodesAndSafeOrTsQueryWithoutBreakingOnSpecialCharacters() {
        var query = LexicalQueryBuilder.build("帮我分析 E_PAY_TIMEOUT 与 RULE-07 (3000ms)! 'quoted' & | : *");

        assertThat(query.isEmpty()).isFalse();
        assertThat(query.exactLikePatterns())
                .contains("%E\\_PAY\\_TIMEOUT%", "%RULE-07%", "%3000ms%");
        assertThat(query.orTsQuery())
                .contains("e_pay_timeout")
                .contains("3000ms")
                .doesNotContain("'")
                .doesNotContain("&")
                .doesNotContain(":")
                .doesNotContain("*");
        assertThat(query.trgmQuery()).startsWith("帮我分析 E_PAY_TIMEOUT");
    }

    @Test
    void handlesBlankAndUnderscoreOnlyQueriesSafely() {
        assertThat(LexicalQueryBuilder.build("   ").isEmpty()).isTrue();
        var underscores = LexicalQueryBuilder.build("___ ---");
        assertThat(underscores.orTsQuery()).isBlank();
    }
}
