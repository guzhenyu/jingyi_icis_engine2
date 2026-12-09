package com.jingyicare.jingyi_icis_engine.service.orders.nursing;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;

import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.MedicationFrequencySpec;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisShift.ShiftSettingsPB;
import com.jingyicare.jingyi_icis_engine.service.orders.meta.frequencies.OrderFrequencySchedule;
import com.jingyicare.jingyi_icis_engine.service.settings.ShiftDayResolver;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

/** 长期间隔护嘱的固定周期，按本地班次日计算。 */
final class NursingOrderIntervalSchedule {
    private NursingOrderIntervalSchedule(
        LocalDateTime orderTimeUtc, LocalDateTime stopTimeUtc, ShiftSettingsPB shiftSettings,
        String zoneId, LocalDate firstShiftDate, List<LocalDateTime> firstPlanTimesLocal,
        long periodDays
    ) {
        this.orderTimeUtc = orderTimeUtc;
        this.stopTimeUtc = stopTimeUtc;
        this.shiftSettings = shiftSettings;
        this.zoneId = zoneId;
        this.firstShiftDate = firstShiftDate;
        this.firstPlanTimesLocal = firstPlanTimesLocal;
        this.periodDays = periodDays;
    }

    static boolean isFixedInterval(MedicationFrequencySpec frequency) {
        return frequency != null && !frequency.getIsOnce() && frequency.hasByInterval()
            && frequency.getByInterval().getIntervalDays() > 0;
    }

    static Optional<NursingOrderIntervalSchedule> create(
        LocalDateTime orderTimeUtc, LocalDateTime stopTimeUtc, ShiftSettingsPB shiftSettings,
        MedicationFrequencySpec frequency, String zoneId
    ) {
        if (!isFixedInterval(frequency) || frequency.getTimeCount() == 0) return Optional.empty();

        LocalDateTime openingShiftStart = ShiftDayResolver.getShiftDayStartLocal(
            shiftSettings, orderTimeUtc, zoneId);
        List<LocalDateTime> openingPlanTimesLocal = OrderFrequencySchedule.getPlanTimesLocal(
            openingShiftStart, frequency);
        boolean openingShiftHasPlan = openingPlanTimesLocal.stream()
            .map(time -> TimeUtils.getUtcFromLocalDateTime(time, zoneId))
            .anyMatch(time -> !time.isBefore(orderTimeUtc));
        LocalDate firstShiftDate = openingShiftStart.toLocalDate();
        List<LocalDateTime> firstPlanTimesLocal = openingPlanTimesLocal;
        if (!openingShiftHasPlan) {
            firstShiftDate = firstShiftDate.plusDays(1);
            firstPlanTimesLocal = openingPlanTimesLocal.stream()
                .map(time -> time.plusDays(1))
                .toList();
        }
        return Optional.of(new NursingOrderIntervalSchedule(orderTimeUtc, stopTimeUtc,
            shiftSettings, zoneId, firstShiftDate, firstPlanTimesLocal,
            frequency.getByInterval().getIntervalDays() + 1L));
    }

    LocalDate firstShiftDate() {
        return firstShiftDate;
    }

    boolean includes(LocalDateTime planTimeUtc) {
        return !planTimesInWindow(planTimeUtc, planTimeUtc.plusNanos(1)).isEmpty();
    }

    List<LocalDateTime> planTimesInWindow(
        LocalDateTime startUtc, LocalDateTime endExclusiveUtc
    ) {
        if (startUtc.isBefore(orderTimeUtc)) startUtc = orderTimeUtc;
        if (stopTimeUtc != null && stopTimeUtc.isBefore(endExclusiveUtc)) {
            endExclusiveUtc = stopTimeUtc;
        }
        if (!startUtc.isBefore(endExclusiveUtc)) return List.of();

        LocalDate startShiftDate = ShiftDayResolver.getShiftDayStartLocal(
            shiftSettings, startUtc, zoneId).toLocalDate();
        LocalDate endShiftDate = ShiftDayResolver.getShiftDayStartLocal(
            shiftSettings, endExclusiveUtc.minusNanos(1), zoneId).toLocalDate();
        // 夏令时跳时可能把前一班次日的时点推过班次起点。
        long firstOffset = Math.max(0, ChronoUnit.DAYS.between(firstShiftDate, startShiftDate) - 1);
        long remainder = firstOffset % periodDays;
        if (remainder != 0) firstOffset += periodDays - remainder;
        long lastOffset = ChronoUnit.DAYS.between(firstShiftDate, endShiftDate);

        List<LocalDateTime> result = new ArrayList<>();
        for (long offset = firstOffset; offset <= lastOffset; offset += periodDays) {
            for (LocalDateTime firstPlanTimeLocal : firstPlanTimesLocal) {
                LocalDateTime planTimeUtc = TimeUtils.getUtcFromLocalDateTime(
                    firstPlanTimeLocal.plusDays(offset), zoneId);
                if (!planTimeUtc.isBefore(startUtc) && planTimeUtc.isBefore(endExclusiveUtc)) {
                    result.add(planTimeUtc);
                }
            }
        }
        result.sort(Comparator.naturalOrder());
        return result;
    }

    private final LocalDateTime orderTimeUtc;
    private final LocalDateTime stopTimeUtc;
    private final ShiftSettingsPB shiftSettings;
    private final String zoneId;
    private final LocalDate firstShiftDate;
    private final List<LocalDateTime> firstPlanTimesLocal;
    private final long periodDays;
}
