package com.jingyicare.jingyi_icis_engine.service.settings.disease;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import com.jingyicare.jingyi_icis_engine.proto.config.IcisSettings.DiseaseRegistrySettingsPB;
import com.jingyicare.jingyi_icis_engine.service.diseaseregistry.RegistryEnums;
import com.jingyicare.jingyi_icis_engine.service.diseaseregistry.RegistryEnums.Disease;
import com.jingyicare.jingyi_icis_engine.service.diseaseregistry.RegistryEnums.Feature;

/** 只保存稳定编码和用户选择。显示名称与单位由专病库按科室字典实时提供。 */
public record DiseaseRegistrySettings(
    List<String> columns, List<String> features, Boolean maskName,
    List<String> keywords, List<String> suspectKeywords
) {
    static DiseaseRegistrySettings defaults(Disease disease) {
        return new DiseaseRegistrySettings(RegistryEnums.COLUMNS, CODES.subList(0, 3), true,
            disease.keywords(), disease.suspectKeywords());
    }

    static DiseaseRegistrySettings from(DiseaseRegistrySettingsPB saved) {
        return new DiseaseRegistrySettings(saved.getColumnsList(), saved.getFeaturesList(),
            !saved.hasMaskName() || saved.getMaskName(), saved.getKeywordsList(),
            saved.getSuspectKeywordsList()).validated();
    }

    DiseaseRegistrySettingsPB toSettingsPB(String disease) {
        return DiseaseRegistrySettingsPB.newBuilder().setDisease(disease)
            .addAllColumns(columns).addAllFeatures(features).setMaskName(maskName)
            .addAllKeywords(keywords).addAllSuspectKeywords(suspectKeywords).build();
    }

    DiseaseRegistrySettings validated() {
        if (maskName == null) throw new IllegalArgumentException("请指定 CSV 是否去除姓名");
        List<String> fields = ordered(columns, RegistryEnums.COLUMNS, "显示列");
        List<String> codes = ordered(features, CODES, "稠密特征");
        if (fields.isEmpty()) throw new IllegalArgumentException("请至少选择一项显示列");
        if (maskName && fields.equals(List.of("name"))) {
            throw new IllegalArgumentException("导出去掉姓名后没有可用列，请再选择一列");
        }
        List<String> terms = terms(keywords);
        if (terms.isEmpty()) throw new IllegalArgumentException("请至少填写一个诊断关键词");
        return new DiseaseRegistrySettings(fields, codes, maskName, terms, terms(suspectKeywords));
    }

    private static List<String> ordered(List<String> values, List<String> allowed, String label) {
        if (values == null || values.size() > allowed.size()
            || values.stream().anyMatch(v -> v == null || !allowed.contains(v))
            || new HashSet<>(values).size() != values.size()) {
            throw new IllegalArgumentException("请检查" + label + "是否缺失、重复或无效");
        }
        return allowed.stream().filter(values::contains).toList();
    }

    private static List<String> terms(List<String> input) {
        if (input == null || input.size() > 30) {
            throw new IllegalArgumentException("请提交关键词列表，每组最多 30 个");
        }
        Set<String> seen = new HashSet<>();
        List<String> result = new ArrayList<>();
        for (String term : input) {
            if (term == null || term.isBlank() || term.length() > 64
                || term.matches("(?s).*[,，、;；\\r\\n].*")) {
                throw new IllegalArgumentException("请检查关键词，每项最长 64 字且不能包含分隔符");
            }
            String key = Normalizer.normalize(term, Normalizer.Form.NFKC)
                .strip().toLowerCase(Locale.ROOT);
            if (key.isBlank()) throw new IllegalArgumentException("关键词不能为空");
            if (seen.add(key)) result.add(term.strip());
        }
        return List.copyOf(result);
    }

    private static final List<String> CODES =
        RegistryEnums.FEATURES.stream().map(Feature::code).toList();
}
