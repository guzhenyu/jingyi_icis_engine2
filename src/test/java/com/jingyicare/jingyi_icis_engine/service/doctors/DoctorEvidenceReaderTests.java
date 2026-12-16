package com.jingyicare.jingyi_icis_engine.service.doctors;

import java.time.LocalDateTime;
import java.util.*;

import org.junit.jupiter.api.Test;

import com.jingyicare.jingyi_icis_engine.entity.monitorings.PatientMonitoringTimePoint;
import com.jingyicare.jingyi_icis_engine.entity.patients.PatientRecord;
import com.jingyicare.jingyi_icis_engine.proto.IcisConfig.Config;
import com.jingyicare.jingyi_icis_engine.proto.IcisTubeViews.PatientTubeRecordPB;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.TubeViewPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringValuePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisNursingScore.ScoreGroupPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.*;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.GenericValuePB;
import com.jingyicare.jingyi_icis_engine.repository.monitorings.*;
import com.jingyicare.jingyi_icis_engine.repository.tubes.PatientTubeRecordRepository;
import com.jingyicare.jingyi_icis_engine.service.doctors.diagnosis.DiagnosisEvidenceReader;
import com.jingyicare.jingyi_icis_engine.service.doctors.factors.DoctorSnapshotReader;
import com.jingyicare.jingyi_icis_engine.service.doctors.overview.*;
import com.jingyicare.jingyi_icis_engine.service.patients.PatientReader;
import com.jingyicare.jingyi_icis_engine.service.tubes.records.PatientTubeReader;

import static com.jingyicare.jingyi_icis_engine.service.doctors.factors.EvaluationWindow.iso;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class DoctorEvidenceReaderTests {
    @Test
    void observationsExcludeCutoffNursingScoresIncludeItWithoutDuplicateSnapshots() {
        PatientReader patients = mock(PatientReader.class);
        PatientRecord patient = new PatientRecord();
        patient.setAdmissionTime(START);
        patient.setDeptId("U");
        when(patients.findById(7L)).thenReturn(Optional.of(patient));
        DiagnosisEvidenceReader evidence = new DiagnosisEvidenceReader(patients, snapshots,
            mock(PatientTubeRecordRepository.class));
        PatientSnapshotPB day = PatientSnapshotPB.newBuilder().setObservation(
            ObservationDaySnapshotPB.newBuilder().addRecord(vital(1, START))
                .addRecord(vital(2, END)))
            .addScoreGroups(ScoreGroupPB.newBuilder()
                .setId(1).setCode("gcs").setRecordedAtIso8601(iso(END))
                .setGroupScore(GenericValuePB.newBuilder().setInt32Val(13)))
            .build();
        when(snapshots.read(7L, "U", START, END.plusNanos(1000), false))
            .thenReturn(List.of(day, day));
        DiagnosisEvidenceReader.Facts facts = evidence.read(7L, "U", START.minusDays(1), END,
            false);
        assertThat(facts.vitals().get("hr")).extracting(DiagnosisEvidenceReader.Point::time)
            .containsExactly(START);
        assertThat(facts.scores().get("gcs")).extracting(DiagnosisEvidenceReader.Point::time)
            .containsExactly(END);
        verify(snapshots).read(7L, "U", START, END.plusNanos(1000), false);
        verifyNoMoreInteractions(snapshots);
    }

    @Test
    void customAndHourlyTimesAreReadFromTheLiveLayout() {
        LocalDateTime custom = START.plusMinutes(13);
        PatientSnapshotPB day = PatientSnapshotPB.newBuilder().setObservation(
            ObservationDaySnapshotPB.newBuilder().addRecord(vital(1, START))
                .addRecord(vital(2, custom)).addRecord(vital(3, custom.plusMinutes(1)))
                .addRecord(vital(4, END)))
            .build();
        when(snapshots.read(7L, "U", START, END, false)).thenReturn(List.of(day, day));
        when(points.findByPidAndTimePointBetweenAndIsDeletedFalse(7L, START, END)).thenReturn(
            List.of(PatientMonitoringTimePoint.builder().timePoint(custom).build()));
        assertThat(overview.vitals(window(), Set.of("hr")).get("hr"))
            .extracting(PatientOverviewReader.Vital::time).containsExactly(START, custom);
    }

    @Test
    void medicationsUseExecutionStartAndTubesUseActualRemovalRegardlessOfStatusTimes() {
        PatientSnapshotPB day = PatientSnapshotPB.newBuilder()
            .addMedicationExecutions(execution(1, START.minusMinutes(1)))
            .addMedicationExecutions(execution(2, END)).addMedicationExecutions(execution(3, START))
            .addTubeRecords(tube(11, START, END))
            .addTubeRecords(tube(12, START.minusDays(2), START.minusHours(1)))
            .addTubeRecords(tube(13, END.plusHours(1), null)).build();
        when(snapshots.read(7L, "U", START, END.plusNanos(1000), true))
            .thenReturn(List.of(day, day));
        assertThat(overview.medications(window()))
            .extracting(MedicationExecutionDayEntryPB::getExecutionId).containsExactly(2L, 3L);
        when(snapshots.tubeDays(eq(7L), eq("U"), eq(START), eq(END.plusNanos(1000)), any()))
            .thenReturn(List.of(day, day));
        OverviewTubeReader tubes = new OverviewTubeReader(
            Config.newBuilder().setZoneId("Asia/Shanghai").build(),
            mock(PatientTubeReader.class), snapshots);
        assertThat(tubes.tubes(window(), true, true))
            .extracting(TubeViewPB::getPatientTubeId)
            .containsExactly(13L, 11L);
    }

    private OverviewWindow window() {
        PatientRecord patient = new PatientRecord();
        patient.setId(7L);
        patient.setDeptId("U");
        patient.setAdmissionTime(START);
        return new OverviewWindow(patient, START, END);
    }

    private PatientTubeDayEntryPB tube(long id, LocalDateTime start, LocalDateTime end) {
        return PatientTubeDayEntryPB.newBuilder().setRecord(
            PatientTubeRecordPB.newBuilder().setPatientTubeRecordId(id)
                .setInsertedAtIso8601(iso(start)).setRemovedAtIso8601(iso(end)))
            .build();
    }

    private MedicationExecutionDayEntryPB execution(long id, LocalDateTime time) {
        return MedicationExecutionDayEntryPB.newBuilder().setExecutionId(id)
            .setStartTimeIso8601(iso(time)).build();
    }

    private MonitoringRecordFactPB vital(long id, LocalDateTime time) {
        return MonitoringRecordFactPB.newBuilder().setParamCode("hr").setRecordId(id)
            .setEffectiveTimeIso8601(iso(time))
            .setRecordedValue(MonitoringValuePB.newBuilder().setValue(
                GenericValuePB.newBuilder().setFloatVal(90f)))
            .build();
    }

    private static final LocalDateTime START = LocalDateTime.of(2024, 3, 10, 0, 0);
    private static final LocalDateTime END = START.plusDays(1);
    private final DoctorSnapshotReader snapshots = mock(DoctorSnapshotReader.class);
    private final PatientMonitoringTimePointRepository points = mock(
        PatientMonitoringTimePointRepository.class);
    private final PatientOverviewReader overview =
        new PatientOverviewReader(points, null, null, snapshots);
}
