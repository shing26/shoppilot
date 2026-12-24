package com.shoppilot.gateway.knowledge;

import com.shoppilot.gateway.ingest.MarkdownChunker;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** AC-KB-1：异常上传全部在解析阶段明确拒绝，绝不进入 biz-mock。 */
class KbUploadParserTest {

    private static final String MARKDOWN = """
            ---
            title: 退货上门取件
            intent: POLICY_RETURN
            domain: ECOMMERCE
            scope: SHOP
            tenant_id: T999
            ---
            ## 上门取件
            买家签收后七天内可预约上门取件，运费按平台规则从退款中扣除。
            """;

    @Test
    @DisplayName("Markdown：严格 UTF-8 + front matter，租户覆盖值被忽略，切块与发布口径一致")
    void parsesMarkdownAndComputesPreviewChunks() {
        KbUploadParser.ParsedUpload parsed = KbUploadParser.parse(
                "return-pickup.md", MARKDOWN.getBytes(StandardCharsets.UTF_8), null, null, null);

        assertThat(parsed.format()).isEqualTo("MD");
        assertThat(parsed.entries()).hasSize(1);
        KbUploadParser.Entry entry = parsed.entries().get(0);
        assertThat(entry.title()).isEqualTo("退货上门取件");
        assertThat(entry.body()).contains("## 上门取件").doesNotContain("tenant_id");
        List<RuleChunk> expected = MarkdownChunker.chunk("rev-KU-1", entry.body(),
                Map.of("title", entry.title(), "intent", entry.intent(), "domain", entry.domain(),
                        "scope", "SHOP", "tenant_id", "T001"), 0L);
        List<RuleChunk> actual = KbUploadParser.chunks(entry, "rev-KU-1");
        assertThat(actual).extracting(RuleChunk::ruleId).containsExactlyElementsOf(
                expected.stream().map(RuleChunk::ruleId).toList());
        assertThat(actual).allMatch(chunk -> "SHOP".equals(chunk.scope()));
    }

    @Test
    @DisplayName("CSV：BOM、RFC4180 引号内逗号/换行与多行 FAQ 均可解析")
    void parsesRfc4180CsvWithBom() {
        String csv = "\uFEFFtitle,body,intent,domain\r\n"
                + "\"退货,规则\",\"第一行说明\n第二行补充\",POLICY_RETURN,ECOMMERCE\r\n"
                + "换货,签收后十天可申请换货,POLICY_RETURN,ECOMMERCE\r\n";

        KbUploadParser.ParsedUpload parsed = KbUploadParser.parse(
                "faq.csv", csv.getBytes(StandardCharsets.UTF_8), null, null, null);

        assertThat(parsed.format()).isEqualTo("CSV");
        assertThat(parsed.entries()).hasSize(2);
        assertThat(parsed.entries().get(0).title()).isEqualTo("退货,规则");
        assertThat(parsed.entries().get(0).body()).contains("第一行说明\n第二行补充");
    }

    @Test
    @DisplayName("Markdown：缺省元数据回退 query，标题再回退首个 H1")
    void usesQueryFallbacksAndFirstHeading() {
        String markdown = "# 发票规则\n## 开票\n买家可在确认收货后申请电子发票。\n";
        KbUploadParser.ParsedUpload parsed = KbUploadParser.parse("invoice.md",
                markdown.getBytes(StandardCharsets.UTF_8), null, "POLICY_RETURN", "ECOMMERCE");

        assertThat(parsed.entries().get(0).title()).isEqualTo("发票规则");
        assertThat(parsed.entries().get(0).intent()).isEqualTo("POLICY_RETURN");
        assertThat(parsed.entries().get(0).domain()).isEqualTo("ECOMMERCE");
    }

    @Test
    @DisplayName("错误矩阵：空/超大/非 UTF-8/无小节/scope 越权/非法枚举均返回明确 code")
    void rejectsInvalidFilesWithExactCodes() {
        assertFailure("a.txt", new byte[]{1}, 400, "kb.upload.format");
        assertFailure("a.md", new byte[0], 400, "kb.upload.empty");
        assertFailure("a.md", " \n\t".getBytes(StandardCharsets.UTF_8), 400, "kb.upload.empty");
        assertFailure("a.md", new byte[KbUploadParser.MAX_BYTES + 1], 413, "kb.upload.too_large");
        assertFailure("a.md", new byte[]{(byte) 0xff, (byte) 0xfe}, 400, "kb.upload.encoding");
        assertFailure("a.md", "正文没有二级标题".getBytes(StandardCharsets.UTF_8), 400, "kb.upload.empty");
        assertFailure("a.md", """
                ---
                intent: POLICY_RETURN
                domain: ECOMMERCE
                scope: PLATFORM
                ---
                ## 小节
                正文
                """.getBytes(StandardCharsets.UTF_8), 400, "kb.upload.scope_forbidden");
        assertFailure("a.md", "## 小节\n正文".getBytes(StandardCharsets.UTF_8), 400, "kb.upload.entry_invalid");
        assertFailure("a.md", """
                ---
                intent: POLICY_RETURN
                domain: UNKNOWN
                ---
                ## 小节
                正文
                """.getBytes(StandardCharsets.UTF_8), 400, "kb.upload.entry_invalid");
    }

    @Test
    @DisplayName("CSV 错误矩阵：表头、引号、列数、空文件与超限各有明确 code")
    void rejectsMalformedCsv() {
        assertFailure("a.csv", "title,body,intent\nx,y,POLICY_RETURN\n".getBytes(StandardCharsets.UTF_8),
                400, "kb.upload.csv_header");
        assertFailure("a.csv", "body,title,intent,domain\n".getBytes(StandardCharsets.UTF_8),
                400, "kb.upload.csv_header");
        assertFailure("a.csv", "title,body,intent,domain\n\"x,y,POLICY_RETURN,ECOMMERCE\n"
                .getBytes(StandardCharsets.UTF_8), 400, "kb.upload.csv_quote");
        assertFailure("a.csv", "title,body,intent,domain\nx\"y,body,POLICY_RETURN,ECOMMERCE\n"
                .getBytes(StandardCharsets.UTF_8), 400, "kb.upload.csv_quote");
        assertFailure("a.csv", "title,body,intent,domain\nx,y,POLICY_RETURN\n".getBytes(StandardCharsets.UTF_8),
                400, "kb.upload.csv_row");
        assertFailure("a.csv", "title,body,intent,domain\n\n".getBytes(StandardCharsets.UTF_8),
                400, "kb.upload.csv_row");
        assertFailure("a.csv", "title,body,intent,domain\n".getBytes(StandardCharsets.UTF_8),
                400, "kb.upload.empty");
        assertFailure("a.csv", "title,body,intent,domain\n\"\",body,POLICY_RETURN,ECOMMERCE\n"
                .getBytes(StandardCharsets.UTF_8), 400, "kb.upload.entry_invalid");
    }

    @Test
    @DisplayName("预算：条目 >200 或切块 >500 均返回 413，且不落半成品")
    void enforcesEntryAndChunkBudgets() {
        StringBuilder tooMany = new StringBuilder("title,body,intent,domain\n");
        for (int i = 0; i < 201; i++) {
            tooMany.append("t").append(i).append(",b,POLICY_RETURN,ECOMMERCE\n");
        }
        assertFailure("a.csv", tooMany.toString().getBytes(StandardCharsets.UTF_8),
                413, "kb.upload.too_large");

        String section = "## 小节\n" + "正文".repeat(65) + "\n";
        String body = section.repeat(3);
        StringBuilder tooManyChunks = new StringBuilder("title,body,intent,domain\n");
        for (int i = 0; i < 200; i++) {
            tooManyChunks.append("t").append(i).append(",\"").append(body)
                    .append("\",POLICY_RETURN,ECOMMERCE\n");
        }
        assertFailure("a.csv", tooManyChunks.toString().getBytes(StandardCharsets.UTF_8),
                413, "kb.upload.too_large");
    }

    private static void assertFailure(String fileName, byte[] bytes, int status, String code) {
        assertThatThrownBy(() -> KbUploadParser.parse(fileName, bytes, null, null, null))
                .isInstanceOfSatisfying(KbUploadException.class, failure -> {
                    assertThat(failure.status()).isEqualTo(status);
                    assertThat(failure.code()).isEqualTo(code);
                });
    }
}
