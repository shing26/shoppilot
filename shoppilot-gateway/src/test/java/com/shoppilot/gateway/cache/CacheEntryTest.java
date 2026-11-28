package com.shoppilot.gateway.cache;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shoppilot.gateway.knowledge.Domain;
import com.shoppilot.tool.Intent;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** 票 237 / U8：旧 L1 条目没有 sourceDocs 时只登记边界，不做回填。 */
class CacheEntryTest {

    /** 与生产 L1 的 mapper 同口径：注册 JavaTime 模块才能读 ISO-8601 的 createdAt。 */
    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();

    @Test
    @DisplayName("旧条目 JSON 缺 sourceDocs：反序列化不抛异常，字段为 null（由输出层折成空串）")
    void oldEntryWithoutSourceDocsDeserializesSafely() throws Exception {
        String oldJson = """
                {
                  "answer": "七天无理由，自签收次日起算",
                  "query": "七天无理由怎么算",
                  "intent": "POLICY_RETURN",
                  "tenantId": "T001",
                  "scope": "platform",
                  "domain": "ECOMMERCE",
                  "kbEpoch": 7,
                  "sourceRuleIds": ["return-01-7day-basic"],
                  "sourceHeadings": ["七天无理由退货的适用起点"],
                  "modelId": "qwen-plus",
                  "createdAt": "2026-10-16T00:00:00Z"
                }
                """;

        CacheEntry entry = mapper.readValue(oldJson, CacheEntry.class);

        assertNull(entry.sourceDocs(), "旧条目没有 sourceDocs，读取层不做回填");
        assertEquals(List.of("return-01-7day-basic"), entry.sourceRuleIds());
        assertEquals(7L, entry.kbEpoch());
    }

    @Test
    @DisplayName("新写入条目把 null sourceDocs 归一为空列表")
    void newEntryNormalizesNullSourceDocs() {
        CacheEntry entry = CacheEntry.of("answer", Intent.POLICY_RETURN, "T001", "platform",
                Domain.ECOMMERCE, 7L, List.of("r1"), List.of("h1"), null, "qwen-plus", "q");

        assertEquals(List.of(), entry.sourceDocs());
    }
}
