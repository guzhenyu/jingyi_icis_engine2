package com.jingyicare.jingyi_icis_engine.service.orders.medication.intake;

import static com.jingyicare.jingyi_icis_engine.service.orders.medication.MedicationOrderEnums.*;
import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.jingyicare.jingyi_icis_engine.entity.medications.MedicationExecutionAction;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.MedicationDosageGroupPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.MedicationDosagePB;

class MedicationIntakeCalculatorTests {
    @Test
    void includesWindowStartAndExcludesWindowEndForBolus() {
        LocalDateTime start = MIDNIGHT.plusMinutes(30);
        LocalDateTime end = start.plusDays(1);
        MedicationDosageGroupPB dosage = dosage(20);

        assertThat(MedicationIntakeCalculator.calculateHours(false, dosage,
            List.of(action(ACTION_TYPE_COMPLETE, start, 0, 20)), start, end, end))
            .isEqualTo(Map.of(MIDNIGHT, 20.0));
        assertThat(MedicationIntakeCalculator.calculateHours(false, dosage,
            List.of(action(ACTION_TYPE_COMPLETE, end, 0, 20)), start, end, end.plusHours(1)))
            .isEmpty();
        assertThat(MedicationIntakeCalculator.calculateHours(false, dosage,
            List.of(action(ACTION_TYPE_COMPLETE, start.minusMinutes(1), 0, 20)), start, end, end))
            .isEmpty();
    }

    @Test
    void includesAnActionAtTheSnapshotAndExcludesFutureActions() {
        LocalDateTime injectedAt = MIDNIGHT.plusMinutes(30);
        List<MedicationExecutionAction> actions =
            List.of(action(ACTION_TYPE_COMPLETE, injectedAt, 0, 20));

        assertThat(MedicationIntakeCalculator.calculateHours(false, dosage(20), actions,
            MIDNIGHT, MIDNIGHT.plusHours(1), injectedAt.minusNanos(1))).isEmpty();
        assertThat(MedicationIntakeCalculator.calculateHours(false, dosage(20), actions,
            MIDNIGHT, MIDNIGHT.plusHours(1), injectedAt))
            .isEqualTo(Map.of(MIDNIGHT, 20.0));
    }

    @Test
    void recordsOnlyThePartsOfUtcHoursInsideTheStatisticalWindow() {
        LocalDateTime start = MIDNIGHT.plusMinutes(30);
        LocalDateTime end = start.plusDays(1);
        List<MedicationExecutionAction> actions = List.of(
            action(ACTION_TYPE_START, MIDNIGHT.minusMinutes(10), 60, 0),
            action(ACTION_TYPE_COMPLETE, MIDNIGHT.plusHours(2), 0, 0));

        Map<LocalDateTime, Double> beforeBoundary = MedicationIntakeCalculator.calculateHours(
            true, dosage(200), actions, start.minusDays(1), start, end);
        Map<LocalDateTime, Double> afterBoundary = MedicationIntakeCalculator.calculateHours(
            true, dosage(200), actions, start, end, end);

        assertThat(beforeBoundary)
            .isEqualTo(Map.of(MIDNIGHT.minusHours(1), 10.0, MIDNIGHT, 30.0));
        assertThat(afterBoundary).isEqualTo(Map.of(MIDNIGHT, 30.0, MIDNIGHT.plusHours(1), 60.0));
    }

    @Test
    void retainsEarlierConsumptionWhenCappingTheRemainingVolume() {
        LocalDateTime start = MIDNIGHT.plusMinutes(30);
        LocalDateTime end = MIDNIGHT.plusHours(2);
        List<MedicationExecutionAction> actions =
            List.of(action(ACTION_TYPE_START, MIDNIGHT.minusMinutes(10), 60, 0));

        assertThat(MedicationIntakeCalculator.calculateHours(true, dosage(30), actions,
            start, end, end)).isEmpty();
        assertThat(MedicationIntakeCalculator.calculateHours(true, dosage(95), actions,
            start, end, end)).isEqualTo(Map.of(MIDNIGHT, 30.0, MIDNIGHT.plusHours(1), 25.0));
    }

    @Test
    void preservesARecordedZeroForAnElapsedFractionOfAMinute() {
        LocalDateTime start = MIDNIGHT.plusMinutes(30);
        LocalDateTime cutoff = start.plusMinutes(1);
        List<MedicationExecutionAction> actions =
            List.of(action(ACTION_TYPE_START, start.plusSeconds(30), 60, 0));

        assertThat(MedicationIntakeCalculator.calculateHours(true, dosage(100), actions,
            start, start.plusDays(1), cutoff)).isEqualTo(Map.of(MIDNIGHT, 0.0));
    }

    @Test
    void addsFastPushWhilePausedWithoutResumingAndUsesTheAdjustedRate() {
        LocalDateTime end = MIDNIGHT.plusHours(2);
        List<MedicationExecutionAction> actions = List.of(
            action(ACTION_TYPE_START, MIDNIGHT, 60, 0),
            action(ACTION_TYPE_PAUSE, MIDNIGHT.plusMinutes(15), 0, 0),
            action(ACTION_TYPE_FAST_PUSH, MIDNIGHT.plusMinutes(30), 0, 9),
            action(ACTION_TYPE_RESUME, MIDNIGHT.plusHours(1), 30, 0),
            action(ACTION_TYPE_ADJUST_SPEED, MIDNIGHT.plusMinutes(90), 60, 0),
            action(ACTION_TYPE_COMPLETE, end, 0, 0));

        assertThat(MedicationIntakeCalculator.calculateHours(true, dosage(200), actions,
            MIDNIGHT, end, end.plusHours(1)))
            .isEqualTo(Map.of(MIDNIGHT, 24.0, MIDNIGHT.plusHours(1), 45.0));
    }

    private static MedicationDosageGroupPB dosage(double volumeMl) {
        return MedicationDosageGroupPB.newBuilder()
            .addMd(MedicationDosagePB.newBuilder().setIntakeVolMl(volumeMl))
            .build();
    }

    private static MedicationExecutionAction action(
        int type, LocalDateTime time, double rate, double volumeMl
    ) {
        return MedicationExecutionAction.builder().actionType(type).createdAt(time)
            .administrationRate(rate).intakeVolMl(volumeMl).build();
    }

    private static final LocalDateTime MIDNIGHT = LocalDateTime.of(2026, 12, 14, 0, 0);
}
