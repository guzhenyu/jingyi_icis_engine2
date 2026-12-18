package com.jingyicare.jingyi_icis_engine.service.reports.ah2report;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;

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

    public List<ReportDay> plan(
        String deptId, LocalDateTime admissionUtc, LocalDateTime queryEndUtc
    ) {
        if (!admissionUtc.isBefore(queryEndUtc)) return List.of();
        LocalDate first = localDate(admissionUtc).minusDays(1);
        LocalDate last = localDate(queryEndUtc);
        List<StatsDayWindow> windows = resolver.resolve(first.datesUntil(last.plusDays(1))
            .map(date -> TimeUtils.getDayMidnightUtc(date, zone)).toList(), deptId);

        int firstIndex = 0;
        // 入科落在重叠区时，从起点较晚的统计日开始分页。
        for (int i = 0; i < windows.size(); i++) {
            if (windows.get(i).balanceStartUtc().isAfter(admissionUtc)) break;
            firstIndex = i;
        }
        if (!admissionUtc.isBefore(windows.get(firstIndex).balanceEndUtc())) {
            firstIndex++;
        }

        List<ReportDay> days = new ArrayList<>();
        for (int i = firstIndex; i < windows.size(); i++) {
            StatsDayWindow day = windows.get(i);
            LocalDateTime rowStartUtc = days.isEmpty()
                ? firstRowStart(day, admissionUtc) : days.getLast().rowEndUtc();
            if (!rowStartUtc.isBefore(queryEndUtc)) break;
            // 正文按相邻统计日的结束点连续取数，在切点重叠或空档时只展示一次。
            if (!day.balanceStartUtc().isBefore(day.balanceEndUtc())
                || !rowStartUtc.isBefore(day.balanceEndUtc())) {
                throw new IllegalArgumentException("Invalid AH2 window on " + first.plusDays(i));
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
