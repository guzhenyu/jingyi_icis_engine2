package com.jingyicare.jingyi_icis_engine.service.doctors.scores.vte;

import java.util.List;

import com.jingyicare.jingyi_icis_engine.proto.config.IcisDoctorScore.DoctorScoreFactorPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisDoctorScore.VTECapriniScorePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisDoctorScore.VTEPaduaScorePB;

/** 输入已完成字典分组与去重校验。出血评估、预防措施和执行记录不参与风险总分。 */
public final class VteRiskScorer {
    private VteRiskScorer() {}

    public static VTEPaduaScorePB padua(VTEPaduaScorePB input) {
        int total = count(input.getOnePointRiskFactorList())
            + 2 * count(input.getTwoPointsRiskFactorList())
            + 3 * count(input.getThreePointsRiskFactorList());
        return input.toBuilder().setTotalScore(total).build();
    }

    public static VTECapriniScorePB caprini(VTECapriniScorePB input) {
        int total = count(input.getOnePointRiskFactorList())
            + 2 * count(input.getTwoPointsRiskFactorList())
            + 3 * count(input.getThreePointsRiskFactorList())
            + 5 * count(input.getFivePointsRiskFactorList());
        return input.toBuilder().setTotalScore(total).build();
    }

    private static int count(List<DoctorScoreFactorPB> factors) {
        int count = 0;
        for (DoctorScoreFactorPB factor : factors) {
            // 旧版“其他风险因素”为文本，保留原来的非空计一次规则。
            if (factor.getValue().getBoolVal() || !factor.getValue().getStrVal().isBlank()) {
                count++;
            }
        }
        return count;
    }
}
