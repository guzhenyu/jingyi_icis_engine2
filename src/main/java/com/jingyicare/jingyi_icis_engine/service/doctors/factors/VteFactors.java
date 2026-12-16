package com.jingyicare.jingyi_icis_engine.service.doctors.factors;

import java.math.BigDecimal;
import java.math.MathContext;
import java.time.LocalDateTime;
import java.time.Period;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import com.google.protobuf.Message;

import com.jingyicare.jingyi_icis_engine.entity.patients.PatientRecord;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisDoctorScore.DoctorFactorEvidencePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisDoctorScore.VTECapriniScorePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisDoctorScore.VTEPaduaScorePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.PatientSnapshotPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.PatientTubeDayEntryPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.GenericValuePB;
import com.jingyicare.jingyi_icis_engine.service.doctors.DoctorFactorLimits;

import static com.jingyicare.jingyi_icis_engine.service.doctors.factors.FactorSession.evidence;

/** 患者主档仅自动给出可证明的周岁、BMI 条件。临床病史与置管信息只供核对。 */
final class VteFactors {
    static Set<String> codes(String type) {
        Set<String> result = new HashSet<>();
        result.add(CATHETER);
        result.add(LisFactors.PLATELET_WARNING);
        if (type.equals("Padua")) {
            result.addAll(Set.of("age_70_or_older", "age_85_or_older", "obesity_bmi_30",
                LisFactors.INR_WARNING));
        } else {
            result.addAll(AGE_RANGES);
            result.add("obesity_bmi_25");
            if (type.equals("Caprini2013")) result.add("obesity_bmi_40");
        }
        return result;
    }

    static void profile(FactorSession s, PatientRecord p, ZoneId zone) {
        LocalDateTime time = s.apache() ? p.getAdmissionTime() : s.window.scoredAt();
        LocalDateTime birth = p.getIcuDateOfBirth();
        boolean padua = s.type.equals("Padua");
        if (birth != null && !birth.isAfter(time)) {
            int age = Period.between(
                birth.atOffset(ZoneOffset.UTC).atZoneSameInstant(zone).toLocalDate(),
                time.atOffset(ZoneOffset.UTC).atZoneSameInstant(zone).toLocalDate()).getYears();
            if (!DoctorFactorLimits.isValid("age", age)) {
                if (s.apache()) s.note("age", "请核对主档出生日期");
                else if (padua) {
                    s.note("age_70_or_older", "请核对主档出生日期");
                    s.note("age_85_or_older", "请核对主档出生日期");
                } else AGE_RANGES.forEach(code -> s.note(code, "请核对主档出生日期"));
            } else if (s.apache()) {
                s.select(new FactorSession.Reading("age", age, time, p.getId(),
                    evidence("age", "患者主档", p.getId(), "icu_date_of_birth",
                        Integer.toString(age), "岁", time, null)),
                    "按入科日计算周岁");
                return;
            } else if (padua) {
                thresholds(s, p, "age_70_or_older", "age_85_or_older", age >= 70, age >= 85,
                    age, "岁");
            } else if (AGE_RANGES.stream().noneMatch(code -> s.existing.containsKey(code)
                && s.existing.get(code).getValue().getBoolVal())) {
                condition(s, p, "age_41_60", age >= 41 && age <= 60, age, "岁");
                condition(s, p, "age_61_74", age >= 61 && age <= 74, age, "岁");
                condition(s, p, "age_75_or_older", age >= 75, age, "岁");
            }
        }
        if (s.apache()) return;
        float height = p.getHeight();
        float weight = p.getWeight();
        // 主档和 HIS 均存厘米。拒绝疑似米数或未扣除平车等特殊称重，避免猜测单位。
        if (Float.isFinite(height) && height > 3 && Float.isFinite(weight)
            && weight > 0 && p.getWeightType().isBlank()) {
            BigDecimal meters = new BigDecimal(Float.toString(height)).movePointLeft(2);
            double bmi = new BigDecimal(Float.toString(weight))
                .divide(meters.multiply(meters), MathContext.DECIMAL64).doubleValue();
            if (padua) {
                condition(s, p, "obesity_bmi_30", bmi >= 30, bmi, "kg/m²");
            } else if (s.type.equals("Caprini2013")) {
                thresholds(s, p, "obesity_bmi_25", "obesity_bmi_40", bmi > 25, bmi > 40,
                    bmi, "kg/m²");
            } else {
                condition(s, p, "obesity_bmi_25", bmi >= 25, bmi, "kg/m²");
            }
        }
        LocalDateTime surgery = p.getSurgeryOperationTime();
        String code = padua ? "recent_trauma_or_surgery" : "major_surgery_history";
        if (surgery != null && !surgery.isAfter(time)
            && !surgery.isBefore(EvaluationWindow.monthBefore(time, zone))
            && !s.existing.containsKey(code)) {
            s.review(evidence(code, "患者主档", p.getId(), "surgery_operation_time",
                EvaluationWindow.iso(surgery), "", surgery, null), "近月有手术记录，请确认术式和时长");
        }
        if (!p.getPastMedicalHistory().isBlank()) {
            s.review(evidence(padua ? "prior_vte" : "dvt_pe_history", "患者主档", p.getId(),
                "past_medical_history", "", "", null, null),
                "主档有既往史，请核对既往血栓、肿瘤及活动受限情况");
        }
    }

    static void tubes(FactorSession s, List<PatientSnapshotPB> days,
        DoctorSourceSettings settings) {
        Set<Long> seen = new HashSet<>();
        for (PatientSnapshotPB day : days) {
            for (PatientTubeDayEntryPB row : day.getTubeRecordsList()) {
                int typeId = row.getRecord().getTubeTypeId();
                long id = row.getRecord().getPatientTubeRecordId();
                if (!settings.getCentralVenousTubeTypeIds().contains(typeId) || !seen.add(id))
                    continue;
                LocalDateTime start = EvaluationWindow
                    .parse(row.getRecord().getInsertedAtIso8601());
                LocalDateTime end = EvaluationWindow.parse(row.getRecord().getRemovedAtIso8601());
                if (start == null || !start.isBefore(s.window.end())
                    || (end != null && !end.isAfter(s.window.start()))) continue;
                s.review(evidence(CATHETER, "管路", id, Integer.toString(typeId),
                    row.getRecord().getTubeName(), "", start, null), "核对中心静脉通路及留置时段");
            }
        }
    }

    // 高档为真必然满足低档。低档已明确为否或被主动清空时，不能自动补出矛盾的高档。
    private static void thresholds(FactorSession s, PatientRecord patient, String lower,
        String higher, boolean low, boolean high, double raw, String unit) {
        if (!low && s.existing.containsKey(higher)
            && s.existing.get(higher).getValue().getBoolVal()) {
            s.note(lower, "主档与已填写的较高阈值不一致，请核对");
            return;
        }
        condition(s, patient, lower, low, raw, unit);
        boolean lowerConfirmed = s.added.containsKey(lower)
            || s.existing.containsKey(lower) && s.existing.get(lower).getValue().getBoolVal();
        if (high && !lowerConfirmed) {
            s.note(higher, "较低阈值已否认或清空，请同时核对两项");
            return;
        }
        condition(s, patient, higher, high, raw, unit);
    }

    private static void condition(FactorSession s, PatientRecord patient, String code,
        boolean matches, double raw, String unit) {
        if (!s.needs(code)) return;
        GenericValuePB value = GenericValuePB.newBuilder().setBoolVal(matches).build();
        DoctorFactorEvidencePB fact = evidence(code, "患者主档", patient.getId(),
            unit.equals("岁") ? "icu_date_of_birth" : "height,weight", Double.toString(raw),
            unit, s.window.scoredAt(), null);
        s.evidence.add(fact.toBuilder().setSelected(true)
            .setValue(fact.getValue().toBuilder().setValue(value))
            .setReason(unit.equals("岁") ? "评估日周岁" : "按厘米及千克计算，判定前不舍入").build());
        s.add(code, value);
    }

    static void append(FactorSession s, Message.Builder output) {
        if (output instanceof VTEPaduaScorePB.Builder padua) {
            s.added.forEach((key, value) -> {
                if (key.equals("age_85_or_older"))
                    padua.addHighRiskThreeOrMore(value);
                else
                    padua.addOnePointRiskFactor(value);
            });
        } else if (output instanceof VTECapriniScorePB.Builder caprini) {
            s.added.forEach((key, value) -> {
                switch (key) {
                    case "age_61_74" -> caprini.addTwoPointsRiskFactor(value);
                    case "age_75_or_older" -> caprini.addThreePointsRiskFactor(value);
                    default -> caprini.addOnePointRiskFactor(value);
                }
            });
        }
    }

    static final String CATHETER = "central_venous_catheter";
    private static final List<String> AGE_RANGES = List.of("age_41_60", "age_61_74",
        "age_75_or_older");
}
