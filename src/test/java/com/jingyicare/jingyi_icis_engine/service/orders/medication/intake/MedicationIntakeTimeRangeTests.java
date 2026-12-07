package com.jingyicare.jingyi_icis_engine.service.orders.medication.intake;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.jingyicare.jingyi_icis_engine.entity.medications.MedicationExecutionAction;
import com.jingyicare.jingyi_icis_engine.entity.medications.MedicationExecutionRecord;
import com.jingyicare.jingyi_icis_engine.service.orders.medication.intake.MedicationIntakeService.*;

class MedicationIntakeTimeRangeTests {
    @Test
    void includesOldAndNewHoursWhenBolusIsMovedEarlier() {
        LocalDateTime oldTime = DAY.plusHours(14).plusMinutes(21);
        LocalDateTime newTime = DAY.plusHours(13).plusMinutes(21);
        MedicationIntakeTimeRange range =
            MedicationIntakeTimeRange.calculateAffectedRanges(
                MedicationExecutionRecord.builder().startTime(newTime).endTime(newTime).build(),
                actions(oldTime), actions(newTime),
                intake(DAY.plusHours(14)), intake(DAY.plusHours(13)), oldTime)
                .combined();

        assertThat(range.startUtc()).isEqualTo(DAY.plusHours(13));
        assertThat(range.endUtc()).isEqualTo(oldTime);
    }

    @Test
    void retainsRemovedContinuousTailEvenWhenNewIntakeIsEmpty() {
        FluidIntakeData oldIntake = intake(DAY.plusHours(12), DAY.plusHours(13), DAY.plusHours(14));
        MedicationIntakeTimeRange range =
            MedicationIntakeTimeRange.calculateAffectedRanges(
                new MedicationExecutionRecord(),
                actions(DAY.plusHours(12), DAY.plusHours(15)), List.of(), oldIntake, null,
                DAY.plusHours(16))
                .combined();

        assertThat(range.startUtc()).isEqualTo(DAY.plusHours(12));
        assertThat(range.endUtc()).isEqualTo(DAY.plusHours(15));
    }

    @Test
    void includesActionTimesAcrossDaysEvenWithoutIntake() {
        LocalDateTime oldTime = DAY.plusHours(23).plusMinutes(50);
        LocalDateTime newTime = DAY.plusDays(1).plusMinutes(10);
        MedicationIntakeTimeRange.AffectedRanges ranges =
            MedicationIntakeTimeRange.calculateAffectedRanges(new MedicationExecutionRecord(),
                actions(oldTime), actions(newTime), null, null, newTime);

        assertThat(ranges.previous()).isEqualTo(
            new MedicationIntakeTimeRange(DAY.plusHours(23), oldTime));
        assertThat(ranges.current()).isEqualTo(
            new MedicationIntakeTimeRange(DAY.plusDays(1), newTime));
        assertThat(ranges.combined()).isEqualTo(
            new MedicationIntakeTimeRange(DAY.plusHours(23), newTime));
    }

    @Test
    void runningInfusionIncludesElapsedPartialHour() {
        LocalDateTime start = DAY.plusHours(12);
        LocalDateTime calcTime = DAY.plusHours(13).plusMinutes(21);
        FluidIntakeData oldIntake = intake(start, start.plusHours(1));
        oldIntake.estimatedFinishTime = DAY.plusDays(1).plusHours(16);
        oldIntake.mlPerHour = 100.0;
        MedicationIntakeTimeRange.AffectedRanges ranges =
            MedicationIntakeTimeRange.calculateAffectedRanges(
                new MedicationExecutionRecord(), actions(start), actions(start),
                oldIntake, intake(start), calcTime);

        assertThat(ranges.previous()).isEqualTo(
            new MedicationIntakeTimeRange(start, calcTime.minusNanos(1)));
        assertThat(ranges.current()).isEqualTo(new MedicationIntakeTimeRange(start, start));
        assertThat(ranges.combined()).isEqualTo(ranges.previous());
    }

    @Test
    void runningInfusionAtShiftBoundaryOnlyIncludesPriorElapsedTime() {
        LocalDateTime shiftBoundary = DAY.plusHours(8);
        LocalDateTime start = shiftBoundary.minusHours(1);
        FluidIntakeData oldIntake = intake(start);
        oldIntake.mlPerHour = 100.0;

        MedicationIntakeTimeRange range =
            MedicationIntakeTimeRange.calculateAffectedRanges(
                new MedicationExecutionRecord(), actions(start), List.of(),
                oldIntake, null, shiftBoundary).combined();

        assertThat(range.startUtc()).isEqualTo(start);
        assertThat(range.endUtc()).isEqualTo(shiftBoundary.minusNanos(1));
    }

    @Test
    void preservesRecordedStartAndExcludesFutureExecutionData() {
        LocalDateTime actualStart = DAY.plusHours(7).plusMinutes(15);
        LocalDateTime calcTime = DAY.plusHours(8);
        LocalDateTime futureTime = DAY.plusHours(9);
        MedicationIntakeTimeRange.AffectedRanges ranges =
            MedicationIntakeTimeRange.calculateAffectedRanges(
                MedicationExecutionRecord.builder()
                    .startTime(actualStart).endTime(futureTime).build(),
                actions(futureTime), actions(calcTime, futureTime),
                intake(futureTime), intake(calcTime, futureTime), calcTime);

        assertThat(ranges.previous()).isNull();
        assertThat(ranges.current()).isEqualTo(new MedicationIntakeTimeRange(calcTime, calcTime));
        assertThat(ranges.combined()).isEqualTo(
            new MedicationIntakeTimeRange(DAY.plusHours(7), calcTime));
    }

    @Test
    void actualActionAtShiftBoundaryIsIncludedInRange() {
        LocalDateTime shiftBoundary = DAY.plusHours(8);
        MedicationIntakeTimeRange range =
            MedicationIntakeTimeRange.calculateAffectedRanges(
                MedicationExecutionRecord.builder()
                    .startTime(shiftBoundary).endTime(shiftBoundary).build(),
                null, actions(shiftBoundary), null, intake(shiftBoundary), shiftBoundary)
                .combined();

        assertThat(range.startUtc()).isEqualTo(shiftBoundary);
        assertThat(range.endUtc()).isEqualTo(shiftBoundary);
    }

    @Test
    void noExecutionHistoryHasNoAffectedRange() {
        assertThat(MedicationIntakeTimeRange.calculateAffectedRanges(
            new MedicationExecutionRecord(), null, List.of(), null, intake(), DAY)
            .combined()).isNull();
    }

    private List<MedicationExecutionAction> actions(LocalDateTime... times) {
        return Arrays.stream(times)
            .map(time -> MedicationExecutionAction.builder().createdAt(time).build()).toList();
    }

    private FluidIntakeData intake(LocalDateTime... hours) {
        FluidIntakeData intake = new FluidIntakeData(3000.0, DAY.plusDays(2), "UTC");
        for (LocalDateTime hour : hours) intake.intakeMap.put(hour, 100.0);
        return intake;
    }

    private static final LocalDateTime DAY = LocalDateTime.of(2025, 9, 17, 0, 0);
}
