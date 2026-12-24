package com.shoppilot.gateway.knowledge;

import com.shoppilot.gateway.ingest.MarkdownChunker;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * AC-KB-1：Markdown/CSV FAQ 的严格解析、校验与切块预算。
 *
 * <p>全部检查在网关内存里完成；校验失败时不调用 biz-mock，确保数据库与索引都不会出现半成品。
 * 切块使用与发布相同的 {@link MarkdownChunker}，预览 ruleId 因此可被最终引用回溯。
 */
public final class KbUploadParser {

    public static final int MAX_BYTES = 1_048_576;
    public static final int MAX_ENTRIES = 200;
    public static final int MAX_CHUNKS = 500;

    private static final Set<String> INTENTS = Set.of(
            "POLICY_RETURN", "POLICY_SHIPPING", "POLICY_PROMO", "POLICY_FRESH", "POLICY_HOTEL");
    private static final Set<String> DOMAINS = Set.of("ECOMMERCE", "HOTEL");
    private static final List<String> CSV_HEADER = List.of("title", "body", "intent", "domain");

    private KbUploadParser() {
    }

    public static ParsedUpload parse(String fileName, byte[] raw, String queryTitle,
                                     String queryIntent, String queryDomain) {
        if (fileName == null || fileName.isBlank()) {
            throw error(400, "kb.upload.format", "fileName 必填，且扩展名须为 .md/.markdown/.csv");
        }
        String format = formatOf(fileName);
        if (raw == null || raw.length == 0) {
            throw error(400, "kb.upload.empty", "上传文件为空");
        }
        if (raw.length > MAX_BYTES) {
            throw error(413, "kb.upload.too_large", "上传文件超过 1 MiB");
        }
        String text = decodeUtf8(raw);
        if (text.isBlank()) {
            throw error(400, "kb.upload.empty", "上传文件仅含空白");
        }
        return "CSV".equals(format)
                ? parseCsv(fileName, text)
                : parseMarkdown(fileName, text, queryTitle, queryIntent, queryDomain);
    }

    public static String formatOf(String fileName) {
        String lower = fileName.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".md") || lower.endsWith(".markdown")) {
            return "MD";
        }
        if (lower.endsWith(".csv")) {
            return "CSV";
        }
        throw error(400, "kb.upload.format", "只支持 .md、.markdown 或 .csv");
    }

    public static List<RuleChunk> chunks(Entry entry, String revisionId) {
        return chunks(entry.title(), entry.body(), entry.intent(), entry.domain(), revisionId);
    }

    private static List<RuleChunk> chunks(String title, String body, String intent, String domain,
                                          String sourceDoc) {
        Map<String, String> frontMatter = new LinkedHashMap<>();
        frontMatter.put("title", title);
        frontMatter.put("intent", intent);
        frontMatter.put("domain", domain);
        frontMatter.put("scope", "SHOP");
        return MarkdownChunker.chunk(sourceDoc, body, frontMatter, 0L);
    }

    private static ParsedUpload parseMarkdown(String fileName, String text, String queryTitle,
                                              String queryIntent, String queryDomain) {
        FrontMatter frontMatter = frontMatter(text);
        String content = frontMatter.content();
        if (!hasNonEmptySecondLevelSection(content)) {
            throw error(400, "kb.upload.empty", "Markdown 至少需要一个非空的 ## 小节");
        }
        Map<String, String> meta = frontMatter.values();
        String title = firstNonBlank(meta.get("title"), queryTitle, firstHeading(content), baseName(fileName));
        if (title == null || title.length() > 200) {
            throw error(400, "kb.upload.entry_invalid", "FAQ 标题必填且不超过 200 字");
        }
        String scope = meta.get("scope");
        if (scope != null && !scope.isBlank() && !"SHOP".equals(scope.trim())) {
            throw error(400, "kb.upload.scope_forbidden", "上传 FAQ 只能是本店范围（scope=SHOP）");
        }
        String intent = normalize(firstNonBlank(meta.get("intent"), queryIntent));
        String domain = normalize(firstNonBlank(meta.get("domain"), queryDomain));
        validateClassification(intent, domain);
        String body = content.strip();
        if (body.isEmpty() || body.length() > 20_000) {
            throw error(400, "kb.upload.entry_invalid", "FAQ 正文必填且不超过 20000 字");
        }
        Entry entry = new Entry(title, body, intent, domain);
        checkChunkBudget(List.of(entry));
        return new ParsedUpload(fileName, "MD", List.of(entry));
    }

    private static ParsedUpload parseCsv(String fileName, String text) {
        String input = text.startsWith("\uFEFF") ? text.substring(1) : text;
        if (input.isBlank()) {
            throw error(400, "kb.upload.empty", "CSV 仅含空白");
        }
        List<List<String>> rows = parseCsvRows(input);
        if (rows.isEmpty()) {
            throw error(400, "kb.upload.empty", "CSV 为空");
        }
        if (!CSV_HEADER.equals(rows.get(0))) {
            throw error(400, "kb.upload.csv_header", "CSV 表头必须严格为 title,body,intent,domain");
        }
        if (rows.size() == 1) {
            throw error(400, "kb.upload.empty", "CSV 只有表头，没有 FAQ 数据行");
        }
        if (rows.size() - 1 > MAX_ENTRIES) {
            throw error(413, "kb.upload.too_large", "FAQ 条目超过 200 条");
        }
        List<Entry> entries = new ArrayList<>(rows.size() - 1);
        for (int index = 1; index < rows.size(); index++) {
            List<String> row = rows.get(index);
            if (row.size() != CSV_HEADER.size()) {
                throw error(400, "kb.upload.csv_row", "CSV 第 " + (index + 1) + " 行必须恰好 4 列");
            }
            String title = row.get(0).strip();
            String body = row.get(1).strip();
            String intent = normalize(row.get(2));
            String domain = normalize(row.get(3));
            if (title.isEmpty() || title.length() > 200 || body.isEmpty() || body.length() > 20_000) {
                throw error(400, "kb.upload.entry_invalid",
                        "CSV 第 " + (index + 1) + " 行标题/正文为空或超过长度上限");
            }
            validateClassification(intent, domain);
            entries.add(new Entry(title, body, intent, domain));
        }
        checkChunkBudget(entries);
        return new ParsedUpload(fileName, "CSV", List.copyOf(entries));
    }

    private static void checkChunkBudget(List<Entry> entries) {
        int chunks = 0;
        for (int index = 0; index < entries.size(); index++) {
            Entry entry = entries.get(index);
            chunks += chunks(entry.title(), entry.body(), entry.intent(), entry.domain(), "candidate-" + index).size();
            if (chunks > MAX_CHUNKS) {
                throw error(413, "kb.upload.too_large", "切块数量超过 500");
            }
        }
    }

    private static void validateClassification(String intent, String domain) {
        if (!INTENTS.contains(intent) || !DOMAINS.contains(domain)) {
            throw error(400, "kb.upload.entry_invalid", "intent 或 domain 不在允许范围内");
        }
    }

    private static String decodeUtf8(byte[] raw) {
        try {
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(raw))
                    .toString();
        } catch (CharacterCodingException invalidEncoding) {
            throw error(400, "kb.upload.encoding", "文件不是合法 UTF-8 编码");
        }
    }

    private static boolean hasNonEmptySecondLevelSection(String markdown) {
        boolean inSection = false;
        boolean contentSeen = false;
        for (String line : markdown.split("\\r\\n|\\n|\\r", -1)) {
            String stripped = line.strip();
            if (stripped.startsWith("## ")) {
                if (inSection && contentSeen) {
                    return true;
                }
                inSection = stripped.substring(3).strip().length() > 0;
                contentSeen = false;
            } else if (inSection && !stripped.isEmpty()) {
                contentSeen = true;
            }
        }
        return inSection && contentSeen;
    }

    private static String firstHeading(String markdown) {
        for (String line : markdown.split("\\r\\n|\\n|\\r", -1)) {
            String stripped = line.strip();
            if (stripped.startsWith("# ")) {
                String heading = stripped.substring(2).strip();
                if (!heading.isEmpty()) {
                    return heading;
                }
            }
        }
        return null;
    }

    private static FrontMatter frontMatter(String text) {
        String[] lines = text.split("\\r\\n|\\n|\\r", -1);
        if (lines.length == 0 || !lines[0].strip().equals("---")) {
            return new FrontMatter(Map.of(), text);
        }
        int end = -1;
        for (int index = 1; index < lines.length; index++) {
            if (lines[index].strip().equals("---")) {
                end = index;
                break;
            }
        }
        if (end < 0) {
            throw error(400, "kb.upload.format", "Markdown front matter 未闭合");
        }
        Map<String, String> values = new LinkedHashMap<>();
        for (int index = 1; index < end; index++) {
            String line = lines[index];
            if (line.isBlank()) {
                continue;
            }
            int colon = line.indexOf(':');
            if (colon <= 0) {
                throw error(400, "kb.upload.format", "Markdown front matter 行缺少 key: value");
            }
            values.put(line.substring(0, colon).strip().toLowerCase(Locale.ROOT),
                    line.substring(colon + 1).strip());
        }
        String content = String.join("\n", java.util.Arrays.copyOfRange(lines, end + 1, lines.length));
        return new FrontMatter(values, content);
    }

    private static List<List<String>> parseCsvRows(String input) {
        List<List<String>> rows = new ArrayList<>();
        List<String> fields = new ArrayList<>();
        StringBuilder field = new StringBuilder();
        boolean inQuotes = false;
        boolean quoteClosed = false;
        int index = 0;
        while (index < input.length()) {
            char current = input.charAt(index);
            if (inQuotes) {
                if (current == '"') {
                    if (index + 1 < input.length() && input.charAt(index + 1) == '"') {
                        field.append('"');
                        index += 2;
                    } else {
                        inQuotes = false;
                        quoteClosed = true;
                        index++;
                    }
                } else if (current == '\r' || current == '\n') {
                    if (current == '\r' && index + 1 < input.length() && input.charAt(index + 1) == '\n') {
                        index++;
                    }
                    field.append('\n');
                    index++;
                } else {
                    field.append(current);
                    index++;
                }
                continue;
            }
            if (quoteClosed) {
                if (current == ',') {
                    fields.add(field.toString());
                    field.setLength(0);
                    quoteClosed = false;
                    index++;
                } else if (current == '\r' || current == '\n') {
                    index = consumeNewline(input, index);
                    finishRecord(rows, fields, field);
                    quoteClosed = false;
                } else {
                    throw error(400, "kb.upload.csv_quote", "闭合引号后必须紧跟逗号或换行");
                }
                continue;
            }
            if (current == '"') {
                if (field.length() == 0) {
                    inQuotes = true;
                    index++;
                } else {
                    throw error(400, "kb.upload.csv_quote", "未加引号的字段中出现引号");
                }
            } else if (current == ',') {
                fields.add(field.toString());
                field.setLength(0);
                index++;
            } else if (current == '\r' || current == '\n') {
                index = consumeNewline(input, index);
                finishRecord(rows, fields, field);
            } else {
                field.append(current);
                index++;
            }
        }
        if (inQuotes) {
            throw error(400, "kb.upload.csv_quote", "CSV 引号未闭合");
        }
        if (quoteClosed || field.length() > 0 || !fields.isEmpty()) {
            finishRecord(rows, fields, field);
        }
        return rows;
    }

    private static int consumeNewline(String input, int index) {
        if (input.charAt(index) == '\r' && index + 1 < input.length() && input.charAt(index + 1) == '\n') {
            return index + 2;
        }
        return index + 1;
    }

    private static void finishRecord(List<List<String>> rows, List<String> fields, StringBuilder field) {
        fields.add(field.toString());
        rows.add(List.copyOf(fields));
        fields.clear();
        field.setLength(0);
    }

    private static String normalize(String value) {
        return value == null ? "" : value.strip().toUpperCase(Locale.ROOT);
    }

    private static String firstNonBlank(String... values) {
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                return value.strip();
            }
        }
        return null;
    }

    private static String baseName(String fileName) {
        String normalized = fileName.replace('\\', '/');
        int slash = normalized.lastIndexOf('/');
        String name = slash >= 0 ? normalized.substring(slash + 1) : normalized;
        int dot = name.lastIndexOf('.');
        return dot > 0 ? name.substring(0, dot) : name;
    }

    private static KbUploadException error(int status, String code, String message) {
        return new KbUploadException(status, code, message);
    }

    private record FrontMatter(Map<String, String> values, String content) {
    }

    public record Entry(String title, String body, String intent, String domain) {
    }

    public record ParsedUpload(String fileName, String format, List<Entry> entries) {
        public ParsedUpload {
            entries = List.copyOf(entries);
        }
    }
}
