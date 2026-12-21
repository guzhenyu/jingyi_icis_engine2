package com.jingyicare.jingyi_icis_engine.service.qcs;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import org.junit.jupiter.api.Test;

import com.jingyicare.jingyi_icis_engine.entity.patients.PatientRecord;
import com.jingyicare.jingyi_icis_engine.entity.scores.PatientScore;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisQualityControl.IcuQcPatientMetricDetailPB;
import com.jingyicare.jingyi_icis_engine.service.doctors.scores.DoctorScoreQcReader.ApacheScore;
import com.jingyicare.jingyi_icis_engine.service.doctors.scores.DoctorScoreQcReader.VteExecution;
import com.jingyicare.jingyi_icis_engine.service.patients.PatientEnums;
import com.jingyicare.jingyi_icis_engine.service.qcs.facts.QcPatientFacts;
import com.jingyicare.jingyi_icis_engine.service.qcs.facts.QcPatientFacts.Stay;

class PatientMetricCalcTests {
    @Test
    void nursingCountsOnlyInStayEventsAndUsesEarliestEvidenceForEachPeriod() {
        List<QcPatientFacts> patients = facts(
            stay(1, START.minusDays(2), MAR.minusHours(1)),
            stay(2, FEB, MAR.plusHours(4)),
            stay(3, START.plusHours(1), FEB),
            stay(4, START.minusDays(1), START),
            stay(5, END, null),
            stay(6, MAR, null));
        Map<Long, List<PatientScore>> scores = Map.of(
            1L, List.of(score(FEB.plusDays(2), "4"), score(START.plusDays(1), "1"),
                score(FEB, "2"), score(START, "0"), score(MAR, "5")),
            2L, List.of(score(FEB.minusMinutes(1), "3"), score(MAR.plusHours(2), "6")),
            3L, List.of(score(FEB, "7"), score(FEB.plusMinutes(1), "8")),
            4L, List.of(score(START, "9")),
            6L, List.of(score(END, "10")));

        QcSeries series = checkPeriods(s ->
            PatientMetricCalc.nursing(patients, scores, s));

        assertCounts(series.total(), 2, 4);
        assertCounts(series.month(START), 1, 2);
        assertCounts(series.month(FEB), 1, 2);
        assertCounts(series.month(MAR), 1, 2);
        assertThat(series.total().patients())
            .extracting(IcuQcPatientMetricDetailPB::getEvidenceText)
            .containsExactly("0", "6", "", "");
        assertThat(series.month(FEB).patients().getFirst().getEvidenceText()).isEqualTo("2");
        assertThat(series.month(MAR).patients().getFirst().getEvidenceText()).isEqualTo("6");
    }

    @Test
    void nursingExcludesDischargeAndPreAdmissionScores() {
        List<QcPatientFacts> patients = facts(
            stay(1, START, FEB), stay(2, FEB.plusHours(2), MAR));
        Map<Long, List<PatientScore>> scores = Map.of(
            1L, List.of(score(FEB, "3")),
            2L, List.of(score(FEB, "4")));
        QcSeries current = checkPeriods(s ->
            PatientMetricCalc.nursing(patients, scores, s));
        assertCounts(current.total(), 0, 2);
    }

    @Test
    void dvtIncludesBothStayEndpointsAndBreaksSimultaneousEvidenceTiesByType() {
        List<QcPatientFacts> patients = facts(
            stay(1, START.minusDays(2), START),
            stay(2, START.plusHours(1), FEB),
            stay(3, FEB, MAR),
            stay(4, MAR, null));
        Map<Long, List<VteExecution>> actions = Map.of(
            1L, List.of(new VteExecution("caprini", START)),
            2L, List.of(new VteExecution("padua", START), new VteExecution("padua", FEB),
                new VteExecution("caprini", FEB), new VteExecution("padua", FEB.plusMinutes(1))),
            3L, List.of(new VteExecution("padua", MAR), new VteExecution("caprini", FEB)),
            4L, List.of(new VteExecution("padua", END)));

        QcSeries series = checkPeriods(s -> PatientMetricCalc.dvt(patients, actions, s));

        assertCounts(series.total(), 3, 4);
        assertCounts(series.month(START), 1, 2);
        assertCounts(series.month(FEB), 2, 2);
        assertCounts(series.month(MAR), 1, 2);
        assertThat(series.month(FEB).patients().getFirst().getEvidenceType())
            .isEqualTo("caprini");
        assertThat(series.month(MAR).patients().getFirst().getEvidenceType()).isEqualTo("padua");
    }

    @Test
    void apacheKeepsFirstZeroScoreAndSeparatesAdmissionAndScoreMonths() {
        List<QcPatientFacts> patients = facts(
            stay(1, START, FEB),
            stay(2, START.plusHours(1), FEB),
            stay(3, FEB, MAR),
            stay(4, START.minusDays(2), null));
        Map<Long, ApacheScore> first = PatientMetricCalc.firstScores(patients, Map.of(
            1L, List.of(new ApacheScore(FEB, 24, null), new ApacheScore(START, 0, null),
                new ApacheScore(START.minusMinutes(1), 19, null)),
            2L, List.of(new ApacheScore(FEB, 15, null)),
            3L, List.of(new ApacheScore(MAR.plusMinutes(1), 15, null)),
            4L, List.of(new ApacheScore(START.minusDays(1), 20, null),
                new ApacheScore(FEB, 22, null))));
        assertThat(first).containsOnlyKeys(1L, 2L, 4L);
        assertThat(first.get(1L).totalScore()).isZero();

        QcSeries admissions = checkPeriods(s -> PatientMetricCalc.apache(patients, first, true, s));
        QcSeries scores = checkPeriods(s -> PatientMetricCalc.apache(patients, first, false, s));

        assertCounts(admissions.total(), 1, 3);
        assertCounts(admissions.month(START), 0, 2);
        assertCounts(admissions.month(FEB), 0, 1);
        assertCounts(scores.total(), 1, 2);
        assertCounts(scores.month(START), 0, 1);
        assertCounts(scores.month(FEB), 1, 1);
        assertThat(admissions.total().patients().getFirst().getNumeratorTimeIso8601())
            .isNotBlank();
        assertThat(admissions.total().patients().getLast().getNumeratorTimeIso8601()).isEmpty();
    }

    @Test
    void mortalityAppliesRiskFromFirstScoreThroughDischargeAndAveragesPositiveRiskOnly() {
        PatientRecord deceased = stay(1, START.minusDays(2), FEB);
        deceased.setDischargeType(PatientEnums.DISCHARGE_TYPE_DEAD);
        List<QcPatientFacts> patients = facts(deceased, stay(2, START, MAR.minusHours(1)),
            stay(3, FEB, null), stay(4, MAR, null), stay(5, MAR, null));
        Map<Long, ApacheScore> first = Map.of(
            1L, new ApacheScore(START.minusDays(1), 15, 0.25f),
            2L, new ApacheScore(FEB, 20, 50f),
            4L, new ApacheScore(MAR, 0, 0f),
            5L, new ApacheScore(END, 17, 0.25f));

        QcSeries series = checkPeriods(s -> PatientMetricCalc.mortality(patients, first, s));

        assertCounts(series.total(), 1.0 / 5, 0.375);
        assertCounts(series.month(START), 0.5, 0.25);
        assertCounts(series.month(FEB), 1.0 / 3, 0.375);
        assertCounts(series.month(MAR), 0, 0);
        assertThat(series.total().patients().getFirst().getShownInNumerator()).isTrue();
        assertThat(series.month(START).patients().getLast().getIsInDenominator()).isFalse();
        assertThat(series.month(FEB).patients().get(1).getPredictedMortalityRate())
            .isEqualTo(0.5);
    }

    @Test
    void assessmentsMergeSameMonthReturnsAndExcludeGapsAndNursingDischarge() {
        List<QcPatientFacts> patients = List.of(returning(1));
        LocalDateTime out = START.plusDays(1);
        LocalDateTime gap = START.plusDays(2);
        LocalDateTime back = START.plusDays(3);
        Map<Long, List<PatientScore>> scores = Map.of(1L, List.of(
            score(out, "1"), score(gap, "2"), score(back, "3"), score(FEB, "4")));
        Map<Long, List<VteExecution>> actions = Map.of(1L, List.of(
            new VteExecution("caprini", out), new VteExecution("padua", FEB),
            new VteExecution("padua", MAR)));
        QcSeries nursing = checkPeriods(s -> PatientMetricCalc.nursing(patients, scores, s));
        QcSeries dvt = checkPeriods(s -> PatientMetricCalc.dvt(patients, actions, s));
        for (QcSeries series : List.of(nursing, dvt)) {
            assertCounts(series.total(), 1, 1);
            assertCounts(series.month(START), 1, 1);
            assertCounts(series.month(FEB), 0, 0);
            assertThat(series.month(FEB).patients()).isEmpty();
        }
        assertThat(nursing.total().patients().getFirst().getEvidenceText()).isEqualTo("3");
        assertThat(dvt.total().patients().getFirst().getEvidenceType()).isEqualTo("caprini");
        assertCounts(nursing.month(MAR), 0, 1);
        assertCounts(dvt.month(MAR), 1, 1);
        QcSeries partial = new QcSeries(gap, back, ZONE, QcSeries.Mode.DETAIL);
        PatientMetricCalc.nursing(patients, scores, partial);
        assertCounts(partial.total(), 0, 0);
        assertThat(partial.total().patients()).isEmpty();
    }

    @Test
    void firstScoreRespectsMergedStayGapsAndEachBucketCutoff() {
        List<QcPatientFacts> patients = List.of(returning(1), returning(2), returning(3));
        patients.getFirst().patient().setDischargeType(PatientEnums.DISCHARGE_TYPE_DEAD);
        Map<Long, ApacheScore> first = PatientMetricCalc.firstScores(patients, Map.of(
            1L, List.of(new ApacheScore(START.plusDays(1), 15, 0.25f)),
            2L, List.of(new ApacheScore(START.plusDays(2), 0, 0.75f),
                new ApacheScore(FEB, 12, 0.75f), new ApacheScore(MAR, 17, 0.5f)),
            3L, List.of(new ApacheScore(END, 24, 0.75f))));
        assertThat(first.get(2L).scoreTime()).isEqualTo(MAR);
        QcSeries byAdmission = checkPeriods(s ->
            PatientMetricCalc.apache(patients, first, true, s));
        assertCounts(byAdmission.total(), 2, 3);
        assertCounts(byAdmission.month(START), 1, 3);
        assertThat(byAdmission.month(START).patients().get(1).getNumeratorTimeIso8601())
            .isEmpty();
        assertThat(byAdmission.total().patients().getLast().getNumeratorTimeIso8601()).isEmpty();

        QcSeries byScore = checkPeriods(s -> PatientMetricCalc.apache(patients, first, false, s));
        assertCounts(byScore.total(), 2, 2);
        assertCounts(byScore.month(START), 1, 1);
        assertCounts(byScore.month(FEB), 0, 0);
        assertCounts(byScore.month(MAR), 1, 1);

        QcSeries risk = checkPeriods(s -> PatientMetricCalc.mortality(patients, first, s));
        assertCounts(risk.total(), 1.0 / 3, 0.375);
        assertCounts(risk.month(START), 1.0 / 3, 0.25);
        assertCounts(risk.month(FEB), 0, 0);
        assertThat(risk.month(FEB).patients()).isEmpty();
        assertCounts(risk.month(MAR), 1.0 / 3, 0.375);
    }

    @Test
    void missingPlanInvalidatesOnlyEligibleSurgicalAdmissionsInTheNewReport() {
        PatientRecord unknown = stay(1, START, null);
        unknown.setAdmissionType(PatientEnums.ADMISSION_TYPE_SURGERY);
        PatientRecord planned = stay(2, FEB, null);
        planned.setFromDeptName("PACU");
        planned.setIsPlannedAdmission(true);
        PatientRecord unplanned = stay(3, MAR, null);
        unplanned.setAdmissionTypes("2,3");
        unplanned.setIsPlannedAdmission(false);
        PatientRecord outside = stay(4, END, null);
        outside.setFromDeptName("手术室");
        PatientRecord medical = stay(5, START, null);

        QcSeries invalid = new QcSeries(START, END, ZONE, QcSeries.Mode.SUMMARY);
        assertThat(PatientMetricCalc.unplanned(List.of(unknown), invalid)).isFalse();


        List<PatientRecord> valid = List.of(planned, unplanned, outside, medical);
        QcSeries current = checkPeriods(s ->
            assertThat(PatientMetricCalc.unplanned(valid, s)).isTrue());
        assertCounts(current.total(), 1, 2);
        assertCounts(current.month(START), 0, 0);
        assertCounts(current.month(FEB), 0, 1);
        assertCounts(current.month(MAR), 1, 1);
    }

    // 同一批事实分别走逐月明细、无明细总览和单时段下钻，逐桶核对数值及证据。
    private static QcSeries checkPeriods(Consumer<QcSeries> calculate) {
        QcSeries series = new QcSeries(START, END, ZONE, QcSeries.Mode.MONTH_DETAILS);
        QcSeries summary = new QcSeries(START, END, ZONE, QcSeries.Mode.SUMMARY);
        calculate.accept(series);
        calculate.accept(summary);
        assertThat(series.months()).extracting(QcBucket::start).containsExactly(START, FEB, MAR);
        checkPeriod(calculate, series.total(), summary.total());
        for (int i = 0; i < series.months().size(); i++) {
            checkPeriod(calculate, series.months().get(i), summary.months().get(i));
        }
        return series;
    }

    private static void checkPeriod(Consumer<QcSeries> calculate, QcBucket all, QcBucket summary) {
        QcSeries detail = new QcSeries(all.start(), all.end(), ZONE, QcSeries.Mode.DETAIL);
        calculate.accept(detail);
        assertThat(summary.value()).isEqualTo(all.value());
        assertThat(summary.patients()).isEmpty();
        assertThat(detail.total().value()).isEqualTo(all.value());
        assertThat(detail.total().patients()).isEqualTo(all.patients());
    }

    private static void assertCounts(QcBucket bucket, double numerator, double denominator) {
        assertThat(bucket.numerator()).isEqualTo(numerator);
        assertThat(bucket.denominator()).isEqualTo(denominator);
        assertThat(bucket.value().getSingle().getRatio()).isEqualTo(
            denominator == 0 ? 0 : numerator / denominator);
    }

    private static PatientScore score(LocalDateTime at, String text) {
        return PatientScore.builder().scoreGroupCode("cpot").effectiveTime(at)
            .scoreStr(text).build();
    }

    private static List<QcPatientFacts> facts(PatientRecord... patients) {
        return List.of(patients).stream().map(patient -> new QcPatientFacts(patient,
            List.of(new Stay(patient.getAdmissionTime(), patient.getDischargeTime())))).toList();
    }

    private static QcPatientFacts returning(long id) {
        LocalDateTime discharge = END.plusHours(3);
        return new QcPatientFacts(stay(id, START, discharge), List.of(
            new Stay(START, START.plusDays(1)),
            new Stay(START.plusDays(3), FEB.minusDays(1)),
            new Stay(MAR, discharge)));
    }

    private static PatientRecord stay(long id, LocalDateTime admission, LocalDateTime discharge) {
        PatientRecord row = new PatientRecord();
        row.setId(id);
        row.setAdmissionTime(admission);
        row.setDischargeTime(discharge);
        return row;
    }

    // 首尾为不完整自然月，月界对应上海当地时间零点。
    private static final String ZONE = "Asia/Shanghai";
    private static final LocalDateTime START = LocalDateTime.of(2025, 1, 11, 15, 30);
    private static final LocalDateTime FEB = LocalDateTime.of(2025, 1, 31, 16, 0);
    private static final LocalDateTime MAR = LocalDateTime.of(2025, 2, 28, 16, 0);
    private static final LocalDateTime END = LocalDateTime.of(2025, 3, 12, 6, 0);
}
