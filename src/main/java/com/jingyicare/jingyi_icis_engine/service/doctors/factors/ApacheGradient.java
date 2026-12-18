package com.jingyicare.jingyi_icis_engine.service.doctors.factors;

import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import com.jingyicare.jingyi_icis_engine.proto.config.IcisBga.BgaResultPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisBga.PatientBgaRecordPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisDoctorScore.DoctorFactorEvidencePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisLis.PatientLisItemPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisLis.PatientLisResultPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringParamPB;
import com.jingyicare.jingyi_icis_engine.service.doctors.DoctorFactorLimits;
import com.jingyicare.jingyi_icis_engine.service.doctors.PatientEnums.Bga;
import com.jingyicare.jingyi_icis_engine.service.doctors.factors.FactorSession.Reading;
import com.jingyicare.jingyi_icis_engine.service.lis.LisMapper;

/** 同份动脉报告中的三项输入。FiO₂ 用百分数，两个分压均已换算为 mmHg。 */
record ApacheGradient(double fio2, double paco2, double pao2, LocalDateTime approvedAt) {
    static boolean requested(FactorSession s) {
        return s.apache() && s.needs("fio2") && s.needs("a_a_do2");
    }

    static ApacheGradient fromGas(PatientBgaRecordPB record, ArterialPanel panel,
        MonitoringParamPB meta, DoctorSourceSettings settings) {
        Reading fio = panel.values.get("fio2");
        Reading po = panel.values.get("pao2");
        if (fio == null || (float) fio.number() < 50 || po == null || meta == null
            || panel.unverified.contains("fio2") || panel.unverified.contains("pao2")) {
            return null;
        }
        String unit = meta.getValueMeta().getUnit();
        if (unit.isBlank()) unit = settings.getBgaPco2Unit();
        Double co = null;
        for (BgaResultPB result : record.getBgaResultList()) {
            if (!Bga.PCO2.equals(result.getParamCode())) continue;
            if (co != null || !result.hasValue()) return null;
            Double raw = FactorUnits.number(result.getValue(), meta.getValueMeta());
            panel.recordOriginal("paco2", result.getValueStr(), raw);
            if (raw == null || panel.unverified.contains("paco2")) return null;
            co = FactorUnits.convert("paco2", raw, unit);
            if (co == null) return null;
        }
        return co == null ? null : new ApacheGradient(fio.number(), co, po.number(),
            EvaluationWindow.parse(record.getReviewedAtIso8601()));
    }

    // 仅核对已导入血气的三项来源，不能用原始 LIS 报告单独推算或补齐任一输入。
    static ApacheGradient fromLis(PatientLisItemPB report, Map<String, List<String>> mapping) {
        Map<String, Double> inputs = new HashMap<>();
        LocalDateTime latest = null;
        for (PatientLisResultPB result : report.getResultsList()) {
            List<String> targets = mapping.getOrDefault(result.getExternalParamCode(), List.of());
            if (targets.size() != 1) continue;
            String key = INPUTS.get(targets.getFirst());
            if (key == null) continue;
            Double raw = FactorUnits.number(result.getResultStr());
            if (raw == null) return null;
            // 血气导入先按 FLOAT 保存。先统一原值精度，避免 0.6f 换算成百分数后误判冲突。
            Double value = FactorUnits.convert(key, raw.floatValue(), result.getUnit());
            if (value == null || inputs.putIfAbsent(key, value) != null) return null;
            LocalDateTime time = LisMapper.resultTime(report, result);
            if (time == null) return null;
            if (latest == null || time.isAfter(latest)) latest = time;
        }
        return inputs.size() == INPUTS.size() ? new ApacheGradient(inputs.get("fio2"),
            inputs.get("paco2"), inputs.get("pao2"), latest) : null;
    }

    ApacheGradient verifiedBy(ApacheGradient original) {
        if (original == null || (float) fio2 != (float) original.fio2
            || (float) paco2 != (float) original.paco2 || (float) pao2 != (float) original.pao2) {
            return null;
        }
        return new ApacheGradient(fio2, paco2, pao2, original.approvedAt);
    }

    Reading estimate(Reading fio) {
        double alveolar = fio2 / 100 * (ATMOSPHERE - WATER_VAPOR) - paco2 / RESPIRATORY_QUOTIENT;
        double gradient = alveolar - pao2;
        if (!DoctorFactorLimits.isValid("a_a_do2", gradient)) return null;
        DoctorFactorEvidencePB item = FactorSession.evidence("a_a_do2", "动脉血气（推算）",
            fio.id(), Bga.FIO2 + "、" + Bga.PCO2 + "、" + Bga.PO2, Float.toString((float) gradient),
            FactorUnits.MMHG, fio.time(), approvedAt);
        return new Reading("a_a_do2", gradient, fio.time(), fio.id(), item);
    }

    String reason() {
        return "同份血气未报告压差，按 FiO₂ " + (float) fio2 + "%、PaCO₂ " + (float) paco2
            + " mmHg、PaO₂ " + (float) pao2 + " mmHg 推算。"
            + "A–aDO₂ = FiO₂ 百分数 / 100 × (" + ATMOSPHERE + " − " + WATER_VAPOR
            + ") − PaCO₂ / " + RESPIRATORY_QUOTIENT + " − PaO₂";
    }

    private static final Map<String, String> INPUTS = Map.of(
        Bga.FIO2, "fio2", Bga.PCO2, "paco2", Bga.PO2, "pao2");
    private static final int ATMOSPHERE = 760;
    private static final int WATER_VAPOR = 47;
    private static final double RESPIRATORY_QUOTIENT = 0.8;
}
