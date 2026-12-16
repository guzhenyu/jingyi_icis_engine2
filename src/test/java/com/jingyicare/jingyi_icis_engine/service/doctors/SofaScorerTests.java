package com.jingyicare.jingyi_icis_engine.service.doctors;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.jingyicare.jingyi_icis_engine.proto.config.IcisDoctorScore.*;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.ReturnCode;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.*;
import com.jingyicare.jingyi_icis_engine.service.ConfigProtoService;
import com.jingyicare.jingyi_icis_engine.service.doctors.scores.sofa.SofaScorer;
import com.jingyicare.jingyi_icis_engine.testutils.TestsBase;
import com.jingyicare.jingyi_icis_engine.utils.Pair;
import com.jingyicare.jingyi_icis_engine.utils.ValueMetaUtils;

public class SofaScorerTests extends TestsBase {
    @Autowired
    public SofaScorerTests(ConfigProtoService protoService) {
        this.sofaMeta = protoService.getConfig().getDoctorScore().getSofaMeta();
        this.sofaRules = protoService.getConfig().getDoctorScore().getSofaRules();
        this.statusCodeMsgList = protoService.getConfig().getText().getStatusCodeMsgList();
    }

    @Test
    public void testSofaScoreLogic() {
        // 构造一个 SOFAScorePB
        SOFAScorePB.Builder pbBuilder = SOFAScorePB.newBuilder();
        // 呼吸(2)：p/f = 90 (<100 =>4分)
        addSofaParam(pbBuilder, "pao2_fio2_ratio", 90.0f, TypeEnumPB.FLOAT);
        // 无呼吸机 / 无机械通气
        addSofaParam(pbBuilder, "respiratory_support", false, TypeEnumPB.BOOL);

        // 凝血(2)：platelet_count = 80 (<100 =>2分)
        addSofaParam(pbBuilder, "platelet_count", 80.0f, TypeEnumPB.FLOAT);

        // 肝脏(4)：bilirubin = 210 (>=204 =>4分，示例)
        addSofaParam(pbBuilder, "bilirubin", 210.0f, TypeEnumPB.FLOAT);

        // 循环(3)：MAP=60 (<70 =>1分)，多巴胺=10(3分)，去甲肾上腺素=0(0分)，肾上腺素=0(0分)，多巴酚丁胺=未使用(0分)
        addSofaParam(pbBuilder, "circulation_mean_arterial_pressure", 60.0f, TypeEnumPB.FLOAT);
        addSofaParam(pbBuilder, "circulation_dopamine_dose", 10.0f, TypeEnumPB.FLOAT);
        addSofaParam(pbBuilder, "circulation_epinephrine_dose", 0.0f, TypeEnumPB.FLOAT);
        addSofaParam(pbBuilder, "circulation_norepinephrine_dose", 0.0f, TypeEnumPB.FLOAT);
        addSofaParam(pbBuilder, "circulation_dobutamine_is_used", false, TypeEnumPB.BOOL);

        // 神经：GCS=10 => 2分 (示例： <=5=>4分, 6~9=>3分, 10~12=>2分, 13~14=>1分,15=>0分)
        addSofaParam(pbBuilder, "glasgow_coma_scale", 10, TypeEnumPB.INT32);

        // 肾脏(4)：creatinine=450(>=441 =>4分)，尿量=600(>=500 =>0分)
        addSofaParam(pbBuilder, "renal_creatinine", 450.0f, TypeEnumPB.FLOAT);
        addSofaParam(pbBuilder, "renal_urine_output", 600.0f, TypeEnumPB.FLOAT);

        // 构建
        SOFAScorePB initialPb = pbBuilder.build();

        // 执行打分
        Pair<ReturnCode, SOFAScorePB> scoreResult = SofaScorer.score(
            sofaMeta, sofaRules, initialPb, statusCodeMsgList
        );
        assertThat(scoreResult.getFirst().getCode()).isEqualTo(0);
        SOFAScorePB scoredPb = scoreResult.getSecond();

        // 分项分数检查（实际值需与 sofa_rules 中配置一致）
        assertThat(getParamScore(scoredPb, "pao2_fio2_ratio"))
            .as("p/f=90 => 4分，未安装呼吸装置设置为2分").isEqualTo(2);
        assertThat(getParamScore(scoredPb, "respiratory_support"))
            .as("呼吸支持 不单独计分").isEqualTo(0);

        assertThat(getParamScore(scoredPb, "platelet_count"))
            .as("platelet=80 => 2分").isEqualTo(2);
        assertThat(getParamScore(scoredPb, "bilirubin"))
            .as("bilirubin=210 => 4分").isEqualTo(4);

        // 循环系统，MAP=60 =>1分，dopamine => 3分，其它血管活性药=0 => 0分 => 取max =>3
        assertThat(getParamScore(scoredPb, "circulation_mean_arterial_pressure"))
            .as("MAP=60 => 1分").isEqualTo(1);
        assertThat(getParamScore(scoredPb, "circulation_dopamine_dose"))
            .as("5 < 10(dopamine) < 15 => 3分").isEqualTo(3);
        assertThat(getParamScore(scoredPb, "circulation_epinephrine_dose")).isEqualTo(0);
        assertThat(getParamScore(scoredPb, "circulation_norepinephrine_dose")).isEqualTo(0);
        assertThat(getParamScore(scoredPb, "circulation_dobutamine_is_used")).isEqualTo(0);

        // 神经：GCS=10 =>2分
        assertThat(getParamScore(scoredPb, "glasgow_coma_scale")).isEqualTo(2);

        // 肾脏： creatinine=450 =>4分,  urine_output=600 =>0分 => 取最大4
        assertThat(getParamScore(scoredPb, "renal_creatinine"))
            .as("Cr=450 => 4分").isEqualTo(4);
        assertThat(getParamScore(scoredPb, "renal_urine_output"))
            .as("尿量=600 => 0分").isEqualTo(0);

        // 总分 = 呼吸2 + 凝血2 + 肝脏4 + 循环3 + 神经2 + 肾脏4 = 17
        assertThat(scoredPb.getSofaScore()).isEqualTo(17);
    }

    @Test
    public void testSofaScoreRespRatio() {
        // 构造一个 SOFAScorePB
        SOFAScorePB.Builder pbBuilder = SOFAScorePB.newBuilder();
        // 呼吸(2)：p/f = 90 (<100 =>4分)
        addSofaParam(pbBuilder, "pao2_fio2_ratio", 90.0f, TypeEnumPB.FLOAT);
        // 有机械通气
        addSofaParam(pbBuilder, "respiratory_support", true, TypeEnumPB.BOOL);
        SOFAScorePB initialPb = pbBuilder.build();
        Pair<ReturnCode, SOFAScorePB> scoreResult = SofaScorer.score(
            sofaMeta, sofaRules, initialPb, statusCodeMsgList
        );
        assertThat(scoreResult.getFirst().getCode()).isEqualTo(0);
        SOFAScorePB scoredPb = scoreResult.getSecond();
        assertThat(getParamScore(scoredPb, "pao2_fio2_ratio"))
            .as("p/f=90 => 4分，安装呼吸装置").isEqualTo(4);
        assertThat(scoredPb.getSofaScore())
            .as("总分 = 呼吸4 + 其它0 = 4").isEqualTo(4);

        pbBuilder = SOFAScorePB.newBuilder();
        // 呼吸(2)：p/f = 90 (<100 =>4分)
        addSofaParam(pbBuilder, "pao2_fio2_ratio", 90.0f, TypeEnumPB.FLOAT);
        // 有机械通气
        addSofaParam(pbBuilder, "respiratory_support", false, TypeEnumPB.BOOL);
        initialPb = pbBuilder.build();
        scoreResult = SofaScorer.score(
            sofaMeta, sofaRules, initialPb, statusCodeMsgList
        );
        assertThat(scoreResult.getFirst().getCode()).isEqualTo(0);
        scoredPb = scoreResult.getSecond();
        assertThat(getParamScore(scoredPb, "pao2_fio2_ratio"))
            .as("p/f=90 => 4分，未安装呼吸装置").isEqualTo(2);
        assertThat(scoredPb.getSofaScore())
            .as("总分 = 呼吸2 + 其它0 = 2").isEqualTo(2);

        pbBuilder = SOFAScorePB.newBuilder();
        // 呼吸(2)：p/f = 500 (>= 400 =>0分)
        addSofaParam(pbBuilder, "pao2_fio2_ratio", 500.0f, TypeEnumPB.FLOAT);
        // 有机械通气
        addSofaParam(pbBuilder, "respiratory_support", true, TypeEnumPB.BOOL);
        initialPb = pbBuilder.build();
        scoreResult = SofaScorer.score(
            sofaMeta, sofaRules, initialPb, statusCodeMsgList
        );
        assertThat(scoreResult.getFirst().getCode()).isEqualTo(0);
        scoredPb = scoreResult.getSecond();
        assertThat(getParamScore(scoredPb, "pao2_fio2_ratio"))
            .as("p/f=500 => 0分，安装呼吸装置，0分").isEqualTo(0);
        assertThat(scoredPb.getSofaScore())
            .as("总分 = 呼吸0 + 其它0 = 0").isEqualTo(0);

        pbBuilder = SOFAScorePB.newBuilder();
        // 呼吸(2)：p/f = 500 (>= 400 =>0分)
        addSofaParam(pbBuilder, "pao2_fio2_ratio", 500.0f, TypeEnumPB.FLOAT);
        // 没有机械通气
        addSofaParam(pbBuilder, "respiratory_support", false, TypeEnumPB.BOOL);
        initialPb = pbBuilder.build();
        scoreResult = SofaScorer.score(
            sofaMeta, sofaRules, initialPb, statusCodeMsgList
        );
        assertThat(scoreResult.getFirst().getCode()).isEqualTo(0);
        scoredPb = scoreResult.getSecond();
        assertThat(getParamScore(scoredPb, "pao2_fio2_ratio"))
            .as("p/f=500 => 0分，未安装呼吸装置，0分").isEqualTo(0);
        assertThat(scoredPb.getSofaScore())
            .as("总分 = 呼吸0 + 其它0 = 0").isEqualTo(0);
    }

    @Test
    void respiratorySupportIsIndependentOfFieldOrderAndDoesNotContributeTwice() {
        SOFAScorePB.Builder input = SOFAScorePB.newBuilder();
        addSofaParam(input, "respiratory_support", true, TypeEnumPB.BOOL);
        addSofaParam(input, "pao2_fio2_ratio", 98f, TypeEnumPB.FLOAT);
        addSofaParam(input, "platelet_count", 150f, TypeEnumPB.FLOAT);
        SOFAScorePB score = SofaScorer.score(sofaMeta, sofaRules, input.build(), statusCodeMsgList)
            .getSecond();
        assertThat(score.getSofaScore()).isEqualTo(4);
        assertThat(score.getSofaParamList()).extracting(DoctorScoreFactorPB::getCode)
            .containsExactly("respiratory_support", "pao2_fio2_ratio", "platelet_count");
    }

    private void addSofaParam(
        SOFAScorePB.Builder builder, String code, Object value, TypeEnumPB type
    ) {
        ValueMetaPB valueMeta = sofaMeta.getSofaParamList().stream()
                .filter(f -> f.getCode().equals(code))
                .map(DoctorScoreFactorMetaPB::getValueMeta)
                .findFirst()
                .orElse(ValueMetaPB.newBuilder().setValueType(type).build());

        GenericValuePB genericValue;
        switch (type) {
            case BOOL:
                genericValue = GenericValuePB.newBuilder().setBoolVal((Boolean) value).build();
                break;
            case INT32:
                genericValue = GenericValuePB.newBuilder().setInt32Val((Integer) value).build();
                break;
            case FLOAT:
                if (value instanceof Number) {
                    double dv = ((Number) value).doubleValue();
                    genericValue = ValueMetaUtils.getValue(valueMeta, dv);
                } else {
                    genericValue = null;
                }
                break;
            default:
                genericValue = null;
                break;
        }
        if (genericValue == null) return;

        DoctorScoreFactorPB factor = DoctorScoreFactorPB.newBuilder()
            .setCode(code)
            .setValue(genericValue)
            .setValueStr(ValueMetaUtils.extractAndFormatParamValue(genericValue, valueMeta))
            .build();

        builder.addSofaParam(factor);
    }

    /**
     * 获取指定 code 的分数
     */
    private int getParamScore(SOFAScorePB scorePb, String code) {
        for (DoctorScoreFactorPB factor : scorePb.getSofaParamList()) {
            if (factor.getCode().equals(code)) {
                return factor.getScore();
            }
        }
        return 0;
    }

    private final SofaScoreMetaPB sofaMeta;
    private final SofaScoreRulesPB sofaRules;
    private final List<String> statusCodeMsgList;
}
