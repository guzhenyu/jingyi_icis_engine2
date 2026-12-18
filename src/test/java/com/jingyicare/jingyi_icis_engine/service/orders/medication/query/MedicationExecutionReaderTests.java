package com.jingyicare.jingyi_icis_engine.service.orders.medication.query;

import static com.jingyicare.jingyi_icis_engine.service.orders.medication.MedicationOrderEnums.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.jingyicare.jingyi_icis_engine.entity.medications.MedicationExecutionAction;
import com.jingyicare.jingyi_icis_engine.entity.medications.MedicationExecutionRecord;
import com.jingyicare.jingyi_icis_engine.entity.medications.MedicationExecutionRecordStat;
import com.jingyicare.jingyi_icis_engine.entity.medications.MedicationOrderGroup;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.MedicationDosageGroupPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.MedicationDosagePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.MedicationExecutionDayEntryPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.MedicationIntakeHourPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.PatientSnapshotPB;
import com.jingyicare.jingyi_icis_engine.repository.medications.MedicationExecutionActionRepository;
import com.jingyicare.jingyi_icis_engine.repository.medications.MedicationExecutionRecordRepository;
import com.jingyicare.jingyi_icis_engine.repository.medications.MedicationExecutionRecordStatRepository;
import com.jingyicare.jingyi_icis_engine.repository.medications.MedicationOrderGroupRepository;
import com.jingyicare.jingyi_icis_engine.service.settings.stats.StatsDayWindow;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

class MedicationExecutionReaderTests {
    @Test
    void snapshotKeepsFullCrossDayActionsButClipsTheClinicalEntryToTheReadTime() {
        LocalDateTime started = DAY_START.minusMinutes(30);
        LocalDateTime completed = DAY_END.plusMinutes(15);
        LocalDateTime cutoff = DAY_START.plusHours(1);
        MedicationExecutionRecord execution = record(started, completed);
        execution.setMedicationDosageGroup(dosage(500.0));
        MedicationExecutionAction first = action(started, ACTION_TYPE_START, 60.0);
        MedicationExecutionAction last = action(completed, ACTION_TYPE_COMPLETE, 0.0);
        last.setId(18L);
        givenSnapshot(execution, List.of(last, first));
        when(statRepo.findAllByPatientIdAndStatsTimeRange(7L, MIDNIGHT, DAY_END))
            .thenReturn(List.of(stat(DAY_START, 23L, 35.0)));

        MedicationExecutionReader.SnapshotData data = reader.getSnapshot(7L, WINDOW, cutoff);
        MedicationExecutionDayEntryPB clinical = data.records().getFirst();
        assertThat(clinical.getEndTimeIso8601()).isEmpty();
        assertThat(clinical.getActionList()).isEmpty();
        assertThat(clinical.getRunningSpan(0).getStartTimeIso8601()).isEqualTo(iso(DAY_START));
        assertThat(clinical.getRunningSpan(0).getEndTimeIso8601()).isEqualTo(iso(cutoff));
        PatientSnapshotPB snapshot = PatientSnapshotPB.newBuilder().setPid(7L)
            .setMedicationReport(data.report()).build();
        MedicationReportData report =
            MedicationReportData.overlapping(snapshot, DAY_START, DAY_END);
        assertThat(report.records().getFirst().getMedicationDosageGroup()).isEqualTo(dosage(500));
        assertThat(report.groups().get(23L).getMedicationDosageGroup()).isEqualTo(dosage(120));
        assertThat(report.actions().get(11L)).extracting(MedicationExecutionAction::getCreatedAt)
            .containsExactly(started, completed);
        assertThat(report.stats().get(11L).getFirst().getConsumedMl()).isEqualTo(35.0);
        assertThat(MedicationReportData.started(snapshot, DAY_START, DAY_END).records()).isEmpty();
    }

    @Test
    void keepsPreShiftDosesForReportsWithoutExtendingAnIncompleteLegacyTimeline() {
        LocalDateTime started = DAY_START.minusHours(2);
        MedicationExecutionRecord execution = record(started, DAY_START.minusMinutes(10));
        givenSnapshot(execution, List.of(action(started, ACTION_TYPE_START, 30.0)));
        MedicationExecutionReader.SnapshotData data =
            reader.getSnapshot(7L, WINDOW, DAY_START.plusHours(1));
        assertThat(data.records()).isEmpty();
        assertThat(data.report().getExecutionCount()).isOne();
    }

    private void givenSnapshot(
        MedicationExecutionRecord execution, List<MedicationExecutionAction> actions
    ) {
        when(recordRepo.findActualDayCandidates(7L, MIDNIGHT, DAY_END, DAY_END))
            .thenReturn(List.of(execution));
        when(actionRepo.findByMedicationExecutionRecordIdInAndIsDeletedFalse(List.of(11L)))
            .thenReturn(actions);
        MedicationOrderGroup group = MedicationOrderGroup.builder().id(23L).deptId("icu")
            .administrationRouteCode("iv").administrationRouteName("静脉")
            .medicationDosageGroup(dosage(120.0)).build();
        when(orderGroupRepo.findByIds(List.of(23L))).thenReturn(List.of(group));
    }

    @Test
    void replaysObservedInfusionUsingExecutionDosageWithMissingContinuousFlag() {
        LocalDateTime started = DAY_START.minusMinutes(30);
        LocalDateTime snapshotAt = DAY_START.plusHours(1).plusNanos(999);
        MedicationExecutionRecord execution = record(started, null);
        execution.setMedicationDosageGroup(dosage(50.0));
        givenExecution(execution, snapshotAt, List.of(action(started, ACTION_TYPE_START, 60.0)));

        MedicationExecutionDayEntryPB entry =
            reader.getDayRecords(7L, DAY_START, DAY_END, snapshotAt).getFirst();

        assertThat(entry.hasIsContinuous()).isFalse();
        assertThat(entry.getRunningSpanList()).hasSize(1);
        assertThat(entry.getHourlyIntake().getHourList())
            .extracting(MedicationIntakeHourPB::getHourStartIso8601,
                MedicationIntakeHourPB::getIntakeMl)
            .containsExactly(tuple(iso(DAY_START), 20.0));
        verifyNoInteractions(statRepo);
    }

    @Test
    void keepsTrustedStoredHoursOnAnIntermediateDayWithoutActions() {
        LocalDateTime snapshotAt = DAY_END.plusDays(1);
        MedicationExecutionRecord execution =
            record(DAY_START.minusDays(1), DAY_END.plusHours(2));
        givenExecution(execution, snapshotAt, List.of());
        when(statRepo.findLegacyHoursForExecutions(List.of(11L), DAY_START, DAY_END, snapshotAt))
            .thenReturn(List.of(
                stat(DAY_START.plusHours(2), 23L, 16.0),
                stat(DAY_START.plusHours(1), 23L, 0.0),
                stat(DAY_START.plusMinutes(30), 23L, 99.0),
                stat(DAY_START.plusHours(3), 99L, 99.0),
                stat(DAY_START.plusHours(4), 23L, Double.NaN)));

        MedicationExecutionDayEntryPB entry =
            reader.getDayRecords(7L, DAY_START, DAY_END, snapshotAt).getFirst();

        assertThat(entry.getActionList()).isEmpty();
        assertThat(entry.getRunningSpanList()).isEmpty();
        assertThat(entry.getHourlyIntake().getHourList())
            .extracting(MedicationIntakeHourPB::getHourStartIso8601,
                MedicationIntakeHourPB::getIntakeMl, MedicationIntakeHourPB::hasIntakeMl)
            .containsExactly(tuple(iso(DAY_START.plusHours(1)), 0.0, true),
                tuple(iso(DAY_START.plusHours(2)), 16.0, true));
    }

    @Test
    void replaysCompletedActionsWithoutReadingTheirDerivedStats() {
        LocalDateTime completed = DAY_START.plusMinutes(20);
        LocalDateTime snapshotAt = completed.plusHours(1);
        MedicationExecutionRecord execution = record(DAY_START, completed);
        MedicationExecutionAction action = action(completed, ACTION_TYPE_COMPLETE, 0.0);
        action.setIntakeVolMl(36.0);
        givenExecution(execution, snapshotAt, List.of(action));

        MedicationExecutionDayEntryPB entry =
            reader.getDayRecords(7L, DAY_START, DAY_END, snapshotAt).getFirst();

        assertThat(entry.getHourlyIntake().getHourList())
            .extracting(MedicationIntakeHourPB::getIntakeMl).containsExactly(36.0);
        verifyNoInteractions(statRepo);
    }

    @Test
    void retainsObservedLegacyStartWithoutGuessingVolumeBeforeCompletion() {
        LocalDateTime snapshotAt = DAY_START.plusMinutes(30);
        givenExecution(record(DAY_START, DAY_END), snapshotAt, List.of());

        MedicationExecutionDayEntryPB entry =
            reader.getDayRecords(7L, DAY_START, DAY_END, snapshotAt).getFirst();

        assertThat(entry.getStartTimeIso8601()).isEqualTo(iso(DAY_START));
        assertThat(entry.getEndTimeIso8601()).isEmpty();
        assertThat(entry.hasHourlyIntake()).isTrue();
        assertThat(entry.getHourlyIntake().getHourList()).isEmpty();
        verifyNoInteractions(statRepo);
    }

    private void givenExecution(
        MedicationExecutionRecord execution, LocalDateTime snapshotAt,
        List<MedicationExecutionAction> actions
    ) {
        LocalDateTime cutoff = snapshotAt.truncatedTo(ChronoUnit.MICROS);
        when(recordRepo.findActualDayCandidates(7L, DAY_START, DAY_END, cutoff))
            .thenReturn(List.of(execution));
        when(actionRepo.findActiveActionsThrough(List.of(11L), cutoff)).thenReturn(actions);
        MedicationOrderGroup group = MedicationOrderGroup.builder().id(23L).deptId("icu")
            .administrationRouteCode("iv").administrationRouteName("静脉")
            .medicationDosageGroup(dosage(120.0)).build();
        when(orderGroupRepo.findByIds(List.of(23L))).thenReturn(List.of(group));
    }

    private static MedicationExecutionRecord record(LocalDateTime start, LocalDateTime end) {
        return MedicationExecutionRecord.builder().id(11L).medicationOrderGroupId(23L)
            .startTime(start).endTime(end).administrationRouteCode("").administrationRouteName("")
            .build();
    }

    private static MedicationExecutionAction action(LocalDateTime time, int type, double rate) {
        return MedicationExecutionAction.builder().id(17L).medicationExecutionRecordId(11L)
            .createdAt(time).actionType(type).administrationRate(rate).intakeVolMl(0.0)
            .createAccountId("nurse").build();
    }

    private static MedicationExecutionRecordStat stat(
        LocalDateTime time, long groupId, double amount
    ) {
        return MedicationExecutionRecordStat.builder().exeRecordId(11L).groupId(groupId)
            .statsTime(time).consumedMl(amount).build();
    }

    private static String dosage(double totalMl) {
        return ProtoUtils.encodeDosageGroup(MedicationDosageGroupPB.newBuilder()
            .addMd(MedicationDosagePB.newBuilder().setIntakeVolMl(totalMl)).build());
    }

    private static String iso(LocalDateTime time) {
        return TimeUtils.toIso8601StringWithNanos(time, "UTC");
    }

    private static final LocalDateTime DAY_START = LocalDateTime.of(2025, 1, 2, 8, 0);
    private static final LocalDateTime DAY_END = DAY_START.plusDays(1);
    private static final LocalDateTime MIDNIGHT = DAY_START.minusHours(8);
    private static final StatsDayWindow WINDOW = new StatsDayWindow(
        MIDNIGHT, DAY_START, DAY_END, DAY_START, DAY_END, 8, 8, 12);

    private final MedicationExecutionRecordRepository recordRepo =
        mock(MedicationExecutionRecordRepository.class);
    private final MedicationExecutionActionRepository actionRepo =
        mock(MedicationExecutionActionRepository.class);
    private final MedicationOrderGroupRepository orderGroupRepo =
        mock(MedicationOrderGroupRepository.class);
    private final MedicationExecutionRecordStatRepository statRepo =
        mock(MedicationExecutionRecordStatRepository.class);
    private final MedicationExecutionReader reader = new MedicationExecutionReader(
        recordRepo, actionRepo, orderGroupRepo, statRepo);
}
