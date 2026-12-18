package com.jingyicare.jingyi_icis_engine.service.doctors.factors;

import java.time.LocalDateTime;
import java.util.*;

import com.jingyicare.jingyi_icis_engine.proto.config.IcisDoctorScore.*;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.*;
import com.jingyicare.jingyi_icis_engine.service.doctors.ScoreUtils;

/** 单次预览的缺项、候选和最终选择。所有读源共享一份，不能跨患者或请求缓存。 */
final class FactorSession {
    FactorSession(String type, EvaluationWindow window, Set<String> needed,
        Map<String, DoctorScoreFactorPB> existing, DoctorScorePB config) {
        this.type = type;
        this.window = window;
        this.needed = needed;
        this.existing = existing;
        List<DoctorScoreFactorMetaPB> meta = apache() ? config.getApacheIiMeta().getApsParamList()
            : config.getSofaMeta().getSofaParamList();
        meta.forEach(f -> metadata.put(f.getCode(), f.getValueMeta()));
        List<FactorScoreRulePB> table = apache() ? config.getApacheIiRules().getRuleList()
            : config.getSofaRules().getRuleList();
        table.forEach(rule -> rules.put(rule.getCode(), rule));
    }

    boolean apache() {
        return type.equals("ApacheII");
    }

    boolean sofa() {
        return type.equals("Sofa");
    }

    boolean needs(String code) {
        return needed.contains(code) && !added.containsKey(code);
    }

    boolean any(Collection<String> codes) {
        return codes.stream().anyMatch(this::needs);
    }

    ValueMetaPB meta(String code) {
        return metadata.getOrDefault(code, ValueMetaPB.getDefaultInstance());
    }

    record Reading(String code, double number, LocalDateTime time, long id,
        DoctorFactorEvidencePB evidence) {
        GenericValuePB value() {
            return switch (code) {
                case "glasgow_coma_scale", "age" ->
                    GenericValuePB.newBuilder().setInt32Val((int) number).build();
                case "respiratory_support", "circulation_dobutamine_is_used" ->
                    GenericValuePB.newBuilder().setBoolVal(number != 0).build();
                default -> GenericValuePB.newBuilder().setFloatVal((float) number).build();
            };
        }

        DoctorFactorEvidencePB marked(boolean selected, String reason) {
            return evidence.toBuilder().setSelected(selected).setReason(reason)
                .setValue(evidence.getValue().toBuilder().setValue(value())).build();
        }
    }

    static DoctorFactorEvidencePB evidence(String code, String source, Object sourceId,
        String external,
        String raw, String unit, LocalDateTime time, LocalDateTime approved) {
        return DoctorFactorEvidencePB.newBuilder().setCode(code).setSource(source)
            .setSourceId(String.valueOf(sourceId)).setExternalCode(external).setUnit(unit)
            .setApprovedAtIso8601(EvaluationWindow.iso(approved))
            .setValue(TimedGenericValuePB.newBuilder().setValueStr(raw)
                .setRecordedAtIso8601(EvaluationWindow.iso(time)))
            .build();
    }

    void note(String code, String reason) {
        if (needs(code)) evidence
            .add(DoctorFactorEvidencePB.newBuilder().setCode(code).setReason(reason).build());
    }

    void review(DoctorFactorEvidencePB item, String reason) {
        evidence.add(item.toBuilder().setSelected(false).setReason(reason).build());
    }

    int points(Reading reading) {
        String code = reading.code();
        if (code.equals("glasgow_coma_scale")) return 15 - (int) reading.number();
        FactorScoreRulePB rule = rules.get(code);
        if (rule == null || !metadata.containsKey(code)) {
            throw new IllegalArgumentException("评分规则缺失，请核对配置：" + code);
        }
        return ScoreUtils.calcFactorScore(code, reading.value(), metadata.get(code), rule);
    }

    void worst(List<Reading> readings) {
        worst(readings, "窗口内最差评分，同分按时刻和记录 ID 取较晚值");
    }

    void worst(List<Reading> readings, String selectedReason) {
        if (readings.isEmpty()) return;
        Reading selected = readings.stream().max(Comparator.comparingInt(this::points)
            .thenComparing(Reading::time).thenComparingLong(Reading::id)).orElseThrow();
        for (Reading item : readings) {
            if (item == selected)
                select(item, selectedReason);
            else
                evidence.add(item.marked(false, "其他有效候选"));
        }
    }

    void select(Reading item, String reason) {
        if (!needs(item.code())) return;
        evidence.add(item.marked(true, reason));
        add(item.code(), item.value());
    }

    void add(String code, GenericValuePB value) {
        if (!needs(code)) return;
        String text = switch (code) {
            case "glasgow_coma_scale", "age" -> Integer.toString(value.getInt32Val());
            case "respiratory_support", "circulation_dobutamine_is_used" ->
                Boolean.toString(value.getBoolVal());
            default -> apache() || sofa() ? Float.toString(value.getFloatVal())
                : Boolean.toString(value.getBoolVal());
        };
        added.put(code, DoctorScoreFactorPB.newBuilder().setCode(code).setValue(value)
            .setValueStr(text).build());
    }

    final String type;
    final EvaluationWindow window;
    final Set<String> needed;
    final Map<String, DoctorScoreFactorPB> existing;
    final Map<String, DoctorScoreFactorPB> added = new LinkedHashMap<>();
    final List<DoctorFactorEvidencePB> evidence = new ArrayList<>();
    private final Map<String, ValueMetaPB> metadata = new HashMap<>();
    private final Map<String, FactorScoreRulePB> rules = new HashMap<>();
}
