package com.jingyicare.jingyi_icis_engine.service.reports.ah2report;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import org.springframework.stereotype.Component;

import com.jingyicare.jingyi_icis_engine.proto.IcisConfig.Config;
import com.jingyicare.jingyi_icis_engine.service.settings.stats.StatsDayWindow;
import com.jingyicare.jingyi_icis_engine.service.settings.stats.StatsDayWindowResolver;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

@Component
public class Ah2ReportDayPlanner {
    public Ah2ReportDayPlanner(Config config, StatsDayWindowResolver resolver) {
        this.zone = ZoneId.of(config.getZoneId());
        this.resolver = resolver;
    }

    public record ReportDay(StatsDayWindow window, LocalDateTime rowStartUtc) {
        public LocalDateTime rowEndUtc() {
            return window.balanceEndUtc();
        }

        public LocalDateTime halfDayEndUtc() {
            return window.balanceStartUtc().plusHours(window.halfDayShiftHours());
        }
    }

    public record ReportDays(
        List<ReportDay> requiredDays, Map<LocalDateTime, ReportDay> cachedDays
    ) {
        public ReportDays {
            requiredDays = List.copyOf(requiredDays);
            cachedDays = Map.copyOf(cachedDays);
        }
    }

    public List<ReportDay> plan(
        String deptId, LocalDateTime admissionUtc, LocalDateTime queryEndUtc
    ) {
        return plan(deptId, admissionUtc, queryEndUtc, List.of()).requiredDays();
    }

    public ReportDays plan(
        String deptId, LocalDateTime admissionUtc, LocalDateTime queryEndUtc,
        Collection<LocalDateTime> cachedMidnights
    ) {
        if (!admissionUtc.isBefore(queryEndUtc)) return new ReportDays(List.of(), Map.of());

        LocalDate admission = localDate(admissionUtc);
        LocalDate end = localDate(queryEndUtc);
        LocalDate first = admission.isBefore(end) ? admission.minusDays(1) : end.minusDays(1);
        LocalDate last = admission.isAfter(end) ? admission : end;
        List<LocalDate> requiredDates = first.datesUntil(last.plusDays(1)).toList();
        Set<LocalDate> datesToResolve = new TreeSet<>(requiredDates);
        List<LocalDate> cachedDates = new ArrayList<>();
        for (LocalDateTime midnight : cachedMidnights) {
            if (midnight == null) continue;
            LocalDate date = localDate(midnight);
            if (!midnight.equals(TimeUtils.getDayMidnightUtc(date, zone))) continue;
            cachedDates.add(date);
            datesToResolve.add(date);
            datesToResolve.add(date.minusDays(1));
        }

        List<LocalDate> dates = List.copyOf(datesToResolve);
        List<StatsDayWindow> windows = resolver.resolve(dates.stream()
            .map(date -> TimeUtils.getDayMidnightUtc(date, zone)).toList(), deptId);
        Map<LocalDate, StatsDayWindow> windowsByDate = new HashMap<>();
        for (int i = 0; i < dates.size(); i++) {
            windowsByDate.put(dates.get(i), windows.get(i));
        }

        List<ReportDay> required = requiredDays(requiredDates, windowsByDate,
            admissionUtc, queryEndUtc);
        if (required.isEmpty()) return new ReportDays(List.of(), Map.of());

        Map<LocalDateTime, ReportDay> cached = new HashMap<>();
        LocalDateTime lastRequiredMidnight = required.getLast().window().dayMidnightUtc();
        for (LocalDate date : cachedDates) {
            StatsDayWindow day = windowsByDate.get(date);
            if (day.dayMidnightUtc().isAfter(lastRequiredMidnight)) {
                LocalDateTime rowStartUtc = windowsByDate.get(date.minusDays(1)).balanceEndUtc();
                cached.put(day.dayMidnightUtc(), new ReportDay(day, rowStartUtc));
            }
        }
        return new ReportDays(required, cached);
    }

    private List<ReportDay> requiredDays(
        List<LocalDate> dates, Map<LocalDate, StatsDayWindow> windows,
        LocalDateTime admissionUtc, LocalDateTime queryEndUtc
    ) {
        int firstIndex = 0;
        // 入科落在重叠区时，从起点较晚的统计日开始分页。
        for (int i = 0; i < dates.size(); i++) {
            if (windows.get(dates.get(i)).balanceStartUtc().isAfter(admissionUtc)) break;
            firstIndex = i;
        }
        if (!admissionUtc.isBefore(windows.get(dates.get(firstIndex)).balanceEndUtc())) {
            firstIndex++;
        }

        List<ReportDay> days = new ArrayList<>();
        for (int i = firstIndex; i < dates.size(); i++) {
            StatsDayWindow day = windows.get(dates.get(i));
            LocalDateTime rowStartUtc = days.isEmpty()
                ? firstRowStart(day, admissionUtc) : days.getLast().rowEndUtc();
            if (!rowStartUtc.isBefore(queryEndUtc)) break;
            // 正文按相邻统计日的结束点连续取数，在切点重叠或空档时只展示一次。
            if (!day.balanceStartUtc().isBefore(day.balanceEndUtc())
                || !rowStartUtc.isBefore(day.balanceEndUtc())) {
                throw new IllegalArgumentException("Invalid AH2 window on " + dates.get(i));
            }
            days.add(new ReportDay(day, rowStartUtc));
        }
        return days;
    }

    private LocalDateTime firstRowStart(StatsDayWindow day, LocalDateTime admissionUtc) {
        return admissionUtc.isBefore(day.balanceStartUtc()) ? admissionUtc : day.balanceStartUtc();
    }

    private LocalDate localDate(LocalDateTime utc) {
        return TimeUtils.getLocalDateTimeFromUtc(utc, zone.getId()).toLocalDate();
    }

    private final ZoneId zone;
    private final StatsDayWindowResolver resolver;
}
