package com.jingyicare.jingyi_icis_engine.service.doctors.scores;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;

import com.jingyicare.jingyi_icis_engine.proto.config.IcisDoctorScore.*;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.GenericValuePB;
import com.jingyicare.jingyi_icis_engine.service.doctors.scores.DoctorScoreCalculator.Result;
import com.jingyicare.jingyi_icis_engine.testutils.TestsBase;

/** 使用部署字典校验分支、边界和完整性。客户端提交的分值必须被忽略。 */
class DoctorScoreCalculatorTests extends TestsBase {
    @ParameterizedTest
    @CsvSource({"40,54,4", "40,55,3", "40,61,1", "40,71,0", "50,200,2", "50,500,4"})
    void oxygenUsesOneBranchAndKeepsZeroCoefficient(float fio2, float oxygen, int expected) {
        ApacheIIScorePB input = apache().addApsParam(number("fio2", fio2))
            .addApsParam(number(fio2 < 50 ? "pao2" : "a_a_do2", oxygen))
            .setApacheIiScore(999).setPredictedMortalityRate(1).setDiagnosticCoefficient(9)
            .build();
        Result result = calculator.calculate("ApacheII", input);
        ApacheIIScorePB score = (ApacheIIScorePB) result.score();
        assertThat(result.assessment().getMissingCodeList()).isEmpty();
        assertThat(score.getApsScore()).isEqualTo(expected);
        assertThat(score.getApacheIiScore()).isEqualTo(expected);
        assertThat(score.hasPredictedMortalityRate()).isTrue();
        assertThat(score.getPredictedMortalityRate()).isBetween(0.0f, 0.1f);
        assertThat(score.hasDiagnosticCoefficient()).isTrue();
        assertThat(score.getDiagnosticCoefficient()).isZero();
        assertThat(score.getMortalityFactorCode()).isEqualTo("infection");
        assertThat(score.hasIsOperative()).isTrue();
        assertThat(score.getIsOperative()).isFalse();
    }

    @Test
    void missingAnswersAndExplicitFalseAreDifferent() {
        ApacheIIScorePB input = apache().clearAge().clearChcParam()
            .addChcParam(answer("cardiovascular_system", false)).build();
        Result result = calculator.calculate("ApacheII", input);
        ApacheIIScorePB score = (ApacheIIScorePB) result.score();
        assertThat(result.assessment().getComplete()).isFalse();
        assertThat(result.assessment().getMissingCodeList())
            .containsExactlyInAnyOrder("age", "fio2", "has_chronic_conditions");
        assertThat(score.hasAge()).isFalse();
        assertThat(score.hasAgeScore()).isFalse();
        assertThat(score.hasPredictedMortalityRate()).isFalse();
        assertThat(score.getChcParamList()).extracting(DoctorScoreFactorPB::getCode)
            .doesNotContain("has_chronic_conditions");
        assertThatThrownBy(() -> result.requireConfirmed(List.of("age", "fio2")))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> result.requireConfirmed(List.of(
            "age", "age", "fio2", "has_chronic_conditions")))
            .isInstanceOf(IllegalArgumentException.class);
        result.requireConfirmed(List.of("age", "fio2", "has_chronic_conditions"));
    }

    @Test
    void rejectsWrongBranchInvalidNumbersOrConflictingAnswers() {
        for (DoctorScoreFactorPB invalid : List.of(number("fio2", 0.4f),
                number("fio2", Float.POSITIVE_INFINITY), number("hco3", 22),
                number("heart_rate", 82), number("foo", 1), answer("fio2", true))) {
            assertThatThrownBy(() -> calculator.calculate("ApacheII",
                apache().addApsParam(invalid).build())).isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> calculator.calculate("ApacheII", apache()
            .addApsParam(number("fio2", 50)).addApsParam(number("pao2", 70)).build()))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> calculator.calculate("ApacheII", apache()
            .addChcParam(answer("cardiovascular_system", true)).build()))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @ParameterizedTest
    @CsvSource({"19,4","20,3","50,2","100,1","150,0"})
    void sofaPlateletThresholds(float count, int expected) {
        assertThat(sofa(number("platelet_count", count))).isEqualTo(expected);
    }

    @ParameterizedTest
    @CsvSource({"0,4","199,4","200,3","499,3","500,0"})
    void sofaKidneyTakesWorseScoreOnce(float output, int expected) {
        assertThat(sofa(number("renal_urine_output", output), number("renal_creatinine", 80)))
            .isEqualTo(expected);
        assertThat(sofa(number("renal_urine_output", output), number("renal_creatinine", 500)))
            .isEqualTo(4);
    }

    @ParameterizedTest
    @CsvSource({
        "bilirubin,19,0", "bilirubin,20,1", "bilirubin,33,2", "bilirubin,102,3",
        "bilirubin,204,3", "bilirubin,204.1,4", "renal_creatinine,110,1",
        "renal_creatinine,171,2", "renal_creatinine,300,3", "renal_creatinine,440,3",
        "renal_creatinine,440.1,4"
    })
    void sofaUsesSiUnitsAtExactBoundaries(String code, float value, int expected) {
        assertThat(sofa(number(code, value))).isEqualTo(expected);
    }

    @Test
    void sofaUsesHighestCardiovascularScoreAndDoesNotInventSupport() {
        assertThat(sofa(number("circulation_mean_arterial_pressure", 70),
            number("circulation_dopamine_dose", 0))).isZero();
        assertThat(sofa(number("circulation_mean_arterial_pressure", 60),
            number("circulation_dopamine_dose", 6),
            number("circulation_norepinephrine_dose", 0.2f))).isEqualTo(4);
        Result result = calculator.calculate("Sofa", SOFAScorePB.newBuilder()
            .addSofaParam(number("pao2_fio2_ratio", 99)).build());
        assertThat(result.assessment().getMissingCodeList()).contains("respiratory_support");
        assertThat(sofa(number("pao2_fio2_ratio", 99), answer("respiratory_support", false)))
            .isEqualTo(2);
        assertThat(sofa(number("pao2_fio2_ratio", 99), answer("respiratory_support", true)))
            .isEqualTo(4);
        assertThat(sofa(number("pao2_fio2_ratio", 500), answer("respiratory_support", true)))
            .isZero();
    }

    @Test
    void paduaRiskItemsDoNotIncludeBleedingOrPrevention() {
        VTEPaduaScorePB input = VTEPaduaScorePB.newBuilder().setTotalScore(999)
            .addOnePointRiskFactor(answer("age_70_or_older", true))
            .addThreePointsRiskFactor(answer("prior_vte", true))
            .addOnePointRiskFactor(answer("obesity_bmi_30", false)).build();
        Result result = calculator.calculate("Padua", input);
        assertThat(((VTEPaduaScorePB) result.score()).getTotalScore()).isEqualTo(4);
        assertThat(result.assessment().getMissingCodeList()).hasSize(8)
            .doesNotContain("age_70_or_older", "obesity_bmi_30", "prior_vte");
        assertThatThrownBy(() -> calculator.calculate("Padua", input.toBuilder()
            .addOnePointRiskFactor(answer("active_malignancy", true)).build()))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void vteAssessmentAndExecutionAreExclusiveWithinTheirOwnGroups() {
        DoctorScoreFactorPB assessed = answer("prevention_physical_only_assess", true);
        DoctorScoreFactorPB executed = answer("prevention_anticoagulant_only_exec", true);
        VTEPaduaScorePB padua = VTEPaduaScorePB.newBuilder()
            .addPreventionAssessment(assessed).addPreventionExecution(executed)
            .addPreventionExecution(answer("prevention_unavailable_exec", false)).build();
        VTEPaduaScorePB valid = (VTEPaduaScorePB) calculator.calculate("Padua", padua).score();
        assertThat(valid.getTotalScore()).isZero();
        assertThatThrownBy(() -> calculator.calculate("Padua", padua.toBuilder()
            .addPreventionAssessment(answer("prevention_unavailable_assess", true)).build()))
            .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("只能选择一项");

        VTECapriniScorePB.Builder caprini = VTECapriniScorePB.newBuilder()
            .addPreventionExecution(executed)
            .addPreventionExecution(answer("prevention_unavailable_exec", true));
        for (String type : List.of("Caprini", "Caprini2013")) {
            assertThatThrownBy(() -> caprini(type, caprini))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("只能选择一项");
        }
    }

    @Test
    void capriniBlankOtherThrombosisTextCannotAddRiskPoints() {
        DoctorScoreFactorPB.Builder other = DoctorScoreFactorPB.newBuilder()
            .setCode("other_congenital_or_acquired_thrombosis");
        other.setValue(GenericValuePB.newBuilder().setStrVal(" 　\t"));
        VTECapriniScorePB.Builder input = VTECapriniScorePB.newBuilder()
            .addThreePointsRiskFactor(other);
        assertThat(caprini("Caprini", input)).isZero();
        other.setValue(GenericValuePB.newBuilder().setStrVal(" 其他明确疾病 "));
        assertThat(caprini("Caprini", input.setThreePointsRiskFactor(0, other))).isEqualTo(3);
    }

    @Test
    void capriniVersionsKeepEventsSeparateAndPreventDoubleCounting() {
        VTECapriniScorePB.Builder input = VTECapriniScorePB.newBuilder()
            .addThreePointsRiskFactor(answer("dvt_pe_history", true));
        assertThat(caprini("Caprini", input)).isEqualTo(3);
        input.addEvent(event("A"));
        assertThat(caprini("Caprini2013", input)).isEqualTo(3);
        assertThatThrownBy(() -> caprini("Caprini", input))
            .isInstanceOf(IllegalArgumentException.class);
        input.addEvent(event("B"));
        assertThat(caprini("Caprini2013", input)).isEqualTo(6);
        assertThatThrownBy(() -> caprini("Caprini2013", input.addEvent(event(" A "))))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void caprini2013ChecksBmiAndAgeGroups() {
        VTECapriniScorePB.Builder input = VTECapriniScorePB.newBuilder()
            .addOnePointRiskFactor(answer("obesity_bmi_40", true));
        assertThatThrownBy(() -> caprini("Caprini2013", input))
            .isInstanceOf(IllegalArgumentException.class);
        input.addOnePointRiskFactor(answer("obesity_bmi_25", true));
        assertThat(caprini("Caprini2013", input)).isEqualTo(2);
        input.addOnePointRiskFactor(answer("age_41_60", true))
            .addTwoPointsRiskFactor(answer("age_61_74", true));
        assertThatThrownBy(() -> caprini("Caprini2013", input))
            .isInstanceOf(IllegalArgumentException.class);
    }

    private int sofa(DoctorScoreFactorPB... factors) {
        SOFAScorePB input = SOFAScorePB.newBuilder().addAllSofaParam(List.of(factors)).build();
        return ((SOFAScorePB) calculator.calculate("Sofa", input).score()).getSofaScore();
    }

    private int caprini(String type, VTECapriniScorePB.Builder input) {
        return ((VTECapriniScorePB) calculator.calculate(type, input.build()).score())
            .getTotalScore();
    }

    private static CapriniEventPB event(String id) {
        return CapriniEventPB.newBuilder().setEventKey(id).addFactorCode("dvt_pe_history").build();
    }

    private static DoctorScoreFactorPB number(String code, float value) {
        return DoctorScoreFactorPB.newBuilder().setCode(code).setScore(999)
            .setValue(GenericValuePB.newBuilder().setFloatVal(value)).build();
    }

    private static DoctorScoreFactorPB answer(String code, boolean value) {
        return DoctorScoreFactorPB.newBuilder().setCode(code)
            .setValue(GenericValuePB.newBuilder().setBoolVal(value)).build();
    }

    private static ApacheIIScorePB.Builder apache() {
        return ApacheIIScorePB.newBuilder().setAge(43).setIsOperative(false)
            .setMortalityFactorCode("infection")
            .addApsParam(number("body_temperature", 37))
            .addApsParam(number("mean_arterial_pressure", 80))
            .addApsParam(number("heart_rate", 80))
            .addApsParam(number("respiratory_rate", 18))
            .addApsParam(number("ph", 7.4f))
            .addApsParam(number("sodium", 140))
            .addApsParam(number("potassium", 4))
            .addApsParam(number("creatinine", 80))
            .addApsParam(answer("has_acute_renal_failure", false))
            .addApsParam(number("hematocrit", 40))
            .addApsParam(number("white_blood_cell_count", 10))
            .addApsParam(DoctorScoreFactorPB.newBuilder().setCode("glasgow_coma_scale")
                .setValue(GenericValuePB.newBuilder().setInt32Val(15)))
            .addChcParam(answer("has_chronic_conditions", false));
    }

    @Autowired
    private DoctorScoreCalculator calculator;
}
