package com.jingyicare.jingyi_icis_engine.service.diseaseregistry;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.jingyicare.jingyi_icis_engine.proto.config.IcisLis.PatientLisItemPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisLis.PatientLisResultPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.PatientSnapshotPB;
import com.jingyicare.jingyi_icis_engine.service.lis.LisMapper;
import com.jingyicare.jingyi_icis_engine.service.lis.LisMetaReader;
import com.jingyicare.jingyi_icis_engine.service.settings.SettingsStore;

/** 只比较已批准且单位明确的血乳酸。外码优先级与本院 LIS 标准参数映射一致。 */
record RegistryLactate(List<String> codes, Set<String> voided) {
    static RegistryLactate load(LisMetaReader lis, SettingsStore settings,
                                /* OUT */ Set<String> warnings) {
        Map<String, List<String>> mappings = lis.mappings(Set.of("lis_LAC", "lis_Lac"));
        List<String> codes = mappings.getOrDefault("lis_LAC", List.of());
        if (codes.isEmpty()) codes = mappings.getOrDefault("lis_Lac", List.of());
        if (codes.isEmpty()) {
            warnings.add("未配置 LIS 血乳酸映射，无法凭乳酸条件纳入疑似病例。");
            return new RegistryLactate(List.of(), Set.of());
        }
        return new RegistryLactate(codes, Set.copyOf(settings.getLisVoidedStatuses()));
    }

    boolean matches(String hisPid, RegistryWindow window, List<PatientSnapshotPB> days,
                    /* OUT */ Set<String> warnings) {
        Map<String, Approved> reports = new HashMap<>();
        for (PatientSnapshotPB day : days) {
            // 批准日正文与跨日采集补集可能同时含有同一版本。
            for (List<PatientLisItemPB> items : List.of(day.getLisItemsList(),
                day.getLisCollectionSupplementsList())) {
                for (PatientLisItemPB report : items) {
                    if (hisPid.isBlank() || !hisPid.equals(report.getHisPid())
                        || report.getReportId().isBlank()
                        || voided.contains(report.getStatus().strip())) continue;
                    for (PatientLisResultPB result : report.getResultsList()) {
                        int priority = codes.indexOf(result.getExternalParamCode());
                        if (priority < 0 || !result.getReportId().isEmpty()
                            && !report.getReportId().equals(result.getReportId())) continue;
                        LocalDateTime approved = LisMapper.resultTime(report, result);
                        if (approved == null || approved.isAfter(window.now())) continue;
                        // 未注明标本时以院方血乳酸映射为准。明确标本必须能识别为血标本。
                        String sample = RegistryQuery.normalize(report.getSampleName());
                        if (!sample.isBlank() && !BLOOD.contains(sample)) {
                            warnings.add("部分乳酸标本无法确认为血标本，未用于筛选。");
                            continue;
                        }
                        reports.merge(report.getReportId(), new Approved(priority, approved,
                            LisMapper.collectionTime(report, result), result), Approved::select);
                    }
                }
            }
        }
        // 先选版本再判断时间、数值和单位，避免被更正的高值回流。
        boolean hit = false;
        for (Approved selected : reports.values()) {
            if (!window.contains(selected.collected())) continue;
            PatientLisResultPB value = selected.result();
            if (!RegistryQuery.normalize(value.getUnit()).replace(" ", "").equals("mmol/l")) {
                warnings.add("部分 LIS 血乳酸单位为空或不是 mmol/L，未用于筛选。");
                continue;
            }
            try {
                BigDecimal number = new BigDecimal(value.getResultStr().strip());
                if (number.compareTo(BigDecimal.valueOf(2)) >= 0) hit = true;
            } catch (NumberFormatException ignored) {
                warnings.add("部分 LIS 血乳酸不是明确的数值，未用于筛选。");
            }
        }
        return hit;
    }

    private record Approved(int priority, LocalDateTime approved, LocalDateTime collected,
                            PatientLisResultPB result) {
        static Approved select(Approved a, Approved b) {
            if (a.priority != b.priority) return a.priority < b.priority ? a : b;
            int order = a.approved.compareTo(b.approved);
            if (order == 0) order = Long.compare(a.result.getId(), b.result.getId());
            return order >= 0 ? a : b;
        }
    }

    private static final Set<String> BLOOD = Set.of(
        "血", "血液", "血清", "血浆", "血清/血浆", "静脉血", "静脉全血", "静脉血浆",
        "静脉血清", "全血", "抗凝血", "抗凝全血", "外周血", "末梢血", "动脉血", "动脉全血",
        "动脉血浆", "动脉血清", "动脉血气", "静脉血气", "血气", "blood", "whole blood",
        "arterial blood", "venous blood", "serum", "plasma");
}
