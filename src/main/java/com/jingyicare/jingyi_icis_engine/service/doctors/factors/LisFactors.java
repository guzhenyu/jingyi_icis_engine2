package com.jingyicare.jingyi_icis_engine.service.doctors.factors;

import java.time.LocalDateTime;
import java.util.*;

import com.jingyicare.jingyi_icis_engine.proto.config.IcisDoctorScore.DoctorFactorEvidencePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisLis.*;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.PatientSnapshotPB;
import com.jingyicare.jingyi_icis_engine.service.bga.meta.BgaMetaMapper;
import com.jingyicare.jingyi_icis_engine.service.doctors.PatientEnums.Bga;
import com.jingyicare.jingyi_icis_engine.service.doctors.PatientEnums.Lis;
import com.jingyicare.jingyi_icis_engine.service.doctors.factors.FactorSession.Reading;
import com.jingyicare.jingyi_icis_engine.service.lis.*;
import com.jingyicare.jingyi_icis_engine.service.settings.SettingsStore;

import static com.jingyicare.jingyi_icis_engine.service.doctors.factors.FactorSession.evidence;

/** 先按标本、采集窗口和预览时的可见性筛选，再按报告分别应用外码优先级。 */
final class LisFactors {
    static Map<String, String> standards(FactorSession s, String hisPid) {
        Map<String, String> keys = new TreeMap<>();
        LABS.forEach((code, standard) -> {
            if (s.needs(code)) keys.put(standard, code);
        });
        if (s.needs("ph")) keys.put(Lis.PH, "ph");
        if (s.needs("fio2") || s.needs(ArterialGasFactors.PF)) keys.put(Lis.FIO2, "fio2");
        if (s.needs("pao2") || s.needs(ArterialGasFactors.PF)) keys.put(Lis.PAO2, "pao2");
        if (s.needs("a_a_do2")) keys.put(Lis.AADO2, "a_a_do2");
        if (hisPid == null || hisPid.isBlank()) {
            keys.values().stream().map(code -> target(s, code)).distinct()
                .forEach(code -> s.note(code, "缺少 HIS 就诊号，无法核对检验结果"));
            return Map.of();
        }
        return keys;
    }

    static List<ArterialPanel> collect(
        FactorSession s, List<PatientSnapshotPB> days, String hisPid, Map<String, String> keys,
        Map<Integer, String> bloodGasItems, DoctorSourceSettings settings, LisMetaReader meta,
        SettingsStore store) {
        String arterialItem = bloodGasItems.get(Bga.ARTERIAL);
        Set<String> otherGasItems = new HashSet<>();
        bloodGasItems.forEach((category, item) -> {
            if (category != Bga.ARTERIAL) otherGasItems.add(item);
        });
        DoctorLisMappings checked = new DoctorLisMappings(keys.keySet(), meta);
        Map<String, List<String>> mappings = checked.byStandard;
        DoctorLisReports selection = DoctorLisReports.collect(s, days, hisPid, keys, mappings,
            arterialItem, otherGasItems, settings, Set.copyOf(store.getLisVoidedStatuses()));
        Map<String, ArterialPanel> panels = selection.panels();
        StandardLisResults matches = StandardLisReader.select(
            keys.keySet(), mappings, selection.eligible());
        for (Map.Entry<String, String> entry : keys.entrySet()) {
            String standard = entry.getKey();
            String code = entry.getValue();
            List<StandardLisResults.Match> hits = matches.byCode().getOrDefault(standard,
                List.of());
            if (hits.isEmpty()) {
                Set<String> reasons = new TreeSet<>();
                if (matches.unknownCodes().contains(standard)) reasons.add("缺少标准检验项");
                if (matches.unmappedCodes().contains(standard)) reasons.add("尚未配置外部检验编码");
                for (String external : mappings.getOrDefault(standard, List.of())) {
                    String conflict = checked.conflict(standard, external);
                    if (conflict != null) reasons.add(conflict);
                    reasons.addAll(selection.rejected().getOrDefault(external, Set.of()));
                }
                s.note(target(s, code),
                    standard + " " + (reasons.isEmpty() ? "未命中已批准结果" : String.join("、", reasons)));
                continue;
            }
            List<Reading> values = new ArrayList<>();
            for (StandardLisResults.Match match : hits) {
                PatientLisResultPB result = match.result();
                PatientLisItemPB report = selection.headers().get(result.getReportId());
                LocalDateTime time = LisMapper.collectionTime(report, result);
                String sample = report.getSampleName().strip();
                String project = BgaMetaMapper.normalizeCode(report.getLisItemCode());
                boolean mapped = project != null && project.equals(arterialItem);
                boolean arterial = settings.getArterialSamples().contains(sample)
                    || (sample.isBlank() && mapped);
                boolean gas = !LABS.containsKey(code);
                DoctorFactorEvidencePB item = evidence(target(s, code), "LIS", result.getId(),
                    result.getExternalParamCode(),
                    result.getResultStr(), result.getUnit(), time, match.effectiveTimeUtc());
                boolean invalidSample = otherGasItems.contains(project)
                    || (gas ? !arterial : arterial || mapped || !BLOOD.contains(sample));
                ArterialPanel panel = null;
                if (gas && (arterial || mapped)) {
                    panel = panels.computeIfAbsent(report.getReportId(), key ->
                        new ArterialPanel(key, false, mapped, project,
                            LisMapper.reportTime(report)));
                    if (invalidSample) panel.invalidSample = true;
                }
                if (invalidSample) {
                    s.review(item, "请核对标本类型及项目映射：" + sample);
                    continue;
                }
                String conflict = checked.conflict(standard, result.getExternalParamCode());
                if (conflict != null) {
                    if (panel != null) panel.unverified.add(code);
                    s.review(item, conflict);
                    continue;
                }
                Double raw = FactorUnits.number(result.getResultStr());
                Double value = raw == null ? null
                    : FactorUnits.convert(code, raw, result.getUnit());
                if (value == null) {
                    if (panel != null) panel.unverified.add(code);
                    s.review(item, raw == null ? "检验原文无法精确解释" : "请核对检验单位或取值范围");
                    continue;
                }
                Reading reading = new Reading(code, value, time, result.getId(), item);
                if (panel != null) {
                    panel.put(reading, s);
                } else if (code.equals("hco3")) {
                    s.review(item, "仅在确认无动脉血气且为血清或静脉碳酸氢根时手动采用");
                } else if (code.equals(PLATELET_WARNING) || code.equals(INR_WARNING)) {
                    if ((code.equals(PLATELET_WARNING) && value < 50)
                        || (code.equals(INR_WARNING) && value > 1.5)) {
                        s.review(item, "出血风险证据，请结合病情确认，不计入 VTE 总分");
                    }
                } else
                    values.add(reading);
            }
            s.worst(values);
        }
        return List.copyOf(panels.values());
    }

    private static String target(FactorSession s, String code) {
        return s.sofa() && (code.equals("pao2") || code.equals("fio2")) ? "pao2_fio2_ratio" : code;
    }

    static final String PLATELET_WARNING = "platelet_count_below_50";
    static final String INR_WARNING = "liver_dysfunction_inr_15";
    private static final Map<String, String> LABS = Map.ofEntries(
        Map.entry("sodium", Lis.NA), Map.entry("potassium", Lis.K),
        Map.entry("creatinine", Lis.CREA),
        Map.entry("renal_creatinine", Lis.CREA), Map.entry("hematocrit", Lis.HCT),
        Map.entry("white_blood_cell_count", Lis.WBC), Map.entry("platelet_count", Lis.PLT),
        Map.entry("bilirubin", Lis.TBIL), Map.entry(PLATELET_WARNING, Lis.PLT),
        Map.entry(INR_WARNING, Lis.INR), Map.entry("hco3", Lis.HCO3));
    private static final Set<String> BLOOD = Set.of("血", "血液", "血清", "血浆", "血清/血浆", "静脉血",
        "静脉全血", "静脉血浆", "静脉血清", "全血", "抗凝血", "抗凝全血", "外周血", "末梢血");
}
