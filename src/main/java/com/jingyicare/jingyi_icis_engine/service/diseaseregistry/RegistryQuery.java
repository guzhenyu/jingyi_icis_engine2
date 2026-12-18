package com.jingyicare.jingyi_icis_engine.service.diseaseregistry;

import java.math.BigDecimal;
import java.text.Normalizer;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import com.jingyicare.jingyi_icis_engine.service.settings.disease.DiseaseRegistrySettings;
import com.jingyicare.jingyi_icis_engine.service.settings.disease.DiseaseRegistrySettingsService;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

/** 日期按医院当地自然日，入科筛选转成 UTC 半开区间。外部字段不得成为 SQL 片段。 */
record RegistryQuery(
    String deptId, String disease, LocalDateTime start, LocalDateTime end,
    Set<Integer> statuses, Integer hours, List<String> keywords, boolean suspect,
    List<String> suspectKeywords, boolean sofaRise, boolean lactate,
    Set<String> features, Set<String> columns
) {
    record Request(
        String deptId, String disease, String startDate, String endDate, List<Integer> statuses,
        BigDecimal hours, List<String> keywords, boolean suspect, List<String> suspectKeywords,
        boolean sofaRise, boolean lactate, List<String> features, List<String> columns,
        String settingsVersion
    ) {
        boolean matches(DiseaseRegistrySettingsService.Item item) {
            // 旧版实验页面未提交版本，仅在科室从未保存过该病种时兼容。
            if (settingsVersion == null) return !item.configured();
            DiseaseRegistrySettings saved = item.settings();
            return item.version().equals(settingsVersion) && saved.columns().equals(columns)
                && saved.keywords().equals(keywords)
                && features != null && (features.isEmpty() || saved.features().equals(features));
        }

        RegistryQuery validate(String zone) {
            check(validDept(deptId), "请选择科室");
            check(RegistryEnums.DISEASES.stream().anyMatch(d -> d.id().equals(disease)),
                "请选择有效病种");
            LocalDate first = date(startDate);
            LocalDate last = date(endDate);
            check(!last.isBefore(first) && last.isBefore(first.plusDays(366)),
                "请检查入科日期顺序，查询范围最多 366 天");
            check(hours == null || hours.stripTrailingZeros().scale() <= 0
                && hours.compareTo(BigDecimal.ONE) >= 0
                && hours.compareTo(BigDecimal.valueOf(8784)) <= 0,
                "入科后小时数须为 1 至 8784 的整数，留空表示不限");
            Set<Integer> states = selection(statuses, STATES, "在科状态");
            Set<String> codes = selection(features, RegistryEnums.CODES, "稠密特征");
            Set<String> fields = selection(columns, RegistryEnums.COLUMNS, "显示列");
            check(!fields.isEmpty(), "请至少选择一个显示列");
            List<String> terms = terms(keywords);
            check(!terms.isEmpty(), "请至少设置一个病种诊断关键词");
            List<String> extra = suspect ? terms(suspectKeywords) : List.of();
            check(!suspect || !extra.isEmpty() || sofaRise || lactate,
                "勾选疑似时请至少指定一项筛选条件");
            return new RegistryQuery(deptId, disease,
                TimeUtils.getUtcFromLocalDateTime(first.atStartOfDay(), zone),
                TimeUtils.getUtcFromLocalDateTime(last.plusDays(1).atStartOfDay(), zone),
                states.isEmpty() ? STATES : states, hours == null ? null : hours.intValueExact(),
                terms, suspect, extra, suspect && sofaRise, suspect && lactate, codes, fields);
        }
    }

    boolean showSofa() {
        return columns.contains("sofa") || columns.contains("sofaTime");
    }

    static boolean validDept(String id) {
        return id != null && !id.isBlank() && id.equals(id.strip()) && id.length() <= 128;
    }

    static String normalize(String text) {
        return Normalizer.normalize(text, Normalizer.Form.NFKC).strip().toLowerCase(Locale.ROOT);
    }

    private static List<String> terms(List<String> input) {
        if (input == null) return List.of();
        check(input.size() <= 30, "每组关键词最多 30 个");
        Set<String> result = new LinkedHashSet<>();
        for (String term : input) {
            check(term != null && !term.isBlank() && term.length() <= 64,
                "关键词不能为空且每项最多 64 个字符");
            String key = normalize(term);
            check(!key.isBlank(), "关键词不能为空");
            result.add(key);
        }
        return List.copyOf(result);
    }

    private static <T> Set<T> selection(List<T> values, Collection<T> domain, String label) {
        if (values == null) return Set.of();
        check(values.size() <= domain.size()
            && values.stream().allMatch(v -> v != null && domain.contains(v)),
            "包含无效的" + label);
        return Set.copyOf(values);
    }

    private static LocalDate date(String value) {
        if (value != null && value.length() == 10) {
            try {
                LocalDate date = LocalDate.parse(value);
                if (date.getYear() > 0 && date.getYear() <= 9999) return date;
            } catch (DateTimeException ignored) {
                // 统一提示日期格式错误。
            }
        }
        throw new Rejected("请选择正确的入科起止日期");
    }

    static void check(boolean condition, String message) {
        if (!condition) throw new Rejected(message);
    }

    static final class Rejected extends RuntimeException {
        Rejected(String message) {
            super(message);
        }
    }

    private static final Set<Integer> STATES = Set.of(1, 2, 3);
}
