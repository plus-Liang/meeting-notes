package com.meetingnotes.web.internal;

import com.meetingnotes.common.ApiException;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * D-370 受控读原文：from/count 入参边界。
 *
 * <p>口径：from 缺省 1（1..100000），count 缺省 20（1..20）；非法一律 400 INVALID_PARAM。
 */
class AgentInternalParamsSliceTest {

    @Test
    void fromDefaultsToOne() {
        assertThat(AgentInternalParams.parseSliceFrom(null)).isEqualTo(1);
        assertThat(AgentInternalParams.parseSliceFrom("")).isEqualTo(1);
    }

    @Test
    void fromAcceptsBounds() {
        assertThat(AgentInternalParams.parseSliceFrom("1")).isEqualTo(1);
        assertThat(AgentInternalParams.parseSliceFrom("100000")).isEqualTo(100000);
    }

    @Test
    void fromRejectsOutOfRangeOrGarbage() {
        for (String bad : new String[]{"0", "100001", "-1", "abc", "1.5", "9999999999"}) {
            assertThatThrownBy(() -> AgentInternalParams.parseSliceFrom(bad))
                    .as("from=%s", bad)
                    .isInstanceOf(ApiException.class)
                    .hasMessageContaining("1..100000");
        }
    }

    @Test
    void countDefaultsToTwentyAndAcceptsBounds() {
        assertThat(AgentInternalParams.parseSliceCount(null)).isEqualTo(20);
        assertThat(AgentInternalParams.parseSliceCount("")).isEqualTo(20);
        assertThat(AgentInternalParams.parseSliceCount("1")).isEqualTo(1);
        assertThat(AgentInternalParams.parseSliceCount("20")).isEqualTo(20);
    }

    @Test
    void countRejectsOutOfRangeOrGarbage() {
        for (String bad : new String[]{"0", "21", "-3", "x", "2.0"}) {
            assertThatThrownBy(() -> AgentInternalParams.parseSliceCount(bad))
                    .as("count=%s", bad)
                    .isInstanceOf(ApiException.class)
                    .hasMessageContaining("1..20");
        }
    }

    @Test
    void resultSnippetsDefaultsToZeroAndAcceptsBounds() {
        assertThat(AgentInternalParams.parseResultSnippets(null)).isEqualTo(0);
        assertThat(AgentInternalParams.parseResultSnippets("")).isEqualTo(0);
        assertThat(AgentInternalParams.parseResultSnippets("0")).isEqualTo(0);
        assertThat(AgentInternalParams.parseResultSnippets("8")).isEqualTo(8);
        assertThat(AgentInternalParams.parseResultSnippets("20")).isEqualTo(20);
    }

    @Test
    void resultSnippetsRejectsOutOfRangeOrGarbage() {
        for (String bad : new String[]{"-1", "21", "abc", "1.5", "999"}) {
            assertThatThrownBy(() -> AgentInternalParams.parseResultSnippets(bad))
                    .as("snippets=%s", bad)
                    .isInstanceOf(ApiException.class)
                    .hasMessageContaining("0..20");
        }
    }
}
