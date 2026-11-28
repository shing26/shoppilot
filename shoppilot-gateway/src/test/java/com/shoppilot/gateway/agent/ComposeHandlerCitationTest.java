package com.shoppilot.gateway.agent;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** 票 237 / U8：旧 L1 条目缺 sourceDocs 时，引用详情只把 doc 折成空串。 */
class ComposeHandlerCitationTest {

    @Test
    @DisplayName("sourceDocs 为 null：ruleId/heading 原样保留，doc 为空串")
    void nullDocsBecomeEmptyDocWithoutDroppingCitations() {
        var details = ComposeHandler.citationDetailsOf(
                List.of("return-01-7day-basic"), List.of("七天无理由退货的适用起点"), null);

        assertEquals(1, details.size());
        assertEquals("return-01-7day-basic", details.get(0).ruleId());
        assertEquals("七天无理由退货的适用起点", details.get(0).heading());
        assertEquals("", details.get(0).doc());
    }
}
