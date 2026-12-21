package com.jingyicare.jingyi_icis_engine.service.qcs;

import static com.jingyicare.jingyi_icis_engine.proto.config.IcisQualityControl.IcuQcTrialRateStatePB.*;
import static com.jingyicare.jingyi_icis_engine.service.qcs.QcMetric.*;
import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.jingyicare.jingyi_icis_engine.entity.patients.PatientRecord;
import com.jingyicare.jingyi_icis_engine.proto.IcisTubeViews.PatientTubeRecordPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisQualityControl.*;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.*;
import com.jingyicare.jingyi_icis_engine.service.qcs.facts.QcPatientFacts;
import com.jingyicare.jingyi_icis_engine.service.qcs.facts.QcPatientFacts.*;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

class InfectionTrialCalcTests {
    @Test
    void patientDaysIncludeOtherPatientsAndCountOncePerLocalDay() {
        QcPatientFacts a = patient(1);
        QcPatientFacts b = patient(2);
        QcPatientFacts c = patient(3);
        c.patient().setHisPatientId("H1");
        point(a, 1, "vent", "是", FEB.minusHours(1));
        point(a, 2, "mode", "PCV", FEB.minusMinutes(1));
        point(a, 3, "mode", "PCV", FEB);
        point(b, 4, "mode", "PCV", FEB);
        point(c, 5, "mode", "PCV", FEB);
        a.diagnoses().add(new Diagnosis(1, "V", "VAP", FEB.plusHours(1)));
        QcSeries summary = calculate(VAP, a, b, c);
        assertThat(summary.months().getFirst().infection().getDeviceDays()).isOne();
        assertThat(summary.months().getLast().infection().getDeviceDays()).isEqualTo(2);
        assertThat(summary.total().infection().getDeviceDays()).isEqualTo(3);
        assertThat(summary.total().infection().getFirstConfirmation().getRatio())
            .isEqualTo(1.0 / 3);
        assertThat(summary.total().infectionStays()).isEmpty();
        reconcile(VAP, summary, a, b, c);
    }

    @Test
    void firstConfirmationCannotBeReplacedByLaterLinkedDiagnosis() {
        QcPatientFacts a = patient(1);
        a.diagnoses().add(new Diagnosis(2, "V", "VAP", FEB.plusHours(4)));
        a.diagnoses().add(new Diagnosis(1, "V", "VAP", FEB.minusHours(2)));
        point(a, 1, "vent", "是", FEB);
        QcSeries result = calculate(VAP, a);
        assertThat(result.total().infection().getUnlinkedStayCount()).isOne();
        assertThat(result.total().infection().getFirstConfirmation().getRatio()).isZero();
        assertThat(result.total().infection().getFirstConfirmation().hasRatio()).isTrue();
        assertThat(result.months().getLast().infection().getReviewStayCount()).isZero();
        reconcile(VAP, result, a);
    }

    @Test
    void repeatedConfirmationOfAPreExistingDiagnosisIsOnlyAClue() {
        QcPatientFacts a = patient(1);
        point(a, 1, "mode", "PCV", JAN.plusHours(1));
        a.diagnoses().add(new Diagnosis(1, "V", "VAP", JAN.minusHours(4)));
        a.diagnoses().add(new Diagnosis(2, "V", "VAP", JAN.plusHours(2)));
        QcSeries detail = new QcSeries(JAN, FEB, ZONE, QcSeries.Mode.DETAIL);
        InfectionTrialCalc.calculate(List.of(a), config(), Map.of(VAP, detail));
        assertThat(detail.total().infection().getFirstConfirmation().getNumerator()).isZero();
        assertThat(detail.total().infection().getUnlinkedStayCount()).isOne();
        assertThat(detail.total().infectionStays().getFirst().getReviewReasonList())
            .contains("PRESENT_ON_ADMISSION");
    }

    @Test
    void missingRuleAndUnknownModeNeverBecomeZeroPercent() {
        QcPatientFacts a = patient(1);
        point(a, 1, "mode", "未知", FEB);
        point(a, 2, "mode", "NIV", FEB.plusDays(1));
        point(a, 3, "vent", "0", FEB.plusDays(2));
        point(a, 4, "vent", "是", FEB.plusDays(3));
        QcSeries series = calculate(VAP, a);
        IcuQcInfectionTrialPB value = series.total().infection();
        assertThat(value.getDeviceDays()).isOne();
        assertThat(value.getUncertainDeviceDays()).isOne();
        assertThat(value.getFirstConfirmation().getState()).isEqualTo(ICU_QC_TRIAL_RATE_INCOMPLETE);
        assertThat(value.getFirstConfirmation().hasRatio()).isFalse();
        IcuQcConfigPB.Builder config = config().toBuilder();
        config.getVapIncidenceRateBuilder().clearDiagnosis();
        QcSeries devices = new QcSeries(JAN, MAR, ZONE, QcSeries.Mode.DETAIL);
        InfectionTrialCalc.calculate(List.of(a), config.build(), Map.of(VAP, devices));
        IcuQcInfectionTrialPB only = devices.total().infection();
        assertThat(only.getDeviceDays()).isOne();
        assertThat(only.getFirstConfirmation().hasNumerator()).isFalse();
        assertThat(only.getFirstConfirmation().getState()).isEqualTo(ICU_QC_TRIAL_RATE_UNCONFIGURED);
    }

    @Test
    void previousMonthExposureLinksExactlyAt48HoursAndPreservesEarlierClues() {
        QcPatientFacts a = patient(1);
        point(a, 1, "mode", "PCV", FEB.minusDays(1));
        a.patient().setDiagnosis("VAP");
        a.diagnoses().add(new Diagnosis(1, "other", "VAP", JAN.plusDays(2)));
        a.diagnoses().add(new Diagnosis(2, "V", "VAP", FEB.plusDays(1)));
        QcSeries result = calculate(VAP, a);
        assertThat(result.total().infection().getFirstConfirmation().getNumerator()).isOne();
        assertThat(result.months().getFirst().infection().getUnlinkedStayCount()).isOne();
        assertThat(result.months().getLast().infection().getDeviceDays()).isZero();
        assertThat(result.months().getLast().infection().getFirstConfirmation().getState())
            .isEqualTo(ICU_QC_TRIAL_RATE_EMPTY);
        reconcile(VAP, result, a);
    }

    @Test
    void catheterIntervalsAreHalfOpenAndExclusionsTakePrecedence() {
        QcPatientFacts a = patient(1);
        tube(a, 1, "左 PICC", JAN.minusDays(4), JAN.plusDays(1));
        tube(a, 2, "右 CVC", JAN, JAN.plusHours(10));
        tube(a, 3, "PICCO", FEB, MAR);
        a.diagnoses().add(new Diagnosis(3, "C", "CRBSI", JAN.plusDays(3)));
        QcSeries result = calculate(CRBSI, a);
        assertThat(result.total().infection().getDeviceDays()).isOne();
        assertThat(result.total().infection().getFirstConfirmation().getNumerator()).isOne();
        reconcile(CRBSI, result, a);
        QcSeries detail = new QcSeries(JAN, MAR, ZONE, QcSeries.Mode.DETAIL);
        InfectionTrialCalc.calculate(List.of(a), config(), Map.of(CRBSI, detail));
        IcuQcInfectionStayPB row = detail.total().infectionStays().getFirst();
        assertThat(row.getLinkedSourceId()).isOne();
        assertThat(row.getReviewReasonList()).contains("BOUNDARY_48H", "CRBSI_SOURCE_UNVERIFIED");
    }

    private void reconcile(QcMetric metric, QcSeries summary, QcPatientFacts... patients) {
        for (QcBucket bucket : summary.buckets()) {
            QcSeries detail = new QcSeries(bucket.start(), bucket.end(), ZONE, QcSeries.Mode.DETAIL);
            InfectionTrialCalc.calculate(List.of(patients), config(), Map.of(metric, detail));
            assertThat(detail.total().value()).isEqualTo(bucket.value());
        }
    }

    private QcSeries calculate(QcMetric metric, QcPatientFacts... patients) {
        QcSeries series = new QcSeries(JAN, MAR, ZONE, QcSeries.Mode.SUMMARY);
        InfectionTrialCalc.calculate(List.of(patients), config(), Map.of(metric, series));
        return series;
    }

    private IcuQcConfigPB config() {
        IcuQcConfigPB.Builder cfg = IcuQcConfigPB.newBuilder();
        cfg.getVapIncidenceRateBuilder().addMonitoringParamCode("vent")
            .addInvasiveModeRule(IcuQcInvasiveModeRulePB.newBuilder()
                .setMonitoringParamCode("mode").addInvasiveModeValue("PCV"))
            .getDiagnosisBuilder().addDiseaseCode("V").addDiagnosisKeyword("VAP");
        cfg.getCrbsiIncidenceRateBuilder().addTubeNameKeyword("PICC")
            .addTubeNameKeyword("CVC").addExcludedTubeNameKeyword("PICCO")
            .getDiagnosisBuilder().addDiseaseCode("C");
        return cfg.build();
    }

    private QcPatientFacts patient(long id) {
        PatientRecord patient = new PatientRecord();
        patient.setId(id);
        patient.setHisPatientId("H" + id);
        patient.setDeptId("test");
        patient.setAdmissionTime(JAN);
        return new QcPatientFacts(patient, List.of(new Stay(JAN, null)));
    }

    private void point(QcPatientFacts p, long id, String code, String value, LocalDateTime at) {
        p.observations().add(MonitoringRecordFactPB.newBuilder().setRecordId(id)
            .setParamCode(code).setRecordedValueText(value)
            .setEffectiveTimeIso8601(TimeUtils.toIso8601StringWithNanos(at, "UTC")).build());
    }

    private void tube(QcPatientFacts p, long id, String name, LocalDateTime start, LocalDateTime end) {
        p.tubes().add(PatientTubeDayEntryPB.newBuilder().setRecord(PatientTubeRecordPB.newBuilder()
            .setPatientTubeRecordId(id).setTubeName(name)
            .setInsertedAtIso8601(TimeUtils.toIso8601StringWithNanos(start, "UTC"))
            .setRemovedAtIso8601(TimeUtils.toIso8601StringWithNanos(end, "UTC"))).build());
    }

    private static final String ZONE = "Asia/Shanghai";
    private static final LocalDateTime JAN = LocalDateTime.of(2024, 12, 31, 16, 0);
    private static final LocalDateTime FEB = JAN.plusMonths(1);
    private static final LocalDateTime MAR = JAN.plusMonths(2);
}
