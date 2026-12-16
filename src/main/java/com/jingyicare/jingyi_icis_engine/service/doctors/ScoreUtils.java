package com.jingyicare.jingyi_icis_engine.service.doctors;

import com.jingyicare.jingyi_icis_engine.proto.config.IcisDoctorScore.FactorScoreRangePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisDoctorScore.FactorScoreRulePB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.GenericValuePB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.ValueMetaPB;
import com.jingyicare.jingyi_icis_engine.utils.ValueMetaUtils;

/** 候选择值和正式计分共用区间定义。规则缺口和重叠都不能被解释为正常值。 */
public final class ScoreUtils {
    private ScoreUtils() {}

    public static int calcFactorScore(
        String code, GenericValuePB value, ValueMetaPB type, FactorScoreRulePB rule
    ) {
        Float numeric = ValueMetaUtils.convertToFloatObj(value, type);
        if (numeric == null) throw new IllegalArgumentException("请核对评分参数类型 " + code);
        return points(code, numeric, rule);
    }

    public static int points(String code, float value, FactorScoreRulePB rule) {
        if (!Float.isFinite(value)) throw new IllegalArgumentException("请核对评分值 " + code);
        Integer points = null;
        for (FactorScoreRangePB range : rule.getRangeList()) {
            if (!includes(value, range)) continue;
            if (points != null) throw new IllegalArgumentException("评分区间重叠，请核对 " + code);
            points = range.getScore();
        }
        if (points == null) throw new IllegalArgumentException("未匹配到评分区间，请核对 " + code);
        return points;
    }

    private static boolean includes(float value, FactorScoreRangePB range) {
        boolean above = range.getIsLowerUnbounded() || value > range.getLowerBound()
            || (range.getIncludeLowerBound() && value == range.getLowerBound());
        boolean below = range.getIsUpperUnbounded() || value < range.getUpperBound()
            || (range.getIncludeUpperBound() && value == range.getUpperBound());
        return above && below;
    }
}
