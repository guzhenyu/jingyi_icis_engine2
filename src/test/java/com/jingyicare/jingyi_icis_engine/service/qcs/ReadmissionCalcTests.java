package com.jingyicare.jingyi_icis_engine.service.qcs;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.jingyicare.jingyi_icis_engine.entity.patients.PatientRecord;
import com.jingyicare.jingyi_icis_engine.entity.patients.ReadmissionHistory;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisQualityControl.IcuQcPatientMetricDetailPB;
import com.jingyicare.jingyi_icis_engine.service.patients.PatientEnums;
import com.jingyicare.jingyi_icis_engine.service.patients.PatientReader;

class ReadmissionCalcTests {
    @Test
    void mergedHistoryUsesTheDischargeMonthAndCountsEachMrnOncePerPeriod() {
        PatientRecord patient = stay(1, "A", START.minusDays(2), null);
        when(reader.findReadmissions(List.of(1L))).thenReturn(Map.of(1L, List.of(
            history(START, START.plusHours(48)),
            history(FEBRUARY, FEBRUARY.plusHours(2)),
            history(FEBRUARY.plusDays(5), FEBRUARY.plusDays(6)))));
        QcSeries series = new QcSeries(START, END, "UTC", QcSeries.Mode.LEGACY);

        calc.calculate(List.of(patient), series);

        assertThat(series.month(START).value().getDenominator()).isEqualTo(1);
        assertThat(series.month(START).value().getNumerator()).isZero();
        assertThat(series.month(FEBRUARY).value().getDenominator()).isEqualTo(1);
        assertThat(series.month(FEBRUARY).value().getNumerator()).isEqualTo(1);
        assertThat(series.total().value().getNumerator()).isEqualTo(1);
        assertThat(series.total().value().getDenominator()).isEqualTo(1);
        List<IcuQcPatientMetricDetailPB> details = series.total().patients();
        assertThat(details).hasSize(3);
        assertThat(details.getFirst().getIsInNumerator()).isFalse();
        assertThat(details.get(1).getIsInNumerator()).isTrue();
        assertThat(details.get(1).getIsInDenominator()).isFalse();
        assertThat(details.get(1).getEvidenceType()).isEqualTo("readmission_history");
        assertThat(details.get(1).getPatient().getAdmissionTimeIso8601())
            .isEqualTo("2025-01-03T00:00:00Z");
        assertThat(details.get(1).getPatient().getDischargeTimeIso8601())
            .isEqualTo("2025-02-01T00:00:00Z");
        assertThat(details.get(1).getReadmissionTimeIso8601()).isEqualTo("2025-02-01T02:00:00Z");
        assertThat(details.getLast().getIsInNumerator()).isFalse();
        assertThat(details.getLast().getShownInNumerator()).isTrue();
        assertThat(series.month(FEBRUARY).patients().getFirst().getIsInDenominator()).isTrue();
        assertThat(patient.getDischargeTime()).isNull();
        verify(reader).findReadmissions(List.of(1L));
    }

    @Test
    void nextStayAfterReportEndIsEvidenceButItsOwnDischargeIsOutside() {
        List<PatientRecord> patients = List.of(
            stay(1, "A", START.minusDays(1), END.minusHours(1)),
            stay(2, "B", START, END),
            stay(3, "C", START, END.minusHours(2)),
            stay(4, " ", START, END.minusHours(2)),
            stay(5, "A", END.plusHours(46), END.plusHours(47)),
            stay(6, "C", END.plusHours(46), null));
        QcSeries series = new QcSeries(START, END, "UTC", QcSeries.Mode.SUMMARY);

        calc.calculate(patients, series);

        verify(reader).findReadmissions(List.of(1L, 2L, 3L));
        assertThat(series.total().value().getNumerator()).isEqualTo(1);
        assertThat(series.total().value().getDenominator()).isEqualTo(2);
        assertThat(series.month(FEBRUARY).value().getRatio()).isEqualTo(0.5);
        assertThat(series.total().patients()).isEmpty();
    }

    @Test
    void priorHistoryOnlyAdjustsTheCurrentAdmissionAndInvalidPairsAreIgnored() {
        PatientRecord patient = stay(1, "A", START.minusDays(4), START);
        when(reader.findReadmissions(List.of(1L))).thenReturn(Map.of(1L, List.of(
            history(START.minusDays(3), START.minusDays(1)),
            history(START, null), history(START, START.minusHours(1)))));
        QcSeries series = new QcSeries(START, END, "UTC", QcSeries.Mode.DETAIL);

        calc.calculate(List.of(patient), series);

        assertThat(series.total().value().getNumerator()).isZero();
        assertThat(series.total().value().getDenominator()).isEqualTo(1);
        assertThat(series.total().patients()).singleElement().satisfies(row -> {
            assertThat(row.getEvidenceType()).isEqualTo("patient_records");
            assertThat(row.getPatient().getAdmissionTimeIso8601())
                .isEqualTo("2024-12-31T00:00:00Z");
            assertThat(row.getDenominatorTimeIso8601()).isEqualTo("2025-01-01T00:00:00Z");
        });
    }

    @Test
    void legacyUsesOnlyAdjacentRecordsAndKeepsItsDetailFields() {
        QcSeries series = new QcSeries(START, END, "UTC", QcSeries.Mode.DETAIL);

        calc.calculateLegacy(List.of(stay(1, "A", START, START.plusDays(1)),
            stay(2, "A", START.plusDays(2), null)), series);

        verifyNoInteractions(reader);
        assertThat(series.total().value().getNumerator()).isEqualTo(1);
        assertThat(series.total().value().getDenominator()).isEqualTo(1);
        assertThat(series.total().patients()).singleElement().satisfies(row -> {
            assertThat(row.getEvidenceType()).isEmpty();
            assertThat(row.getDenominatorTimeIso8601()).isEmpty();
            assertThat(row.getReadmissionTimeIso8601()).isEqualTo("2025-01-03T00:00Z");
        });
    }

    private static PatientRecord stay(
        long pid, String mrn, LocalDateTime admission, LocalDateTime discharge
    ) {
        PatientRecord patient = new PatientRecord();
        patient.setId(pid);
        patient.setHisMrn(mrn);
        patient.setAdmissionTime(admission);
        patient.setDischargeTime(discharge);
        patient.setAdmissionStatus(discharge == null
            ? PatientEnums.ADMISSION_STATUS_ADMITTED : PatientEnums.ADMISSION_STATUS_DISCHARGED);
        return patient;
    }

    private static ReadmissionHistory history(LocalDateTime out, LocalDateTime back) {
        return ReadmissionHistory.builder().patientId(1L)
            .icuDischargeTime(out).icuAdmissionTime(back).build();
    }

    private static final LocalDateTime START = LocalDateTime.of(2025, 1, 1, 0, 0);
    private static final LocalDateTime FEBRUARY = START.plusMonths(1);
    private static final LocalDateTime END = START.plusMonths(2);
    private final PatientReader reader = mock(PatientReader.class);
    private final ReadmissionCalc calc = new ReadmissionCalc(reader);
}
