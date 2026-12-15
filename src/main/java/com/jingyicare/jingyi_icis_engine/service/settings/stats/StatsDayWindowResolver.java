package com.jingyicare.jingyi_icis_engine.service.settings.stats;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

import org.springframework.stereotype.Component;

import com.jingyicare.jingyi_icis_engine.entity.settings.BalanceStatsShift;
import com.jingyicare.jingyi_icis_engine.service.ProtoConfig;
import com.jingyicare.jingyi_icis_engine.utils.Consts;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

@Component
public class StatsDayWindowResolver {
    public StatsDayWindowResolver(
        ProtoConfig protoConfig,
        StatsDayConfigReader statsDayConfigReader
    ) {
        this.ZONE_ID = protoConfig.getConfig().getZoneId();
        this.zone = ZoneId.of(ZONE_ID);
        this.statsDayConfigReader = statsDayConfigReader;
    }

    /** dayMidnightUtc 是当地统计日午夜对应的 UTC 时刻，不是模块查询起点。 */
    public StatsDayWindow resolve(LocalDateTime dayMidnightUtc, String deptId) {
        return resolve(Collections.singletonList(dayMidnightUtc), deptId).get(0);
    }

    /**
     * 批量解析当地统计日午夜对应的 UTC，结果与输入逐项对应，保留顺序和重复项。
     * 非空输入只读取一次科室配置历史；空列表返回空列表。
     */
    public List<StatsDayWindow> resolve(List<LocalDateTime> dayMidnightUtcs, String deptId) {
        requireDepartment(deptId);
        if (dayMidnightUtcs == null) {
            throw new IllegalArgumentException("Statistical days are required");
        }

        // 验证当地午夜对应的 UTC 时刻，转换为当地日期，检查是否与输入一致。
        List<LocalDate> days = new ArrayList<>(dayMidnightUtcs.size());
        for (LocalDateTime dayMidnightUtc : dayMidnightUtcs) {
            if (dayMidnightUtc == null) {
                throw new IllegalArgumentException("Statistical day is required");
            }
            LocalDate day = TimeUtils.getLocalDateTimeFromUtc(dayMidnightUtc, ZONE_ID)
                .toLocalDate();
            if (!dayMidnightUtc.equals(TimeUtils.getDayMidnightUtc(day, zone))) {
                throw new IllegalArgumentException("Statistical day must start at local midnight");
            }
            days.add(day);
        }
        if (days.isEmpty()) return List.of();

        List<BalanceStatsShift> shifts = statsDayConfigReader.listActiveByDept(deptId);
        List<StatsDayWindow> windows = new ArrayList<>(days.size());
        for (LocalDate day : days) {
            windows.add(resolveDay(day, shifts));
        }
        return windows;
    }

    /** 按医院当地统计日期解析观察与出入量窗口。 */
    public StatsDayWindow resolveByDate(LocalDate day, String deptId) {
        requireDepartment(deptId);
        if (day == null) {
            throw new IllegalArgumentException("Statistical day is required");
        }
        return resolveDay(day, statsDayConfigReader.listActiveByDept(deptId));
    }

    /**
     * 返回观察或出入量半开窗口包含 utc 的统计日期，按日期升序去重。
     * 各统计日独立选取配置，因此配置变更时可能返回多个日期，也可能返回空列表。
     * 仅检查当地前一天、当天、后一天，面向当前业务，不保证历史大幅时区跳变的完整性。
     * 例如萨摩亚、托克劳（2011）、基里巴斯（1994）、马绍尔群岛（1993）的跳日，
     * 以及莫斯科（1918）的跨午夜前拨，可能使时间点归属当地前两天的统计窗口。
     */
    public List<LocalDate> resolveStatisticDates(LocalDateTime utc, String deptId) {
        return resolveStatisticDates(Collections.singletonList(utc), deptId).get(utc);
    }

    /** 按输入首次出现的顺序解析观察或出入量统计日。非空批次查询一次配置。 */
    public Map<LocalDateTime, List<LocalDate>> resolveStatisticDates(
        List<LocalDateTime> utcs, String deptId
    ) {
        return resolveDates(utcs, deptId, true);
    }

    /** 仅返回监测半开窗口命中的统计日，窗口重叠时保留所有命中日期。 */
    public Map<LocalDateTime, List<LocalDate>> resolveMonitoringDates(
        List<LocalDateTime> utcs, String deptId
    ) {
        return resolveDates(utcs, deptId, false);
    }

    private Map<LocalDateTime, List<LocalDate>> resolveDates(
        List<LocalDateTime> utcs, String deptId, boolean includeBalance
    ) {
        Map<LocalDateTime, List<LocalDate>> dates = new LinkedHashMap<>();
        resolveDateMatches(utcs, deptId).forEach((time, matches) -> dates.put(time,
            matches.stream().filter(match -> includeBalance || match.monitoring())
                .map(DateMatch::date).toList()));
        return dates;
    }

    /** 同一时点在该统计日实际命中的窗口。重叠日各自保留，空档不补日期。 */
    public record DateMatch(LocalDate date, boolean monitoring, boolean balance) {}

    /** 观察及出入量分别归档。整批时点只查一次科室配置，共用每日窗口。 */
    public Map<LocalDateTime, List<DateMatch>> resolveDateMatches(
        List<LocalDateTime> utcs, String deptId
    ) {
        requireDepartment(deptId);
        if (utcs == null || utcs.stream().anyMatch(Objects::isNull)) {
            throw new IllegalArgumentException("Time is required");
        }
        if (utcs.isEmpty()) return Map.of();

        List<BalanceStatsShift> shifts = statsDayConfigReader.listActiveByDept(deptId);
        Map<LocalDate, StatsDayWindow> windows = new HashMap<>();
        Map<LocalDateTime, List<DateMatch>> statisticDates = new LinkedHashMap<>();
        for (LocalDateTime utc : utcs) {
            if (statisticDates.containsKey(utc)) continue;
            List<DateMatch> matches = new ArrayList<>();
            for (LocalDate day : candidateDays(utc)) {
                StatsDayWindow window = windows.computeIfAbsent(
                    day, key -> resolveDay(key, shifts));
                boolean monitoring = containsUtc(utc,
                    window.monitoringStartUtc(), window.monitoringEndUtc());
                boolean balance = containsUtc(utc,
                    window.balanceStartUtc(), window.balanceEndUtc());
                if (monitoring || balance) matches.add(new DateMatch(day, monitoring, balance));
            }
            statisticDates.put(utc, matches);
        }
        return statisticDates;
    }

    /**
     * 按输入首次出现的顺序，返回各时间点命中的出入量窗口起点（UTC）。
     * 窗口包含起点，排除结束时刻。窗口重叠可命中多个起点，空缺时返回空列表。
     */
    public Map<LocalDateTime, List<LocalDateTime>> resolveBalanceStartsUtc(
        String deptId, List<LocalDateTime> inputTimesUtc
    ) {
        requireDepartment(deptId);
        if (inputTimesUtc == null || inputTimesUtc.stream().anyMatch(Objects::isNull)) {
            throw new IllegalArgumentException("Time is required");
        }
        if (inputTimesUtc.isEmpty()) return Map.of();

        List<BalanceStatsShift> shifts = statsDayConfigReader.listActiveByDept(deptId);
        Map<LocalDateTime, List<LocalDateTime>> balanceStarts = new LinkedHashMap<>();
        for (LocalDateTime utc : inputTimesUtc) {
            balanceStarts.computeIfAbsent(utc, time -> resolveBalanceWindows(time, shifts).stream()
                .map(StatsDayWindow::balanceStartUtc)
                .collect(Collectors.toCollection(ArrayList::new)));
        }
        return balanceStarts;
    }

    /**
     * 按当地统计日期升序返回包含该 UTC 时点的出入量窗口。
     * 窗口包含起点、排除终点，重叠时返回所有命中，空档时返回空列表。
     * 与统计日期的时点解析相同，只检查当地前一天、当天、后一天。
     */
    public List<StatsDayWindow> resolveBalanceWindowsAt(LocalDateTime utc, String deptId) {
        requireDepartment(deptId);
        if (utc == null) {
            throw new IllegalArgumentException("Time is required");
        }
        return resolveBalanceWindows(utc, statsDayConfigReader.listActiveByDept(deptId));
    }

    /**
     * 按当地统计日期升序返回与 UTC 半开区间 [startUtc, endUtc) 相交的完整出入量窗口。
     * 只接触区间端点不算相交。空区间或完全落在空档中的区间返回空列表。
     * 非空区间只读取一次科室配置。与时点解析一样，不覆盖历史大幅时区跳变。
     */
    public List<StatsDayWindow> resolveBalanceWindowsOverlapping(
        String deptId, LocalDateTime startUtc, LocalDateTime endUtc
    ) {
        return resolveOverlapping(deptId, startUtc, endUtc, true);
    }

    public List<StatsDayWindow> resolveMonitoringWindowsOverlapping(
        String deptId, LocalDateTime startUtc, LocalDateTime endUtc
    ) {
        return resolveOverlapping(deptId, startUtc, endUtc, false);
    }

    private List<StatsDayWindow> resolveOverlapping(
        String deptId, LocalDateTime startUtc, LocalDateTime endUtc, boolean balance
    ) {
        requireDepartment(deptId);
        if (startUtc == null || endUtc == null || startUtc.isAfter(endUtc)) {
            throw new IllegalArgumentException("Invalid time range");
        }
        if (startUtc.equals(endUtc)) return List.of();

        LocalDate startDay = TimeUtils.getLocalDateTimeFromUtc(startUtc, ZONE_ID).toLocalDate();
        LocalDate endDay = TimeUtils.getLocalDateTimeFromUtc(endUtc, ZONE_ID).toLocalDate();
        // 时钟跨午夜回拨时，当地结束日期可能早于开始日期。
        LocalDate firstDay = startDay.isBefore(endDay) ? startDay : endDay;
        LocalDate lastDay = startDay.isAfter(endDay) ? startDay : endDay;
        List<BalanceStatsShift> shifts = statsDayConfigReader.listActiveByDept(deptId);
        // 加入两侧相邻日，以覆盖跨午夜的统计窗口和夏令时回拨。
        return firstDay.minusDays(1).datesUntil(lastDay.plusDays(2))
            .map(day -> resolveDay(day, shifts))
            .filter(window -> {
                LocalDateTime start = balance
                    ? window.balanceStartUtc() : window.monitoringStartUtc();
                LocalDateTime end = balance ? window.balanceEndUtc() : window.monitoringEndUtc();
                return start.isBefore(end) && start.isBefore(endUtc) && startUtc.isBefore(end);
            })
            .toList();
    }

    /**
     * 按当地日期升序返回两个端点命中的出入量统计日及其间每日的窗口，包含首尾。
     * 端点无命中时纳入当地当天和前一天。整批只读取一次科室配置。
     */
    public List<StatsDayWindow> getAffectedStatsDayWindows(
        String deptId, LocalDateTime startUtc, LocalDateTime endUtc
    ) {
        if (startUtc == null || endUtc == null || startUtc.isAfter(endUtc)) {
            throw new IllegalArgumentException("Invalid time range");
        }
        requireDepartment(deptId);

        List<BalanceStatsShift> shifts = statsDayConfigReader.listActiveByDept(deptId);
        List<LocalDate> affectedDays = new ArrayList<>();
        for (LocalDateTime utc : List.of(startUtc, endUtc)) {
            List<StatsDayWindow> matches = resolveBalanceWindows(utc, shifts);
            if (matches.isEmpty()) {
                LocalDate day = TimeUtils.getLocalDateTimeFromUtc(utc, ZONE_ID).toLocalDate();
                affectedDays.add(day.minusDays(1));
                affectedDays.add(day);
            } else {
                for (StatsDayWindow window : matches) {
                    affectedDays.add(TimeUtils.getLocalDateTimeFromUtc(
                        window.dayMidnightUtc(), ZONE_ID).toLocalDate());
                }
            }
        }
        LocalDate firstDay = Collections.min(affectedDays);
        LocalDate lastDay = Collections.max(affectedDays);
        return firstDay.datesUntil(lastDay.plusDays(1))
            .map(day -> resolveDay(day, shifts))
            .toList();
    }

    /** 返回出入量区间最早和最晚命中的统计日及中间日期。 */
    public List<LocalDate> resolveAffectedBalanceDates(
        String deptId, Collection<BalanceRange> ranges
    ) {
        requireDepartment(deptId);
        if (ranges.isEmpty()) return List.of();

        List<BalanceStatsShift> shifts = statsDayConfigReader.listActiveByDept(deptId);
        Map<LocalDate, StatsDayWindow> windows = new HashMap<>();
        List<LocalDate> boundaryDates = new ArrayList<>();
        for (BalanceRange range : ranges) {
            // 每个统计日窗口跨相邻当地日期，首尾命中日期在区间两端附近。
            List<LocalDate> candidates = new ArrayList<>(candidateDays(range.startUtc()));
            candidates.addAll(candidateDays(range.endUtc()));
            for (LocalDate day : candidates) {
                StatsDayWindow window =
                    windows.computeIfAbsent(day, key -> resolveDay(key, shifts));
                if (!range.endUtc().isBefore(window.balanceStartUtc())
                    && range.startUtc().isBefore(window.balanceEndUtc())) {
                    boundaryDates.add(day);
                }
            }
        }
        List<LocalDate> sortedDates = boundaryDates.stream().distinct().sorted().toList();
        return sortedDates.isEmpty() ? List.of()
            : sortedDates.getFirst().datesUntil(sortedDates.getLast().plusDays(1)).toList();
    }

    public record BalanceRange(LocalDateTime startUtc, LocalDateTime endUtc) {
        public BalanceRange {
            if (startUtc == null || endUtc == null || startUtc.isAfter(endUtc)) {
                throw new IllegalArgumentException("Invalid balance time range");
            }
        }
    }

    private List<StatsDayWindow> resolveBalanceWindows(
        LocalDateTime utc, List<BalanceStatsShift> shifts
    ) {
        List<StatsDayWindow> windows = new ArrayList<>();
        for (LocalDate candidateDay : candidateDays(utc)) {
            StatsDayWindow window = resolveDay(candidateDay, shifts);
            if (containsUtc(utc, window.balanceStartUtc(), window.balanceEndUtc())) {
                windows.add(window);
            }
        }
        return windows;
    }

    private List<LocalDate> candidateDays(LocalDateTime utc) {
        // 取当前时间点的当地日期及前后各一天，避免配置变更时遗漏。
        LocalDate day = TimeUtils.getLocalDateTimeFromUtc(utc, ZONE_ID).toLocalDate();
        return List.of(day.minusDays(1), day, day.plusDays(1));
    }

    private boolean containsUtc(LocalDateTime utc, LocalDateTime start, LocalDateTime end) {
        return !utc.isBefore(start) && utc.isBefore(end);
    }

    private static void requireDepartment(String deptId) {
        if (deptId == null || deptId.isBlank()) {
            throw new IllegalArgumentException("Department is required");
        }
    }

    private StatsDayWindow resolveDay(LocalDate day, List<BalanceStatsShift> shifts) {
        LocalDate nextDay = day.plusDays(1);
        LocalDateTime cutoff = TimeUtils.getDayMidnightUtc(nextDay, zone);
        // 配置已按生效时间倒序排列，严格排除恰好在截止时刻生效的记录。
        BalanceStatsShift shift = shifts.stream()
            .filter(candidate -> candidate.getEffectiveTime().isBefore(cutoff))
            .findFirst().orElse(null);

        Integer startHour = shift == null ? Consts.DEFAULT_SHIFT_START_HOUR : shift.getStartHour();
        if (startHour == null || !TimeUtils.isValidHour(startHour)) {
            throw new IllegalArgumentException("Invalid balance start hour: " + startHour);
        }
        Integer configuredMonHour = shift == null ? null : shift.getMonStartHour();
        int monHour = configuredMonHour != null && TimeUtils.isValidHour(configuredMonHour)
            ? configuredMonHour : startHour;
        Integer configuredHalfHours = shift == null ? null : shift.getHalfDayShiftHours();
        int halfHours = configuredHalfHours != null && configuredHalfHours >= 1
            && configuredHalfHours <= 23 ? configuredHalfHours : DEFAULT_HALF_DAY_HOURS;

        // 两个当地端点分别换算，保留相邻统计日之间的重叠或空缺。
        return new StatsDayWindow(
            TimeUtils.getDayMidnightUtc(day, zone),
            getHourUtc(day, monHour),
            getHourUtc(nextDay, monHour),
            getHourUtc(day, startHour),
            getHourUtc(nextDay, startHour),
            startHour, monHour, halfHours);
    }

    private LocalDateTime getHourUtc(LocalDate day, int hour) {
        return TimeUtils.getUtcFromLocalDateTime(day.atTime(hour, 0), ZONE_ID);
    }

    private static final int DEFAULT_HALF_DAY_HOURS = 12;

    private final String ZONE_ID;
    private final ZoneId zone;
    private final StatsDayConfigReader statsDayConfigReader;
}
