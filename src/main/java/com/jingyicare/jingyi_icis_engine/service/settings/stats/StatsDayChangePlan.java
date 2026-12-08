package com.jingyicare.jingyi_icis_engine.service.settings.stats;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.TreeMap;
import java.util.TreeSet;

import com.jingyicare.jingyi_icis_engine.entity.settings.BalanceStatsShift;
import com.jingyicare.jingyi_icis_engine.repository.snapshots.SnapshotJdbc.DateRange;
import com.jingyicare.jingyi_icis_engine.service.locks.LockKeys;
import com.jingyicare.jingyi_icis_engine.utils.Consts;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

record StatsDayChangePlan(
    String deptId, List<BalanceStatsShift> configs, List<DateRange> dates, List<Long> patientIds
) {
    List<String> lockKeys() {
        List<String> keys = new ArrayList<>();
        keys.add(LockKeys.statsDayConfig(deptId));
        if (!dates.isEmpty()) {
            // 覆盖首次生成快照的患者，锁后用主档锁冻结引擎内的科室成员。
            keys.add(LockKeys.patientRecords());
            patientIds.forEach(pid -> keys.add(LockKeys.patientSnapshot(pid)));
        }
        return keys;
    }

    static List<DateRange> affectedDates(
        List<BalanceStatsShift> current, Long id, ShiftConfig replacement, String zoneId
    ) {
        if (id != null && current.stream().noneMatch(shift -> id.equals(shift.getId()))) {
            return List.of();
        }
        if (replacement != null && current.stream().anyMatch(shift ->
            !shift.getId().equals(id)
                && shift.getEffectiveTime().equals(replacement.effectiveTime()))) {
            return List.of();
        }

        List<ShiftConfig> after = new ArrayList<>();
        for (BalanceStatsShift shift : current) {
            if (!shift.getId().equals(id)) after.add(ShiftConfig.from(shift));
        }
        if (replacement != null) after.add(replacement);

        NavigableMap<LocalDate, Hours> previousRules =
            byEffectiveDate(current.stream().map(ShiftConfig::from).toList(), zoneId);
        NavigableMap<LocalDate, Hours> nextRules = byEffectiveDate(after, zoneId);
        TreeSet<LocalDate> boundaries = new TreeSet<>(previousRules.keySet());
        boundaries.addAll(nextRules.keySet());

        List<DateRange> ranges = new ArrayList<>();
        LocalDate start = null;
        for (LocalDate boundary : boundaries) {
            boolean changed = !hoursAt(previousRules, boundary)
                .equals(hoursAt(nextRules, boundary));
            if (changed && start == null) start = boundary;
            if (!changed && start != null) {
                ranges.add(new DateRange(start, boundary));
                start = null;
            }
        }
        if (start != null) ranges.add(new DateRange(start, null));
        return ranges;
    }

    private static NavigableMap<LocalDate, Hours> byEffectiveDate(
        List<ShiftConfig> shifts, String zoneId
    ) {
        NavigableMap<LocalDate, Hours> result = new TreeMap<>();
        // 同一当地日期有多个配置时，窗口解析采用当天最后生效的一条。
        for (ShiftConfig shift : shifts.stream()
            .sorted(Comparator.comparing(ShiftConfig::effectiveTime).reversed()).toList()) {
            LocalDate day = TimeUtils.getLocalDateTimeFromUtc(shift.effectiveTime(), zoneId)
                .toLocalDate();
            Integer monHour = shift.monStartHour();
            result.putIfAbsent(day, new Hours(shift.startHour(),
                monHour != null && TimeUtils.isValidHour(monHour) ? monHour : shift.startHour()));
        }
        return result;
    }

    private static Hours hoursAt(NavigableMap<LocalDate, Hours> rules, LocalDate day) {
        Map.Entry<LocalDate, Hours> entry = rules.floorEntry(day);
        return entry == null ? DEFAULT_HOURS : entry.getValue();
    }

    record ShiftConfig(
        LocalDateTime effectiveTime, int startHour, Integer monStartHour, Integer halfDayHours
    ) {
        static ShiftConfig from(BalanceStatsShift shift) {
            return new ShiftConfig(shift.getEffectiveTime(), shift.getStartHour(),
                shift.getMonStartHour(), shift.getHalfDayShiftHours());
        }
    }

    private record Hours(int balance, int monitoring) {}

    private static final Hours DEFAULT_HOURS =
        new Hours(Consts.DEFAULT_SHIFT_START_HOUR, Consts.DEFAULT_SHIFT_START_HOUR);
}
