package com.jingyicare.jingyi_icis_engine.service.doctors.scores;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.springframework.stereotype.Component;

import com.google.protobuf.Message;

import com.jingyicare.jingyi_icis_engine.entity.doctors.DoctorScoreType;
import com.jingyicare.jingyi_icis_engine.proto.IcisConfig.Config;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisDoctorScore.*;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.ReturnCode;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.GenericValuePB;
import com.jingyicare.jingyi_icis_engine.service.doctors.DoctorFactorLimits;
import com.jingyicare.jingyi_icis_engine.service.doctors.scores.apache.ApacheIIScorer;
import com.jingyicare.jingyi_icis_engine.service.doctors.scores.sofa.SofaScorer;
import com.jingyicare.jingyi_icis_engine.service.doctors.scores.vte.VTECaprini2013Scorer;
import com.jingyicare.jingyi_icis_engine.service.doctors.scores.vte.VteRiskScorer;
import com.jingyicare.jingyi_icis_engine.utils.Pair;

/** 只使用本次提交的因子。预览和保存共用一套校验、计分与完整性规则。 */
@Component
public class DoctorScoreCalculator {
    public DoctorScoreCalculator(Config config) {
        meta = config.getDoctorScore();
        catalog = new DoctorScoreCatalog(meta);
        messages = config.getText().getStatusCodeMsgList();
    }

    public record Result(Message score, DoctorScoreAssessmentPB assessment) {
        public void requireConfirmed(List<String> confirmed) {
            Set<String> codes = new HashSet<>(confirmed);
            if (confirmed.size() != codes.size()
                || !codes.equals(new HashSet<>(assessment.getMissingCodeList()))) {
                throw new IllegalArgumentException("缺项尚未确认或已发生变化，请重新计算并核对");
            }
        }
    }

    public Result calculate(String type, Message input) {
        DoctorScoreType kind = DoctorScoreType.fromCode(type);
        DoctorScoreCatalog.Answers answers = catalog.validate(kind, input);
        Set<String> missing = new LinkedHashSet<>(answers.unanswered());
        Map<String, GenericValuePB> values = answers.values();
        Message clean = answers.score();
        Message scored = switch (kind) {
            case APACHE -> apache((ApacheIIScorePB) clean, values, missing);
            case SOFA -> sofa((SOFAScorePB) clean, values, missing);
            case PADUA -> VteRiskScorer.padua((VTEPaduaScorePB) clean);
            case CAPRINI, CAPRINI_2013 -> caprini((VTECapriniScorePB) clean, values,
                kind == DoctorScoreType.CAPRINI_2013);
        };
        return new Result(scored, DoctorScoreAssessmentPB.newBuilder()
            .setRuleVersion(kind.ruleVersion()).setComplete(missing.isEmpty())
            .addAllMissingCode(missing).build());
    }

    private ApacheIIScorePB apache(ApacheIIScorePB input, Map<String, GenericValuePB> values,
                                    Set<String> missing) {
        if (input.hasAge() && !DoctorFactorLimits.isValid("age", input.getAge())) {
            throw new IllegalArgumentException("请核对年龄");
        }
        for (String code : List.of("body_temperature", "mean_arterial_pressure", "heart_rate",
                "respiratory_rate", "fio2", "sodium", "potassium", "creatinine",
                "has_acute_renal_failure", "hematocrit", "white_blood_cell_count",
                "glasgow_coma_scale")) {
            if (!values.containsKey(code)) missing.add(code);
        }
        if (values.containsKey("fio2")) {
            boolean high = values.get("fio2").getFloatVal() >= 50;
            if (values.containsKey(high ? "pao2" : "a_a_do2")) {
                throw new IllegalArgumentException("氧合分支与吸氧浓度不符，请核对");
            }
            String needed = high ? "a_a_do2" : "pao2";
            if (!values.containsKey(needed)) missing.add(needed);
        }
        if (values.containsKey("ph") && values.containsKey("hco3")) {
            throw new IllegalArgumentException("仅在无动脉血气时可用 HCO₃⁻ 替代 pH");
        }
        if (!values.containsKey("ph") && !values.containsKey("hco3")) missing.add("ph");
        if (!input.hasAge()) missing.add("age");
        if (!input.hasIsOperative()) missing.add("is_operative");
        if (input.getIsOperative() && !input.hasIsEmergencyOperation()) {
            missing.add("is_emergency_operation");
        }
        if (input.getMortalityFactorCode().isBlank()) missing.add("mortality_factor_code");
        if (!input.getIsOperative() && input.getIsEmergencyOperation()) {
            throw new IllegalArgumentException("请核对手术和急诊手术选项");
        }
        boolean chronic = input.getChcParamList().stream()
            .filter(f -> !f.getCode().equals("non_operative_or_emergency_surgery"))
            .anyMatch(f -> f.getValue().getBoolVal());
        if (!values.containsKey("has_chronic_conditions") && !chronic) {
            missing.add("has_chronic_conditions");
        }
        if (chronic && values.containsKey("has_chronic_conditions")
            && !values.get("has_chronic_conditions").getBoolVal()) {
            throw new IllegalArgumentException("慢性健康总项和明细不一致");
        }
        ApacheIIScorePB.Builder normalized = input.toBuilder();
        if (input.hasIsOperative() && (!input.getIsOperative() || input.hasIsEmergencyOperation())) {
            String code = "non_operative_or_emergency_surgery";
            boolean derived = !input.getIsOperative() || input.getIsEmergencyOperation();
            if (!values.containsKey(code)) {
                normalized.addChcParam(DoctorScoreFactorPB.newBuilder().setCode(code)
                    .setValue(GenericValuePB.newBuilder().setBoolVal(derived)));
            } else if (values.get(code).getBoolVal() != derived) {
                throw new IllegalArgumentException("手术类别与慢性健康选项不一致");
            }
        }
        ApacheIIScorePB result = require(ApacheIIScorer.score(meta.getApacheIiMeta(),
            meta.getApacheIiRules(), normalized.build(), messages));
        return missing.isEmpty() ? result : result.toBuilder().clearPredictedMortalityRate().build();
    }

    private SOFAScorePB sofa(SOFAScorePB input, Map<String, GenericValuePB> values,
                             Set<String> missing) {
        for (DoctorScoreFactorMetaPB factor : meta.getSofaMeta().getSofaParamList()) {
            String code = factor.getCode();
            if (values.containsKey(code)) continue;
            if (code.equals("respiratory_support") && (!values.containsKey("pao2_fio2_ratio")
                || values.get("pao2_fio2_ratio").getFloatVal() >= 200)) continue;
            missing.add(code);
        }
        return require(SofaScorer.score(meta.getSofaMeta(), meta.getSofaRules(), input, messages));
    }

    private VTECapriniScorePB caprini(VTECapriniScorePB input,
                                      Map<String, GenericValuePB> values, boolean current) {
        Set<String> selected = new HashSet<>();
        values.forEach((code, value) -> {
            if (value.getBoolVal()) selected.add(code);
        });
        if (selected.stream().filter(code -> code.startsWith("age_")).count() > 1) {
            throw new IllegalArgumentException("年龄分组只能选择一项");
        }
        if (current) {
            return VTECaprini2013Scorer.score(input, selected);
        }
        if (input.getEventCount() != 0) throw new IllegalArgumentException("旧版不能提交新版事件");
        return VteRiskScorer.caprini(input);
    }

    private static <T> T require(Pair<ReturnCode, T> value) {
        if (value.getFirst().getCode() != 0) {
            throw new IllegalArgumentException(value.getFirst().getMsg());
        }
        return value.getSecond();
    }

    private final DoctorScorePB meta;
    private final DoctorScoreCatalog catalog;
    private final List<String> messages;
}
