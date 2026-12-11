package com.jingyicare.jingyi_icis_engine.service.monitorings.records;

import java.time.LocalDateTime;
import java.util.List;

import com.jingyicare.jingyi_icis_engine.service.settings.stats.StatsDayWindow;

/** 出入量原始记录的半开读取范围和要重算的完整统计日。 */
public record BalanceRecordsQueryPlan(
    LocalDateTime readStartUtc, LocalDateTime readEndUtc, List<StatsDayWindow> statsDays
) {
    public BalanceRecordsQueryPlan {
        statsDays = List.copyOf(statsDays);
    }

    public static BalanceRecordsQueryPlan forDisplay(
        LocalDateTime startUtc, LocalDateTime endUtc, List<StatsDayWindow> days
    ) {
        LocalDateTime readStart = startUtc;
        LocalDateTime readEnd = endUtc;
        for (StatsDayWindow day : days) {
            if (day.balanceStartUtc().isBefore(readStart)) readStart = day.balanceStartUtc();
            if (day.balanceEndUtc().isAfter(readEnd)) readEnd = day.balanceEndUtc();
        }
        return new BalanceRecordsQueryPlan(readStart, readEnd, days);
    }

    public static BalanceRecordsQueryPlan forStatsDay(StatsDayWindow day) {
        return new BalanceRecordsQueryPlan(
            day.balanceStartUtc(), day.balanceEndUtc(), List.of(day));
    }
}
