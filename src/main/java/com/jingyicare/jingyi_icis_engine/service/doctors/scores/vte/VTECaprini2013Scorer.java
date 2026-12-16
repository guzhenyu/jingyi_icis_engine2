package com.jingyicare.jingyi_icis_engine.service.doctors.scores.vte;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import com.jingyicare.jingyi_icis_engine.proto.config.IcisDoctorScore.*;

/** 2013 版的基础勾选已计一次，独立事件只补第二次及以后的分数。 */
public final class VTECaprini2013Scorer {
    private VTECaprini2013Scorer() {}

    public static VTECapriniScorePB score(VTECapriniScorePB input, Set<String> selected) {
        if (selected.contains("bed_rest_over_72h")
            && selected.contains("bedridden_medical_patient")) {
            throw new IllegalArgumentException("活动受限时长只能选择一档");
        }
        if (selected.contains("obesity_bmi_40") && !selected.contains("obesity_bmi_25")) {
            throw new IllegalArgumentException("BMI 大于 40 时还需选择 BMI 大于 25");
        }
        if (selected.contains(JOINT) && (selected.contains(MAJOR) || selected.contains(LONG))) {
            throw new IllegalArgumentException("择期髋膝置换不重复加普通手术时长分");
        }
        if (selected.contains("planned_minor_surgery") && selected.contains(MAJOR)
            || selected.contains(LONG) && !selected.contains(MAJOR)) {
            throw new IllegalArgumentException("请核对本次手术类别和时长");
        }
        Set<String> ids = new HashSet<>();
        Map<String, Integer> counts = new HashMap<>();
        for (CapriniEventPB event : input.getEventList()) {
            String key = event.getEventKey().trim();
            if (key.isBlank() || !ids.add(key) || event.getFactorCodeCount() != 1) {
                throw new IllegalArgumentException("同一次血栓或置换事件仅登记一次，请核对事件");
            }
            String code = event.getFactorCode(0);
            if (!POINTS.containsKey(code) || !selected.contains(code)) {
                throw new IllegalArgumentException("独立事件和已勾选的风险因素不一致");
            }
            counts.merge(code, 1, Integer::sum);
        }
        int total = VteRiskScorer.caprini(input).getTotalScore();
        for (Map.Entry<String, Integer> item : counts.entrySet()) {
            total += (item.getValue() - 1) * POINTS.get(item.getKey());
        }
        return input.toBuilder().setTotalScore(total).build();
    }

    private static final String JOINT = "elective_lower_limb_joint_replacement";
    private static final String MAJOR = "major_surgery_over_45min";
    private static final String LONG = "surgery_over_2h";
    private static final Map<String, Integer> POINTS = Map.of("dvt_pe_history", 3, JOINT, 5);
}
