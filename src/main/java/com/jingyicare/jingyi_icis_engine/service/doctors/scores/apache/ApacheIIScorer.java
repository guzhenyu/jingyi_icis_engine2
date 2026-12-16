package com.jingyicare.jingyi_icis_engine.service.doctors.scores.apache;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisDoctorScore.*;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.ReturnCode;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.GenericValuePB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.ValueMetaPB;
import com.jingyicare.jingyi_icis_engine.service.doctors.ScoreUtils;
import com.jingyicare.jingyi_icis_engine.utils.Pair;
import com.jingyicare.jingyi_icis_engine.utils.ReturnCodeUtils;
import com.jingyicare.jingyi_icis_engine.utils.ValueMetaUtils;

/** 生理分、年龄、慢性健康状况和预计病死率分别计算。历史读取不调用此类。 */
public final class ApacheIIScorer {
    private ApacheIIScorer() {}

    public static Map<String, ValueMetaPB> extractValueMetaMap(ApacheIIScoreMetaPB meta) {
        return Stream.concat(meta.getApsParamList().stream(), meta.getChcParamList().stream())
            .collect(Collectors.toMap(DoctorScoreFactorMetaPB::getCode,
                DoctorScoreFactorMetaPB::getValueMeta));
    }

    public static Pair<ReturnCode, ApacheIIScorePB> score(
        ApacheIIScoreMetaPB meta, ApacheIIScoreRulesPB rules, ApacheIIScorePB input,
        List<String> messages
    ) {
        Map<String, FactorScoreRulePB> ranges = rules.getRuleList().stream()
            .collect(Collectors.toMap(FactorScoreRulePB::getCode, rule -> rule));
        Map<String, ValueMetaPB> types = extractValueMetaMap(meta);
        ApacheIIScorePB.Builder out = ApacheIIScorePB.newBuilder();
        String error = physiology(input, out, types, ranges);
        if (error != null) return invalid(messages, error);
        if (input.hasAge()) {
            if (!ranges.containsKey("age")) return invalid(messages, "age");
            out.setAge(input.getAge()).setAgeScore(
                ScoreUtils.points("age", input.getAge(), ranges.get("age")));
        }

        error = chronicHealth(input, out, types);
        if (error != null) return invalid(messages, error);
        out.setApacheIiScore(out.getApsScore() + out.getAgeScore() + out.getChcScore());
        if (input.hasIsOperative()) out.setIsOperative(input.getIsOperative());
        if (input.hasIsEmergencyOperation()) {
            out.setIsEmergencyOperation(input.getIsEmergencyOperation());
        }
        if (!input.getMortalityFactorCode().isBlank() && !predict(meta, input, out)) {
            return invalid(messages, input.getMortalityFactorCode());
        }
        return new Pair<>(ReturnCodeUtils.getReturnCode(messages, StatusCode.OK), out.build());
    }

    private static String physiology(
        ApacheIIScorePB input, ApacheIIScorePB.Builder out, Map<String, ValueMetaPB> types,
        Map<String, FactorScoreRulePB> ranges
    ) {
        Map<String, DoctorScoreFactorPB.Builder> items = new LinkedHashMap<>();
        for (DoctorScoreFactorPB item : input.getApsParamList()) {
            String code = item.getCode();
            ValueMetaPB type = types.get(code);
            if (type == null || items.containsKey(code) || !item.hasValue()) return code;
            GenericValuePB value = item.getValue();
            DoctorScoreFactorPB.Builder graded = item.toBuilder().clearScore()
                .setValueStr(ValueMetaUtils.extractAndFormatParamValue(value, type));
            items.put(code, graded);
            switch (code) {
                case "fio2", "has_acute_renal_failure" -> { /* 只决定其他项的算法 */ }
                case "glasgow_coma_scale" -> graded.setScore(15 - value.getInt32Val());
                default -> {
                    if (!ranges.containsKey(code)) return code;
                    graded.setScore(ScoreUtils.calcFactorScore(code, value, type, ranges.get(code)));
                }
            }
        }

        // 沿用页面的氧合分展示位置，配对指标不重复计分。
        DoctorScoreFactorPB.Builder fio2 = items.get("fio2");
        if (fio2 != null) {
            float raw = fio2.getValue().getFloatVal();
            // 正式接口已校验百分比，兼容底层旧比例输入。
            float fraction = raw > 1 ? raw / 100 : raw;
            DoctorScoreFactorPB.Builder oxygen = items.get(fraction >= 0.5f ? "a_a_do2" : "pao2");
            if (oxygen != null) fio2.setScore(oxygen.getScore());
        }
        if (items.containsKey("a_a_do2")) items.get("a_a_do2").setScore(0);
        if (items.containsKey("pao2")) items.get("pao2").setScore(0);
        if (items.containsKey("ph") && items.containsKey("hco3")) items.get("hco3").setScore(0);
        DoctorScoreFactorPB.Builder renal = items.get("has_acute_renal_failure");
        DoctorScoreFactorPB.Builder creatinine = items.get("creatinine");
        if (creatinine != null && renal != null && renal.getValue().getBoolVal()) {
            creatinine.setScore(2 * creatinine.getScore());
        }
        int total = 0;
        for (DoctorScoreFactorPB.Builder item : items.values()) {
            total += item.getScore();
            out.addApsParam(item);
        }
        out.setApsScore(total);
        return null;
    }

    private static String chronicHealth(
        ApacheIIScorePB input, ApacheIIScorePB.Builder out, Map<String, ValueMetaPB> types
    ) {
        boolean chronic = false;
        boolean answered = false;
        DoctorScoreFactorPB surgery = null;
        for (DoctorScoreFactorPB item : input.getChcParamList()) {
            String code = item.getCode();
            if (!types.containsKey(code) || !item.hasValue()) return code;
            if ("non_operative_or_emergency_surgery".equals(code)) {
                surgery = item;
                continue;
            }
            chronic |= item.getValue().getBoolVal();
            if ("has_chronic_conditions".equals(code)) answered = true;
            else out.addChcParam(item);
        }
        if (answered || chronic) {
            out.addChcParam(0, DoctorScoreFactorPB.newBuilder().setCode("has_chronic_conditions")
                .setValue(GenericValuePB.newBuilder().setBoolVal(chronic)));
        }
        if (surgery != null) {
            out.addChcParam(surgery);
            if (chronic) out.setChcScore(surgery.getValue().getBoolVal() ? 5 : 2);
        }
        return null;
    }

    private static boolean predict(
        ApacheIIScoreMetaPB meta, ApacheIIScorePB input, ApacheIIScorePB.Builder out
    ) {
        String code = input.getMortalityFactorCode();
        boolean operative = input.getIsOperative();
        Stream<List<DoctorScoreFactorPB>> coefficients = operative
            ? Stream.of(meta.getOpSurgeryCoefList(), meta.getOpPostoperativeComplicationsCoefList(),
                meta.getOpNosCoefList())
            : Stream.of(meta.getNopRespiratoryFailureCoefList(),
                meta.getNopCardiovascularFailureCoefList(), meta.getNopTraumaCoefList(),
                meta.getNopNeurologicalDisorderCoefList(), meta.getNopOtherConditionsCoefList(),
                meta.getNopOrganDamageCoefList());
        DoctorScoreFactorPB selected = coefficients.flatMap(List::stream)
            .filter(f -> code.equals(f.getCode())).findFirst().orElse(null);
        if (selected == null || !selected.hasValue()) return false;
        float coefficient = selected.getValue().getFloatVal();
        if (!Float.isFinite(coefficient)) return false;
        Stream.of(meta.getOpSurgeryList(), meta.getOpPostoperativeComplicationsList(),
            meta.getOpNosList(), meta.getNopRespiratoryFailureList(),
            meta.getNopCardiovascularFailureList(), meta.getNopTraumaList(),
            meta.getNopNeurologicalDisorderList(), meta.getNopOtherConditionsList(),
            meta.getNopOrganDamageList()).flatMap(List::stream)
            .filter(f -> code.equals(f.getCode())).findFirst()
            .ifPresent(f -> out.setMortalityFactorName(f.getName()));
        double logOdds = -3.517 + 0.146 * out.getApacheIiScore() + coefficient;
        if (operative && input.getIsEmergencyOperation()) logOdds += 0.603;
        out.setMortalityFactorCode(code).setDiagnosticCoefficient(coefficient)
            .setPredictedMortalityRate((float) (1 / (1 + Math.exp(-logOdds))));
        return true;
    }

    private static Pair<ReturnCode, ApacheIIScorePB> invalid(List<String> messages, String code) {
        return new Pair<>(ReturnCodeUtils.getReturnCode(
            messages, StatusCode.UNEXPECTED_APACHE_II_SCORE_FACTOR, code), null);
    }
}
