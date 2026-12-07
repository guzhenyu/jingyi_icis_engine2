package com.jingyicare.jingyi_icis_engine.service.orders.medication.intake;

import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

import com.jingyicare.jingyi_icis_engine.entity.medications.MedicationExecutionAction;
import com.jingyicare.jingyi_icis_engine.entity.medications.MedicationExecutionRecord;

/** 用药执行变更影响的闭区间。 */
public record MedicationIntakeTimeRange(LocalDateTime startUtc, LocalDateTime endUtc) {
    public static AffectedRanges calculateAffectedRanges(
        MedicationExecutionRecord record,
        List<MedicationExecutionAction> oldActions, List<MedicationExecutionAction> newActions,
        MedicationIntakeService.FluidIntakeData oldIntake,
        MedicationIntakeService.FluidIntakeData newIntake, LocalDateTime calcTimeUtc
    ) {
        Objects.requireNonNull(calcTimeUtc, "calcTimeUtc");
        MedicationIntakeTimeRange previous = calculateActionRange(
            oldActions, oldIntake, calcTimeUtc);
        MedicationIntakeTimeRange current = calculateActionRange(
            newActions, newIntake, calcTimeUtc);
        List<LocalDateTime> times = new ArrayList<>(6);
        times.add(record.getStartTime());
        times.add(record.getEndTime());
        if (previous != null) {
            times.add(previous.startUtc());
            times.add(previous.endUtc());
        }
        if (current != null) {
            times.add(current.startUtc());
            times.add(current.endUtc());
        }
        return new AffectedRanges(previous, current, rangeOf(times, calcTimeUtc));
    }

    private static MedicationIntakeTimeRange calculateActionRange(
        List<MedicationExecutionAction> actions, MedicationIntakeService.FluidIntakeData intake,
        LocalDateTime calcTimeUtc
    ) {
        List<LocalDateTime> times = new ArrayList<>();
        if (actions != null) actions.forEach(action -> times.add(action.getCreatedAt()));
        if (intake != null) times.addAll(intake.intakeMap.keySet());
        MedicationIntakeTimeRange range = rangeOf(times, calcTimeUtc);
        if (range == null || intake == null) return range;

        LocalDateTime runningEndUtc = intake.finishTime;
        if (runningEndUtc == null && intake.mlPerHour > 0 && !intake.isLeftZero()) {
            runningEndUtc = calcTimeUtc;
        }
        if (runningEndUtc == null || runningEndUtc.isAfter(calcTimeUtc)
            || !runningEndUtc.isAfter(range.endUtc())) return range;
        // 输注区间排除结束时刻，恰好在该时刻发生的动作仍作为独立时间点纳入。
        return new MedicationIntakeTimeRange(range.startUtc(), runningEndUtc.minusNanos(1));
    }

    private static MedicationIntakeTimeRange rangeOf(
        List<LocalDateTime> times, LocalDateTime calcTimeUtc
    ) {
        List<LocalDateTime> valid = times.stream()
            .filter(time -> time != null && !time.isAfter(calcTimeUtc)).toList();
        if (valid.isEmpty()) return null;

        // 执行动作发生在任意时刻，入量观察项按整点存储。
        return new MedicationIntakeTimeRange(
            Collections.min(valid).truncatedTo(ChronoUnit.HOURS), Collections.max(valid));
    }

    public record AffectedRanges(
        MedicationIntakeTimeRange previous, MedicationIntakeTimeRange current,
        MedicationIntakeTimeRange combined
    ) {}
}
