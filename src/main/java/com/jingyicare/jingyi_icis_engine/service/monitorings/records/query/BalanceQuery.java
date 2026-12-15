package com.jingyicare.jingyi_icis_engine.service.monitorings.records.query;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;

import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.experimental.Accessors;

import com.jingyicare.jingyi_icis_engine.service.settings.stats.StatsDayWindow;

/** 出入量先按请求时段和选中的统计日确定读取范围，再据此选管道和读取明细。 */
@Getter
@EqualsAndHashCode
@Accessors(fluent = true)
public final class BalanceQuery {
    public BalanceQuery(
        RecordQueryContext context, RecordTimeRange requestRange, List<StatsDayWindow> statsDays
    ) {
        this.context = Objects.requireNonNull(context);
        this.requestRange = Objects.requireNonNull(requestRange);
        this.statsDays = List.copyOf(statsDays);
        this.readRange = coveringRange(requestRange, this.statsDays);
    }

    public static BalanceQuery forStatsDay(RecordQueryContext context, StatsDayWindow day) {
        RecordTimeRange range = new RecordTimeRange(day.balanceStartUtc(), day.balanceEndUtc());
        return new BalanceQuery(context, range, List.of(day));
    }

    public static BalanceQuery forMedicationStatsDay(
        long pid, String deptId, String accountId, StatsDayWindow day
    ) {
        if (day.dayMidnightUtc() == null) {
            throw new IllegalArgumentException("出入量报表必须指定统计日");
        }
        return forStatsDay(new RecordQueryContext(
            pid, deptId, accountId, RecordQueryContext.MEDICATION_ONLY), day);
    }

    // 页面和用药重算各自确定统计日。空档仍读原范围，交叠时保留所有命中的日期。
    public static RecordTimeRange coveringRange(RecordTimeRange range, List<StatsDayWindow> days) {
        LocalDateTime start = range.startUtc();
        LocalDateTime end = range.endExclusiveUtc();
        for (StatsDayWindow day : days) {
            if (day.balanceStartUtc().isBefore(start)) start = day.balanceStartUtc();
            if (day.balanceEndUtc().isAfter(end)) end = day.balanceEndUtc();
        }
        return new RecordTimeRange(start, end);
    }

    private final RecordQueryContext context;
    private final RecordTimeRange requestRange;
    private final List<StatsDayWindow> statsDays;
    private final RecordTimeRange readRange;
}
