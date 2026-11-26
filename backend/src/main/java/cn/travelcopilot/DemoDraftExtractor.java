package cn.travelcopilot;

import cn.travelcopilot.ConversationModels.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.temporal.TemporalAdjusters;
import java.util.*;
import java.util.regex.*;

/** 有限中文句式的确定性演示适配器，不调用模型；不识别的表达必须提示并保留原草稿。 */
@Component
public class DemoDraftExtractor {
    private static final String CITY = "杭州|上海|北京|广州|深圳|成都|南京";
    private static final String DATE =
            "\\d{4}-\\d{1,2}-\\d{1,2}|(?:\\d{4}年)?\\d{1,2}月\\d{1,2}[日号]?|今天|明天|后天|(?:下周|本周|周)[一二三四五六日天]";
    private final ObjectMapper json;
    private final DraftPolicy policy;

    public DemoDraftExtractor(ObjectMapper json, DraftPolicy policy) {
        this.json = json;
        this.policy = policy;
    }

    /** 仅返回本轮明确识别的变更；相对日期以服务端上海日期为基准。 */
    public Extraction extract(Draft current, String text) {
        ObjectNode patch = json.createObjectNode();
        List<String> notices = new ArrayList<>();
        match(
                text,
                "(?:从|出发地[是为：:]?|出发城市[是为：:]?)\\s*(" + CITY + ")",
                m -> patch.put("origin", m.group(1)));
        match(
                text,
                "(?:去|到|目的地(?:改成|改为|是|为|：|:)?|目的城市(?:改成|改为|是|为|：|:)?)\\s*(" + CITY + ")",
                m -> patch.put("destination", m.group(1)));
        match(text, "(" + CITY + ")\\s*(?:出发)", m -> patch.put("origin", m.group(1)));
        match(
                text,
                "(" + CITY + ")\\s*(?:到|至|→)\\s*(" + CITY + ")",
                m -> {
                    patch.put("origin", m.group(1));
                    patch.put("destination", m.group(2));
                });
        readDates(current, text, patch, notices);
        Matcher budget =
                Pattern.compile(
                                "(?:预算|限额)(?:改成|改为|调整到|调整为|降到|提高到|是|为|：|:)?\\s*(-?\\d+(?:\\.\\d+)?)\\s*(万|千)?(?:元|块)?")
                        .matcher(text);
        if (budget.find()) {
            try {
                BigDecimal amount = new BigDecimal(budget.group(1));
                if (budget.group(2) != null)
                    amount =
                            amount.multiply(
                                    new BigDecimal("万".equals(budget.group(2)) ? "10000" : "1000"));
                patch.put("budgetCents", amount.movePointRight(2).longValueExact());
            } catch (ArithmeticException ex) {
                throw new BusinessException(422, "DEMO_AMOUNT", "预算请填写最多两位小数、范围1至100000元的金额。");
            }
        }
        match(
                text,
                "(?:事由|出差目的|工作内容)(?:改为|改成|是|为|：|:)?\\s*([^，。；;\\n]{1,300})",
                m -> patch.put("purpose", m.group(1).strip()));
        if (!patch.has("purpose"))
            match(
                    text,
                    "((?:参加|拜访|开展|进行|洽谈|对接|验收|调研)[^，。；;\\n]{2,100})",
                    m -> patch.put("purpose", m.group(1).strip()));
        match(
                text,
                "(?:会议地点|会议地址)(?:改成|改为|是|为|在|：|:)?\\s*([^，。；;\\n]{1,200})",
                m -> patch.put("meetingLocation", m.group(1).strip()));
        match(
                text,
                "(?:偏好|要求)(?:改成|改为|是|为|：|:)?\\s*([^，。；;\\n]{1,600})",
                m -> patch.put("preferences", m.group(1).strip()));
        if (text.matches("(?s).*(更便宜|便宜一点|经济优先|最低价|省钱).*")) patch.put("pricePreference", "LOWEST");
        if (text.matches("(?s).*(取消价格偏好|不限价格偏好|均衡方案).*")) patch.put("pricePreference", "BALANCED");
        if (text.matches("(?s).*(上午|早上)出发.*")) patch.put("departurePeriod", "MORNING");
        if (text.contains("下午出发")) patch.put("departurePeriod", "AFTERNOON");
        if (text.matches("(?s).*(不限出发时段|取消出发时段|时间不限).*")) patch.put("departurePeriod", "ANY");
        for (var entry :
                Map.of(
                                "会议地点",
                                "meetingLocation",
                                "偏好",
                                "preferences",
                                "预算",
                                "budgetCents",
                                "返程日期",
                                "endDate")
                        .entrySet())
            if (text.contains("清空" + entry.getKey()) || text.contains("取消" + entry.getKey()))
                patch.putNull(entry.getValue());
        if (patch.isEmpty()) notices.add("演示解析没有识别到可保存的字段，请按示例描述，或直接编辑草稿。");
        return new Extraction(patch, "DEMO", "rule-parser-v1", null, String.join("\n", notices));
    }

    private void readDates(Draft current, String text, ObjectNode patch, List<String> notices) {
        Matcher matcher = Pattern.compile(DATE).matcher(text);
        List<LocalDate> dates = new ArrayList<>();
        List<Integer> ends = new ArrayList<>();
        while (matcher.find()) {
            try {
                dates.add(
                        parseDate(
                                matcher.group(),
                                dates.isEmpty() ? current.startDate() : dates.getFirst()));
                ends.add(matcher.end());
            } catch (java.time.DateTimeException ex) {
                throw new BusinessException(422, "DEMO_DATE", "日期不存在，请使用有效的YYYY-MM-DD日期。");
            }
        }
        if (dates.size() > 2) {
            notices.add("本轮包含超过两个日期，请明确出发与返程日期。");
            return;
        }
        if (dates.size() == 2) {
            boolean returnFirst =
                    text.substring(ends.getFirst(), Math.min(text.length(), ends.getFirst() + 4))
                            .matches("^(返程|返回|回来).*");
            patch.put("startDate", dates.get(returnFirst ? 1 : 0).toString());
            patch.put("endDate", dates.get(returnFirst ? 0 : 1).toString());
        } else if (dates.size() == 1) {
            String prefix = text.substring(0, ends.getFirst()).replaceAll("(?s).*[,，。；;\\n]", "");
            String suffix = text.substring(ends.getFirst()).split("[,，。；;\\n]", 2)[0];
            boolean endOnly = (prefix + suffix).matches("(?s).*(返程|返回|回来|结束).*");
            patch.put(endOnly ? "endDate" : "startDate", dates.getFirst().toString());
        }
        Matcher duration = Pattern.compile("(?:出差|共|待|总共)([一二两三四五六七八九十]|\\d{1,2})天").matcher(text);
        if (duration.find()) {
            String number = duration.group(1).replace("两", "二");
            int days =
                    number.matches("\\d+")
                            ? Integer.parseInt(number)
                            : "一二三四五六七八九十".indexOf(number) + 1;
            LocalDate start =
                    patch.has("startDate")
                            ? LocalDate.parse(patch.get("startDate").asText())
                            : current.startDate();
            if (start == null) notices.add("已看到出差天数，请补充出发日期后再告诉我天数。");
            else if (patch.has("endDate")
                    && !patch.get("endDate").asText().equals(start.plusDays(days - 1).toString())) {
                notices.add("出差天数与出发、返程日期不一致，请明确最终返程日期。");
                patch.putNull("endDate");
            } else patch.put("endDate", start.plusDays(days - 1).toString());
        }
    }

    private LocalDate parseDate(String text, LocalDate contextDate) {
        LocalDate today = policy.today();
        if (text.equals("今天")) return today;
        if (text.equals("明天")) return today.plusDays(1);
        if (text.equals("后天")) return today.plusDays(2);
        if (text.startsWith("下周")) {
            int offset = "一二三四五六日天".indexOf(text.charAt(2));
            return today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
                    .plusWeeks(1)
                    .plusDays(Math.min(offset, 6));
        }
        if (text.startsWith("本周") || text.startsWith("周")) {
            int offset = Math.min("一二三四五六日天".indexOf(text.charAt(text.length() - 1)), 6);
            if (text.startsWith("本周"))
                return today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
                        .plusDays(offset);
            LocalDate anchor = contextDate == null ? today : contextDate;
            return anchor.with(TemporalAdjusters.nextOrSame(DayOfWeek.of(offset + 1)));
        }
        String[] parts = text.replaceAll("[年月日号]", "-").replaceAll("-$", "").split("-");
        if (parts.length == 3)
            return LocalDate.of(
                    Integer.parseInt(parts[0]),
                    Integer.parseInt(parts[1]),
                    Integer.parseInt(parts[2]));
        // 未给年份时采用本年，让过去的日期触发追问，不静默推迟一年。
        return LocalDate.of(
                today.getYear(), Integer.parseInt(parts[0]), Integer.parseInt(parts[1]));
    }

    private void match(String text, String regex, java.util.function.Consumer<Matcher> action) {
        Matcher matcher = Pattern.compile(regex).matcher(text);
        if (matcher.find()) action.accept(matcher);
    }
}
