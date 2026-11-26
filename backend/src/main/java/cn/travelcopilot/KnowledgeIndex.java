package cn.travelcopilot;

import static cn.travelcopilot.BusinessException.require;

import cn.travelcopilot.KnowledgeModels.*;

import java.nio.ByteBuffer;
import java.nio.charset.*;
import java.util.*;

/** 离线演示索引：中文二元词/英文词的 512 维哈希向量，加原始词覆盖率重排；不是神经语义模型。 */
public final class KnowledgeIndex {
    private KnowledgeIndex() {}

    private static final int DIMENSIONS = 512;
    private static final Set<String> STOP_WORDS =
            Set.of("多少", "什么", "可以", "如何", "是否", "需要", "怎么", "哪些", "能够", "请问");

    /** 严格 UTF-8 解码，拒绝二进制、控制字符、空文件及超限文件；解析失败不产生数据库版本。 */
    public static String decode(String fileName, byte[] bytes) {
        require(
                fileName != null && fileName.matches("(?i)[^/\\\\\\p{Cntrl}]{1,150}\\.(txt|md)"),
                400,
                "POLICY_FILE",
                "制度仅支持 UTF-8 TXT/Markdown，文件名不能包含路径");
        require(
                bytes.length > 0 && bytes.length <= 131072,
                413,
                "POLICY_SIZE",
                "制度文件大小须为 1–128KiB");
        try {
            String text =
                    StandardCharsets.UTF_8
                            .newDecoder()
                            .onMalformedInput(CodingErrorAction.REPORT)
                            .onUnmappableCharacter(CodingErrorAction.REPORT)
                            .decode(ByteBuffer.wrap(bytes))
                            .toString();
            require(
                    !text.isBlank() && text.length() <= 20000,
                    400,
                    "POLICY_TEXT",
                    "制度正文须为 1–20000 字符");
            require(
                    text.codePoints()
                            .noneMatch(
                                    c ->
                                            Character.isISOControl(c)
                                                    && c != '\n'
                                                    && c != '\r'
                                                    && c != '\t'),
                    400,
                    "POLICY_TEXT",
                    "制度包含不可解析的控制字符");
            return text.replace("\uFEFF", "").replace("\r\n", "\n");
        } catch (CharacterCodingException ex) {
            throw new BusinessException(400, "POLICY_ENCODING", "请上传 UTF-8 编码文本");
        }
    }

    /** 按非空段落切分；长段落以 500 字符窗口、60 字符重叠拆分，引用编号对应这些索引段。 */
    public static List<String> split(String text) {
        List<String> chunks = new ArrayList<>();
        for (String paragraph : text.split("\\n\\s*\\n")) {
            String content = paragraph.strip();
            if (content.isEmpty()) continue;
            for (int start = 0; start < content.length(); start += 440) {
                int end = Math.min(start + 500, content.length());
                chunks.add(content.substring(start, end));
                if (end == content.length()) break;
            }
        }
        require(!chunks.isEmpty() && chunks.size() <= 100, 400, "POLICY_CHUNKS", "制度最多支持 100 个索引段");
        return List.copyOf(chunks);
    }

    /** 原文与问题使用相同分词；别名只扩展明确的演示领域词，不推测用户事实。 */
    static Set<String> terms(String text) {
        String normalized =
                text.toLowerCase(Locale.ROOT)
                        .replace("住宿", "酒店")
                        .replace("宾馆", "酒店")
                        .replace("火车", "高铁")
                        .replace("动车", "高铁")
                        .replace("票据", "发票")
                        .replace("报帐", "报销");
        Set<String> terms = new HashSet<>();
        var matcher =
                java.util.regex.Pattern.compile("[\\p{IsHan}]+|[a-z0-9]+").matcher(normalized);
        while (matcher.find()) {
            String word = matcher.group();
            if (word.codePoints()
                    .allMatch(c -> Character.UnicodeScript.of(c) == Character.UnicodeScript.HAN)) {
                for (int i = 0; i + 1 < word.length(); i++) terms.add(word.substring(i, i + 2));
            } else terms.add(word);
        }
        terms.removeAll(STOP_WORDS);
        return terms;
    }

    /** L2 归一化词特征哈希，向量落库；哈希碰撞还需原始词重排过滤，不能只凭余弦作答。 */
    public static double[] vector(String text) {
        double[] vector = new double[DIMENSIONS];
        for (String term : terms(text)) vector[Math.floorMod(term.hashCode(), DIMENSIONS)] += 1;
        double norm = Math.sqrt(Arrays.stream(vector).map(v -> v * v).sum());
        if (norm > 0) for (int i = 0; i < vector.length; i++) vector[i] /= norm;
        return vector;
    }

    /** 只接收上游已完成组织、部门、发布版本与日期过滤的片段。返回至多五条真实出处。 */
    public static List<Citation> retrieve(String question, List<Source> sources) {
        Set<String> queryTerms = terms(question);
        double[] queryVector = vector(question);
        List<Citation> ranked = new ArrayList<>();
        for (Source source : sources)
            for (Chunk chunk : source.chunks()) {
                Set<String> words = terms(chunk.text());
                long matched = queryTerms.stream().filter(words::contains).count();
                double coverage = (double) matched / Math.max(1, queryTerms.size());
                // 至少一个领域词且覆盖率足够；保守拒答，避免相似但无依据的问题被强行回答。
                if (matched < 1 || coverage < 0.18) continue;
                double cosine = 0;
                for (int i = 0; i < DIMENSIONS; i++) cosine += queryVector[i] * chunk.vector()[i];
                double score = 0.65 * coverage + 0.35 * cosine;
                if (score < 0.16) continue;
                ranked.add(
                        new Citation(
                                source.document().id(),
                                source.document().title(),
                                chunk.version(),
                                chunk.paragraph(),
                                chunk.text(),
                                Math.round(score * 10000) / 10000.0));
            }
        return ranked.stream()
                .sorted(
                        Comparator.comparingDouble(Citation::score)
                                .reversed()
                                .thenComparing(Citation::documentId)
                                .thenComparingInt(Citation::paragraph))
                .limit(5)
                .toList();
    }

    /** 仅识别明确的金额上限模板冲突，不将一般自然语言理解伪装成语义推理。 */
    public static List<String> evidenceConflicts(String question, List<Source> sources) {
        List<String> conflicts = new ArrayList<>();
        for (String topic : List.of("酒店", "预算")) {
            if (!terms(question).contains(topic)) continue;
            String subject = topic.equals("酒店") ? "(?:酒店|住宿|宾馆)" : "预算";
            var pattern =
                    java.util.regex.Pattern.compile(
                            subject
                                    + "[^。\\n"
                                    + "]{0,25}?(?:不超过|上限为?|限额为?)[^\\d]{0,4}(\\d+(?:\\.\\d{1,2})?)元");
            Set<String> limits = new HashSet<>();
            for (Source source : sources)
                for (Chunk chunk : source.chunks()) {
                    var matcher = pattern.matcher(chunk.text());
                    while (matcher.find())
                        limits.add(
                                new java.math.BigDecimal(matcher.group(1))
                                        .stripTrailingZeros()
                                        .toPlainString());
                }
            if (limits.size() > 1) conflicts.add(topic + "原文上限不一致");
        }
        return conflicts;
    }
}
