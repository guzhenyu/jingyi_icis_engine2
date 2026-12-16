package com.jingyicare.jingyi_icis_engine.service.doctors.scores.sofa;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisDoctorScore.*;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.ReturnCode;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.ValueMetaPB;
import com.jingyicare.jingyi_icis_engine.service.doctors.ScoreUtils;
import com.jingyicare.jingyi_icis_engine.utils.Pair;
import com.jingyicare.jingyi_icis_engine.utils.ReturnCodeUtils;
import com.jingyicare.jingyi_icis_engine.utils.ValueMetaUtils;

/** 经典 SOFA。每个器官只贡献一次分数，缺项由完整性检查另行标记。 */
public final class SofaScorer {
    private SofaScorer() {}

    public static Pair<ReturnCode, SOFAScorePB> score(
        SofaScoreMetaPB meta, SofaScoreRulesPB rules, SOFAScorePB input, List<String> messages
    ) {
        Map<String, ValueMetaPB> dictionary = meta.getSofaParamList().stream().collect(
            Collectors.toMap(DoctorScoreFactorMetaPB::getCode, DoctorScoreFactorMetaPB::getValueMeta));
        Map<String, FactorScoreRulePB> ranges = rules.getRuleList().stream()
            .collect(Collectors.toMap(FactorScoreRulePB::getCode, rule -> rule));
        Map<String, DoctorScoreFactorPB> factors = new LinkedHashMap<>();
        boolean supported = input.getSofaParamList().stream()
            .anyMatch(item -> SUPPORT.equals(item.getCode()) && item.getValue().getBoolVal());
        for (DoctorScoreFactorPB item : input.getSofaParamList()) {
            String code = item.getCode();
            ValueMetaPB type = dictionary.get(code);
            FactorScoreRulePB range = ranges.get(code);
            boolean flag = SUPPORT.equals(code) || DOBUTAMINE.equals(code);
            if (type == null || factors.containsKey(code) || !item.hasValue()
                || (!flag && range == null)) {
                return new Pair<>(ReturnCodeUtils.getReturnCode(
                    messages, StatusCode.UNEXPECTED_SOFA_SCORE_FACTOR, code), null);
            }
            int points = switch (code) {
                case SUPPORT -> 0;
                case DOBUTAMINE -> item.getValue().getBoolVal() ? 2 : 0;
                default -> ScoreUtils.calcFactorScore(code, item.getValue(), type, range);
            };
            // 有支持也必须满足相应的 P/F 低值条件。无支持或未确认时只能暂计到 2 分。
            if (PF.equals(code) && !supported) points = Math.min(2, points);
            factors.put(code, item.toBuilder().setScore(points)
                .setValueStr(ValueMetaUtils.extractAndFormatParamValue(item.getValue(), type))
                .build());
        }

        int respiratory = highest(factors, PF);
        int coagulation = highest(factors, "platelet_count");
        int liver = highest(factors, "bilirubin");
        int circulation = highest(factors, "circulation_mean_arterial_pressure",
            "circulation_dopamine_dose", "circulation_epinephrine_dose",
            "circulation_norepinephrine_dose", DOBUTAMINE);
        int neurological = highest(factors, "glasgow_coma_scale");
        int renal = highest(factors, "renal_creatinine", "renal_urine_output");
        int total = respiratory + coagulation + liver + circulation + neurological + renal;
        SOFAScorePB score = SOFAScorePB.newBuilder()
            .addAllSofaParam(factors.values()).setSofaScore(total).build();
        return new Pair<>(ReturnCodeUtils.getReturnCode(messages, StatusCode.OK), score);
    }

    private static int highest(Map<String, DoctorScoreFactorPB> factors, String... codes) {
        int highest = 0;
        for (String code : codes) {
            DoctorScoreFactorPB value = factors.get(code);
            if (value != null) highest = Math.max(highest, value.getScore());
        }
        return highest;
    }

    private static final String PF = "pao2_fio2_ratio";
    private static final String SUPPORT = "respiratory_support";
    private static final String DOBUTAMINE = "circulation_dobutamine_is_used";
}
