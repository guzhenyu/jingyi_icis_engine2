package com.jingyicare.jingyi_icis_engine.service.qcs;

import static com.jingyicare.jingyi_icis_engine.service.qcs.QcMetric.EXTUBATION;
import static com.jingyicare.jingyi_icis_engine.service.qcs.QcMetric.REINTUBATION;
import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

import com.jingyicare.jingyi_icis_engine.entity.patients.PatientRecord;
import com.jingyicare.jingyi_icis_engine.proto.IcisTubeViews.PatientTubeRecordPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisQualityControl.IcuQcConfigPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisQualityControl.IcuQcSingleResultPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.PatientTubeDayEntryPB;
import com.jingyicare.jingyi_icis_engine.service.patients.PatientEnums;
import com.jingyicare.jingyi_icis_engine.service.qcs.facts.QcPatientFacts;
import com.jingyicare.jingyi_icis_engine.service.qcs.facts.QcPatientFacts.Stay;
import com.jingyicare.jingyi_icis_engine.service.qcs.facts.QcTubeEvents;
import com.jingyicare.jingyi_icis_engine.testutils.TestsBase;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

@Transactional
class ExtubationCalcTests extends TestsBase {
    @Test
    void independentCasesUseTheRemovalMonthAndKeepTheExact48HourBoundary() {
        LocalDateTime removed = FEB.minusMinutes(1).plusNanos(123000);
        PatientTubeDayEntryPB first = tube(1, ORAL, START.minusDays(2), removed, false);
        PatientTubeDayEntryPB next = tube(2, ORAL, removed.plusHours(48), null, null);
        QcPatientFacts a = patient(1, next, first, first);
        QcPatientFacts b = patient(2, tube(3, ORAL, START, removed, true),
            tube(4, ORAL, removed.plusHours(1), null, null));
        QcPatientFacts c = patient(3, tube(5, ORAL, START, removed, false),
            tube(6, ORAL, removed.plusHours(48).plusNanos(1000), null, null));
        QcSeries ext = series(QcSeries.Mode.MONTH_DETAILS);
        QcSeries re = series(QcSeries.Mode.MONTH_DETAILS);
        ExtubationCalc.calculate(List.of(a, b, c), config(), CUTOFF,
            Map.of(EXTUBATION, ext, REINTUBATION, re));

        counts(ext.total(), 1, 3, 0);
        counts(re.total(), 1, 2, 0);
        counts(re.month(removed), 1, 2, 0);
        counts(re.month(FEB), 0, 0, 0);
        assertThat(re.total().patients().getFirst().getTube().getNextTubeRecordId()).isEqualTo(2);
        assertThat(re.total().patients().getFirst().getEvidenceText()).contains("恰满 48 小时");
        assertThat(re.total().patients().getFirst().getNumeratorTimeIso8601())
            .isEqualTo(iso(removed.plusHours(48)));
        QcSeries january = new QcSeries(START, FEB, "UTC", QcSeries.Mode.SUMMARY);
        ExtubationCalc.calculate(List.of(a, b, c), config(), CUTOFF, Map.of(REINTUBATION, january));
        counts(january.total(), 1, 2, 0);
        assertThat(january.total().patients()).isEmpty();
    }

    @Test
    void sharedNextTubeAcrossMonthsIsPendingInBothIndependentDetails() {
        QcPatientFacts one = patient(1, tube(1, ORAL, START, FEB.minusHours(1), false),
            tube(2, ORAL, START.plusDays(1), FEB.plusHours(1), false),
            tube(3, ORAL, FEB.plusHours(2), null, null));
        QcSeries summary = series(QcSeries.Mode.SUMMARY);
        ExtubationCalc.calculate(List.of(one), config(), CUTOFF, Map.of(REINTUBATION, summary));
        counts(summary.total(), 0, 2, 2);
        for (QcBucket month : summary.months()) {
            QcSeries detail = new QcSeries(month.start(), month.end(), "UTC", QcSeries.Mode.DETAIL);
            ExtubationCalc.calculate(List.of(one), config(), CUTOFF, Map.of(REINTUBATION, detail));
            assertThat(detail.total().value()).isEqualTo(month.value());
            counts(detail.total(), 0, 1, 1);
        }
    }

    @Test
    void exchangeIsNotRemovalAndAnUnknownPlanStaysUnknown() {
        LocalDateTime time = START.plusDays(2);
        PatientTubeDayEntryPB old = tube(1, ORAL, START, time, false);
        PatientTubeDayEntryPB tail = tube(2, ORAL, time, time.plusHours(2), null).toBuilder()
            .setPrevTubeRecordId(1).setRootTubeRecordId(1).build();
        PatientTubeDayEntryPB retained = tube(3, ORAL, START, time, true).toBuilder()
            .setRecord(tube(3, ORAL, START, time, true).getRecord().toBuilder()
                .setIsRetainedOnDischarge(1)).build();
        QcPatientFacts patient = patient(1, tail, old, retained,
            tube(4, "气管切开套管", START, time, true));
        QcSeries ext = series(QcSeries.Mode.DETAIL);
        QcSeries re = series(QcSeries.Mode.DETAIL);
        ExtubationCalc.calculate(List.of(patient), config(), CUTOFF,
            Map.of(EXTUBATION, ext, REINTUBATION, re));

        counts(ext.total(), 0, 1, 1);
        counts(re.total(), 0, 0, 1);
        assertThat(ext.total().patients()).singleElement().satisfies(row -> {
            assertThat(row.getTube().getTubeRecordId()).isEqualTo(2);
            assertThat(row.getTube().hasUnplanned()).isFalse();
        });
        assertThat(re.total().patients().getFirst().getIsInDenominator()).isFalse();
    }

    @Test
    void noSkippingAnInterveningDifferentNameAndNoReusingNewInsertions() {
        LocalDateTime at = START.plusDays(2);
        QcPatientFacts different = patient(1, tube(1, ORAL, START, at, false),
            tube(2, NASAL, at.plusHours(1), null, null),
            tube(3, ORAL, at.plusHours(2), null, null));
        QcPatientFacts duplicate = patient(2, tube(4, ORAL, START, at, false),
            tube(5, ORAL, START.plusHours(1), at.plusHours(1), false),
            tube(6, ORAL, at.plusHours(2), null, null));
        QcPatientFacts tied = patient(3, tube(7, ORAL, START, at, false),
            tube(8, ORAL, at, null, null));
        QcSeries series = series(QcSeries.Mode.DETAIL);
        ExtubationCalc.calculate(List.of(different, duplicate, tied), config(), CUTOFF,
            Map.of(REINTUBATION, series));

        counts(series.total(), 0, 4, 4);
        assertThat(series.total().patients().getFirst().getTube().getNextTubeName())
            .isEqualTo(NASAL);
        assertThat(series.total().patients().getLast().getReviewReasonList())
            .contains("独立置管与拔管同刻");
    }

    @Test
    void usesActualStayIntervalsIndependentRulesAndObservationCutoff() {
        LocalDateTime time = START.plusDays(6);
        QcPatientFacts patient = patient(1, tube(1, ORAL, START, time, false),
            tube(2, NASAL, START, time, true),
            tube(3, ORAL, START, time.plusHours(1), false),
            tube(4, ORAL, START, time.plusHours(9), false));
        QcPatientFacts breaks = new QcPatientFacts(patient.patient(), List.of(
            new Stay(START, time.plusHours(1)), new Stay(time.plusHours(8), null)));
        breaks.tubes().addAll(patient.tubes());
        IcuQcConfigPB.Builder config = config().toBuilder();
        config.getUnplannedExtubationRateBuilder().clear().addTubeNameKeyword("经鼻");
        config.getReintubationWithin48HRateBuilder().clear().addTubeNameKeyword("经口");
        QcSeries ext = series(QcSeries.Mode.DETAIL);
        QcSeries re = series(QcSeries.Mode.DETAIL);
        ExtubationCalc.calculate(List.of(breaks), config.build(), time.plusHours(10),
            Map.of(EXTUBATION, ext, REINTUBATION, re));

        counts(ext.total(), 1, 1, 0);
        counts(re.total(), 0, 2, 2);
    }

    @Test
    void sourceLookupBlocksDeletedAndOutOfWindowSuccessors() {
        String dept = "qc-tube";
        jdbc.update("INSERT INTO rbac_departments (dept_id, dept_name) VALUES (?, ?)", dept, dept);
        Long pid = jdbc.queryForObject("""
            INSERT INTO patient_records (dept_id, admission_time) VALUES (?, ?) RETURNING id
            """, Long.class, dept, START);
        Integer type = jdbc.queryForObject("""
            INSERT INTO tube_types (dept_id, type, name, display_order, is_deleted, is_disabled)
            VALUES (?, 'test', '气管', 1, false, false) RETURNING id
            """, Integer.class, dept);
        for (int i = 0; i < 2; i++) {
            jdbc.update("""
                INSERT INTO patient_tube_records
                (pid, tube_type_id, tube_name, inserted_at, inserted_by,
                 prev_tube_record_id, is_deleted) VALUES (?, ?, ?, ?, 'test', ?, ?)
                """, pid, type, ORAL, FEB, 100L + i, i == 0);
        }
        QcPatientFacts patient = patient(pid, tube(100, ORAL, START, FEB, false),
            tube(101, ORAL, START, FEB, false));
        tubes.checkSuccessors(List.of(patient));
        assertThat(patient.missingTubeSuccessorIds()).containsExactlyInAnyOrder(100L, 101L);
        QcSeries ext = series(QcSeries.Mode.DETAIL);
        QcSeries re = series(QcSeries.Mode.DETAIL);
        ExtubationCalc.calculate(List.of(patient), config(), CUTOFF,
            Map.of(EXTUBATION, ext, REINTUBATION, re));
        counts(ext.total(), 0, 0, 2);
        counts(re.total(), 0, 0, 2);
    }

    private static void counts(QcBucket bucket, int hits, int population, int pending) {
        IcuQcSingleResultPB value = bucket.value().getSingle();
        assertThat(value.getNumerator()).isEqualTo(hits);
        assertThat(value.getDenominator()).isEqualTo(population);
        assertThat(value.getReviewCount()).isEqualTo(pending);
        assertThat(value.hasRatio()).isEqualTo(population > 0);
    }

    private static QcSeries series(QcSeries.Mode mode) {
        return new QcSeries(START, FEB.plusMonths(1), "UTC", mode);
    }

    private static IcuQcConfigPB config() {
        IcuQcConfigPB.Builder config = IcuQcConfigPB.newBuilder();
        config.getUnplannedExtubationRateBuilder().addTubeNameKeyword("气管");
        config.getReintubationWithin48HRateBuilder().addTubeNameKeyword("气管");
        return config.build();
    }

    private static QcPatientFacts patient(long pid, PatientTubeDayEntryPB... entries) {
        PatientRecord record = new PatientRecord();
        record.setId(pid);
        record.setDeptId("icu");
        record.setAdmissionTime(START);
        record.setAdmissionStatus(PatientEnums.ADMISSION_STATUS_ADMITTED);
        QcPatientFacts facts = new QcPatientFacts(record, List.of(new Stay(START, null)));
        facts.tubes().addAll(List.of(entries));
        return facts;
    }

    private static PatientTubeDayEntryPB tube(
        long id, String name, LocalDateTime start, LocalDateTime end, Boolean unplanned
    ) {
        PatientTubeDayEntryPB.Builder entry = PatientTubeDayEntryPB.newBuilder()
            .setRecord(PatientTubeRecordPB.newBuilder().setPatientTubeRecordId(id)
                .setTubeName(name).setTubeTypeId(1)
                .setInsertedAtIso8601(iso(start)).setRemovedAtIso8601(iso(end)));
        if (unplanned != null) entry.setIsUnplannedRemoval(unplanned);
        return entry.build();
    }

    private static String iso(LocalDateTime time) {
        return TimeUtils.toIso8601StringWithNanos(time, "UTC");
    }

    private static final LocalDateTime START = LocalDateTime.of(2025, 1, 1, 0, 0);
    private static final LocalDateTime FEB = START.plusMonths(1);
    private static final LocalDateTime CUTOFF = FEB.plusMonths(2);
    private static final String ORAL = "经口气管插管";
    private static final String NASAL = "经鼻气管插管";
    @Autowired private QcTubeEvents tubes;
    @Autowired private JdbcTemplate jdbc;
}
