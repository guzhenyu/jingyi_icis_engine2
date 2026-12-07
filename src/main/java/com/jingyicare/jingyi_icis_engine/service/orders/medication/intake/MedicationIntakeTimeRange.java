package com.jingyicare.jingyi_icis_engine.service.orders.medication.intake;

import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

import com.jingyicare.jingyi_icis_engine.entity.medications.MedicationExecutionAction;
import com.jingyicare.jingyi_icis_engine.entity.medications.MedicationExecutionRecord;

/** 用药入量重算和护理单失效所涉及的闭区间。 */
public record MedicationIntakeTimeRange(LocalDateTime startUtc, LocalDateTime endUtc) {
    public static Optional<MedicationIntakeTimeRange> calculate(
        MedicationExecutionRecord record,
        List<MedicationExecutionAction> oldActions, List<MedicationExecutionAction> newActions,
        MedicationIntakeService.FluidIntakeData oldIntake,
        MedicationIntakeService.FluidIntakeData newIntake
    ) {
        List<LocalDateTime> times = new ArrayList<>();
        times.add(record.getStartTime());
        times.add(record.getEndTime());
        includeActions(times, oldActions);
        includeActions(times, newActions);
        includeIntake(times, oldIntake);
        includeIntake(times, newIntake);
        List<LocalDateTime> sortedTimes = times.stream().filter(Objects::nonNull).sorted().toList();
        if (sortedTimes.isEmpty()) return Optional.empty();

        // 执行动作发生在任意时刻，入量观察项按整点存储。
        return Optional.of(new MedicationIntakeTimeRange(
            sortedTimes.getFirst().truncatedTo(ChronoUnit.HOURS), sortedTimes.getLast()));
    }

    /** 删除包含闭区间末端。查询排除上界，因此将末端向后移一纳秒。 */
    public LocalDateTime queryEndUtc() {
        return endUtc.plusNanos(1);
    }

    private static void includeActions(
        List<LocalDateTime> times, List<MedicationExecutionAction> actions
    ) {
        if (actions != null) actions.forEach(action -> times.add(action.getCreatedAt()));
    }

    private static void includeIntake(
        List<LocalDateTime> times, MedicationIntakeService.FluidIntakeData intake
    ) {
        if (intake == null) return;
        times.addAll(intake.intakeMap.keySet());
        times.add(intake.estimatedFinishTime);
    }
}
