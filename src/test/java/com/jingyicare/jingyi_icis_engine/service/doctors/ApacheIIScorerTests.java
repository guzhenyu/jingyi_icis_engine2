package com.jingyicare.jingyi_icis_engine.service.doctors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.jingyicare.jingyi_icis_engine.proto.config.IcisDoctorScore.*;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.ReturnCode;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.*;
import com.jingyicare.jingyi_icis_engine.service.ConfigProtoService;
import com.jingyicare.jingyi_icis_engine.service.doctors.scores.apache.ApacheIIScorer;
import com.jingyicare.jingyi_icis_engine.testutils.TestsBase;
import com.jingyicare.jingyi_icis_engine.utils.Pair;
import com.jingyicare.jingyi_icis_engine.utils.ValueMetaUtils;

public class ApacheIIScorerTests extends TestsBase {
    public ApacheIIScorerTests(@Autowired ConfigProtoService protoService) {
        this.apacheMeta = protoService.getConfig().getDoctorScore().getApacheIiMeta();
        this.apacheRules = protoService.getConfig().getDoctorScore().getApacheIiRules();
        this.statusCodeMsgList = protoService.getConfig().getText().getStatusCodeMsgList();
    }

    @Test
    public void testApacheScore() {
        // 创建 ApacheIIScorePB
        ApacheIIScorePB.Builder apacheIiScoreBuilder = ApacheIIScorePB.newBuilder();

        // 设置 APS 参数，赋予特定的值以便验证分数
        addApsParam(apacheIiScoreBuilder, "body_temperature", 39.0f, TypeEnumPB.FLOAT); // 假设分数 3
        addApsParam(apacheIiScoreBuilder, "mean_arterial_pressure", 130.0f, TypeEnumPB.FLOAT);
        addApsParam(apacheIiScoreBuilder, "heart_rate", 110.0f, TypeEnumPB.FLOAT); // 假设分数 2
        addApsParam(apacheIiScoreBuilder, "respiratory_rate", 25.0f, TypeEnumPB.FLOAT); // 假设分数 1
        addApsParam(apacheIiScoreBuilder, "fio2", 0.4f, TypeEnumPB.FLOAT); // FiO2 < 0.5，使用 PaO2
        addApsParam(apacheIiScoreBuilder, "a_a_do2", 200.0f, TypeEnumPB.FLOAT); // 假设分数 2
        addApsParam(apacheIiScoreBuilder, "pao2", 70.0f, TypeEnumPB.FLOAT); // 低氧浓度分支
        addApsParam(apacheIiScoreBuilder, "ph", 7.45f, TypeEnumPB.FLOAT); // 假设分数 0
        addApsParam(apacheIiScoreBuilder, "hco3", 22.0f, TypeEnumPB.FLOAT); // 应被忽略（因 pH 存在）
        addApsParam(apacheIiScoreBuilder, "sodium", 145.0f, TypeEnumPB.FLOAT); // 假设分数 0
        addApsParam(apacheIiScoreBuilder, "potassium", 4.5f, TypeEnumPB.FLOAT); // 假设分数 0
        addApsParam(apacheIiScoreBuilder, "creatinine", 50.0f, TypeEnumPB.FLOAT); // 假设分数 2
        addApsParam(apacheIiScoreBuilder, "has_acute_renal_failure", true, TypeEnumPB.BOOL);
        addApsParam(apacheIiScoreBuilder, "hematocrit", 40.0f, TypeEnumPB.FLOAT); // 假设分数 0
        addApsParam(apacheIiScoreBuilder, "white_blood_cell_count", 10.0f, TypeEnumPB.FLOAT);
        addApsParam(apacheIiScoreBuilder, "glasgow_coma_scale", 15, TypeEnumPB.INT32);

        // 设置 CHC 参数，模拟慢性疾病和急诊情况
        addChcParam(apacheIiScoreBuilder, "has_chronic_conditions", true);
        addChcParam(apacheIiScoreBuilder, "cardiovascular_system", true);
        addChcParam(apacheIiScoreBuilder, "respiratory_system", false);
        addChcParam(apacheIiScoreBuilder, "liver_system", false);
        addChcParam(apacheIiScoreBuilder, "kidney_system", false);
        addChcParam(apacheIiScoreBuilder, "immune_dysfunction", false);
        addChcParam(apacheIiScoreBuilder, "non_operative_or_emergency_surgery", true);

        // 设置年龄
        apacheIiScoreBuilder.setAge(43);

        ApacheIIScorePB scorePb = apacheIiScoreBuilder.build();

        // 调用 score 方法
        Pair<ReturnCode, ApacheIIScorePB> scoreResult = ApacheIIScorer.score(
                apacheMeta, apacheRules, scorePb, statusCodeMsgList);
        assertThat(scoreResult.getFirst().getCode()).isEqualTo(0);

        ApacheIIScorePB newScorePb = scoreResult.getSecond();
        assertThat(newScorePb).isNotNull();

        // 验证每个 APS 参数的分数
        assertThat(getApsParamScore(newScorePb, "body_temperature")).isEqualTo(3); // 39.0°C
        assertThat(getApsParamScore(newScorePb, "mean_arterial_pressure")).isEqualTo(3); // 130 mmHg
        assertThat(getApsParamScore(newScorePb, "heart_rate")).isEqualTo(2); // 110 bpm
        assertThat(getApsParamScore(newScorePb, "respiratory_rate")).isEqualTo(1); // 25 bpm
        assertThat(getApsParamScore(newScorePb, "fio2")).isEqualTo(1); // FiO2 < 0.5，使用 PaO2 分数
        assertThat(getApsParamScore(newScorePb, "a_a_do2")).isEqualTo(0); // 被忽略
        assertThat(getApsParamScore(newScorePb, "pao2")).isEqualTo(0); // 被忽略
        assertThat(getApsParamScore(newScorePb, "ph")).isEqualTo(0); // 7.45
        assertThat(getApsParamScore(newScorePb, "hco3")).isEqualTo(0); // 被忽略（因 pH 存在）
        assertThat(getApsParamScore(newScorePb, "sodium")).isEqualTo(0); // 145 mmol/L
        assertThat(getApsParamScore(newScorePb, "potassium")).isEqualTo(0); // 4.5 mmol/L
        assertThat(getApsParamScore(newScorePb, "creatinine")).isEqualTo(4); // 50 μmol/L，急性肾衰竭加倍
        assertThat(getApsParamScore(newScorePb, "has_acute_renal_failure")).isEqualTo(0); // 无分数
        assertThat(getApsParamScore(newScorePb, "hematocrit")).isEqualTo(0); // 40%
        assertThat(getApsParamScore(newScorePb, "white_blood_cell_count")).isEqualTo(0);
        assertThat(getApsParamScore(newScorePb, "glasgow_coma_scale")).isEqualTo(0); // 15 - 15 = 0

        // 验证 APS 总分
        // 3 + 3 + 2 + 1 + 1 + 0 + 0 + 0 + 0 + 0 + 0 + 4 + 0 + 0 + 0 + 0 = 14
        assertThat(newScorePb.getApsScore()).isEqualTo(14);

        // 验证年龄分数
        assertThat(newScorePb.getAgeScore()).isEqualTo(0); // 43 岁，Apache II 年龄分数通常为 0

        // 验证 CHC 分数
        // 有慢性疾病（cardiovascular_system = true）且为急诊，分数为 5
        assertThat(newScorePb.getChcScore()).isEqualTo(5);

        // 验证总分
        // aps_score (14) + age_score (0) + chc_score (5) = 19
        assertThat(newScorePb.getApacheIiScore()).isEqualTo(19);
    }

    @Test
    public void testApsFio2Score() {
        // 测试 FiO2 分数逻辑：FiO2 < 0.5 使用 pao2 分数，FiO2 >= 0.5 使用 a_a_do2 分数

        // 测试用例 1：FiO2 < 0.5
        ApacheIIScorePB.Builder apacheIiScoreBuilder = ApacheIIScorePB.newBuilder();
        addApsParam(apacheIiScoreBuilder, "fio2", 0.4f, TypeEnumPB.FLOAT); // FiO2 < 0.5
        addApsParam(apacheIiScoreBuilder, "a_a_do2", 200.0f, TypeEnumPB.FLOAT); // 假设分数 2
        addApsParam(apacheIiScoreBuilder, "pao2", 70.0f, TypeEnumPB.FLOAT); // 低氧浓度分支

        ApacheIIScorePB scorePb = apacheIiScoreBuilder.build();

        Pair<ReturnCode, ApacheIIScorePB> scoreResult = ApacheIIScorer.score(
                apacheMeta, apacheRules, scorePb, statusCodeMsgList);
        assertThat(scoreResult.getFirst().getCode()).isEqualTo(0);

        ApacheIIScorePB newScorePb = scoreResult.getSecond();
        assertThat(newScorePb).isNotNull();

        // 验证 FiO2 分数使用 PaO2
        assertThat(getApsParamScore(newScorePb, "fio2")).isEqualTo(1);
        assertThat(getApsParamScore(newScorePb, "a_a_do2")).isEqualTo(0); // 被忽略
        assertThat(getApsParamScore(newScorePb, "pao2")).isEqualTo(0); // 被忽略
        assertThat(newScorePb.getApsScore()).isEqualTo(1); // 仅 FiO2 贡献分数

        // 测试用例 2：FiO2 >= 0.5
        apacheIiScoreBuilder.clear();
        addApsParam(apacheIiScoreBuilder, "fio2", 50.0f, TypeEnumPB.FLOAT); // FiO2 >= 0.5
        addApsParam(apacheIiScoreBuilder, "a_a_do2", 200.0f, TypeEnumPB.FLOAT); // 高氧浓度分支
        addApsParam(apacheIiScoreBuilder, "pao2", 60.0f, TypeEnumPB.FLOAT); // 应被忽略

        scorePb = apacheIiScoreBuilder.build();
        scoreResult = ApacheIIScorer.score(apacheMeta, apacheRules, scorePb, statusCodeMsgList);
        assertThat(scoreResult.getFirst().getCode()).isEqualTo(0);

        newScorePb = scoreResult.getSecond();
        assertThat(newScorePb).isNotNull();

        // 验证 FiO2 分数使用 a_a_do2
        assertThat(getApsParamScore(newScorePb, "fio2")).isEqualTo(2);
        assertThat(getApsParamScore(newScorePb, "a_a_do2")).isEqualTo(0); // 被忽略
        assertThat(getApsParamScore(newScorePb, "pao2")).isEqualTo(0); // 被忽略
        assertThat(newScorePb.getApsScore()).isEqualTo(2); // 仅 FiO2 贡献分数
    }

    @Test
    public void testApsPhScore() {
        // 测试 pH 和 HCO3 分数逻辑：pH 存在时忽略 HCO3，否则使用 HCO3 分数

        // 测试用例 1：pH 和 HCO3 同时存在
        ApacheIIScorePB.Builder apacheIiScoreBuilder = ApacheIIScorePB.newBuilder();
        addApsParam(apacheIiScoreBuilder, "ph", 7.45f, TypeEnumPB.FLOAT); // 假设分数 0
        addApsParam(apacheIiScoreBuilder, "hco3", 22.0f, TypeEnumPB.FLOAT); // 应被忽略

        ApacheIIScorePB scorePb = apacheIiScoreBuilder.build();

        Pair<ReturnCode, ApacheIIScorePB> scoreResult = ApacheIIScorer.score(
                apacheMeta, apacheRules, scorePb, statusCodeMsgList);
        assertThat(scoreResult.getFirst().getCode()).isEqualTo(0);

        ApacheIIScorePB newScorePb = scoreResult.getSecond();
        assertThat(newScorePb).isNotNull();

        // 验证 pH 分数优先
        assertThat(getApsParamScore(newScorePb, "ph")).isEqualTo(0);
        assertThat(getApsParamScore(newScorePb, "hco3")).isEqualTo(0); // 被忽略
        assertThat(newScorePb.getApsScore()).isEqualTo(0); // 无分数贡献

        // 测试用例 2：仅 HCO3 存在
        apacheIiScoreBuilder.clear();
        addApsParam(apacheIiScoreBuilder, "hco3", 18.0f, TypeEnumPB.FLOAT); // 假设分数 2

        scorePb = apacheIiScoreBuilder.build();
        scoreResult = ApacheIIScorer.score(apacheMeta, apacheRules, scorePb, statusCodeMsgList);
        assertThat(scoreResult.getFirst().getCode()).isEqualTo(0);

        newScorePb = scoreResult.getSecond();
        assertThat(newScorePb).isNotNull();

        // 验证 HCO3 分数
        assertThat(getApsParamScore(newScorePb, "hco3")).isEqualTo(2);
        assertThat(getApsParamScore(newScorePb, "ph")).isEqualTo(0); // 未设置
        assertThat(newScorePb.getApsScore()).isEqualTo(2); // 仅 HCO3 贡献分数
    }

    @Test
    public void testCreatinineScore() {
        // 测试肌酐分数逻辑：有急性肾衰竭时分数翻倍

        // 测试用例 1：无急性肾衰竭
        ApacheIIScorePB.Builder apacheIiScoreBuilder = ApacheIIScorePB.newBuilder();
        addApsParam(apacheIiScoreBuilder, "creatinine", 1.5f, TypeEnumPB.FLOAT); // 假设分数 2
        addApsParam(apacheIiScoreBuilder, "has_acute_renal_failure", false, TypeEnumPB.BOOL);

        ApacheIIScorePB scorePb = apacheIiScoreBuilder.build();

        Pair<ReturnCode, ApacheIIScorePB> scoreResult = ApacheIIScorer.score(
                apacheMeta, apacheRules, scorePb, statusCodeMsgList);
        assertThat(scoreResult.getFirst().getCode()).isEqualTo(0);

        ApacheIIScorePB newScorePb = scoreResult.getSecond();
        assertThat(newScorePb).isNotNull();

        // 验证肌酐分数
        assertThat(getApsParamScore(newScorePb, "creatinine")).isEqualTo(2);
        assertThat(getApsParamScore(newScorePb, "has_acute_renal_failure")).isEqualTo(0);
        assertThat(newScorePb.getApsScore()).isEqualTo(2); // 仅肌酐贡献分数

        // 测试用例 2：有急性肾衰竭
        apacheIiScoreBuilder.clear();
        addApsParam(apacheIiScoreBuilder, "creatinine", 1.5f, TypeEnumPB.FLOAT); // 基础分数 2
        addApsParam(apacheIiScoreBuilder, "has_acute_renal_failure", true, TypeEnumPB.BOOL);

        scorePb = apacheIiScoreBuilder.build();
        scoreResult = ApacheIIScorer.score(apacheMeta, apacheRules, scorePb, statusCodeMsgList);
        assertThat(scoreResult.getFirst().getCode()).isEqualTo(0);

        newScorePb = scoreResult.getSecond();
        assertThat(newScorePb).isNotNull();

        // 验证肌酐分数翻倍
        assertThat(getApsParamScore(newScorePb, "creatinine")).isEqualTo(4); // 2 * 2
        assertThat(getApsParamScore(newScorePb, "has_acute_renal_failure")).isEqualTo(0);
        assertThat(newScorePb.getApsScore()).isEqualTo(4); // 仅肌酐贡献分数
    }

    @Test
    public void testMortalityRate() {
        // 创建 ApacheIIScorePB
        ApacheIIScorePB.Builder apacheIiScoreBuilder = ApacheIIScorePB.newBuilder();

        // 设置 apache_ii_score = 0，不设置 APS 和 CHC 参数
        apacheIiScoreBuilder.setApacheIiScore(0);

        // 设置年龄为 43（不影响病死率，因为 age_score = 0）
        apacheIiScoreBuilder.setAge(43);

        // 勾选非手术
        apacheIiScoreBuilder.setIsOperative(false);
        apacheIiScoreBuilder.setMortalityFactorCode("asthma_or_allergy");

        ApacheIIScorePB scorePb = apacheIiScoreBuilder.build();

        // 调用 score 方法
        Pair<ReturnCode, ApacheIIScorePB> scoreResult = ApacheIIScorer.score(
                apacheMeta, apacheRules, scorePb, statusCodeMsgList);
        assertThat(scoreResult.getFirst().getCode()).isEqualTo(0);

        ApacheIIScorePB newScorePb = scoreResult.getSecond();
        assertThat(newScorePb).isNotNull();

        // 计算预期病死率
        // 系数来自 ApacheIIScoreMetaPB（之前提供的配置）
        float coefSum = -3.517f + 0.146f * 0 - 2.108f; // apache_ii_score = 0

        // 预期病死率：1 / (1 + e^(-coefSum))
        float expectedMortalityRate = (float) (1.0 / (1.0 + Math.exp(-coefSum)));

        // 验证病死率（允许浮点数误差）
        assertThat(newScorePb.getPredictedMortalityRate())
            .isCloseTo(expectedMortalityRate, within(0.0001f));

        // 验证其他分数
        assertThat(newScorePb.getApsScore()).isEqualTo(0);
        assertThat(newScorePb.getAgeScore()).isEqualTo(0);
        assertThat(newScorePb.getChcScore()).isEqualTo(0);
        assertThat(newScorePb.getApacheIiScore()).isEqualTo(0);
    }

    // 辅助方法：添加 APS 参数
    private void addApsParam(
        ApacheIIScorePB.Builder builder, String code, Object value, TypeEnumPB type
    ) {
        ValueMetaPB valueMeta = apacheMeta.getApsParamList().stream()
                .filter(f -> f.getCode().equals(code))
                .map(DoctorScoreFactorMetaPB::getValueMeta)
                .findFirst()
                .orElse(ValueMetaPB.newBuilder().setValueType(type).build());

        GenericValuePB genericValue;
        switch (type) {
            case FLOAT:
                genericValue = ValueMetaUtils.getValue(valueMeta, ((Float) value).doubleValue());
                break;
            case INT32:
                genericValue = ValueMetaUtils.getValue(valueMeta, ((Integer) value).doubleValue());
                break;
            case BOOL:
                genericValue = GenericValuePB.newBuilder().setBoolVal((Boolean) value).build();
                break;
            default:
                throw new IllegalArgumentException("Unsupported type: " + type);
        }

        builder.addApsParam(DoctorScoreFactorPB.newBuilder()
                .setCode(code)
                .setValue(genericValue)
                .setValueStr(ValueMetaUtils.extractAndFormatParamValue(genericValue, valueMeta))
                .build());
    }

    // 辅助方法：添加 CHC 参数
    private void addChcParam(ApacheIIScorePB.Builder builder, String code, boolean value) {
        ValueMetaPB valueMeta = apacheMeta.getChcParamList().stream()
                .filter(f -> f.getCode().equals(code))
                .map(DoctorScoreFactorMetaPB::getValueMeta)
                .findFirst()
                .orElse(ValueMetaPB.newBuilder().setValueType(TypeEnumPB.BOOL).build());

        GenericValuePB genericValue = GenericValuePB.newBuilder().setBoolVal(value).build();
        builder.addChcParam(DoctorScoreFactorPB.newBuilder()
                .setCode(code)
                .setValue(genericValue)
                .setValueStr(ValueMetaUtils.extractAndFormatParamValue(genericValue, valueMeta))
                .build());
    }

    // 辅助方法：获取 APS 参数分数
    private int getApsParamScore(ApacheIIScorePB scorePb, String code) {
        return scorePb.getApsParamList().stream()
                .filter(f -> f.getCode().equals(code))
                .findFirst()
                .map(DoctorScoreFactorPB::getScore)
                .orElse(0);
    }

    private final ApacheIIScoreMetaPB apacheMeta;
    private final ApacheIIScoreRulesPB apacheRules;
    private final List<String> statusCodeMsgList;
}
