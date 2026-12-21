package com.jingyicare.jingyi_icis_engine.service.qcs;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.jingyicare.jingyi_icis_engine.entity.patients.PatientRecord;
import com.jingyicare.jingyi_icis_engine.entity.scores.PatientScore;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisNursingRecord.NursingRecordPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisNursingScore.ScoreGroupPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisQualityControl.IcuQcConfigPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisQualityControl.IcuQcPatientMetricDetailPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.MonitoringRecordFactPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.GenericValuePB;
import com.jingyicare.jingyi_icis_engine.service.qcs.facts.QcPatientFacts;
import com.jingyicare.jingyi_icis_engine.service.qcs.facts.QcPatientFacts.Diagnosis;
import com.jingyicare.jingyi_icis_engine.service.qcs.facts.QcPatientFacts.Stay;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

class CohortCalcTests {
    @Test
    void positiveEvidenceIsCountedOncePerPeriodAndNotErasedByLaterStop() {
        QcPatientFacts a = diagnosed(1, "中重度 ards");
        a.nursing().add(nursing(1, JAN, "已行俯卧位通气"));
        a.observations().add(visible(1, JAN, "prone", "ON", ""));
        a.nursing().add(nursing(2, JAN.plusHours(1), "停止俯卧位通气"));
        QcPatientFacts b = patient(2);
        b.timedHistory().add(new Diagnosis(2, "", "ARDS", JAN));
        b.nursing().add(nursing(3, JAN, "拟行俯卧位通气"));
        b.nursing().add(nursing(4, FEB, "持续俯卧位通气"));
        QcPatientFacts excluded = diagnosed(3, "排除 ARDS");

        QcSeries series = calculate(QcMetric.ARDS, a, b, excluded);
        assertThat(series.months().getFirst().numerator()).isEqualTo(1);
        assertThat(series.months().getFirst().denominator()).isEqualTo(2);
        assertThat(series.months().getLast().numerator()).isEqualTo(1);
        assertThat(series.months().getLast().denominator()).isEqualTo(2);
        assertThat(series.total().numerator()).isEqualTo(2);
        assertThat(series.total().denominator()).isEqualTo(2);
        assertThat(series.total().reviewCount()).isEqualTo(2);
        assertThat(series.total().patients()).hasSize(2);
        assertThat(series.total().patients().getLast().getSourceId()).isEqualTo(4L);
        assertThat(series.total().patients().getLast().getEvidenceType())
            .isEqualTo("nursing_records");
    }

    @ParameterizedTest
    @ValueSource(strings = {"仅俯卧位", "建议行俯卧位通气", "拒绝实施俯卧位通气", "未予俯卧位通气",
        "已停止俯卧位通气", "已告知俯卧位通气注意事项", "拟行俯卧位通气"})
    void posturePlansAndNonAffirmativeNotesNeverProveVentilation(String text) {
        QcPatientFacts facts = diagnosed(1, "ARDS");
        facts.nursing().add(nursing(1, JAN, text));
        facts.observations().add(visible(1, JAN, "body_position", "on", ""));
        facts.observations().add(visible(2, JAN.plusHours(1), "prone", "unknown", ""));
        facts.observations().add(visible(3, END, "prone", "on", ""));
        QcBucket total = calculate(QcMetric.ARDS, facts).total();
        assertThat(total.denominator()).isEqualTo(1);
        assertThat(total.numerator()).isZero();
        assertThat(total.reviewCount()).isOne();
    }

    @Test
    void contradictoryActionsAtTheSameTimeAreNotSuccessful() {
        QcPatientFacts facts = diagnosed(1, "ARDS");
        facts.nursing().add(nursing(1, JAN, "拒绝俯卧位通气"));
        facts.observations().add(visible(3, JAN, "prone", "on", ""));
        QcBucket total = calculate(QcMetric.ARDS, facts).total();
        assertThat(total.numerator()).isZero();
        assertThat(total.patients().getFirst().getReviewReasonList())
            .anyMatch(reason -> reason.contains("冲突"));
    }

    @Test
    void excludesNegativeHistoryAndMildCasesAndSeparatesUndatedOrUncertainCases() {
        QcPatientFacts master = patient(1);
        master.patient().setDiagnosis("ARDS");
        QcPatientFacts uncertain = diagnosed(2, "不能排除 ARDS");
        QcBucket total = calculate(QcMetric.ARDS, master, uncertain, diagnosed(3, "轻度 ARDS"),
            diagnosed(4, "既往 ARDS"), diagnosed(5, "排除 ARDS"),
            diagnosed(6, "ARDS 无需实施俯卧位通气")).total();
        assertThat(total.reviewCount()).isEqualTo(2);
        assertThat(total.denominator()).isZero();
        assertThat(total.patients()).hasSize(2)
            .allMatch(row -> !row.getIsInDenominator() && row.getReviewReasonCount() > 0);
    }

    @Test
    void laterDiagnosisDoesNotBackfillAndASeparateStayCannotSupplyEvidence() {
        QcPatientFacts late = patient(1);
        late.diagnoses().add(new Diagnosis(1, "brain", "脑出血", FEB));
        late.observations().add(visible(2, FEB, "score_gcs", "15分", ""));
        QcPatientFacts separate = new QcPatientFacts(patient(2).patient(), List.of(
            new Stay(JAN, JAN.plusHours(1)), new Stay(FEB, END)));
        separate.timedHistory().add(new Diagnosis(3, "", "脑出血", JAN));
        separate.observations().add(visible(4, JAN.plusHours(1), "score_gcs", "15", ""));
        separate.observations().add(visible(5, FEB, "score_gcs", "15", ""));

        QcSeries series = calculate(QcMetric.BRAIN, late, separate);
        assertThat(series.months().getFirst().denominator()).isEqualTo(1);
        assertThat(series.months().getFirst().numerator()).isZero();
        assertThat(series.months().getLast().denominator()).isEqualTo(1);
        assertThat(series.months().getLast().numerator()).isEqualTo(1);
        assertThat(series.total().denominator()).isEqualTo(2);
        assertThat(series.total().numerator()).isEqualTo(1);
    }

    @Test
    void validFourZeroAndGcsAreCountedOnceWithTheirMirrors() {
        QcPatientFacts four = diagnosed(1, "脑出血");
        four.scores().add(score(5, fourZero(), "0分"));
        four.observations().add(visible(7, JAN, "score_four", "0", "score:5"));
        QcPatientFacts gcs = diagnosed(2, "脑出血");
        gcs.scores().add(score(6, gcsFull(), "15分"));
        QcPatientFacts observed = diagnosed(3, "脑出血");
        observed.observations().add(visible(9, JAN, "score_four", "0分", ""));
        QcBucket total = calculate(QcMetric.BRAIN, four, gcs, observed).total();

        assertThat(total.denominator()).isEqualTo(3);
        assertThat(total.numerator()).isEqualTo(3);
        assertThat(total.reviewCount()).isZero();
        assertThat(total.patients()).extracting(IcuQcPatientMetricDetailPB::getSourceId)
            .containsExactly(5L, 6L, 9L);
        assertThat(total.patients().getFirst().getEvidenceText()).contains("FOUR 0 分");
    }

    @Test
    void invalidScoresAndOrphanedMirrorsStayPending() {
        QcPatientFacts a = diagnosed(1, "脑出血");
        a.scores().add(score(1, fourZero().toBuilder().removeItem(1).build(), "0"));
        a.observations().add(visible(3, JAN, "score_four", "0", "score:1"));
        QcPatientFacts b = diagnosed(2, "脑出血");
        b.observations().add(visible(5, JAN, "score_gcs", "15", "score:99"));
        b.observations().add(visible(6, JAN, "score_gcs", "0", ""));
        b.observations().add(visible(7, FEB, "score_four", "无法评估", ""));
        b.observations().add(visible(8, FEB, "score_four", "", ""));
        QcPatientFacts c = diagnosed(3, "脑出血");
        c.scores().add(score(8, gcsFull(), "14分"));
        QcPatientFacts d = diagnosed(4, "脑出血");
        d.scores().add(score(9, gcsFull(), "15分"));
        d.observations().add(visible(11, JAN, "score_gcs", "13", "score:9"));

        QcBucket total = calculate(QcMetric.BRAIN, a, b, c, d).total();
        assertThat(total.denominator()).isEqualTo(4);
        assertThat(total.numerator()).isZero();
        assertThat(total.reviewCount()).isEqualTo(4);
    }

    @Test
    void summaryDoesNotBuildDetails() {
        QcSeries series = new QcSeries(JAN, END, "UTC", QcSeries.Mode.SUMMARY);
        CohortCalc.calculate(List.of(diagnosed(1, "ARDS")), config(),
            Map.of(QcMetric.ARDS, series));
        assertThat(series.total().denominator()).isEqualTo(1);
        assertThat(series.total().patients()).isEmpty();
        assertThat(series.months()).allMatch(period -> period.patients().isEmpty());
    }

    private QcSeries calculate(QcMetric metric, QcPatientFacts... patients) {
        QcSeries series = new QcSeries(JAN, END, "UTC", QcSeries.Mode.MONTH_DETAILS);
        CohortCalc.calculate(List.of(patients), config(), Map.of(metric, series));
        return series;
    }

    private IcuQcConfigPB config() {
        IcuQcConfigPB.Builder builder = IcuQcConfigPB.newBuilder();
        builder.getArdsPronePositionRateBuilder().addMonitoringParamCode("prone")
            .addMonitoringParamCode("body_position").addMonitoringPositiveValue("on")
            .addNursingRecordKeyword("俯卧位").addDiagnosisKeyword("ARDS")
            .addDiseaseNameKeyword("ARDS");
        builder.getBrainInjuryConsciousnessAssessmentRateBuilder().addDiagnosisKeyword("脑出血")
            .addDiseaseNameKeyword("脑出血").addScoreGroupCode("gcs").addScoreGroupCode("four")
            .addMonitoringParamCode("score_gcs").addMonitoringParamCode("score_four");
        return builder.build();
    }

    private QcPatientFacts patient(long id) {
        PatientRecord patient = new PatientRecord();
        patient.setId(id);
        patient.setAdmissionTime(JAN);
        patient.setDeptId("ICU");
        return new QcPatientFacts(patient, List.of(new Stay(JAN, END)));
    }

    private QcPatientFacts diagnosed(long id, String text) {
        QcPatientFacts facts = patient(id);
        facts.diagnoses().add(new Diagnosis(id, "", text, JAN));
        return facts;
    }

    private NursingRecordPB nursing(long id, LocalDateTime time, String content) {
        return NursingRecordPB.newBuilder().setId(id).setContent(content)
            .setEffectiveTimeIso8601(TimeUtils.toIso8601StringWithNanos(time, "UTC")).build();
    }

    private MonitoringRecordFactPB visible(
        long id, LocalDateTime at, String code, String value, String source
    ) {
        return MonitoringRecordFactPB.newBuilder().setRecordId(id).setParamCode(code)
            .setSource(source).setRecordedValueText(value)
            .setEffectiveTimeIso8601(TimeUtils.toIso8601StringWithNanos(at, "UTC")).build();
    }

    private PatientScore score(long id, ScoreGroupPB group, String text) {
        return PatientScore.builder().id(id).scoreGroupCode(group.getCode()).scoreStr(text)
            .score(ProtoUtils.encodeScoreGroupPB(group)).effectiveTime(JAN).build();
    }

    private ScoreGroupPB fourZero() {
        ScoreGroupPB.Builder group = ScoreGroupPB.newBuilder().setCode("four")
            .setGroupScore(GenericValuePB.newBuilder().setInt32Val(0));
        group.addItemBuilder().setCode("eye_response").addScoreOptionCode("no_eye_response");
        group.addItemBuilder().setCode("motor_response").addScoreOptionCode("no_motor_response");
        group.addItemBuilder().setCode("brainstem_reflex")
            .addScoreOptionCode("no_brainstem_reflex");
        group.addItemBuilder().setCode("respiration").addScoreOptionCode("vent_depend_or_apnea");
        return group.build();
    }

    private ScoreGroupPB gcsFull() {
        ScoreGroupPB.Builder group = ScoreGroupPB.newBuilder().setCode("gcs")
            .setGroupScore(GenericValuePB.newBuilder().setInt32Val(15));
        group.addItemBuilder().setCode("eye_opening").addScoreOptionCode("normal");
        group.addItemBuilder().setCode("verbal_response").addScoreOptionCode("oriented");
        group.addItemBuilder().setCode("motor_response").addScoreOptionCode("obeys_commands");
        return group.build();
    }

    private static final LocalDateTime JAN = LocalDateTime.parse("2026-01-31T00:00:00");
    private static final LocalDateTime FEB = JAN.plusDays(1);
    private static final LocalDateTime END = FEB.plusDays(1);
}
